// Just enough of Android and org.json for the safety code to compile and run on a computer.
// The real classes only exist on the phone; nothing here changes what the safety code does.

package android.content

abstract class Context {
    open val applicationContext: Context get() = this
}

class StubContext : Context()
