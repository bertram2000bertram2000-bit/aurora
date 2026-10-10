package com.aurora.agent.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.aurora.agent.data.AppGraph

/**
 * The Accept and Deny buttons of the approval notification. It only answers a request that is still waiting in this process:
 * if the app was closed in the meantime nothing is waiting any more, and the notification is simply removed.
 */
class ApprovalActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ApprovalNotice.ACTION) return
        val chat = intent.getStringExtra(ApprovalNotice.EXTRA_CHAT) ?: return
        val tool = intent.getStringExtra(ApprovalNotice.EXTRA_TOOL) ?: return
        val approve = intent.getBooleanExtra(ApprovalNotice.EXTRA_APPROVE, false)
        val session = AppGraph.sessionsOrNull()?.session(chat)
        if (session != null) session.decide(tool, approve) else AgentService.cancelApproval(context, chat, tool)
    }
}
