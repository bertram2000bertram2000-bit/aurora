package com.aurora.agent.model

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class GeoPoint(val lat: Double, val lng: Double) {
    fun pair(): String = String.format(Locale.US, "%.6f,%.6f", lat, lng)
}

/** A place on a map card. */
data class MapPlace(
    val name: String,
    val point: GeoPoint,
    val detail: String? = null,
    /** Google place id, when the place came from Google. */
    val placeId: String? = null,
)

/**
 * What a location tool shows in the chat: you, places, and a route. Stored with the tool call (as
 * JSON) so the map still shows after the app restarts.
 */
data class GeoMap(
    val me: GeoPoint? = null,
    val accuracyM: Int? = null,
    val places: List<MapPlace> = emptyList(),
    val destination: MapPlace? = null,
    val route: List<GeoPoint> = emptyList(),
    /** walking, driving, cycling or transit */
    val mode: String? = null,
    val distanceM: Int? = null,
    val durationS: Int? = null,
    /** The search that found [places], for the Google Maps link. */
    val query: String? = null,
    /** "google" or "osm": where places and the route came from. */
    val source: String = "osm",
) {
    fun toJson(): String {
        val o = JSONObject()
        me?.let { o.put("me", pt(it)) }
        accuracyM?.let { o.put("acc", it) }
        if (places.isNotEmpty()) o.put("places", JSONArray().apply { places.forEach { put(placeJson(it)) } })
        destination?.let { o.put("dest", placeJson(it)) }
        if (route.isNotEmpty()) {
            // Compact: a flat array of 5-decimal coordinates (about 1 m).
            val a = JSONArray()
            route.forEach { a.put(round5(it.lat)); a.put(round5(it.lng)) }
            o.put("route", a)
        }
        mode?.let { o.put("mode", it) }
        distanceM?.let { o.put("dist", it) }
        durationS?.let { o.put("dur", it) }
        query?.let { o.put("q", it) }
        o.put("src", source)
        return o.toString()
    }

    /** The real Google Maps for this card: directions, a search, or a pin. Opens the Maps app if installed. */
    fun googleMapsUrl(): String {
        val dest = destination
        return when {
            dest != null -> buildString {
                append("https://www.google.com/maps/dir/?api=1")
                me?.let { append("&origin=").append(it.pair()) }
                append("&destination=").append(dest.point.pair())
                dest.placeId?.let { append("&destination_place_id=").append(enc(it)) }
                append("&travelmode=").append(googleMode(mode))
            }
            places.size == 1 -> "https://www.google.com/maps/search/?api=1&query=" + places[0].point.pair() +
                (places[0].placeId?.let { "&query_place_id=" + enc(it) } ?: "")
            places.isNotEmpty() && !query.isNullOrBlank() -> "https://www.google.com/maps/search/?api=1&query=" + enc(query) +
                (me?.let { "&center=" + it.pair() } ?: "")
            me != null -> "https://www.google.com/maps/search/?api=1&query=" + me.pair()
            else -> "https://www.google.com/maps"
        }
    }

    companion object {
        fun fromJson(s: String?): GeoMap? {
            if (s.isNullOrBlank()) return null
            return runCatching {
                val o = JSONObject(s)
                val r = o.optJSONArray("route")
                val route = if (r == null) emptyList() else (0 until r.length() / 2).map { GeoPoint(r.optDouble(it * 2), r.optDouble(it * 2 + 1)) }
                GeoMap(
                    me = o.optJSONObject("me")?.let(::ptOf),
                    accuracyM = if (o.has("acc")) o.getInt("acc") else null,
                    places = o.optJSONArray("places")?.let { a -> (0 until a.length()).mapNotNull { placeOf(a.optJSONObject(it)) } }.orEmpty(),
                    destination = placeOf(o.optJSONObject("dest")),
                    route = route,
                    mode = o.optString("mode").ifBlank { null },
                    distanceM = if (o.has("dist")) o.getInt("dist") else null,
                    durationS = if (o.has("dur")) o.getInt("dur") else null,
                    query = o.optString("q").ifBlank { null },
                    source = o.optString("src", "osm"),
                )
            }.getOrNull()
        }

        fun googleMode(mode: String?): String = when (mode) {
            "driving" -> "driving"
            "cycling" -> "bicycling"
            "transit" -> "transit"
            else -> "walking"
        }

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        private fun round5(d: Double) = (d * 100000).roundToInt() / 100000.0
        private fun pt(p: GeoPoint) = JSONObject().put("lat", p.lat).put("lng", p.lng)
        private fun ptOf(o: JSONObject) = GeoPoint(o.getDouble("lat"), o.getDouble("lng"))
        private fun placeJson(p: MapPlace) = JSONObject().put("name", p.name).put("lat", p.point.lat).put("lng", p.point.lng).apply {
            p.detail?.let { put("detail", it) }
            p.placeId?.let { put("pid", it) }
        }
        private fun placeOf(o: JSONObject?): MapPlace? = o?.let {
            runCatching {
                MapPlace(it.getString("name"), GeoPoint(it.getDouble("lat"), it.getDouble("lng")), it.optString("detail").ifBlank { null }, it.optString("pid").ifBlank { null })
            }.getOrNull()
        }
    }
}

