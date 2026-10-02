package com.aurora.agent.ui.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.LruCache
import com.aurora.agent.connectors.Net
import com.aurora.agent.model.GeoMap
import com.aurora.agent.model.GeoPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.tan

/**
 * Draws a location result as a picture: dark map tiles with the route, the places and you on top.
 * Done natively instead of in a WebView, so the route always shows: even when no tile loads, the
 * route and pins are drawn on the dark background. Tiles are cached on disk.
 */
object MapRenderer {
    /** Tiles are fetched at 2x (512 px), so the world is 512 * 2^z pixels wide at zoom z. */
    private const val TILE = 512
    private const val MAX_ZOOM = 17

    private val memory = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun cached(key: String): Bitmap? = memory.get(key)

    suspend fun render(map: GeoMap, width: Int, height: Int, density: Float, cacheDir: File): Bitmap {
        val key = "${map.toJson().hashCode()}:${width}x$height"
        memory.get(key)?.let { return it }
        val w = width.coerceIn(64, 2048)
        val h = height.coerceIn(64, 2048)

        val points = buildList {
            addAll(map.route)
            map.places.forEach { add(it.point) }
            map.destination?.let { add(it.point) }
            map.me?.let { add(it) }
        }
        val pad = 44f * density
        val zoom: Int
        val cx: Double
        val cy: Double
        if (points.isEmpty()) {
            zoom = 2
            cx = worldX(0.0, zoom)
            cy = worldY(20.0, zoom)
        } else {
            val minLat = points.minOf { it.lat }
            val maxLat = points.maxOf { it.lat }
            val minLng = points.minOf { it.lng }
            val maxLng = points.maxOf { it.lng }
            var z = if (points.size == 1 || (maxLat - minLat < 1e-5 && maxLng - minLng < 1e-5)) 16 else MAX_ZOOM
            while (z > 2) {
                val spanX = worldX(maxLng, z) - worldX(minLng, z)
                val spanY = worldY(minLat, z) - worldY(maxLat, z)
                if (spanX <= w - 2 * pad && spanY <= h - 2 * pad) break
                z--
            }
            zoom = z
            cx = (worldX(minLng, zoom) + worldX(maxLng, zoom)) / 2
            cy = (worldY(minLat, zoom) + worldY(maxLat, zoom)) / 2
        }
        val left = cx - w / 2.0
        val top = cy - h / 2.0

        val tiles = fetchTiles(zoom, left, top, w, h, File(cacheDir, "maptiles"))
        val bmp = withContext(Dispatchers.Default) { draw(map, zoom, left, top, w, h, density, tiles) }
        memory.put(key, bmp)
        return bmp
    }

    private fun worldX(lng: Double, z: Int) = (lng + 180.0) / 360.0 * TILE * 2.0.pow(z)

    private fun worldY(lat: Double, z: Int): Double {
        val r = Math.toRadians(lat.coerceIn(-85.0, 85.0))
        return (1.0 - ln(tan(r) + 1.0 / cos(r)) / PI) / 2.0 * TILE * 2.0.pow(z)
    }

    /** A loaded tile and whether it's from the fallback (light) style that needs darkening. */
    private class Tile(val x: Int, val y: Int, val bitmap: Bitmap?, val light: Boolean)

    private suspend fun fetchTiles(z: Int, left: Double, top: Double, w: Int, h: Int, dir: File): List<Tile> {
        val n = 2.0.pow(z).toInt()
        val tx0 = floor(left / TILE).toInt()
        val ty0 = floor(top / TILE).toInt()
        val tx1 = floor((left + w) / TILE).toInt()
        val ty1 = floor((top + h) / TILE).toInt()
        val coords = (ty0..ty1).flatMap { ty -> (tx0..tx1).map { tx -> tx to ty } }
        dir.mkdirs()
        return coroutineScope {
            coords.map { (tx, ty) ->
                async(Dispatchers.IO) {
                    if (ty < 0 || ty >= n) return@async Tile(tx, ty, null, false)
                    val x = Math.floorMod(tx, n)
                    val dark = File(dir, "c_${z}_${x}_$ty.png")
                    val light = File(dir, "o_${z}_${x}_$ty.png")
                    decode(dark)?.let { return@async Tile(tx, ty, it, false) }
                    decode(light)?.let { return@async Tile(tx, ty, it, true) }
                    val sub = "abcd"[Math.floorMod(x + ty, 4)]
                    val carto = "https://$sub.basemaps.cartocdn.com/dark_all/$z/$x/$ty@2x.png"
                    com.aurora.agent.service.MapTiles.keyed(carto)?.let { k -> download(k, dark)?.let { return@async Tile(tx, ty, it, false) } }
                    download(carto, dark)?.let { return@async Tile(tx, ty, it, false) }
                    // CARTO unreachable: OpenStreetMap's own tiles, darkened when drawn.
                    download("https://tile.openstreetmap.org/$z/$x/$ty.png", light)?.let { return@async Tile(tx, ty, it, true) }
                    Tile(tx, ty, null, false)
                }
            }.awaitAll()
        }
    }

    private fun decode(f: File): Bitmap? = if (f.isFile && f.length() > 0) runCatching { BitmapFactory.decodeFile(f.path) }.getOrNull() else null

    private suspend fun download(url: String, to: File): Bitmap? = runCatching {
        val r = Net.request("GET", url, mapOf("Accept" to "image/png,image/*"), timeoutMs = 15_000, maxBytes = 1_500_000)
        if (r.code !in 200..299 || r.body.isEmpty()) return@runCatching null
        val b = BitmapFactory.decodeByteArray(r.body, 0, r.body.size) ?: return@runCatching null
        runCatching { to.writeBytes(r.body) }
        b
    }.getOrNull()

