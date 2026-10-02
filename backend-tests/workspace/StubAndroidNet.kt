// Android stand-ins so WorkspaceFs.kt compiles and runs on a computer. The real classes only exist on the phone.
package android.net

class Uri private constructor(private val s: String) {
    val authority: String?
        get() = s.substringAfter("://", "").substringBefore('/').ifEmpty { null }
    override fun toString(): String = s
    companion object {
        fun parse(s: String): Uri = Uri(s)
    }
}
