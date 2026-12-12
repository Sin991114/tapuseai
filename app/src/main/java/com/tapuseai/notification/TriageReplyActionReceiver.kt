package com.tapuseai.notification

import android.app.NotificationManager
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat

/**
 * Non-exported BroadcastReceiver that executes Tier B 1-Tap user-approved replies
 * directly via Android RemoteInput (0 UI, 0 screenshots, 0 foreground hijack).
 */
class TriageReplyActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val triageId = intent.getStringExtra(EXTRA_TRIAGE_ID).orEmpty()
        val notifId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
        if (triageId.isEmpty()) return

        val nm = context.getSystemService(NotificationManager::class.java)

        when (action) {
            ACTION_APPROVE_SEND -> {
                val pending = PendingReplyStore.consume(triageId)
                if (pending == null) {
                    if (notifId > 0) nm.cancel(notifId)
                    return
                }
                if (!pending.canDirectSend) {
                    copyDraftToClipboard(context, pending.suggestedReply)
                    if (notifId > 0) nm.cancel(notifId)
                    Toast.makeText(context, "Reply copied to clipboard", Toast.LENGTH_SHORT).show()
                    return
                }

                val sent = runCatching {
                    val fillInIntent = Intent()
                    val results = Bundle().apply {
                        putCharSequence(pending.remoteInput!!.resultKey, pending.suggestedReply)
                    }
                    RemoteInput.addResultsToIntent(arrayOf(pending.remoteInput!!), fillInIntent, results)
                    RemoteInput.setResultsSource(fillInIntent, RemoteInput.SOURCE_FREE_FORM_INPUT)
                    pending.actionIntent!!.send(context, 0, fillInIntent)
                    true
                }.onFailure { err ->
                    Log.w(TAG, "RemoteInput send failed for ${pending.appLabel}: ${err.message}")
                }.getOrDefault(false)

                if (sent) {
                    Log.i(TAG, "1-Tap RemoteInput reply sent via ${pending.appLabel} to ${pending.senderDisplay}")
                    val confirmedNotif = NotificationCompat.Builder(context, NotificationTriageService.CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.ic_menu_send)
                        .setContentTitle("Sent via ${pending.appLabel}")
                        .setContentText("To ${pending.senderDisplay}: ${pending.suggestedReply}")
                        .setAutoCancel(true)
                        .setTimeoutAfter(6_000L)
                        .build()
                    nm.notify(pending.notificationId, confirmedNotif)
                } else {
                    copyDraftToClipboard(context, pending.suggestedReply)
                    if (notifId > 0) nm.cancel(notifId)
                    Toast.makeText(
                        context,
                        "Could not send directly (original notification expired); draft copied.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }

            ACTION_COPY_DRAFT -> {
                val pending = PendingReplyStore.consume(triageId)
                val draft = pending?.suggestedReply ?: intent.getStringExtra(EXTRA_DRAFT_TEXT).orEmpty()
                if (draft.isNotBlank()) {
                    copyDraftToClipboard(context, draft)
                    Toast.makeText(context, "Draft copied to clipboard", Toast.LENGTH_SHORT).show()
                }
                if (notifId > 0) nm.cancel(notifId)
            }

            ACTION_DISMISS -> {
                PendingReplyStore.consume(triageId)
                if (notifId > 0) nm.cancel(notifId)
            }
        }
    }

    private fun copyDraftToClipboard(context: Context, text: String) {
        runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("TapUseAI Draft Reply", text))
        }
    }

    companion object {
        private const val TAG = "TapUseAI-Triage"
        const val ACTION_APPROVE_SEND = "com.tapuseai.triage.APPROVE_SEND"
        const val ACTION_COPY_DRAFT = "com.tapuseai.triage.COPY_DRAFT"
        const val ACTION_DISMISS = "com.tapuseai.triage.DISMISS"
        const val EXTRA_TRIAGE_ID = "extra_triage_id"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
        const val EXTRA_DRAFT_TEXT = "extra_draft_text"
    }
}
