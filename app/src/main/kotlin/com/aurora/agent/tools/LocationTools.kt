package com.aurora.agent.tools

import com.aurora.agent.model.DiffLine
import com.aurora.agent.model.Geo
import com.aurora.agent.model.GeoMap
import com.aurora.agent.model.GeoPoint
import com.aurora.agent.model.MapPlace
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.model.ToolResult
import com.aurora.agent.provider.ApiException
import com.aurora.agent.provider.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.cos
import kotlin.math.roundToInt

/** A position from the phone. */
data class GeoFix(val point: GeoPoint, val accuracyM: Float?, val provider: String, val time: Long)

/** Where the phone is. Throws [ToolError] with a readable reason when it can't tell. */
fun interface LocationSource {
    suspend fun current(): GeoFix
}

/** The web calls the location tools make; tests replace it. */
interface GeoHttp {
    /** [readMs]: how long to wait for the answer before giving up; 0 means the normal 15 s. */
    suspend fun get(url: String, headers: Map<String, String> = emptyMap(), readMs: Int = 0): JSONObject
    suspend fun post(url: String, headers: Map<String, String>, body: JSONObject, readMs: Int = 0): JSONObject
}

/** Map and place services answer in a second or two; a request that takes longer is dropped, not waited for. */
object DefaultGeoHttp : GeoHttp {
    override suspend fun get(url: String, headers: Map<String, String>, readMs: Int) =
        Http.getJson(url, headers, retries = if (readMs > 0) 0 else 1, readMs = if (readMs > 0) readMs else 15_000)

    override suspend fun post(url: String, headers: Map<String, String>, body: JSONObject, readMs: Int) =
        Http.postJson(url, headers, body, retries = 1, readMs = if (readMs > 0) readMs else 20_000)
}

/**
 * Location, nearby places and routes. Every call waits for the user's approval, in every mode,
 * because each one reveals where the user is. With a Google Maps key set, places and routes come
 * from Google; otherwise from OpenStreetMap (Overpass, Nominatim, OSRM). The result shows as a map
 * in the chat that opens the real Google Maps.
 */
