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
    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): JSONObject
    suspend fun post(url: String, headers: Map<String, String>, body: JSONObject): JSONObject
}

object DefaultGeoHttp : GeoHttp {
    override suspend fun get(url: String, headers: Map<String, String>) = Http.getJson(url, headers, retries = 1)
    override suspend fun post(url: String, headers: Map<String, String>, body: JSONObject) = Http.postJson(url, headers, body, retries = 1)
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
            "Find places near the user's current location (or near given coordinates): toilets, cafes, pharmacies, " +
                "ATMs, supermarkets, a named shop, anything. Waits for the user's approval. Returns the places sorted by " +
                "distance, with direction, address and opening hours when known, and shows them on a map in the chat. " +
                "To guide the user to one, call show_route with its coordinates.",
            schema(
                "query" to prop("string", "What to look for, e.g. \"public toilet\", \"coffee\", \"pharmacy open now\", \"IKEA\"."),
                "osm_tag" to prop(
                    "string",
                    "Optional exact OpenStreetMap tag for precise category searches without a Google key, e.g. " +
                        "\"amenity=toilets\", \"amenity=drinking_water\", \"shop=bakery\", \"amenity=atm\".",
                ),
                "radius_m" to prop("integer", "Search radius in meters, 100 to 20000. Default 1500."),
                "limit" to prop("integer", "Maximum places, 1 to 20. Default 8."),
                "near_lat" to prop("number", "Search around this latitude instead of the user's location."),
                "near_lng" to prop("number", "Search around this longitude instead of the user's location."),
                required = listOf("query"),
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
            "find_places" -> "Finding \"${a.optString("query")}\" nearby"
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
                DiffLine(DiffLine.Kind.ADD, a.optString("query")),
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

    private suspend fun places(a: JSONObject): ToolResult {
        val query = a.optString("query").trim()
        if (query.isEmpty()) throw ToolError("query is empty.")
        val radius = a.optInt("radius_m", 1500).coerceIn(100, 20_000)
        val limit = a.optInt("limit", 8).coerceIn(1, 20)
        val center: GeoPoint
        var fix: GeoFix? = null
        if (a.has("near_lat") && a.has("near_lng")) {
            center = GeoPoint(a.getDouble("near_lat"), a.getDouble("near_lng"))
        } else {
            fix = source.current()
            center = fix.point
        }
        val key = googleKey()
        val found = if (!key.isNullOrBlank()) googlePlaces(key, query, center, radius, limit) else osmPlaces(query, a.optString("osm_tag").trim(), center, radius, limit)
        val sorted = found.sortedBy { Geo.distanceM(center, it.point) }.take(limit)
        val origin = if (fix != null) "you" else "${center.pair()}"
        val out = if (sorted.isEmpty()) {
            "Nothing found for \"$query\" within ${Geo.formatDistance(radius.toDouble())} of $origin. Try a larger radius_m or other words."
        } else {
            buildString {
                append("Places for \"").append(query).append("\" near ").append(origin).append(", nearest first:\n")
                sorted.forEachIndexed { i, p ->
                    val d = Geo.distanceM(center, p.point)
                    append(i + 1).append(". ").append(p.name).append(" — ").append(Geo.formatDistance(d)).append(' ')
                        .append(Geo.bearing(center, p.point)).append(" · ").append(p.point.pair())
                    p.detail?.let { append(" · ").append(it) }
                    append('\n')
                }
                append("Use show_route with a place's coordinates to guide the user there.")
            }
        }
        return ToolResult(
            output = out.trim(),
            summary = if (sorted.isEmpty()) "No \"$query\" nearby" else "${sorted.size} × \"$query\" nearby · nearest ${Geo.formatDistance(Geo.distanceM(center, sorted[0].point))}",
            map = GeoMap(me = fix?.point ?: center, accuracyM = fix?.accuracyM?.roundToInt(), places = sorted, query = query, source = if (key.isNullOrBlank()) "osm" else "google").toJson(),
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
        // A name or anything else: Nominatim, limited to the area around the center.
        val dLat = radius / 111_320.0
        val dLng = radius / (111_320.0 * cos(Math.toRadians(center.lat)).coerceAtLeast(0.01))
        val box = String.format(Locale.US, "%.6f,%.6f,%.6f,%.6f", center.lng - dLng, center.lat + dLat, center.lng + dLng, center.lat - dLat)
        val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=${(limit * 2).coerceAtMost(40)}&extratags=1&bounded=1" +
            "&viewbox=$box&q=" + enc(query)
        val arr = http.get(url, langHeader()).optJSONArray("data") ?: JSONArray()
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
        var last: Exception? = null
        for (endpoint in OVERPASS) {
            try {
                return parseOverpass(http.get("$endpoint?data=" + enc(q)), tag)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: ToolError("The OpenStreetMap search failed.")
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
        private val OVERPASS = listOf("https://overpass-api.de/api/interpreter", "https://overpass.kumi.systems/api/interpreter")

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
