package android.app

import android.content.Context
import android.content.Intent

class PendingIntent(val intent: Intent) {
    companion object {
        const val FLAG_MUTABLE = 1
        const val FLAG_UPDATE_CURRENT = 2
        fun getBroadcast(c: Context, id: Int, i: Intent, flags: Int): PendingIntent = PendingIntent(i)
    }
}
