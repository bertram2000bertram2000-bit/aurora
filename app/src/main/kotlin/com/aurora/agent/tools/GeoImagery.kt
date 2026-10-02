package com.aurora.agent.tools

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import com.aurora.agent.connectors.Net
import com.aurora.agent.model.Attachment
import com.aurora.agent.model.AttachmentKind
import com.aurora.agent.model.GeoPoint
import com.aurora.agent.model.newId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * Pictures of places for vision models: satellite and street-map views stitched from map tiles
 * (Esri World Imagery, CARTO), photos taken nearby (Wikimedia Commons), and, with a Google Maps
 * key, Street View and the place's own photos. Saved as small JPEGs in the app's files so the
 * chat can resend them with the conversation.
 */
class GeoImagery(private val dir: File) {

    /** An image plus a line describing it for the model. */
    class Shot(val attachment: Attachment, val caption: String)

    enum class Layer { SATELLITE, MAP }

    /**
     * A [size]x[size] view centered on [center] at tile [zoom], with numbered pins at [pins]
     * (the center gets a ring when it isn't one of them).
     */
    suspend fun tiles(center: GeoPoint, zoom: Int, layer: Layer, pins: List<GeoPoint> = emptyList(), label: String, size: Int = 640): Shot {
        val z = zoom.coerceIn(3, if (layer == Layer.SATELLITE) 19 else 19)
        val n = 2.0.pow(z)
        val cx = (center.lng + 180.0) / 360.0 * n * 256.0
        val latR = Math.toRadians(center.lat)
        val cy = (1.0 - ln(tan(latR) + 1.0 / cos(latR)) / PI) / 2.0 * n * 256.0
        val left = cx - size / 2.0
        val top = cy - size / 2.0
        val tx0 = floor(left / 256.0).toInt()
        val ty0 = floor(top / 256.0).toInt()
        val tx1 = floor((left + size) / 256.0).toInt()
        val ty1 = floor((top + size) / 256.0).toInt()
        val max = n.toInt()

        val coords = (ty0..ty1).flatMap { ty -> (tx0..tx1).map { tx -> tx to ty } }
        val bitmaps = coroutineScope {
            coords.map { (tx, ty) ->
                async(Dispatchers.IO) {
                    if (ty < 0 || ty >= max) return@async null
                    val x = Math.floorMod(tx, max)
                    val url = when (layer) {
                        Layer.SATELLITE -> "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/$z/$ty/$x"
                        Layer.MAP -> "https://${"abcd"[Math.floorMod(x + ty, 4)]}.basemaps.cartocdn.com/rastertiles/voyager/$z/$x/$ty@2x.png"
                    }
                    val tries = listOfNotNull(if (layer == Layer.MAP) com.aurora.agent.service.MapTiles.keyed(url) else null, url)
                    var bmp: Bitmap? = null
                    for (u in tries) {
                        bmp = runCatching {
                            val r = Net.request("GET", u, mapOf("Accept" to "image/*"), timeoutMs = 20_000, maxBytes = 2_000_000)
                            if (r.code in 200..299) BitmapFactory.decodeByteArray(r.body, 0, r.body.size) else null
                        }.getOrNull()
                        if (bmp != null) break
                    }
                    bmp
                }
            }.awaitAll()
        }
        if (bitmaps.all { it == null }) throw ToolError("Couldn't load ${if (layer == Layer.SATELLITE) "satellite" else "map"} images (no connection?).")

        return withContext(Dispatchers.Default) {
            val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            canvas.drawColor(Color.rgb(20, 16, 30))
            coords.forEachIndexed { i, (tx, ty) ->
                val b = bitmaps[i] ?: return@forEachIndexed
                val dx = (tx * 256.0 - left).toFloat()
                val dy = (ty * 256.0 - top).toFloat()
                canvas.drawBitmap(b, null, android.graphics.RectF(dx, dy, dx + 256f, dy + 256f), Paint(Paint.FILTER_BITMAP_FLAG))
                b.recycle()
            }
            fun px(p: GeoPoint): Pair<Float, Float> {
                val x = (p.lng + 180.0) / 360.0 * n * 256.0 - left
                val lr = Math.toRadians(p.lat)
                val y = (1.0 - ln(tan(lr) + 1.0 / cos(lr)) / PI) / 2.0 * n * 256.0 - top
                return x.toFloat() to y.toFloat()
            }
            val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f; color = Color.rgb(34, 211, 238) }
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 61, 154) }
            val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 20f; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER }
            val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f; color = Color.WHITE }
            if (pins.isEmpty()) {
                val (x, y) = px(center)
                canvas.drawCircle(x, y, 26f, ring)
                canvas.drawLine(x - 8f, y, x + 8f, y, ring)
                canvas.drawLine(x, y - 8f, x, y + 8f, ring)
            }
            pins.forEachIndexed { i, p ->
                val (x, y) = px(p)
                if (x < -20 || y < -20 || x > size + 20 || y > size + 20) return@forEachIndexed
                canvas.drawCircle(x, y, 14f, fill)
                canvas.drawCircle(x, y, 14f, outline)
                canvas.drawText("${i + 1}", x, y + 7f, white)
            }
            // Scale, so the model can judge sizes.
            val mPerPx = 156_543.03392 * cos(latR) / 2.0.pow(z)
            val across = (mPerPx * size).roundToInt()
            val barM = niceLength(mPerPx * size / 4)
            val barPx = (barM / mPerPx).toFloat()
            val bg = Paint().apply { color = Color.argb(170, 0, 0, 0) }
            canvas.drawRect(8f, size - 40f, 24f + maxOf(barPx, 150f), size - 8f, bg)
            val bar = Paint().apply { color = Color.WHITE; strokeWidth = 3f }
            canvas.drawLine(16f, size - 16f, 16f + barPx, size - 16f, bar)
            val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 15f }
            canvas.drawText("${fmtM(barM)}  ·  view ≈ ${fmtM(across.toDouble())} wide", 16f, size - 23f, small)
            val credit = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 255, 255, 255); textSize = 12f; textAlign = Paint.Align.RIGHT }
            canvas.drawText(if (layer == Layer.SATELLITE) "Imagery © Esri, Maxar, Earthstar" else "© OpenStreetMap © CARTO", size - 8f, 18f, credit)

            val name = (if (layer == Layer.SATELLITE) "satellite" else "map") + "-" + newId().take(6) + ".jpg"
            val att = save(out, name)
            out.recycle()
            Shot(att, "$label: ${if (layer == Layer.SATELLITE) "satellite photo" else "street map"} centered on ${center.pair()}, about ${fmtM(across.toDouble())} across (north up)" +
                if (pins.isNotEmpty()) ", numbered pins = result numbers" else ", ring = the spot")
        }
    }

    /** Photos people took near [p], from Wikimedia Commons (free, no key). */
    suspend fun nearbyPhotos(p: GeoPoint, radiusM: Int, count: Int): List<Shot> {
        val url = "https://commons.wikimedia.org/w/api.php?action=query&format=json&generator=geosearch&ggsnamespace=6" +
            "&ggscoord=${p.lat}%7C${p.lng}&ggsradius=${radiusM.coerceIn(10, 10_000)}&ggslimit=${(count * 3).coerceAtMost(30)}" +
            "&prop=imageinfo%7Ccoordinates&iiprop=url%7Cextmetadata&iiurlwidth=800"
        val r = Net.request("GET", url, mapOf("Accept" to "application/json"), timeoutMs = 20_000, maxBytes = 3_000_000)
        val pages = runCatching { JSONObject(r.text()).optJSONObject("query")?.optJSONObject("pages") }.getOrNull() ?: return emptyList()
        data class Cand(val title: String, val thumb: String, val desc: String, val dist: Double)
        val cands = ArrayList<Cand>()
        pages.keys().forEach { k ->
            val pg = pages.optJSONObject(k) ?: return@forEach
            val title = pg.optString("title").removePrefix("File:")
            if (!title.lowercase(Locale.ROOT).let { it.endsWith(".jpg") || it.endsWith(".jpeg") || it.endsWith(".png") || it.endsWith(".webp") }) return@forEach
            val info = pg.optJSONArray("imageinfo")?.optJSONObject(0) ?: return@forEach
            val thumb = info.optString("thumburl").ifBlank { return@forEach }
            val meta = info.optJSONObject("extmetadata")
            val desc = meta?.optJSONObject("ImageDescription")?.optString("value").orEmpty().replace(Regex("<[^>]+>"), "").trim().take(160)
            val c = pg.optJSONArray("coordinates")?.optJSONObject(0)
            val d = if (c != null) com.aurora.agent.model.Geo.distanceM(p, GeoPoint(c.optDouble("lat"), c.optDouble("lon"))) else radiusM.toDouble()
            cands += Cand(title, thumb, desc, d)
        }
        val picked = cands.sortedBy { it.dist }.take(count)
        return coroutineScope {
            picked.map { c ->
                async(Dispatchers.IO) {
                    runCatching {
                        val img = Net.request("GET", c.thumb, mapOf("Accept" to "image/*"), timeoutMs = 20_000, maxBytes = 4_000_000)
                        if (img.code !in 200..299) return@runCatching null
                        val bmp = BitmapFactory.decodeByteArray(img.body, 0, img.body.size) ?: return@runCatching null
                        val att = save(scaled(bmp, 800), "photo-" + newId().take(6) + ".jpg")
                        Shot(att, "Photo \"${c.title}\" taken about ${c.dist.roundToInt()} m away" + if (c.desc.isNotBlank()) " — ${c.desc}" else "")
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }
    }

    /** Google Street View at [p], looking toward [heading] (or Google's default view). Needs the Street View Static API. */
    suspend fun streetView(key: String, p: GeoPoint, heading: Int?, label: String): Shot? {
        val meta = Net.request(
            "GET",
            "https://maps.googleapis.com/maps/api/streetview/metadata?location=${p.lat},${p.lng}&radius=80&source=outdoor&key=" + enc(key),
            timeoutMs = 15_000,
        )
        val status = runCatching { JSONObject(meta.text()).optString("status") }.getOrDefault("")
        if (status != "OK") return null
        val url = "https://maps.googleapis.com/maps/api/streetview?size=640x400&location=${p.lat},${p.lng}&radius=80&source=outdoor&fov=90" +
            (heading?.let { "&heading=$it" } ?: "") + "&key=" + enc(key)
        val r = Net.request("GET", url, timeoutMs = 20_000, maxBytes = 3_000_000)
        if (r.code !in 200..299) return null
        val bmp = BitmapFactory.decodeByteArray(r.body, 0, r.body.size) ?: return null
        return Shot(save(bmp, "street-" + newId().take(6) + ".jpg"), "$label: Street View" + (heading?.let { " facing ${it}°" } ?: ""))
    }

    /** The place's own photos from Google Places (needs the Places API (New)). */
    suspend fun placePhotos(key: String, placeId: String, count: Int): List<Shot> {
        val r = Net.request(
            "GET", "https://places.googleapis.com/v1/places/" + enc(placeId),
            mapOf("X-Goog-Api-Key" to key, "X-Goog-FieldMask" to "photos,displayName"), timeoutMs = 15_000,
        )
        val o = runCatching { JSONObject(r.text()) }.getOrNull() ?: return emptyList()
        val name = o.optJSONObject("displayName")?.optString("text").orEmpty()
        val photos = o.optJSONArray("photos") ?: return emptyList()
        val refs = (0 until minOf(count, photos.length())).mapNotNull { photos.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotBlank() } }
        return coroutineScope {
            refs.mapIndexed { i, ref ->
                async(Dispatchers.IO) {
                    runCatching {
                        val img = Net.request("GET", "https://places.googleapis.com/v1/$ref/media?maxWidthPx=800&key=" + enc(key), timeoutMs = 20_000, maxBytes = 5_000_000)
                        var res = img
                        var hops = 0
                        while (Net.isRedirect(res.code) && hops++ < 3) {
                            val loc = res.header("location") ?: break
                            res = Net.request("GET", loc, timeoutMs = 20_000, maxBytes = 5_000_000)
                        }
                        if (res.code !in 200..299) return@runCatching null
                        val bmp = BitmapFactory.decodeByteArray(res.body, 0, res.body.size) ?: return@runCatching null
                        Shot(save(scaled(bmp, 800), "place-" + newId().take(6) + ".jpg"), "Photo ${i + 1} of ${name.ifBlank { "the place" }} (Google)")
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun save(bmp: Bitmap, name: String): Attachment {
        dir.mkdirs()
        val f = File(dir, name)
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        return Attachment(
            id = newId(),
            uri = Uri.fromFile(f).toString(),
            name = name,
            mime = "image/jpeg",
            sizeBytes = f.length(),
            kind = AttachmentKind.IMAGE,
        )
    }

    private fun scaled(b: Bitmap, maxEdge: Int): Bitmap {
        val longest = maxOf(b.width, b.height)
        if (longest <= maxEdge) return b
        val s = maxEdge.toFloat() / longest
        val out = Bitmap.createScaledBitmap(b, (b.width * s).toInt().coerceAtLeast(1), (b.height * s).toInt().coerceAtLeast(1), true)
        if (out != b) b.recycle()
        return out
    }

    private fun niceLength(m: Double): Double {
        val steps = listOf(1.0, 2.0, 5.0, 10.0, 20.0, 25.0, 50.0, 100.0, 200.0, 250.0, 500.0, 1000.0, 2000.0, 5000.0, 10_000.0, 20_000.0, 50_000.0)
        return steps.lastOrNull { it <= m } ?: steps.first()
    }

    private fun fmtM(m: Double): String = if (m >= 1000) String.format(Locale.US, "%.1f km", m / 1000) else "${m.roundToInt()} m"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
