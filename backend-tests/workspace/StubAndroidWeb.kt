package android.webkit

class MimeTypeMap private constructor() {
    private val types = mapOf("txt" to "text/plain", "kt" to "text/x-kotlin", "json" to "application/json", "png" to "image/png", "md" to "text/markdown", "html" to "text/html")
    fun getMimeTypeFromExtension(ext: String): String? = types[ext]
    companion object {
        private val one = MimeTypeMap()
        fun getSingleton(): MimeTypeMap = one
    }
}