object Geo {
    /** Great-circle distance in meters. */
    fun distanceM(a: GeoPoint, b: GeoPoint): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLng = Math.toRadians(b.lng - a.lng)
        val h = sin(dLat / 2).let { it * it } + cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLng / 2).let { it * it }
        return 2 * r * atan2(sqrt(h), sqrt(1 - h))
    }

    /** Compass direction from [a] to [b]: N, NE, E, … */
    fun bearing(a: GeoPoint, b: GeoPoint): String {
        val y = sin(Math.toRadians(b.lng - a.lng)) * cos(Math.toRadians(b.lat))
        val x = cos(Math.toRadians(a.lat)) * sin(Math.toRadians(b.lat)) -
            sin(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * cos(Math.toRadians(b.lng - a.lng))
        val deg = (Math.toDegrees(atan2(y, x)) + 360) % 360
        return listOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")[((deg + 22.5) / 45).toInt() % 8]
    }

    fun formatDistance(m: Double): String = when {
        m < 1000 -> "${(m / 10).roundToInt() * 10} m"
        m < 10_000 -> String.format(Locale.US, "%.1f km", m / 1000)
        else -> "${(m / 1000).roundToInt()} km"
    }

    fun formatDuration(s: Int): String = when {
        s < 60 -> "under a minute"
        s < 3600 -> "${(s + 30) / 60} min"
        else -> "${s / 3600} h ${(s % 3600 + 30) / 60} min"
    }

    /** Google's encoded polyline format. */
    fun decodePolyline(enc: String): List<GeoPoint> {
        val out = ArrayList<GeoPoint>()
        var i = 0
        var lat = 0
        var lng = 0
        while (i < enc.length) {
            var shift = 0
            var result = 0
            var b: Int
            do {
                b = enc[i++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20 && i < enc.length)
            lat += if (result and 1 != 0) (result shr 1).inv() else result shr 1
            shift = 0
            result = 0
            do {
                b = enc[i++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20 && i < enc.length)
            lng += if (result and 1 != 0) (result shr 1).inv() else result shr 1
            out += GeoPoint(lat / 1e5, lng / 1e5)
        }
        return out
    }

    /** Keeps every [n]th point (and the last) so long routes stay small in the chat file. */
    fun thin(points: List<GeoPoint>, max: Int = 600): List<GeoPoint> {
        if (points.size <= max) return points
        val step = points.size.toDouble() / max
        val out = (0 until max).map { points[(it * step).toInt()] }.toMutableList()
        if (out.last() != points.last()) out += points.last()
        return out
    }

    /**
     * OpenStreetMap tags for everyday searches, so "bathroom" finds public toilets and "atm" finds cash
     * machines. Keys are lowercase words; the first word of the query that matches wins.
     */
    val OSM_TAGS: Map<String, String> = mapOf(
        "toilet" to "amenity=toilets", "toilets" to "amenity=toilets", "bathroom" to "amenity=toilets",
        "restroom" to "amenity=toilets", "wc" to "amenity=toilets", "loo" to "amenity=toilets", "klo" to "amenity=toilets",
        "toilette" to "amenity=toilets", "cafe" to "amenity=cafe", "coffee" to "amenity=cafe", "café" to "amenity=cafe",
        "restaurant" to "amenity=restaurant", "food" to "amenity=restaurant", "fast" to "amenity=fast_food",
        "pharmacy" to "amenity=pharmacy", "apotheke" to "amenity=pharmacy", "atm" to "amenity=atm", "bank" to "amenity=bank",
        "hospital" to "amenity=hospital", "doctor" to "amenity=doctors", "dentist" to "amenity=dentist",
        "supermarket" to "shop=supermarket", "grocery" to "shop=supermarket", "groceries" to "shop=supermarket",
        "bakery" to "shop=bakery", "kiosk" to "shop=kiosk", "convenience" to "shop=convenience",
        "gas" to "amenity=fuel", "fuel" to "amenity=fuel", "petrol" to "amenity=fuel", "parking" to "amenity=parking",
        "charging" to "amenity=charging_station", "water" to "amenity=drinking_water", "fountain" to "amenity=drinking_water",
        "bench" to "amenity=bench", "bar" to "amenity=bar", "pub" to "amenity=pub", "police" to "amenity=police",
        "post" to "amenity=post_office", "library" to "amenity=library", "bus" to "highway=bus_stop",
        "station" to "railway=station", "train" to "railway=station", "subway" to "railway=subway_entrance",
        "playground" to "leisure=playground", "park" to "leisure=park", "gym" to "leisure=fitness_centre",
        "hotel" to "tourism=hotel", "museum" to "tourism=museum", "wifi" to "internet_access=wlan",
        "bike" to "amenity=bicycle_rental", "taxi" to "amenity=taxi", "cinema" to "amenity=cinema",
        // Nature: forests, meadows, fields and reserves are mapped as areas.
        "forest" to "landuse=forest", "forests" to "landuse=forest", "wald" to "landuse=forest",
        "wood" to "natural=wood", "woods" to "natural=wood", "woodland" to "natural=wood",
        "meadow" to "landuse=meadow", "meadows" to "landuse=meadow", "wiese" to "landuse=meadow",
        "field" to "landuse=farmland", "fields" to "landuse=farmland", "farmland" to "landuse=farmland", "acker" to "landuse=farmland",
        "nature" to "leisure=nature_reserve", "reserve" to "leisure=nature_reserve", "naturschutzgebiet" to "leisure=nature_reserve",
        "grassland" to "natural=grassland", "heath" to "natural=heath", "lake" to "natural=water", "pond" to "natural=water",
        "beach" to "natural=beach", "strand" to "natural=beach", "viewpoint" to "tourism=viewpoint", "garden" to "leisure=garden",
        "picnic" to "leisure=picnic_table", "camping" to "tourism=camp_site", "campsite" to "tourism=camp_site",
    )

    /**
     * One search phrase per item: "forest, wood, nature and meadow" style lists (commas, semicolons,
     * slashes, line breaks, " or ", " oder ") become separate searches instead of one query nothing matches.
     */
    fun splitQuery(query: String): List<String> =
        query.split(Regex("""\s*[,;|\n]\s*|\s+/\s+|\s+(?:or|oder)\s+""", RegexOption.IGNORE_CASE))
            .map { it.trim().trim('"', '\'') }.filter { it.isNotEmpty() }.distinct()

    /** Common place words, English to German: OpenStreetMap names and Nominatim searches are in the local language. */
    private val DE_WORDS: Map<String, String> = mapOf(
        "forest" to "Wald", "wood" to "Wald", "woods" to "Wald", "woodland" to "Wald", "meadow" to "Wiese", "field" to "Feld",
        "fields" to "Felder", "nature" to "Natur", "nature reserve" to "Naturschutzgebiet", "lake" to "See", "pond" to "Teich",
        "river" to "Fluss", "stream" to "Bach", "beach" to "Strand", "park" to "Park", "garden" to "Garten", "hill" to "Hügel",
        "mountain" to "Berg", "viewpoint" to "Aussichtspunkt", "trail" to "Wanderweg", "hiking" to "Wandern", "bridge" to "Brücke",
        "playground" to "Spielplatz", "toilet" to "Toilette", "toilets" to "Toilette", "bathroom" to "Toilette",
        "pharmacy" to "Apotheke", "bakery" to "Bäckerei", "supermarket" to "Supermarkt", "grocery" to "Lebensmittel",
        "hospital" to "Krankenhaus", "doctor" to "Arzt", "dentist" to "Zahnarzt", "library" to "Bibliothek", "museum" to "Museum",
        "church" to "Kirche", "castle" to "Burg", "harbor" to "Hafen", "harbour" to "Hafen", "station" to "Bahnhof",
        "train station" to "Bahnhof", "bus stop" to "Bushaltestelle", "swimming pool" to "Schwimmbad", "pool" to "Schwimmbad",
        "restaurant" to "Restaurant", "cafe" to "Café", "coffee" to "Kaffee", "bar" to "Bar", "pub" to "Kneipe", "hotel" to "Hotel",
        "gas station" to "Tankstelle", "petrol station" to "Tankstelle", "parking" to "Parkplatz", "school" to "Schule",
        "kindergarten" to "Kindergarten", "cemetery" to "Friedhof", "market" to "Markt", "shop" to "Geschäft", "store" to "Laden",
        "bike" to "Fahrrad", "bicycle" to "Fahrrad", "campsite" to "Campingplatz", "camping" to "Camping", "zoo" to "Zoo",
        "farm" to "Bauernhof", "barn" to "Scheune", "path" to "Weg", "dog park" to "Hundewiese", "picnic" to "Picknick",
    )

    /** Roughly Germany, Austria and Switzerland. */
    fun isGermanSpeaking(c: GeoPoint): Boolean = c.lat in 45.8..55.1 && c.lng in 5.8..17.2

    /**
     * The German form of [query] (whole phrase first, then word by word), or null when nothing changes or
     * the place isn't German-speaking. Searched in addition to the original, never instead of it.
     */
    fun germanVariant(query: String, c: GeoPoint): String? {
        if (!isGermanSpeaking(c)) return null
        val q = query.trim().lowercase(Locale.ROOT)
        DE_WORDS[q]?.let { return it }
        var changed = false
        val out = query.trim().split(Regex("\\s+")).map { w ->
            val de = DE_WORDS[w.lowercase(Locale.ROOT).trim(',', '.')]
            if (de != null) { changed = true; de } else w
        }
        return if (changed) out.joinToString(" ") else null
    }

    /** The OSM tag for a free-text query, or null when it needs a name search instead. */
    fun tagFor(query: String): String? =
        query.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+")).firstNotNullOfOrNull { OSM_TAGS[it] ?: OSM_TAGS[it.removeSuffix("s")] }
}
