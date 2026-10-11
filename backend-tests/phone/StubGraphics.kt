// Just enough of android.graphics for ShotGrid to compile here; the drawing itself only runs on the phone.
package android.graphics

class Bitmap {
    enum class Config { ARGB_8888 }
    enum class CompressFormat { JPEG }
    val width: Int = 0
    val height: Int = 0
    fun copy(config: Config, mutable: Boolean): Bitmap = this
    fun recycle() {}
    fun compress(format: CompressFormat, quality: Int, out: java.io.OutputStream): Boolean = false
}

object BitmapFactory {
    fun decodeByteArray(data: ByteArray, offset: Int, length: Int): Bitmap? = null
}

class Canvas(val bitmap: Bitmap) {
    fun drawLine(x1: Float, y1: Float, x2: Float, y2: Float, paint: Paint) {}
    fun drawText(text: String, x: Float, y: Float, paint: Paint) {}
}

object Color {
    const val WHITE = -1
    const val BLACK = -16777216
    fun argb(a: Int, r: Int, g: Int, b: Int): Int = (a shl 24) or (r shl 16) or (g shl 8) or b
}

class Paint(flags: Int = 0) {
    enum class Style { STROKE, FILL }
    var color = 0
    var strokeWidth = 0f
    var textSize = 0f
    var isFakeBoldText = false
    var style = Style.FILL
    companion object { const val ANTI_ALIAS_FLAG = 1 }
}
