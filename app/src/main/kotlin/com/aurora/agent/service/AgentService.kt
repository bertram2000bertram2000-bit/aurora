package com.aurora.agent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.aurora.agent.MainActivity
import com.aurora.agent.R

/**
 * Keeps the process alive while the agent runs, so a long task finishes even with the screen off.
 * Started when a run begins and stopped when it ends. Uses the specialUse type, which has no
 * time cap (unlike dataSync on Android 15+).
 */
class AgentService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "Working…"
        val notification = buildProgress(this, text)
        // Android requires startForeground after every startForegroundService, even if the run
        // already ended; otherwise it kills the app. So go foreground first, then honour a pending stop.
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(PROGRESS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(PROGRESS_ID, notification)
        }
        foregroundStarted = true
        holdCpu(this)
        if (pendingStop) {
            pendingStop = false
            foregroundStarted = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        foregroundStarted = false
        releaseCpu()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_TEXT = "text"
        private const val CHANNEL_PROGRESS = "agent_progress"
        private const val CHANNEL_APPROVAL = "agent_approval"
        private const val PROGRESS_ID = 1
        private const val APPROVAL_ID = 2

        /** Set by MainActivity; approval alerts are only posted while the app isn't on screen. */
        @Volatile var appVisible: Boolean = false

        @Volatile private var foregroundStarted = false
        @Volatile private var pendingStop = false

        /**
         * Keeps the CPU awake, but only while the agent or a background job is working and never
         * longer than [CPU_HOLD_MS] (Android also frees it if Aurora's process dies). This replaces the permanent wake
         * lock the Termux setup used to take, which kept the phone from ever sleeping.
         */
        private var cpuLock: PowerManager.WakeLock? = null

        @Synchronized
        private fun holdCpu(context: Context) {
            runCatching {
                val lock = cpuLock ?: context.getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Aurora:agent")
                    ?.also { it.setReferenceCounted(false); cpuLock = it }
                lock?.acquire(CPU_HOLD_MS)
            }
        }

        @Synchronized
        private fun releaseCpu() {
            runCatching { cpuLock?.takeIf { it.isHeld }?.release() }
        }

        private const val CPU_HOLD_MS = 6 * 60 * 60 * 1000L

        fun start(context: Context, text: String) {
            ensureChannels(context)
            val intent = Intent(context, AgentService::class.java).putExtra(EXTRA_TEXT, text)
            pendingStop = false
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                // Not allowed from the background on this device state; the run continues without it.
            }
        }

        fun update(context: Context, text: String) {
            ensureChannels(context)
            runCatching { manager(context).notify(PROGRESS_ID, buildProgress(context, text)) }
            if (foregroundStarted) holdCpu(context)
        }

        fun stop(context: Context) {
            releaseCpu()
            if (foregroundStarted) {
                foregroundStarted = false
                context.stopService(Intent(context, AgentService::class.java))
            } else {
                // The service hasn't reached onStartCommand yet; it will stop itself right after.
                pendingStop = true
            }
            runCatching { manager(context).cancel(PROGRESS_ID) }
            cancelApproval(context)
        }

        /**
         * Tells the user something is waiting for them while the app is not on screen. With [chatId] and [toolId] the notification
         * is an approval request for that tool call and carries Deny and Accept buttons (Accept asks for the phone to be unlocked
         * first); without them it is a plain "tap to answer" alert, as for a question from the agent.
         */
        fun notifyApproval(context: Context, what: String, chatId: String? = null, toolId: String? = null, preview: List<String> = emptyList()) {
            if (appVisible) return
            ensureChannels(context)
            val actionable = chatId != null && toolId != null
            val b = Notification.Builder(context, CHANNEL_APPROVAL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle("Aurora needs your approval")
                .setContentText(ApprovalNotice.headline(what))
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_REMINDER)
                // What a command says can be private: the lock screen shows only the title, with no buttons.
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(
                    Notification.Builder(context, CHANNEL_APPROVAL)
                        .setSmallIcon(R.drawable.ic_launcher_monochrome)
                        .setContentTitle("Aurora needs your approval")
                        .build(),
                )
            if (chatId != null && toolId != null) {
                b.setStyle(Notification.BigTextStyle().bigText(ApprovalNotice.detail(what, preview)))
                b.addAction(decisionAction(context, chatId, toolId, approve = false))
                b.addAction(decisionAction(context, chatId, toolId, approve = true))
            }
            val id = if (actionable) ApprovalNotice.notificationId(chatId!!, toolId!!) else APPROVAL_ID
            runCatching { manager(context).notify(id, b.build()) }
        }

        private fun decisionAction(context: Context, chatId: String, toolId: String, approve: Boolean): Notification.Action {
            val intent = Intent(ApprovalNotice.ACTION)
                .setClass(context, ApprovalActionReceiver::class.java)
                // The address only makes the two buttons different PendingIntents; the receiver reads the extras.
                .setData(Uri.parse(ApprovalNotice.addressFor(chatId, toolId, approve)))
                .putExtra(ApprovalNotice.EXTRA_CHAT, chatId)
                .putExtra(ApprovalNotice.EXTRA_TOOL, toolId)
                .putExtra(ApprovalNotice.EXTRA_APPROVE, approve)
            val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_launcher_monochrome), if (approve) "Accept" else "Deny", pending)
                .setAuthenticationRequired(approve)
                .build()
        }

        /** Removes every approval and question alert. */
        fun cancelApproval(context: Context) {
            runCatching {
                val m = manager(context)
                m.cancel(APPROVAL_ID)
                m.activeNotifications.filter { ApprovalNotice.isApprovalId(it.id) }.forEach { m.cancel(it.id) }
            }
        }

        /** Removes the alert of one approval request, leaving the others. */
        fun cancelApproval(context: Context, chatId: String, toolId: String) {
            runCatching { manager(context).cancel(ApprovalNotice.notificationId(chatId, toolId)) }
        }

        /** Removes the "tap to answer" alert of an agent question. */
        fun cancelQuestion(context: Context) {
            runCatching { manager(context).cancel(APPROVAL_ID) }
        }

        private fun buildProgress(context: Context, text: String): Notification =
            Notification.Builder(context, CHANNEL_PROGRESS)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle("Aurora is working")
                .setContentText(text)
                .setContentIntent(openApp(context))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .build()

        private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        private fun manager(context: Context): NotificationManager =
            context.getSystemService(NotificationManager::class.java)
                ?: throw IllegalStateException("Notification service unavailable")

        private fun ensureChannels(context: Context) {
            val m = manager(context)
            if (m.getNotificationChannel(CHANNEL_PROGRESS) == null) {
                m.createNotificationChannel(
                    NotificationChannel(CHANNEL_PROGRESS, "Agent progress", NotificationManager.IMPORTANCE_LOW),
                )
            }
            if (m.getNotificationChannel(CHANNEL_APPROVAL) == null) {
                m.createNotificationChannel(
                    NotificationChannel(CHANNEL_APPROVAL, "Approval requests", NotificationManager.IMPORTANCE_HIGH),
                )
            }
        }
    }
}
