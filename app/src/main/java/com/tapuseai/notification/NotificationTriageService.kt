package com.tapuseai.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationCompat
import com.tapuseai.data.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * L0 Zero-UI Message Assistant powered by Android [NotificationListenerService] + [RemoteInput].
 *
 * Monitors WhatsApp, Slack, and Gmail notifications in the background with ZERO screenshots:
 * 1. Filters noise, duplicates, banking/sensitive packages, and OTP messages at 0 tokens.
 * 2. Sends OTP-redacted text to a Quarantined Reader LLM (0 tools, anti-IPI delimiters).
 * 3. Extracts any live Direct Reply [RemoteInput] action and posts a Tier B notification card
 *    with a 1-Tap "Send Reply" button (never sends without explicit user approval).
 */
class NotificationTriageService : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val triageClient = LlmTriageClient()
    private val dedup = NotificationTriageEngine.DedupWindow()
    private val activeSourceKeys = ConcurrentHashMap<String, Long>()
    private val postedCardsBySourceKey = ConcurrentHashMap<String, MutableSet<Int>>()

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        _isConnected.value = true
        Log.i(TAG, "L0 NotificationTriageService connected")
    }

    override fun onListenerDisconnected() {
        _isConnected.value = false
        Log.i(TAG, "L0 NotificationTriageService disconnected")
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        _isConnected.value = false
        activeSourceKeys.clear()
        postedCardsBySourceKey.clear()
        scope.cancel()
        super.onDestroy()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val key = sbn?.key ?: return
        activeSourceKeys.remove(key)
        val nm = getSystemService(NotificationManager::class.java)
        val stale = PendingReplyStore.removeBySourceKey(key)
        for (item in stale) {
            nm.cancel(item.notificationId)
        }
        postedCardsBySourceKey.remove(key)?.forEach { id ->
            nm.cancel(id)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return
        if (pkg !in NotificationTriageEngine.SUPPORTED_PACKAGES) return

        val settings = SettingsRepository(applicationContext).load()
        if (!NotificationTriageEngine.isPackageEnabledForTriage(pkg, settings)) return
        if (settings.activeApiKey().isBlank()) return

        val notif = sbn.notification ?: return
        val extras = notif.extras ?: return

        var title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val inboxLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
            .orEmpty()
        var text = bigText.ifBlank {
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        }.ifBlank {
            inboxLines.lastOrNull().orEmpty()
        }

        // Prefer the latest MessagingStyle message when WhatsApp/Slack bundles multiple unread lines,
        // and extract Android 9+ Person metadata to detect self-authored messages (prevents self-reply loops).
        var isFromSelf = false
        val selfPerson: Person? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelable(Notification.EXTRA_MESSAGING_PERSON, Person::class.java)
        } else {
            @Suppress("DEPRECATION")
            extras.getParcelable(Notification.EXTRA_MESSAGING_PERSON) as? Person
        }
        @Suppress("DEPRECATION")
        val selfDisplayName = selfPerson?.name?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_SELF_DISPLAY_NAME)?.toString()
        val selfKey = selfPerson?.key

        @Suppress("DEPRECATION")
        val rawMessages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        val latestMsgBundle = rawMessages?.lastOrNull() as? android.os.Bundle
        if (latestMsgBundle != null) {
            val latestText = latestMsgBundle.getCharSequence("text")?.toString().orEmpty()
            val senderPerson: Person? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                latestMsgBundle.getParcelable("sender_person", Person::class.java)
            } else {
                @Suppress("DEPRECATION")
                latestMsgBundle.getParcelable("sender_person") as? Person
            }
            val latestSender = senderPerson?.name?.toString()?.takeIf { it.isNotBlank() }
                ?: latestMsgBundle.getCharSequence("sender")?.toString().orEmpty()
            isFromSelf = NotificationTriageEngine.isMessagingSenderSelf(
                senderName = latestSender,
                senderKey = senderPerson?.key,
                selfName = selfDisplayName,
                selfKey = selfKey,
                hasSenderMetadata = senderPerson != null || latestSender.isNotBlank()
            )
            if (latestText.isNotBlank()) text = latestText
            if (latestSender.isNotBlank()) title = latestSender
        }
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
        val convTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString().orEmpty()
        val isOngoing = sbn.isOngoing || (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val isGroupSummary = (notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0

        val replyBinding = extractDirectReplyBinding(notif)
        val openContentIntent = notif.contentIntent

        val incoming = NotificationTriageEngine.IncomingNotification(
            key = sbn.key.orEmpty(),
            packageName = pkg,
            title = title,
            text = text,
            subText = subText,
            conversationTitle = convTitle,
            isOngoing = isOngoing,
            isGroupSummary = isGroupSummary,
            hasDirectReply = replyBinding != null,
            postedAtMs = sbn.postTime,
            isFromSelf = isFromSelf
        )

        val eligible = when (val filtered = NotificationTriageEngine.filterNotification(incoming, settings)) {
            is NotificationTriageEngine.FilterResult.Eligible -> filtered
            is NotificationTriageEngine.FilterResult.Skipped -> {
                Log.d(TAG, "L0 triage skipped ($pkg): ${filtered.reason}")
                return
            }
        }

        if (!dedup.shouldProcess(eligible.dedupSignature)) {
            return
        }

        val sourceKey = sbn.key.orEmpty()
        val postToken = System.nanoTime()
        if (sourceKey.isNotEmpty()) {
            if (activeSourceKeys.size > MAX_TRACKED_SOURCES) {
                activeSourceKeys.clear()
            }
            activeSourceKeys[sourceKey] = postToken
        }
        scope.launch {
            try {
                val decision = triageClient.triage(
                    eligible = eligible,
                    hasDirectReply = replyBinding != null,
                    settings = settings
                )
                if (!NotificationTriageEngine.shouldShowTriageCard(decision)) {
                    Log.d(TAG, "L0 triage classified IGNORE/LOW no-reply for ${eligible.appLabel}")
                    return@launch
                }
                if (sourceKey.isNotEmpty() && !isSourceStillActive(sourceKey, postToken)) {
                    Log.d(TAG, "Skipped stale L0 triage card for already-dismissed notification (${eligible.appLabel})")
                    return@launch
                }
                postApprovalNotification(eligible, decision, replyBinding, openContentIntent, sourceKey)
            } catch (t: Throwable) {
                Log.w(TAG, "L0 triage LLM error (${eligible.appLabel}): ${t.message}")
            }
        }
    }

    private fun isSourceStillActive(sourceKey: String, postToken: Long): Boolean {
        val trackedToken = activeSourceKeys[sourceKey] ?: return false
        if (trackedToken != postToken) return false
        return runCatching {
            val live = activeNotifications ?: return@runCatching true
            live.any { it.key == sourceKey }
        }.getOrDefault(true)
    }

    private data class DirectReplyBinding(
        val actionIntent: PendingIntent,
        val remoteInput: RemoteInput
    )

    private fun extractDirectReplyBinding(notification: Notification): DirectReplyBinding? {
        val standardActions = notification.actions.orEmpty().toList()
        val wearableActions = Notification.WearableExtender(notification).actions.orEmpty()
        val allActions = standardActions + wearableActions

        for (action in allActions) {
            val pi = action.actionIntent ?: continue
            val inputs = action.remoteInputs ?: continue
            val freeForm = inputs.firstOrNull { it.allowFreeFormInput } ?: inputs.firstOrNull() ?: continue
            return DirectReplyBinding(actionIntent = pi, remoteInput = freeForm)
        }
        return null
    }

    private fun postApprovalNotification(
        eligible: NotificationTriageEngine.FilterResult.Eligible,
        decision: NotificationTriageEngine.TriageDecision,
        replyBinding: DirectReplyBinding?,
        openContentIntent: PendingIntent?,
        sourceKey: String
    ) {
        ensureChannel()
        val triageId = UUID.randomUUID().toString()
        val notifId = nextNotifId.getAndIncrement()
        val draft = decision.cleanReply()
        val urgencyTag = decision.parsedUrgency().name

        if (!draft.isNullOrBlank()) {
            PendingReplyStore.put(
                PendingReplyStore.PendingReply(
                    triageId = triageId,
                    notificationId = notifId,
                    appLabel = eligible.appLabel,
                    senderDisplay = eligible.senderDisplay,
                    suggestedReply = draft,
                    actionIntent = replyBinding?.actionIntent,
                    remoteInput = replyBinding?.remoteInput,
                    sourceKey = sourceKey
                )
            )
        }

        val bigBody = buildString {
            if (decision.summary.isNotBlank()) {
                appendLine("Summary: ${decision.summary}")
            }
            if (!draft.isNullOrBlank()) {
                append("Draft Reply: \"$draft\"")
            } else {
                append("Message: ${eligible.sanitizedBody.take(180)}")
            }
        }.trim()

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("[${eligible.appLabel}] ${eligible.senderDisplay} · $urgencyTag")
            .setContentText(draft?.let { "Reply: $it" } ?: decision.summary.ifBlank { eligible.sanitizedBody.take(100) })
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigBody))
            .setPriority(
                if (decision.parsedUrgency() == NotificationTriageEngine.Urgency.HIGH) {
                    NotificationCompat.PRIORITY_HIGH
                } else {
                    NotificationCompat.PRIORITY_DEFAULT
                }
            )
            .setAutoCancel(true)

        if (openContentIntent != null) {
            builder.setContentIntent(openContentIntent)
        }

        if (!draft.isNullOrBlank() && replyBinding != null) {
            val approveIntent = PendingIntent.getBroadcast(
                this,
                notifId * 10 + 1,
                Intent(this, TriageReplyActionReceiver::class.java).apply {
                    action = TriageReplyActionReceiver.ACTION_APPROVE_SEND
                    putExtra(TriageReplyActionReceiver.EXTRA_TRIAGE_ID, triageId)
                    putExtra(TriageReplyActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(android.R.drawable.ic_menu_send, "1-Tap Send", approveIntent)
        }

        if (!draft.isNullOrBlank()) {
            val copyIntent = PendingIntent.getBroadcast(
                this,
                notifId * 10 + 2,
                Intent(this, TriageReplyActionReceiver::class.java).apply {
                    action = TriageReplyActionReceiver.ACTION_COPY_DRAFT
                    putExtra(TriageReplyActionReceiver.EXTRA_TRIAGE_ID, triageId)
                    putExtra(TriageReplyActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
                    putExtra(TriageReplyActionReceiver.EXTRA_DRAFT_TEXT, draft)
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(android.R.drawable.ic_menu_edit, "Copy Draft", copyIntent)
        }

        val dismissIntent = PendingIntent.getBroadcast(
            this,
            notifId * 10 + 3,
            Intent(this, TriageReplyActionReceiver::class.java).apply {
                action = TriageReplyActionReceiver.ACTION_DISMISS
                putExtra(TriageReplyActionReceiver.EXTRA_TRIAGE_ID, triageId)
                putExtra(TriageReplyActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dismiss", dismissIntent)

        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(notifId, builder.build())
        if (sourceKey.isNotEmpty()) {
            if (postedCardsBySourceKey.size > MAX_TRACKED_SOURCES) {
                postedCardsBySourceKey.clear()
            }
            postedCardsBySourceKey.computeIfAbsent(sourceKey) { ConcurrentHashMap.newKeySet() }.add(notifId)
        }
        Log.i(TAG, "Posted L0 1-Tap triage card (${eligible.appLabel}, urgency=$urgencyTag, directReply=${replyBinding != null})")
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "TapUseAI Message Triage",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Zero-screenshot WhatsApp, Slack, and Gmail triage summaries with 1-Tap confirmation replies."
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "TapUseAI-Triage"
        const val CHANNEL_ID = "tapuseai_triage"
        private const val MAX_TRACKED_SOURCES = 128
        private val nextNotifId = AtomicInteger(5100)

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        /**
         * Checks Android's enabled_notification_listeners setting for this service without
         * requiring the listener to have already received an event.
         */
        fun isNotificationAccessGranted(context: Context): Boolean {
            if (_isConnected.value) return true
            val flat = runCatching {
                Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            }.getOrNull().orEmpty()
            val cn = ComponentName(context, NotificationTriageService::class.java).flattenToString()
            val shortCn = ComponentName(context, NotificationTriageService::class.java).flattenToShortString()
            return flat.contains(cn) || flat.contains(shortCn)
        }
    }
}
