package android.net

class Uri private constructor(private val text: String) {
    override fun toString(): String = text
    companion object { fun fromFile(file: java.io.File): Uri = Uri("file://" + file.path) }
}