class LocationTools(
    private val source: LocationSource,
    private val googleKey: () -> String?,
    private val http: GeoHttp = DefaultGeoHttp,
    /** Satellite views, photos and Street View for vision models; null in tests. */
    private val imagery: GeoImagery? = null,
    /** Free web search for place_details reviews (returns the result text), or null when there is none. */
    private val webSearch: (suspend (String) -> String?)? = null,
) : ToolRuntime {

    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            "get_location",
            "Get the user's current location (coordinates, accuracy and nearest address). Waits for the user's " +
                "approval every time. Shows a map in the chat. Only use it when the user's request needs where they are.",
            schema(required = emptyList()),
        ),
        ToolSpec(
            "find_places",
            "Find places near the user, near coordinates, or in a named area (near_place: \"Kreuzberg, Berlin\"). Much more than one " +
                "keyword: run several searches at once (queries), use exact OpenStreetMap filters (osm_tags), keep only places that " +
                "contain a feature (with_feature: playgrounds with a rope or suspension bridge, parks with a drinking fountain), keep " +
                "only places whose descriptions or reviews mention keywords, and attach satellite views of the best matches (look) to " +
                "check them yourself. Results are sorted by distance with direction, address, hours and details, and shown on a map. " +
                "Needs the user's approval only when it uses their current location.",
            schema(
                "query" to prop("string", "What to look for, e.g. \"public toilet\", \"coffee\", \"IKEA\", \"playground\". A list (\"forest, meadow, lake\") is searched item by item."),
                "queries" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string"))
                    .put("description", "Several searches merged into one result, e.g. [\"playground\", \"adventure playground\", \"Spielplatz\"]. Write them in the local language of the area as well as English (Aurora adds German itself in Germany, Austria and Switzerland)."),
                "osm_tags" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put(
                    "description",
                    "Exact OpenStreetMap filters (any of them matches). Conditions joined with &: \"leisure=playground\", " +
                        "\"amenity=cafe&outdoor_seating=yes\", \"shop~bakery|pastry\" (~ is a regex), \"amenity=toilets&wheelchair=yes\".",
                ),
                "with_feature" to prop(
                    "string",
                    "Keep only places that have this inside or right next to them, as an OSM filter. Playground equipment is mapped as " +
                        "playground=* nodes (slide, swing, climbingframe, zipwire, bridge, rope_traverse, sandpit, water…), e.g. " +
                        "\"playground~bridge|rope\"; other examples: \"amenity=drinking_water\", \"amenity=bench\", \"leisure=picnic_table\".",
                ),
                "feature_radius_m" to prop("integer", "How far from the place's area a feature may be. Default 30."),
                "keywords" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put(
                    "description",
                    "Prefer places whose name, description, tags or (with a Google key and details) reviews mention any of these, " +
                        "e.g. [\"suspension bridge\", \"Hängebrücke\"]. Matching places come first.",
                ),
                "details" to prop("boolean", "Include every OSM tag, or Google's summary, website, weekly hours and review snippets."),
                "look" to prop("integer", "Attach satellite views of the top N results (0-4, default 0) so you can inspect them."),
                "radius_m" to prop("integer", "Search radius in meters, 100 to 20000. Default 1500."),
                "limit" to prop("integer", "Maximum places, 1 to 25. Default 8."),
                "near_place" to prop("string", "Search around a named place or address instead of the user's location."),
                "near_lat" to prop("number", "Search around this latitude instead of the user's location."),
                "near_lng" to prop("number", "Search around this longitude instead of the user's location."),
                "osm_tag" to prop("string", "Single OpenStreetMap tag (older form of osm_tags)."),
                required = emptyList(),
            ),
        ),
        ToolSpec(
            "look_at_place",
            "Look at a place with your own eyes (needs a model that reads images): a satellite photo, a street map, photos people " +
                "took nearby (Wikimedia Commons) and, with a Google Maps key, Street View and the place's own photos. Use it to check " +
                "what's really there (playground equipment, entrances, parking, terrain, what a building looks like) or to describe " +
                "a place. Give coordinates (from find_places or get_location) or a place name. Doesn't use the user's location, so no approval.",
            schema(
                "lat" to prop("number", "Latitude."),
                "lng" to prop("number", "Longitude."),
                "place" to prop("string", "A place or address to look up when you have no coordinates."),
                "views" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put(
                    "description", "Any of satellite, map, photos, street, place_photos. Default: satellite and photos (plus street with a Google key).",
                ),
                "zoom" to prop("integer", "Satellite/map zoom 14-19. 19 ≈ 120 m across (equipment, cars), 18 ≈ 240 m, 16 ≈ 1 km. Default 18."),
                "heading" to prop("integer", "Street View direction in degrees (0 = north). Default: Google's choice."),
                "place_id" to prop("string", "Google place id from find_places, for place_photos."),
                "photo_radius_m" to prop("integer", "How far nearby photos may be. Default 150."),
                "count" to prop("integer", "Max photos per photo view, 1-4. Default 3."),
                required = emptyList(),
            ),
        ),
        ToolSpec(
            "place_details",
            "Look closer at one place, free (no Google key): its OpenStreetMap details (opening hours, phone, website, wheelchair access, fees, " +
                "whether it has toilets, outdoor seating…), what is around it (look_for ANY words: toilet, bench, parking, drinking water, " +
                "playground, bbq… checked within radius_m), a short Wikipedia summary when there is one, and what people write about it " +
                "(reviews: web search snippets, or Google's reviews if a Google key is set). Pick the aspects you need. " +
                "Give osm_id (\"node/123\", from find_places) or lat+lng (with the name) or a place name. Doesn't use the user's location, so no approval.",
            schema(
                "osm_id" to prop("string", "OpenStreetMap element, e.g. \"way/123456\" or \"node/987\" (find_places shows it as osm)."),
                "lat" to prop("number", "Latitude of the place."),
                "lng" to prop("number", "Longitude of the place."),
                "name" to prop("string", "The place's name (picks the right one when several are close)."),
                "place" to prop("string", "A place or address to look up when you have no coordinates."),
                "aspects" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put(
                    "description",
                    "Any of: details (hours, phone, website, access, facilities of the place itself), nearby (things around it, see look_for), " +
                        "reviews (what people say, with ratings if the sources show them), wikipedia, tags (every raw OSM tag). Default: details and nearby.",
                ),
                "look_for" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put(
                    "description",
                    "What to check around the place, in any words (\"toilet\", \"bench\", \"parking\", \"Spielplatz\", \"ice cream\"). " +
                        "Default: a checklist of common amenities (toilets, drinking water, benches, picnic tables, shelter, parking, playground, bins, cafés).",
                ),
                "radius_m" to prop("integer", "How far around the place to look for look_for items, 30 to 1000. Default 150."),
                required = emptyList(),
            ),
        ),
        ToolSpec(
            "show_route",
            "Plan a route from the user's current location (or from given coordinates) to a destination and show it " +
                "on a map in the chat, with distance, travel time and turn-by-turn steps. Tapping the map opens Google " +
                "Maps with the same directions. Waits for the user's approval.",
            schema(
                "to_lat" to prop("number", "Destination latitude."),
                "to_lng" to prop("number", "Destination longitude."),
                "to_name" to prop("string", "Destination name to show, e.g. \"Public toilet, Stadtpark\"."),
                "mode" to prop("string", "walking (default), driving, cycling or transit."),
                "from_lat" to prop("number", "Optional start latitude; default is the user's current location."),
                "from_lng" to prop("number", "Optional start longitude."),
                required = listOf("to_lat", "to_lng"),
            ),
        ),
    )

    private val usesGoogle: Boolean get() = !googleKey().isNullOrBlank()

    override fun runningSummary(call: ModelEvent.ToolCall): String {
        val a = args(call)
        return when (call.name) {
            "get_location" -> "Getting your location"
            "find_places" -> "Finding " + searchLabel(a) + (a.optString("near_place").takeIf { it.isNotBlank() }?.let { " near $it" } ?: " nearby")
            "place_details" -> "Checking " + (a.optString("name").ifBlank { a.optString("place").ifBlank { a.optString("osm_id").ifBlank { "the place" } } })
            "look_at_place" -> "Looking at " + (a.optString("place").ifBlank { if (a.has("lat")) "${a.optDouble("lat")}, ${a.optDouble("lng")}" else "the place" })
            "show_route" -> "Route to " + (a.optString("to_name").ifBlank { "destination" })
            else -> "Running ${call.name}"
        }
    }

    override suspend fun preview(call: ModelEvent.ToolCall): List<DiffLine> {
        val a = args(call)
        val service = if (usesGoogle) "Google Maps" else "OpenStreetMap"
        return when (call.name) {
            "get_location" -> listOf(DiffLine(DiffLine.Kind.GAP, "Shares your current location with the model"))
            "find_places" -> listOf(
                DiffLine(DiffLine.Kind.GAP, "Uses your current location to search $service"),
                DiffLine(DiffLine.Kind.ADD, searchLabel(a)),
            )
            "show_route" -> listOf(
                DiffLine(DiffLine.Kind.GAP, "Uses your current location to plan a ${modeOf(a)} route with $service"),
                DiffLine(DiffLine.Kind.ADD, a.optString("to_name").ifBlank { "${a.optDouble("to_lat")}, ${a.optDouble("to_lng")}" }),
            )
            else -> emptyList()
        }
    }

    override suspend fun execute(call: ModelEvent.ToolCall): ToolResult {
        val a = args(call)
        return try {
            when (call.name) {
                "get_location" -> location()
                "find_places" -> places(a)
                "look_at_place" -> look(a)
                "place_details" -> placeDetails(a)
                "show_route" -> route(a)
                else -> throw ToolError("Unknown tool \"${call.name}\".")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ToolError) {
            ToolResult(output = "Error: ${e.message}", isError = true, summary = e.message?.take(80) ?: "Failed")
        } catch (e: ApiException) {
            ToolResult(output = "Error: the map service failed: ${e.message}", isError = true, summary = "Map service failed")
        } catch (e: Exception) {
            ToolResult(output = "Error: ${e.message ?: e.javaClass.simpleName}", isError = true, summary = "Failed")
        }
    }

    override suspend fun undo(undoId: String): String = throw ToolError("Nothing to undo.")

    /**
     * Calls that don't touch the user's position (a search around given coordinates or a named
     * place, a route from given coordinates, looking at a place) run without asking.
     */
    override fun gate(call: ModelEvent.ToolCall, mode: com.aurora.agent.model.PermissionMode): GateDecision? {
        val a = args(call)
        val elsewhere = when (call.name) {
            "find_places" -> (a.has("near_lat") && a.has("near_lng")) || a.optString("near_place").isNotBlank()
            "show_route" -> a.has("from_lat") && a.has("from_lng")
            "look_at_place", "place_details" -> true
            else -> false
        }
        return if (elsewhere) GateDecision(Gate.ALLOW) else null
    }

    private fun searchLabel(a: JSONObject): String {
        val qs = queriesOf(a)
        val tags = (strings(a.optJSONArray("osm_tags")) + listOf(a.optString("osm_tag"))).filter { it.isNotBlank() }
        val base = qs.joinToString(" / ").ifBlank { tags.joinToString(" / ").ifBlank { "places" } }
        val feature = a.optString("with_feature").takeIf { it.isNotBlank() }?.let { " with $it" }.orEmpty()
        return "\"" + base.take(60) + "\"" + feature
    }

    /** Every search phrase of the call; a list written into one string ("forest, wood, meadow") counts as several. */
    private fun queriesOf(a: JSONObject): List<String> =
        (strings(a.optJSONArray("queries")) + listOf(a.optString("query").trim())).flatMap { Geo.splitQuery(it) }.distinct()

    private fun strings(arr: JSONArray?): List<String> =
        if (arr == null) emptyList() else (0 until arr.length()).map { arr.optString(it).trim() }.filter { it.isNotEmpty() }

    // ---------------------------------------------------------------- tools

    private suspend fun location(): ToolResult {
        val fix = source.current()
        val address = runCatching { reverse(fix.point) }.getOrNull()
        val age = ((System.currentTimeMillis() - fix.time) / 1000).coerceAtLeast(0)
        val sb = StringBuilder("Current location: ${fix.point.pair()}")
        fix.accuracyM?.let { sb.append(" (±${it.roundToInt()} m)") }
        sb.append(", from ${fix.provider}, ${ageText(age)}.")
        address?.let { sb.append("\nAddress: ").append(it) }
        return ToolResult(
            output = sb.toString(),
            summary = address?.let { "You're at ${it.substringBefore(",").take(60)}" } ?: "Got your location",
            map = GeoMap(me = fix.point, accuracyM = fix.accuracyM?.roundToInt()).toJson(),
        )
    }

    /** A search hit with everything worth telling the model. */
    private class Found(
        val place: MapPlace,
        /** Lower-case text keywords are matched against. */
        val haystack: String,
        val extra: List<String> = emptyList(),
        val features: List<String> = emptyList(),
        val key: String,
    )

    private suspend fun places(a: JSONObject): ToolResult {
        val asked = queriesOf(a)
        val tags = (strings(a.optJSONArray("osm_tags")) + listOf(a.optString("osm_tag").trim())).filter { it.isNotEmpty() }.distinct()
        val feature = a.optString("with_feature").trim().ifBlank { null }
        val keywords = strings(a.optJSONArray("keywords")).map { it.lowercase(Locale.ROOT) }
        if (asked.isEmpty() && tags.isEmpty()) throw ToolError("Give a query, queries or osm_tags.")
        val t0 = if (a.has("_t0")) a.optLong("_t0") else System.currentTimeMillis()
        val deadline = t0 + SEARCH_BUDGET_MS
        val radius = a.optInt("radius_m", 1500).coerceIn(100, 20_000)
        val limit = a.optInt("limit", 8).coerceIn(1, 25)
        val details = a.optBoolean("details", false)
        val featureRadius = a.optInt("feature_radius_m", 30).coerceIn(0, 300)

        var fix: GeoFix? = null
        var centerName: String? = null
        val center: GeoPoint = when {
            a.has("near_lat") && a.has("near_lng") -> GeoPoint(a.getDouble("near_lat"), a.getDouble("near_lng"))
            a.optString("near_place").isNotBlank() -> {
                val g = geocode(a.optString("near_place")) ?: throw ToolError("Couldn't find \"${a.optString("near_place")}\".")
                centerName = g.first
                g.second
            }
            else -> {
                fix = source.current()
                fix.point
            }
        }
        if (!valid(center)) throw ToolError("Those coordinates aren't valid.")
        val key = googleKey()
        val found = ArrayList<Found>()
        val notes = ArrayList<String>()
        var failures = 0
        var queries: List<String> = asked
        val useGoogleNow = !key.isNullOrBlank() && asked.isNotEmpty()
        // Only a failure of an essential search counts; extra searches (translated words, open-ended words) may fail quietly.
        suspend fun collect(j: kotlinx.coroutines.Deferred<List<Found>>?, essential: Boolean, what: String) {
            if (j == null) return
            try {
                found += j.await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (essential) failures++
                notes += "$what failed: ${e.message?.take(120)}"
            }
        }
        // supervisorScope: one failing search must not cancel the others (a plain scope rethrows the first failure).
        supervisorScope {
            // 1. The fast search starts at once: exact tags (amenity=cafe), which the map server answers from an index.
            //    It does not wait for translation.
            val exactNow = tags.ifEmpty { if (useGoogleNow && feature == null) emptyList() else asked.mapNotNull { Geo.tagFor(it) } }.distinct()
            val exactJob = if (exactNow.isNotEmpty()) async { overpassFound(exactNow, feature, featureRadius, center, radius, details, deadline) } else null

            // 2. Meanwhile each word is translated into the local language of the area (names on the map are in it).
            val translating = async {
                runCatching {
                    areaLanguage(center) // once, before the parallel translations (Nominatim asks for one request at a time)
                    coroutineScope { asked.map { q -> async { translateForArea(q, center) } }.map { it.await() } }.filterNotNull()
                }.getOrDefault(emptyList())
            }
            val local = withTimeoutOrNull(3_500L) { translating.await() } ?: emptyList() // a nicety: never make the result wait for it
            if (!translating.isCompleted) translating.cancel()
            queries = (asked + local).distinct()

            val googleJobs = if (useGoogleNow) queries.map { q -> async { googleFound(key!!, q, center, radius, limit, details) } } else emptyList()

            // 3. The open-ended search: any word, matched in names and in what a place IS. Heavier, so it has
            //    its own short limit and cannot spoil the fast search above.
            val extraSpecs = if (tags.isNotEmpty() || (useGoogleNow && feature == null)) emptyList() else
                (queries.mapNotNull { Geo.tagFor(it) } + queries.flatMap { openSpecs(it) }).distinct().filter { it !in exactNow }
            val extraJob = if (extraSpecs.isNotEmpty()) {
                async { overpassFound(extraSpecs, feature, featureRadius, center, radius, details, minOf(deadline, System.currentTimeMillis() + 20_000L)) }
            } else null

            collect(exactJob, essential = true, what = "The map search")
            googleJobs.forEach { collect(it, essential = true, what = "A Google search") }
            collect(extraJob, essential = exactJob == null && googleJobs.isEmpty(), what = "The wider word search")
        }
        val useGoogle = useGoogleNow
        // Free-text name search (Nominatim, one request a second at most) only when the map search found nothing:
        // the open-ended search above already matches names, so this is the fallback for a map server that is down.
        if (!useGoogle && tags.isEmpty() && found.isEmpty()) {
            for (q in queries.take(4)) {
                if (found.size >= limit || deadline - System.currentTimeMillis() < 8_000) break
                try {
                    found += nominatimFound(q, center, radius, limit)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures++
                    notes += "One name search failed: ${e.message?.take(120)}"
                }
            }
        }
        if (found.isEmpty() && failures > 0) {
            throw ToolError(
                "The map servers didn't answer in time (${notes.lastOrNull().orEmpty().take(140)}). This is usually temporary: try again in a minute, " +
                    "or search the web (web_search) for the place.",
            )
        }
        if (feature != null && found.isNotEmpty() && found.none { it.features.isNotEmpty() } && !key.isNullOrBlank()) {
            notes += "Google results can't be checked for \"$feature\"; only OpenStreetMap ones are filtered."
        }

        // Merge duplicates (the same place from two searches), keyword matches first, then nearest.
        val merged = LinkedHashMap<String, Found>()
        found.forEach { f ->
            val near = merged.values.firstOrNull { o -> o.key == f.key || (o.place.name.equals(f.place.name, true) && Geo.distanceM(o.place.point, f.place.point) < 60) }
            if (near == null) merged[f.key] = f
        }
        fun hits(f: Found) = keywords.count { f.haystack.contains(it) }
        var list = merged.values.sortedWith(compareBy<Found>({ -hits(it) }, { Geo.distanceM(center, it.place.point) }))
        if (keywords.isNotEmpty() && list.isNotEmpty() && list.none { hits(it) > 0 }) {
            notes += "None of the results mention " + keywords.joinToString(" / ") + "; look_at_place can check candidates visually."
        }
        list = list.take(limit)
        if (list.isEmpty() && radius < 20_000 && !a.optBoolean("_widened") && deadline - System.currentTimeMillis() > 20_000) {
            // Nothing close by: look further out once, instead of handing the model an empty answer.
            val wider = (radius * 4).coerceAtMost(20_000)
            val again = places(JSONObject(a.toString()).put("radius_m", wider).put("_widened", true).put("_t0", t0))
            return again.copy(output = "Nothing within ${Geo.formatDistance(radius.toDouble())}, so the search was widened to ${Geo.formatDistance(wider.toDouble())}.\n" + again.output)
        }

        val origin = when {
            fix != null -> "you"
            centerName != null -> centerName!!
            else -> center.pair()
        }
        val label = searchLabel(a)
        val sb = StringBuilder()
        if (list.isEmpty()) {
            sb.append("Nothing found for ").append(label).append(" within ").append(Geo.formatDistance(radius.toDouble())).append(" of ").append(origin)
                .append(". Try a larger radius_m, other words, other osm_tags, or a looser with_feature.")
        } else {
            sb.append("Places for ").append(label).append(" near ").append(origin).append(":\n")
            list.forEachIndexed { i, f ->
                val p = f.place
                val d = Geo.distanceM(center, p.point)
                sb.append(i + 1).append(". ").append(p.name).append(" — ").append(Geo.formatDistance(d)).append(' ')
                    .append(Geo.bearing(center, p.point)).append(" · ").append(p.point.pair())
                p.detail?.let { sb.append(" · ").append(it) }
                p.placeId?.let { sb.append(" · place_id ").append(it) }
                if (f.features.isNotEmpty()) sb.append("\n   has: ").append(f.features.distinct().take(12).joinToString(", "))
                if (keywords.isNotEmpty() && hits(f) > 0) sb.append("\n   mentions: ").append(keywords.filter { f.haystack.contains(it) }.joinToString(", "))
                f.extra.forEach { sb.append("\n   ").append(it) }
                sb.append('\n')
            }
            sb.append("Use show_route with a place's coordinates to guide the user there, or look_at_place to see it.")
        }
        if (queries.size > asked.size) notes += "Also searched, translated for this area: " + (queries - asked.toSet()).joinToString(", ")
        notes.forEach { sb.append("\n(").append(it).append(')') }

        // Pictures of the best matches, so the model can check them itself.
        val shots = ArrayList<GeoImagery.Shot>()
        val look = a.optInt("look", 0).coerceIn(0, 4)
        val img = imagery
        if (look > 0 && img != null && list.isNotEmpty()) {
            coroutineScope {
                list.take(look).mapIndexed { i, f ->
                    async { runCatching { img.tiles(f.place.point, 19, GeoImagery.Layer.SATELLITE, listOf(f.place.point), "Result ${i + 1} (${f.place.name})") }.getOrNull() }
                }.forEach { d -> d.await()?.let { shots += it } }
            }
            if (shots.isNotEmpty()) {
                sb.append("\n\nAttached images:\n")
                shots.forEachIndexed { i, s -> sb.append(i + 1).append(". ").append(s.caption).append('\n') }
            }
        }

        val sorted = list.map { it.place }
        return ToolResult(
            output = sb.toString().trim(),
            summary = if (sorted.isEmpty()) "Nothing found for $label" else "${sorted.size} places · nearest ${Geo.formatDistance(Geo.distanceM(center, sorted.minByOrNull { Geo.distanceM(center, it.point) }!!.point))}",
            map = GeoMap(
                me = fix?.point ?: center, accuracyM = fix?.accuracyM?.roundToInt(), places = sorted,
                query = queries.firstOrNull() ?: label, source = if (key.isNullOrBlank()) "osm" else "google",
            ).toJson(),
            images = shots.map { it.attachment },
        )
    }

    private suspend fun look(a: JSONObject): ToolResult {
        val img = imagery ?: throw ToolError("Images aren't available in this build.")
        val point: GeoPoint
        var name = a.optString("place").trim()
        if (a.has("lat") && a.has("lng")) {
            point = GeoPoint(a.getDouble("lat"), a.getDouble("lng"))
        } else if (name.isNotEmpty()) {
            val g = geocode(name) ?: throw ToolError("Couldn't find \"$name\".")
            name = g.first
            point = g.second
        } else {
            throw ToolError("Give lat and lng, or place.")
        }
        if (!valid(point)) throw ToolError("Those coordinates aren't valid.")
        val key = googleKey()
        val views = strings(a.optJSONArray("views")).map { it.lowercase(Locale.ROOT) }.ifEmpty {
            listOfNotNull("satellite", "photos", if (!key.isNullOrBlank()) "street" else null)
        }
        val zoom = a.optInt("zoom", 18).coerceIn(14, 19)
        val count = a.optInt("count", 3).coerceIn(1, 4)
        val label = name.ifBlank { point.pair() }
        val shots = ArrayList<GeoImagery.Shot>()
        val notes = ArrayList<String>()
        coroutineScope {
            val jobs = views.distinct().map { v ->
                async {
                    try {
                        when (v) {
                            "satellite" -> listOf(img.tiles(point, zoom, GeoImagery.Layer.SATELLITE, emptyList(), label))
                            "map" -> listOf(img.tiles(point, zoom, GeoImagery.Layer.MAP, emptyList(), label))
                            "photos" -> img.nearbyPhotos(point, a.optInt("photo_radius_m", 150), count).also {
                                if (it.isEmpty()) notes += "No public photos were taken within ${a.optInt("photo_radius_m", 150)} m."
                            }
                            "street" -> if (key.isNullOrBlank()) {
                                notes += "Street View needs a Google Maps key (Settings → Location & maps)."
                                emptyList<GeoImagery.Shot>()
                            } else {
                                listOfNotNull(img.streetView(key, point, if (a.has("heading")) a.optInt("heading") else null, label)).also {
                                    if (it.isEmpty()) notes += "No Street View imagery here."
                                }
                            }
                            "place_photos" -> {
                                val pid = a.optString("place_id").trim()
                                if (key.isNullOrBlank() || pid.isEmpty()) {
                                    notes += "place_photos needs a Google Maps key and a place_id from find_places."
                                    emptyList<GeoImagery.Shot>()
                                } else {
                                    img.placePhotos(key, pid, count)
                                }
                            }
                            else -> {
                                notes += "Unknown view \"$v\"."
                                emptyList<GeoImagery.Shot>()
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        notes += "$v failed: ${e.message?.take(100)}"
                        emptyList<GeoImagery.Shot>()
                    }
                }
            }
            jobs.forEach { shots += it.await() }
        }
        val sb = StringBuilder("Views of ").append(label).append(" (").append(point.pair()).append("):\n")
        if (shots.isEmpty()) sb.append("No images could be made.\n")
        shots.forEachIndexed { i, s -> sb.append(i + 1).append(". ").append(s.caption).append('\n') }
        notes.forEach { sb.append('(').append(it).append(")\n") }
        sb.append("The images follow this result. If you can't see images, say so instead of guessing what they show.")
        return ToolResult(
            output = sb.toString().trim(),
            isError = shots.isEmpty(),
            summary = "${shots.size} views of ${label.take(40)}",
            map = GeoMap(places = listOf(MapPlace(label, point)), query = label).toJson(),
            images = shots.map { it.attachment },
        )
    }

    /** A named place or address to coordinates (Nominatim). */
    private suspend fun geocode(q: String): Pair<String, GeoPoint>? {
        val arr = http.get("https://nominatim.openstreetmap.org/search?format=jsonv2&limit=1&q=" + enc(q), langHeader()).optJSONArray("data") ?: return null
        val o = arr.optJSONObject(0) ?: return null
        val lat = o.optString("lat").toDoubleOrNull() ?: return null
        val lng = o.optString("lon").toDoubleOrNull() ?: return null
        return o.optString("display_name").split(", ").take(3).joinToString(", ").ifBlank { q } to GeoPoint(lat, lng)
    }

    private suspend fun nominatimFound(q: String, center: GeoPoint, radius: Int, limit: Int): List<Found> =
        nominatimSearch(q, center, radius, limit).map { p ->
            Found(p, (p.name + " " + p.detail.orEmpty()).lowercase(Locale.ROOT), key = "n:" + p.point.pair())
        }

    private suspend fun googleFound(key: String, q: String, c: GeoPoint, radius: Int, limit: Int, details: Boolean): List<Found> {
        val body = JSONObject()
            .put("textQuery", q)
            .put("maxResultCount", limit.coerceIn(1, 20))
            .put(
                "locationBias",
                JSONObject().put("circle", JSONObject().put("center", JSONObject().put("latitude", c.lat).put("longitude", c.lng)).put("radius", radius.toDouble().coerceAtMost(50_000.0))),
            )
        val fields = "places.id,places.displayName,places.formattedAddress,places.location,places.rating,places.userRatingCount," +
            "places.currentOpeningHours.openNow,places.types,places.primaryTypeDisplayName" +
            if (details) ",places.editorialSummary,places.reviews,places.websiteUri,places.regularOpeningHours.weekdayDescriptions,places.nationalPhoneNumber" else ""
        val o = http.post("https://places.googleapis.com/v1/places:searchText", mapOf("X-Goog-Api-Key" to key, "X-Goog-FieldMask" to fields), body)
        val base = parseGooglePlaces(o)
        val arr = o.optJSONArray("places") ?: JSONArray()
        return base.mapIndexed { i, p ->
            val raw = arr.optJSONObject(i) ?: JSONObject()
            val extra = ArrayList<String>()
            raw.optJSONObject("primaryTypeDisplayName")?.optString("text")?.takeIf { it.isNotBlank() }?.let { extra += "type: $it" }
            raw.optJSONObject("editorialSummary")?.optString("text")?.takeIf { it.isNotBlank() }?.let { extra += "about: $it" }
            raw.optString("websiteUri").takeIf { it.isNotBlank() }?.let { extra += "web: $it" }
            raw.optString("nationalPhoneNumber").takeIf { it.isNotBlank() }?.let { extra += "phone: $it" }
            raw.optJSONObject("regularOpeningHours")?.optJSONArray("weekdayDescriptions")?.let { w ->
                extra += "hours: " + (0 until w.length()).joinToString("; ") { w.optString(it) }
            }
            val reviews = raw.optJSONArray("reviews")
            val reviewText = StringBuilder()
            if (reviews != null) {
                for (j in 0 until minOf(reviews.length(), 5)) {
                    val t = reviews.optJSONObject(j)?.optJSONObject("text")?.optString("text").orEmpty()
                    if (t.isNotBlank()) {
                        reviewText.append(t).append(' ')
                        if (j < 3) extra += "review: \"" + t.replace('\n', ' ').take(220) + "\""
                    }
                }
            }
            val types = raw.optJSONArray("types")?.let { t -> (0 until t.length()).joinToString(" ") { t.optString(it) } }.orEmpty()
            Found(
                p,
                listOf(p.name, p.detail.orEmpty(), types, extra.joinToString(" "), reviewText.toString()).joinToString(" ").lowercase(Locale.ROOT),
                extra,
                key = "g:" + (p.placeId ?: p.point.pair()),
            )
        }
    }

    /**
     * One Overpass query for every filter, plus (with [feature]) the features to look for, matched
     * to the places whose area contains them or lies within [featureRadius] meters.
     */
    private suspend fun overpassFound(specs: List<String>, feature: String?, featureRadius: Int, c: GeoPoint, radius: Int, details: Boolean, deadline: Long): List<Found> {
        val mains = specs.map { parseSpec(it) }
        val feat = feature?.let { parseSpec(it) }
        val around = "(around:$radius,${c.lat},${c.lng})"
        val q = buildString {
            append("[out:json][timeout:25];")
            append(overpassUnion(mains, around, "main"))
            append(".main out center bb tags 400;")
            if (feat != null) {
                append(overpassSelector(feat, "(around:${radius + 300},${c.lat},${c.lng})")).append("->.f;.f out center tags 500;")
            }
        }
        // 12 s per server: the tag-indexed searches answer in a few seconds; a server that needs longer is overloaded, try the next.
        val els = runOverpass(q, deadline, perTryMs = 12_000L).optJSONArray("elements") ?: JSONArray()

        class El(val id: String, val lat: Double, val lng: Double, val tags: JSONObject, val bounds: DoubleArray?)
        val all = LinkedHashMap<String, El>()
        for (i in 0 until els.length()) {
            val e = els.optJSONObject(i) ?: continue
            val lat = if (e.has("lat")) e.optDouble("lat") else e.optJSONObject("center")?.optDouble("lat") ?: continue
            val lng = if (e.has("lon")) e.optDouble("lon") else e.optJSONObject("center")?.optDouble("lon") ?: continue
            val b = e.optJSONObject("bounds")?.let { doubleArrayOf(it.optDouble("minlat"), it.optDouble("minlon"), it.optDouble("maxlat"), it.optDouble("maxlon")) }
            val id = e.optString("type") + e.optLong("id")
            val prev = all[id]
            all[id] = El(id, lat, lng, e.optJSONObject("tags") ?: JSONObject(), b ?: prev?.bounds)
        }
        val places = all.values.filter { el -> mains.any { matches(it, el.tags) } }
        val features = if (feat != null) all.values.filter { matches(feat, it.tags) } else emptyList()
        val primaryTag = specs.first()
        return places.mapNotNull { el ->
            val access = el.tags.optString("access")
            if (access == "private" || access == "no") return@mapNotNull null
            val has = if (feat == null) emptyList() else features.filter { f ->
                f.id != el.id && (inside(f.lat, f.lng, el.bounds, featureRadius) || Geo.distanceM(GeoPoint(el.lat, el.lng), GeoPoint(f.lat, f.lng)) <= featureRadius.coerceAtLeast(15))
            }.map { f -> describeFeature(f.tags) }
            if (feat != null && has.isEmpty()) return@mapNotNull null
            val base = parseOverpass(JSONObject().put("elements", JSONArray().put(JSONObject().put("lat", el.lat).put("lon", el.lng).put("tags", el.tags))), primaryTag).firstOrNull()
                ?: return@mapNotNull null
            val name = el.tags.optString("name").ifBlank { labelFor(el.tags, primaryTag) }
            val extra = ArrayList<String>()
            el.tags.optString("description").takeIf { it.isNotBlank() }?.let { extra += "description: ${it.take(200)}" }
            if (details) {
                val t = el.tags.keys().asSequence().filter { it != "name" }.joinToString("; ") { k -> "$k=${el.tags.optString(k)}" }
                if (t.isNotBlank()) extra += "tags: ${t.take(600)}"
            }
            val hay = (el.tags.keys().asSequence().joinToString(" ") { k -> "$k ${el.tags.optString(k)}" } + " " + has.joinToString(" ")).lowercase(Locale.ROOT)
            Found(base.copy(name = name), hay, extra, has, key = "o:" + el.id)
        }
    }

    private fun inside(lat: Double, lng: Double, b: DoubleArray?, padM: Int): Boolean {
        if (b == null) return false
        val dLat = padM / 111_320.0
        val dLng = padM / (111_320.0 * cos(Math.toRadians(lat)).coerceAtLeast(0.01))
        return lat >= b[0] - dLat && lat <= b[2] + dLat && lng >= b[1] - dLng && lng <= b[3] + dLng
    }

    private fun describeFeature(t: JSONObject): String {
        val main = listOf("playground", "amenity", "leisure", "tourism", "sport", "man_made", "shop", "natural")
            .firstOrNull { t.has(it) }?.let { k -> t.optString(k).replace('_', ' ') }
        val name = t.optString("name").ifBlank { null }
        return listOfNotNull(name, main).joinToString(" · ").ifBlank { "feature" }
    }

    private fun labelFor(tags: JSONObject, spec: String): String {
        val k = parseSpec(spec).firstOrNull()?.first
        val v = k?.takeIf { !it.startsWith("*") }?.let { tags.optString(it) }?.takeIf { it.isNotBlank() }
            ?: KIND_KEYS.firstNotNullOfOrNull { key -> tags.optString(key).takeIf { it.isNotBlank() } }
            ?: spec.takeIf { it.contains('=') && !it.contains('~') }?.substringAfter('=')?.substringBefore('&')
            ?: "place"
        return v.replace('_', ' ').replaceFirstChar { it.titlecase(Locale.ROOT) }
    }

    /** "a=b&c~d|e&f!=g&h" -> conditions (key, op, value). */
    private fun parseSpec(spec: String): List<Triple<String, String, String>> = spec.split('&').mapNotNull { part ->
        val p = part.trim().replace("\"", "")
        when {
            p.isEmpty() -> null
            p.contains("!=") -> Triple(p.substringBefore("!=").trim(), "!=", p.substringAfter("!=").trim())
            p.contains("!~") -> Triple(p.substringBefore("!~").trim(), "!~", p.substringAfter("!~").trim())
            p.contains('~') -> Triple(p.substringBefore('~').trim(), "~", p.substringAfter('~').trim())
            p.contains('=') -> Triple(p.substringBefore('=').trim(), "=", p.substringAfter('=').trim())
            else -> Triple(p, "has", "")
        }
    }

    private fun overpassFilter(c: List<Triple<String, String, String>>): String = c.joinToString("") { (k, op, v) ->
        if (k.startsWith("*") && op == "~") return@joinToString "[~\"^(${k.drop(1)})$\"~\"$v\",i]"
        when (op) {
            "=" -> "[\"$k\"=\"$v\"]"
            "!=" -> "[\"$k\"!=\"$v\"]"
            "~" -> "[\"$k\"~\"$v\",i]"
            "!~" -> "[\"$k\"!~\"$v\",i]"
            else -> "[\"$k\"]"
        }
    }

    /**
     * One Overpass selector. A search with a regex (a name, a word inside a value) lists the area FIRST:
     * Overpass then tests only the elements near the user. With the tag first it tests every name on the
     * planet, which takes tens of seconds. Exact tags (amenity=toilets) are fast the other way round.
     */
    private fun overpassSelector(c: List<Triple<String, String, String>>, around: String): String {
        val heavy = c.any { (k, op, _) -> op == "~" || op == "!~" || k.startsWith("*") }
        return if (heavy) "nwr$around${overpassFilter(c)}" else "nwr${overpassFilter(c)}$around"
    }

    /**
     * Many searches in one query. The area is read ONCE into a set, and every search filters that set;
     * writing each search with its own "around" would make Overpass scan the area again for each of them.
     */
    private fun overpassUnion(specs: List<List<Triple<String, String, String>>>, around: String, into: String): String = buildString {
        append("nwr").append(around).append("->.a;(")
        specs.forEach { append("nwr.a").append(overpassFilter(it)).append(';') }
        append(")->.").append(into).append(';')
    }

    private fun matches(c: List<Triple<String, String, String>>, t: JSONObject): Boolean = c.all { (k, op, v) ->
        if (k.startsWith("*") && op == "~") {
            val keyRe = runCatching { Regex("^(${k.drop(1)})$") }.getOrNull()
            val valRe = runCatching { Regex(v, RegexOption.IGNORE_CASE) }.getOrNull()
            return@all keyRe != null && valRe != null && t.keys().asSequence().any { key -> keyRe.matches(key) && valRe.containsMatchIn(t.optString(key)) }
        }
        val value = if (t.has(k)) t.optString(k) else null
        when (op) {
            "=" -> value == v
            "!=" -> value != v
            "~" -> value != null && runCatching { Regex(v, RegexOption.IGNORE_CASE).containsMatchIn(value) }.getOrDefault(false)
            "!~" -> value == null || !runCatching { Regex(v, RegexOption.IGNORE_CASE).containsMatchIn(value) }.getOrDefault(false)
            else -> value != null
        }
    }


    // ---------------------------------------------------------------- open-ended search, translation

    /** A word as an Overpass regex fragment: letters and digits kept, anything else matches one character. */
    private fun osmWord(w: String): String = w.trim().lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), ".").trim('.')

    /**
     * Searches for any word without a word list: places whose NAME contains it, and places whose TYPE
     * is it (a tag value such as landuse=forest or amenity=toilets, with a plural or an underscore compound).
     */
    private fun openSpecs(query: String): List<String> {
        val w = osmWord(query)
        if (w.length < 3) return emptyList()
        return listOf("name~$w", "*${KIND_KEYS.joinToString("|")}~(^|_)${w}s?($|_)")
    }

    private val areaLanguages = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val translations = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The main language of the country around [c] (from OpenStreetMap), or null if unknown. */
    private suspend fun areaLanguage(c: GeoPoint): String? {
        val k = String.format(Locale.US, "%.1f,%.1f", c.lat, c.lng)
        areaLanguages[k]?.let { return it.ifEmpty { null } }
        val cc = runCatching {
            http.get("https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=3&addressdetails=1&lat=${c.lat}&lon=${c.lng}", langHeader(), readMs = 6_000)
                .optJSONObject("address")?.optString("country_code").orEmpty().lowercase(Locale.ROOT)
        }.getOrDefault("")
        val lang = COUNTRY_LANG[cc]
        areaLanguages[k] = lang.orEmpty()
        return lang
    }

    /**
     * [query] in the language of the area around [c], from the free MyMemory translation service (no key).
     * Null when the area speaks English, the service is down or over its free limit, or nothing changes.
     * In German-speaking places a small built-in word list is the offline fallback.
     */
    private suspend fun translateForArea(query: String, c: GeoPoint): String? {
        val lang = areaLanguage(c) ?: return null
        if (lang == "en") return null
        val cacheKey = "$lang|${query.lowercase(Locale.ROOT)}"
        translations[cacheKey]?.let { return it.ifEmpty { null } }
        val online = runCatching {
            val o = http.get("https://api.mymemory.translated.net/get?langpair=en%7C$lang&q=" + enc(query), langHeader(), readMs = 6_000)
            val text = o.optJSONObject("responseData")?.optString("translatedText").orEmpty().trim()
            if (o.optInt("responseStatus", 200) != 200 || text.isEmpty() || text.contains("MYMEMORY", ignoreCase = true)) null else text
        }.getOrNull()
        val result = (online ?: if (lang == "de") Geo.germanVariant(query, c) else null)
            ?.takeIf { !it.equals(query, ignoreCase = true) }
        translations[cacheKey] = result.orEmpty()
        return result
    }

    /**
     * Asks Overpass, and its mirror if the first one is slow or down, within [deadline]. Each try is
     * cut off at the socket, so one stuck server can't hold the whole search.
     */
    private suspend fun runOverpass(q: String, deadline: Long = System.currentTimeMillis() + 45_000L, perTryMs: Long = 20_000L): JSONObject {
        var last: Exception? = null
        for (endpoint in OVERPASS) {
            val left = deadline - System.currentTimeMillis()
            if (left < 4_000) break
            try {
                return http.get("$endpoint?data=" + enc(q), emptyMap(), readMs = minOf(left, perTryMs).toInt())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: ToolError("The OpenStreetMap server didn't answer in time.")
    }

    // ---------------------------------------------------------------- place_details

    private class OsmEl(val type: String, val id: Long, val lat: Double, val lng: Double, val tags: JSONObject, val bounds: DoubleArray?)

    private fun elementsOf(json: JSONObject): List<OsmEl> {
        val els = json.optJSONArray("elements") ?: return emptyList()
        return (0 until els.length()).mapNotNull { i ->
            val e = els.optJSONObject(i) ?: return@mapNotNull null
            val lat = if (e.has("lat")) e.optDouble("lat") else e.optJSONObject("center")?.optDouble("lat") ?: return@mapNotNull null
            val lng = if (e.has("lon")) e.optDouble("lon") else e.optJSONObject("center")?.optDouble("lon") ?: return@mapNotNull null
            val b = e.optJSONObject("bounds")?.let { doubleArrayOf(it.optDouble("minlat"), it.optDouble("minlon"), it.optDouble("maxlat"), it.optDouble("maxlon")) }
            OsmEl(e.optString("type"), e.optLong("id"), lat, lng, e.optJSONObject("tags") ?: JSONObject(), b)
        }
    }

    private suspend fun placeDetails(a: JSONObject): ToolResult {
        val hint = a.optString("name").trim()
        val osmId = a.optString("osm_id").trim().lowercase(Locale.ROOT)
        var point: GeoPoint? = if (a.has("lat") && a.has("lng")) GeoPoint(a.getDouble("lat"), a.getDouble("lng")) else null
        if (point == null && osmId.isEmpty()) {
            val q = a.optString("place").trim().ifBlank { hint }
            if (q.isBlank()) throw ToolError("Give osm_id, lat and lng, or a place name.")
            val g = geocode(q) ?: throw ToolError("Couldn't find \"$q\".")
            point = g.second
        }
        if (point != null && !valid(point)) throw ToolError("Those coordinates aren't valid.")
        val pt: GeoPoint? = point
        val aspects = strings(a.optJSONArray("aspects")).map { it.lowercase(Locale.ROOT) }.ifEmpty { listOf("details", "nearby") }
        val notes = ArrayList<String>()

        // The OpenStreetMap element itself: by id, or the closest named one at the given point.
        val idMatch = Regex("^(node|way|relation)/(\\d+)$").find(osmId)
        val el: OsmEl? = if (idMatch != null) {
            val kind = if (idMatch.groupValues[1] == "relation") "rel" else idMatch.groupValues[1]
            elementsOf(runOverpass("[out:json][timeout:25];$kind(${idMatch.groupValues[2]});out center bb tags;")).firstOrNull()
        } else if (pt != null) {
            val near = elementsOf(runOverpass("[out:json][timeout:25];nwr(around:80,${pt.lat},${pt.lng})[\"name\"];out center bb tags 40;"))
            val named = if (hint.isNotEmpty()) near.filter { it.tags.optString("name").contains(hint, ignoreCase = true) || hint.contains(it.tags.optString("name"), ignoreCase = true) } else emptyList()
            (named.ifEmpty { near }).minByOrNull { Geo.distanceM(pt, GeoPoint(it.lat, it.lng)) }
        } else null
        if (idMatch != null && el == null) throw ToolError("No OpenStreetMap element $osmId.")
        val center = el?.let { GeoPoint(it.lat, it.lng) } ?: pt ?: throw ToolError("Couldn't locate the place.")
        val tags = el?.tags ?: JSONObject()
        val name = tags.optString("name").ifBlank { hint }.ifBlank { a.optString("place").ifBlank { center.pair() } }
        val sb = StringBuilder()
        sb.append(name)
        el?.let { sb.append(" · ").append(labelFor(tags, "")).append(" · https://www.openstreetmap.org/").append(it.type).append('/').append(it.id) }
        sb.append("\nAt ").append(center.pair()).append('\n')
        if (el == null) notes += "No named OpenStreetMap place at those coordinates; showing what is around them."

        if ("details" in aspects || "tags" in aspects) {
            sb.append("\nDetails (OpenStreetMap):\n")
            val shown = LinkedHashSet<String>()
            for ((key, label) in DETAIL_KEYS) {
                val v = tags.optString(key).takeIf { it.isNotBlank() } ?: continue
                shown += key
                sb.append("- ").append(label).append(": ").append(v.replace(';', ',')).append('\n')
            }
            val addr = listOf("addr:street", "addr:housenumber", "addr:postcode", "addr:city").mapNotNull { tags.optString(it).takeIf { v -> v.isNotBlank() } }
            if (addr.isNotEmpty()) sb.append("- Address: ").append(addr.joinToString(" ")).append('\n')
            val ownToilets = tags.keys().asSequence().filter { it == "toilets" || it.startsWith("toilets:") }.map { "$it=${tags.optString(it)}" }.toList()
            if (ownToilets.isNotEmpty()) sb.append("- Toilets (mapped on the place): ").append(ownToilets.joinToString(", ")).append('\n')
            if (shown.isEmpty() && addr.isEmpty() && ownToilets.isEmpty()) sb.append("- Nothing is mapped about this place beyond its name and type.\n")
            if ("tags" in aspects) {
                sb.append("All tags: ").append(tags.keys().asSequence().joinToString("; ") { "$it=${tags.optString(it)}" }.take(1500)).append('\n')
            }
        }

        if ("nearby" in aspects) {
            val words = strings(a.optJSONArray("look_for")).ifEmpty { DEFAULT_LOOK_FOR }
            var radius = a.optInt("radius_m", 150).coerceIn(30, 1000)
            el?.bounds?.let { b -> radius = maxOf(radius, (Geo.distanceM(GeoPoint(b[0], b[1]), GeoPoint(b[2], b[3])) / 2 + 30).toInt()).coerceAtMost(1000) }
            val specs = words.associateWith { w -> openSpecs(w).ifEmpty { listOf("name~${osmWord(w).ifEmpty { "x" }}") }.map { parseSpec(it) } }
            val q = buildString {
                append("[out:json][timeout:25];")
                append(overpassUnion(specs.values.flatten(), "(around:$radius,${center.lat},${center.lng})", "main"))
                append(".main out center tags 500;")
            }
            val around = runCatching { elementsOf(runOverpass(q)) }.getOrElse { e ->
                if (e is CancellationException) throw e
                notes += "The surroundings could not be read (${e.message?.take(100)})."
                emptyList()
            }.filter { it.type + it.id != (el?.let { x -> x.type + x.id }) }
            sb.append("\nAround it (within ").append(Geo.formatDistance(radius.toDouble())).append("):\n")
            for ((w, conds) in specs) {
                val hits = around.filter { e -> conds.any { c -> matches(c, e.tags) } }
                    .sortedBy { Geo.distanceM(center, GeoPoint(it.lat, it.lng)) }
                if (hits.isEmpty()) {
                    sb.append("- ").append(w).append(": none found in OpenStreetMap (that doesn't prove there is none; it may just not be mapped)\n")
                } else {
                    val n = hits.first()
                    val d = Geo.distanceM(center, GeoPoint(n.lat, n.lng))
                    sb.append("- ").append(w).append(": ").append(hits.size).append(" found, nearest ")
                        .append(n.tags.optString("name").ifBlank { labelFor(n.tags, "") }).append(' ')
                        .append(Geo.formatDistance(d)).append(' ').append(Geo.bearing(center, GeoPoint(n.lat, n.lng)))
                    listOf("opening_hours" to "hours", "fee" to "fee", "wheelchair" to "wheelchair", "access" to "access").forEach { (k, l) ->
                        n.tags.optString(k).takeIf { it.isNotBlank() }?.let { v -> sb.append(" · ").append(l).append(": ").append(v) }
                    }
                    sb.append('\n')
                }
            }
        }

        if ("wikipedia" in aspects) {
            val wp = tags.optString("wikipedia")
            val lang = wp.substringBefore(':', "").takeIf { it.length in 2..3 }
            val title = wp.substringAfter(':', "").trim()
            if (lang != null && title.isNotEmpty()) {
                val summary = runCatching {
                    http.get("https://$lang.wikipedia.org/api/rest_v1/page/summary/" + enc(title.replace(' ', '_')).replace("+", "%20"), langHeader()).optString("extract")
                }.getOrDefault("")
                if (summary.isNotBlank()) sb.append("\nWikipedia (").append(lang).append("): ").append(summary.take(900)).append('\n')
                else notes += "No Wikipedia summary could be read for $wp."
            } else {
                notes += "This place has no Wikipedia link in OpenStreetMap."
            }
        }

        if ("reviews" in aspects) {
            sb.append("\nWhat people say:\n")
            val key = googleKey()
            var got = false
            if (!key.isNullOrBlank() && name.isNotBlank()) {
                val g = runCatching { googleFound(key, name, center, 200, 3, true) }.getOrDefault(emptyList())
                    .minByOrNull { Geo.distanceM(center, it.place.point) }
                if (g != null && Geo.distanceM(center, g.place.point) < 150) {
                    sb.append("Google: ").append(g.place.detail.orEmpty()).append('\n')
                    g.extra.forEach { sb.append("  ").append(it).append('\n') }
                    got = true
                }
            }
            val search = webSearch
            if (search != null && name.isNotBlank()) {
                val city = tags.optString("addr:city").ifBlank { runCatching { reverse(center) }.getOrNull()?.split(", ")?.let { p -> p.getOrNull(p.size - 4) ?: p.lastOrNull() }.orEmpty() }
                val found = runCatching { search("$name $city Bewertungen reviews") }.getOrNull()
                if (!found.isNullOrBlank()) {
                    sb.append("Web search snippets (the sources' own wording and ratings, not checked by Aurora; open a page with web_fetch to read more):\n")
                        .append(found.take(3500)).append('\n')
                    got = true
                }
            }
            if (!got) sb.append("No reviews could be found for this place (free sources only cover well-known places).\n")
        }

        notes.forEach { sb.append('\n').append('(').append(it).append(')') }
        return ToolResult(
            output = sb.toString().trim(),
            summary = "Details · " + name.take(50),
            map = GeoMap(places = listOf(MapPlace(name, center)), query = name).toJson(),
        )
    }

    private suspend fun route(a: JSONObject): ToolResult {
        if (!a.has("to_lat") || !a.has("to_lng")) throw ToolError("to_lat and to_lng are required.")
        val dest = GeoPoint(a.getDouble("to_lat"), a.getDouble("to_lng"))
        if (!valid(dest)) throw ToolError("Those destination coordinates aren't valid.")
        val name = a.optString("to_name").trim().ifBlank { dest.pair() }
        val mode = modeOf(a)
        val fix: GeoFix?
        val from = if (a.has("from_lat") && a.has("from_lng")) {
            fix = null
            GeoPoint(a.getDouble("from_lat"), a.getDouble("from_lng"))
        } else {
            fix = source.current()
            fix.point
        }
        val key = googleKey()
        val r = if (!key.isNullOrBlank()) googleRoute(key, from, dest, mode) else osmRoute(from, dest, mode)
        val sb = StringBuilder()
        sb.append("Route to ").append(name).append(": ").append(Geo.formatDistance(r.distanceM.toDouble()))
            .append(", about ").append(Geo.formatDuration(r.durationS)).append(' ').append(r.modeUsed).append(".\n")
        r.note?.let { sb.append(it).append('\n') }
        r.steps.take(30).forEachIndexed { i, s -> sb.append(i + 1).append(". ").append(s).append('\n') }
        if (r.steps.size > 30) sb.append("… ${r.steps.size - 30} more steps.\n")
        sb.append("The map in the chat opens Google Maps with these directions when tapped.")
        val map = GeoMap(
            me = from,
            accuracyM = fix?.accuracyM?.roundToInt(),
            destination = MapPlace(name, dest),
            route = Geo.thin(r.points),
            mode = mode,
            distanceM = r.distanceM,
            durationS = r.durationS,
            source = if (key.isNullOrBlank()) "osm" else "google",
        )
        return ToolResult(
            output = sb.toString().trim(),
            summary = "${Geo.formatDistance(r.distanceM.toDouble())} · ${Geo.formatDuration(r.durationS)} ${r.modeUsed} to ${name.take(40)}",
            map = map.toJson(),
        )
    }

    /** A fix as text for the user's own message ("share my location"), with address and map link. */
    suspend fun describeForMessage(fix: GeoFix): String {
        val address = runCatching { reverse(fix.point) }.getOrNull()
        return buildString {
            append("My current location: ").append(fix.point.pair())
            fix.accuracyM?.let { append(" (±").append(it.roundToInt()).append(" m)") }
            append('\n')
            address?.let { append("Address: ").append(it).append('\n') }
            append("Google Maps: ").append(GeoMap(me = fix.point).googleMapsUrl())
        }
    }

    // ---------------------------------------------------------------- OpenStreetMap

    private suspend fun reverse(p: GeoPoint): String? {
        val o = http.get("https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=18&lat=${p.lat}&lon=${p.lng}", langHeader())
        return o.optString("display_name").ifBlank { null }
    }

    internal suspend fun osmPlaces(query: String, osmTag: String, center: GeoPoint, radius: Int, limit: Int): List<MapPlace> {
        val tag = osmTag.ifBlank { null } ?: Geo.tagFor(query)
        if (tag != null) {
            val list = overpass(tag, center, radius)
            if (list.isNotEmpty()) return list
        }
        return nominatimSearch(query, center, radius, limit)
    }

    private val nominatimLock = Mutex()
    @Volatile private var lastNominatimAt = 0L

    /** Nominatim's rules: one request at a time, at most one a second. */
    private suspend fun <T> politeNominatim(block: suspend () -> T): T = nominatimLock.withLock {
        val wait = lastNominatimAt + 1_100L - System.currentTimeMillis()
        if (wait > 0) delay(wait)
        try {
            block()
        } finally {
            lastNominatimAt = System.currentTimeMillis()
        }
    }

    /** A name or anything else: Nominatim, limited to the area around the center. */
    private suspend fun nominatimSearch(query: String, center: GeoPoint, radius: Int, limit: Int): List<MapPlace> {
        val dLat = radius / 111_320.0
        val dLng = radius / (111_320.0 * cos(Math.toRadians(center.lat)).coerceAtLeast(0.01))
        val box = String.format(Locale.US, "%.6f,%.6f,%.6f,%.6f", center.lng - dLng, center.lat + dLat, center.lng + dLng, center.lat - dLat)
        val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=${(limit * 2).coerceAtMost(40)}&extratags=1&bounded=1" +
            "&viewbox=$box&q=" + enc(query)
        val arr = politeNominatim { http.get(url, langHeader(), readMs = 10_000) }.optJSONArray("data") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val lat = o.optString("lat").toDoubleOrNull() ?: return@mapNotNull null
            val lng = o.optString("lon").toDoubleOrNull() ?: return@mapNotNull null
            val name = o.optString("name").ifBlank { o.optString("display_name").substringBefore(",") }.ifBlank { query }
            val extra = o.optJSONObject("extratags")
            val detail = listOfNotNull(
                o.optString("display_name").takeIf { it.isNotBlank() }?.split(", ")?.drop(1)?.take(3)?.joinToString(", "),
                extra?.optString("opening_hours")?.takeIf { it.isNotBlank() }?.let { "hours: $it" },
            ).joinToString(" · ").ifBlank { null }
            MapPlace(name, GeoPoint(lat, lng), detail)
        }
    }

    private suspend fun overpass(tag: String, c: GeoPoint, radius: Int): List<MapPlace> {
        val filter = tag.split('=', limit = 2).let { kv ->
            if (kv.size == 2) "[\"${kv[0].trim()}\"=\"${kv[1].trim()}\"]" else "[\"${kv[0].trim()}\"]"
        }
        val q = "[out:json][timeout:25];nwr$filter(around:$radius,${c.lat},${c.lng});out center tags 80;"
        return parseOverpass(runOverpass(q), tag)
    }

    // ---------------------------------------------------------------- Google

    private suspend fun googlePlaces(key: String, query: String, c: GeoPoint, radius: Int, limit: Int): List<MapPlace> {
        val body = JSONObject()
            .put("textQuery", query)
            .put("maxResultCount", limit.coerceIn(1, 20))
            .put(
                "locationBias",
                JSONObject().put("circle", JSONObject().put("center", JSONObject().put("latitude", c.lat).put("longitude", c.lng)).put("radius", radius.toDouble().coerceAtMost(50_000.0))),
            )
        val headers = mapOf(
            "X-Goog-Api-Key" to key,
            "X-Goog-FieldMask" to "places.id,places.displayName,places.formattedAddress,places.location,places.rating," +
                "places.userRatingCount,places.currentOpeningHours.openNow",
        )
        return parseGooglePlaces(http.post("https://places.googleapis.com/v1/places:searchText", headers, body))
    }

    private suspend fun googleRoute(key: String, from: GeoPoint, to: GeoPoint, mode: String): RouteInfo {
        fun wp(p: GeoPoint) = JSONObject().put("location", JSONObject().put("latLng", JSONObject().put("latitude", p.lat).put("longitude", p.lng)))
        val travel = when (mode) {
            "driving" -> "DRIVE"
            "cycling" -> "BICYCLE"
            "transit" -> "TRANSIT"
            else -> "WALK"
        }
        val body = JSONObject().put("origin", wp(from)).put("destination", wp(to)).put("travelMode", travel)
            .put("languageCode", Locale.getDefault().toLanguageTag())
        val headers = mapOf(
            "X-Goog-Api-Key" to key,
            "X-Goog-FieldMask" to "routes.distanceMeters,routes.duration,routes.polyline.encodedPolyline," +
                "routes.legs.steps.navigationInstruction,routes.legs.steps.distanceMeters",
        )
        return parseGoogleRoute(http.post("https://routes.googleapis.com/directions/v2:computeRoutes", headers, body), mode)
    }

    private suspend fun osmRoute(from: GeoPoint, to: GeoPoint, mode: String): RouteInfo {
        val profile = when (mode) {
            "driving" -> "car"
            "cycling" -> "bike"
            else -> "foot"
        }
        val url = "https://routing.openstreetmap.de/routed-$profile/route/v1/driving/" +
            String.format(Locale.US, "%.6f,%.6f;%.6f,%.6f", from.lng, from.lat, to.lng, to.lat) +
            "?overview=full&geometries=geojson&steps=true"
        val r = parseOsrm(http.get(url), if (mode == "transit") "walking" else mode)
        return if (mode == "transit") r.copy(note = "Public transit routes aren't available from OpenStreetMap; this is the walking route. Google Maps (tap the map) shows transit options.") else r
    }

    // ---------------------------------------------------------------- helpers

    private fun modeOf(a: JSONObject): String = when (a.optString("mode").lowercase(Locale.ROOT)) {
        "driving", "drive", "car" -> "driving"
        "cycling", "bicycling", "bike", "bicycle" -> "cycling"
        "transit", "public transport", "bus", "train" -> "transit"
        else -> "walking"
    }

    private fun langHeader() = mapOf("Accept-Language" to Locale.getDefault().toLanguageTag())

    private fun args(call: ModelEvent.ToolCall): JSONObject =
        runCatching { JSONObject(call.args.ifBlank { "{}" }) }.getOrElse { JSONObject() }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun valid(p: GeoPoint) = p.lat in -90.0..90.0 && p.lng in -180.0..180.0 && !p.lat.isNaN() && !p.lng.isNaN()

    private fun ageText(s: Long) = when {
        s < 5 -> "just now"
        s < 120 -> "$s s ago"
        else -> "${s / 60} min ago"
    }

    data class RouteInfo(val points: List<GeoPoint>, val distanceM: Int, val durationS: Int, val steps: List<String>, val modeUsed: String, val note: String? = null)

    companion object {
        /** OpenStreetMap keys that say what a place IS; the words searched are matched against their values. */
        private val KIND_KEYS = listOf(
            "amenity", "shop", "leisure", "tourism", "natural", "landuse", "historic", "craft", "sport",
            "cuisine", "man_made", "waterway", "place", "highway", "railway",
        )

        /** Facts worth showing about a place itself: OSM key to label. */
        private val DETAIL_KEYS = listOf(
            "opening_hours" to "Hours", "phone" to "Phone", "contact:phone" to "Phone", "website" to "Website",
            "contact:website" to "Website", "email" to "Email", "operator" to "Operator", "description" to "Description",
            "wheelchair" to "Wheelchair access", "fee" to "Fee", "charge" to "Charge", "access" to "Access", "dog" to "Dogs",
            "internet_access" to "Internet", "outdoor_seating" to "Outdoor seating", "takeaway" to "Takeaway", "delivery" to "Delivery",
            "cuisine" to "Cuisine", "drinking_water" to "Drinking water", "smoking" to "Smoking", "payment:cards" to "Cards accepted",
            "lit" to "Lit at night", "surface" to "Surface", "capacity" to "Capacity", "min_age" to "Minimum age", "max_age" to "Maximum age",
        )

        /** A starting checklist for "what is there around it", not a limit: look_for takes any words. */
        private val DEFAULT_LOOK_FOR = listOf("toilets", "drinking water", "bench", "picnic table", "shelter", "parking", "playground", "waste basket", "cafe")

        /** Country code to main language, used only to translate searches into it. */
        private val COUNTRY_LANG = mapOf(
            "de" to "de", "at" to "de", "ch" to "de", "li" to "de", "fr" to "fr", "es" to "es", "it" to "it", "nl" to "nl",
            "pl" to "pl", "pt" to "pt", "br" to "pt", "dk" to "da", "se" to "sv", "no" to "no", "fi" to "fi", "cz" to "cs",
            "sk" to "sk", "hu" to "hu", "ro" to "ro", "bg" to "bg", "gr" to "el", "tr" to "tr", "hr" to "hr", "si" to "sl",
            "ru" to "ru", "ua" to "uk", "jp" to "ja", "kr" to "ko", "cn" to "zh", "mx" to "es", "ar" to "es", "gb" to "en",
            "us" to "en", "ie" to "en", "au" to "en", "ca" to "en", "nz" to "en",
        )

        /** Everything one find_places call may spend on the network, in total. */
        private const val SEARCH_BUDGET_MS = 60_000L

        private val OVERPASS = listOf("https://overpass-api.de/api/interpreter", "https://overpass.kumi.systems/api/interpreter", "https://overpass.private.coffee/api/interpreter")

        /** A readable label for an unnamed OSM place, from its tag: "amenity=toilets" → "Toilets". */
        private fun labelOf(tag: String): String =
            tag.substringAfter('=').replace('_', ' ').replaceFirstChar { it.titlecase(Locale.ROOT) }

        internal fun parseOverpass(o: JSONObject, tag: String): List<MapPlace> {
            val els = o.optJSONArray("elements") ?: return emptyList()
            return (0 until els.length()).mapNotNull { i ->
                val e = els.optJSONObject(i) ?: return@mapNotNull null
                val lat = if (e.has("lat")) e.optDouble("lat") else e.optJSONObject("center")?.optDouble("lat") ?: return@mapNotNull null
                val lng = if (e.has("lon")) e.optDouble("lon") else e.optJSONObject("center")?.optDouble("lon") ?: return@mapNotNull null
                val t = e.optJSONObject("tags") ?: JSONObject()
                val access = t.optString("access")
                if (access == "private" || access == "no") return@mapNotNull null
                val name = t.optString("name").ifBlank { labelOf(tag) }
                val street = listOf(t.optString("addr:street"), t.optString("addr:housenumber")).filter { it.isNotBlank() }.joinToString(" ")
                val detail = listOfNotNull(
                    street.ifBlank { null },
                    t.optString("opening_hours").ifBlank { null }?.let { "hours: $it" },
                    t.optString("fee").ifBlank { null }?.let { if (it == "no") "free" else "fee: $it" },
                    t.optString("wheelchair").ifBlank { null }?.let { "wheelchair: $it" },
                    t.optString("changing_table").takeIf { it == "yes" }?.let { "changing table" },
                    t.optString("operator").ifBlank { null },
                ).joinToString(" · ").ifBlank { null }
                MapPlace(name, GeoPoint(lat, lng), detail)
            }
        }

        internal fun parseGooglePlaces(o: JSONObject): List<MapPlace> {
            val arr = o.optJSONArray("places") ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val p = arr.optJSONObject(i) ?: return@mapNotNull null
                val loc = p.optJSONObject("location") ?: return@mapNotNull null
                val name = p.optJSONObject("displayName")?.optString("text").orEmpty().ifBlank { "Place" }
                val open = p.optJSONObject("currentOpeningHours")?.let { h -> if (h.has("openNow")) (if (h.optBoolean("openNow")) "open now" else "closed now") else null }
                val rating = if (p.has("rating")) "★ ${p.optDouble("rating")}" + (if (p.has("userRatingCount")) " (${p.optInt("userRatingCount")})" else "") else null
                val detail = listOfNotNull(p.optString("formattedAddress").ifBlank { null }, open, rating).joinToString(" · ").ifBlank { null }
                MapPlace(name, GeoPoint(loc.optDouble("latitude"), loc.optDouble("longitude")), detail, p.optString("id").ifBlank { null })
            }
        }

        internal fun parseGoogleRoute(o: JSONObject, mode: String): RouteInfo {
            val r = o.optJSONArray("routes")?.optJSONObject(0) ?: throw ToolError("Google found no $mode route there.")
            val points = r.optJSONObject("polyline")?.optString("encodedPolyline")?.let { Geo.decodePolyline(it) }.orEmpty()
            val steps = ArrayList<String>()
            val legs = r.optJSONArray("legs") ?: JSONArray()
            for (i in 0 until legs.length()) {
                val st = legs.optJSONObject(i)?.optJSONArray("steps") ?: continue
                for (j in 0 until st.length()) {
                    val s = st.optJSONObject(j) ?: continue
                    val text = s.optJSONObject("navigationInstruction")?.optString("instructions").orEmpty().replace('\n', ' ')
                    if (text.isNotBlank()) steps += text + (if (s.has("distanceMeters")) " (${Geo.formatDistance(s.optInt("distanceMeters").toDouble())})" else "")
                }
            }
            val dur = r.optString("duration").removeSuffix("s").toDoubleOrNull()?.roundToInt() ?: 0
            return RouteInfo(points, r.optInt("distanceMeters"), dur, steps, mode)
        }

        internal fun parseOsrm(o: JSONObject, mode: String): RouteInfo {
            if (o.optString("code") != "Ok") throw ToolError("No $mode route found there (${o.optString("message").ifBlank { o.optString("code") }}).")
            val r = o.optJSONArray("routes")?.optJSONObject(0) ?: throw ToolError("No $mode route found there.")
            val coords = r.optJSONObject("geometry")?.optJSONArray("coordinates") ?: JSONArray()
            val points = (0 until coords.length()).mapNotNull { i -> coords.optJSONArray(i)?.let { GeoPoint(it.getDouble(1), it.getDouble(0)) } }
            val steps = ArrayList<String>()
            val legs = r.optJSONArray("legs") ?: JSONArray()
            for (i in 0 until legs.length()) {
                val st = legs.optJSONObject(i)?.optJSONArray("steps") ?: continue
                for (j in 0 until st.length()) {
                    val s = st.optJSONObject(j) ?: continue
                    steps += osrmInstruction(s)
                }
            }
            return RouteInfo(points, r.optDouble("distance").roundToInt(), r.optDouble("duration").roundToInt(), steps.filter { it.isNotBlank() }, mode)
        }

        private fun osrmInstruction(s: JSONObject): String {
            val m = s.optJSONObject("maneuver") ?: JSONObject()
            val type = m.optString("type")
            val mod = m.optString("modifier").replace("uturn", "U-turn")
            val road = s.optString("name").ifBlank { null }
            val dist = s.optDouble("distance", 0.0)
            val onto = road?.let { " onto $it" } ?: ""
            val text = when (type) {
                "depart" -> "Head ${dirWord(m.optInt("bearing_after", -1))}" + (road?.let { " on $it" } ?: "")
                "arrive" -> "Arrive at the destination" + if (mod == "left" || mod == "right") " (on your $mod)" else ""
                "turn", "end of road", "fork" -> when (mod) {
                    "straight" -> "Continue straight$onto"
                    "" -> "Turn$onto"
                    else -> "Turn $mod$onto"
                }
                "new name", "continue" -> "Continue" + (if (mod.isNotBlank() && mod != "straight") " $mod" else "") + onto
                "roundabout", "rotary" -> "At the roundabout take exit ${s.optJSONObject("maneuver")?.optInt("exit", 0)?.takeIf { it > 0 } ?: ""}$onto".replace("exit $onto", "the exit$onto")
                else -> (if (mod.isNotBlank()) "Go $mod" else "Continue") + onto
            }
            return if (type == "arrive" || dist < 1) text else "$text (${Geo.formatDistance(dist)})"
        }

        private fun dirWord(bearing: Int): String = if (bearing < 0) "out" else
            listOf("north", "northeast", "east", "southeast", "south", "southwest", "west", "northwest")[((bearing + 22.5) / 45).toInt() % 8]
    }
}