    private fun draw(map: GeoMap, z: Int, left: Double, top: Double, w: Int, h: Int, d: Float, tiles: List<Tile>): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(android.graphics.Color.rgb(11, 7, 24))

        val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
        // Inverts the light OSM style and tints it toward the app's purple night look.
        val darken = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            val invert = ColorMatrix(floatArrayOf(-1f, 0f, 0f, 0f, 255f, 0f, -1f, 0f, 0f, 255f, 0f, 0f, -1f, 0f, 255f, 0f, 0f, 0f, 1f, 0f))
            val dim = ColorMatrix().apply { setScale(0.62f, 0.58f, 0.72f, 1f) }
            invert.postConcat(dim)
            colorFilter = ColorMatrixColorFilter(invert)
        }
        tiles.forEach { t ->
            val b = t.bitmap ?: return@forEach
            val dx = (t.x * TILE - left).toFloat()
            val dy = (t.y * TILE - top).toFloat()
            c.drawBitmap(b, null, RectF(dx, dy, dx + TILE, dy + TILE), if (t.light) darken else tilePaint)
            b.recycle()
        }

        fun px(p: GeoPoint): Pair<Float, Float> = (worldX(p.lng, z) - left).toFloat() to (worldY(p.lat, z) - top).toFloat()

        // Route: dark halo, bright line, fine dashes on top.
        if (map.route.size >= 2) {
            val path = Path()
            map.route.forEachIndexed { i, p ->
                val (x, y) = px(p)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            val stroke = { width: Float, color: Int -> Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = width; this.color = color
                strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
            } }
            c.drawPath(path, stroke(10f * d, android.graphics.Color.argb(110, 0, 0, 0)))
            c.drawPath(path, stroke(5.5f * d, android.graphics.Color.rgb(255, 61, 154)))
            c.drawPath(path, stroke(1.6f * d, android.graphics.Color.argb(200, 255, 209, 230)).apply {
                pathEffect = android.graphics.DashPathEffect(floatArrayOf(2f * d, 9f * d), 0f)
            })
        }

        val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2.2f * d }
        val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE; textSize = 12f * d; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER
        }
        map.places.forEachIndexed { i, p ->
            val (x, y) = px(p.point)
            val r = 12f * d
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(x - r, y - r, x + r, y + r, android.graphics.Color.rgb(255, 61, 154), android.graphics.Color.rgb(139, 92, 255), Shader.TileMode.CLAMP)
            }
            c.drawCircle(x, y + 1.5f * d, r, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.argb(120, 0, 0, 0) })
            c.drawCircle(x, y, r, fill)
            c.drawCircle(x, y, r, white)
            c.drawText("${i + 1}", x, y + 4.3f * d, label)
        }

        map.destination?.let { dest ->
            val (x, y) = px(dest.point)
            val r = 13f * d
            // A teardrop pin whose tip is exactly on the destination.
            val pin = Path().apply {
                moveTo(x, y)
                cubicTo(x - r * 0.4f, y - r * 0.9f, x - r, y - r * 1.25f, x - r, y - r * 1.9f)
                arcTo(RectF(x - r, y - r * 2.9f, x + r, y - r * 0.9f), 180f, 180f, false)
                cubicTo(x + r, y - r * 1.25f, x + r * 0.4f, y - r * 0.9f, x, y)
                close()
            }
            c.drawPath(pin, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.argb(110, 0, 0, 0); maskFilter = null })
            c.drawPath(pin, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(x - r, y - 3 * r, x + r, y, android.graphics.Color.rgb(255, 163, 107), android.graphics.Color.rgb(255, 61, 154), Shader.TileMode.CLAMP)
            })
            c.drawPath(pin, white)
            c.drawCircle(x, y - r * 1.9f, r * 0.38f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE })
        }

        map.me?.let { me ->
            val (x, y) = px(me)
            map.accuracyM?.let { acc ->
                val mPerPx = cos(Math.toRadians(me.lat)) * 2 * PI * 6_378_137.0 / (TILE * 2.0.pow(z))
                val rr = (acc / mPerPx).toFloat()
                if (rr > 10f * d && rr < max(w, h)) {
                    c.drawCircle(x, y, rr, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.argb(38, 34, 211, 238) })
                    c.drawCircle(x, y, rr, Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * d; color = android.graphics.Color.argb(150, 34, 211, 238) })
                }
            }
            c.drawCircle(x, y, 14f * d, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.argb(70, 34, 211, 238) })
            c.drawCircle(x, y, 7.5f * d, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.rgb(34, 211, 238) })
            c.drawCircle(x, y, 7.5f * d, white)
        }

        // Attribution, required by the tile providers.
        val credit = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.argb(170, 185, 173, 214); textSize = 9f * d; textAlign = Paint.Align.RIGHT }
        val text = if (tiles.any { it.light }) "© OpenStreetMap" else "© OpenStreetMap © CARTO"
        val tw = credit.measureText(text)
        c.drawRect(w - tw - 10f * d, h - 15f * d, w.toFloat(), h.toFloat(), Paint().apply { color = android.graphics.Color.argb(150, 7, 4, 15) })
        c.drawText(text, w - 5f * d, h - 4f * d, credit)
        if (tiles.all { it.bitmap == null }) {
            val note = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.argb(160, 185, 173, 214); textSize = 10f * d }
            c.drawText("Map tiles couldn't load (offline?)", 8f * d, h - 4f * d, note)
        }
        return out
    }

    @Suppress("unused")
    private fun clampZoom(z: Int) = min(max(z, 2), MAX_ZOOM)
}
