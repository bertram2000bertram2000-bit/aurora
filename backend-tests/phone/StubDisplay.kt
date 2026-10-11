// Display classes, only so AndroidPhoneBackend.defaultScreen compiles here; on a computer it falls back to the fixed default.
package android.hardware.display

class DisplayManager {
    fun getDisplay(id: Int): android.view.Display = android.view.Display()
}
