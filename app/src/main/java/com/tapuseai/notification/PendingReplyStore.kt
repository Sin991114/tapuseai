package com.tapuseai.notification

import android.app.PendingIntent
import android.app.RemoteInput

/**
 * Thread-safe bounded TTL store holding pending L0 RemoteInput replies waiting for
 * Tier B 1-Tap human confirmation in the notification shade.
 *
 * Uses atomic one-shot [consume] so tapping "1-Tap Send" twice can never send duplicate replies.
 */
object PendingReplyStore {

    data class PendingReply(
        val triageId: String,
        val notificationId: Int,
        val appLabel: String,
        val senderDisplay: String,
        val suggestedReply: String,
        val actionIntent: PendingIntent?,
        val remoteInput: RemoteInput?,
        val createdAtMs: Long = System.currentTimeMillis(),
        val sourceKey: String = ""
    ) {
        val canDirectSend: Boolean get() = actionIntent != null && remoteInput != null
    }

    private const val MAX_ENTRIES = 32
    private const val TTL_MS = 30 * 60_000L // 30 minutes

    private val entries = LinkedHashMap<String, PendingReply>()

    @Synchronized
    fun put(entry: PendingReply, nowMs: Long = System.currentTimeMillis()) {
        pruneLocked(nowMs)
        entries[entry.triageId] = entry
        while (entries.size > MAX_ENTRIES) {
            val oldest = entries.keys.firstOrNull() ?: break
            entries.remove(oldest)
        }
    }

    @Synchronized
    fun peek(triageId: String, nowMs: Long = System.currentTimeMillis()): PendingReply? {
        pruneLocked(nowMs)
        return entries[triageId]
    }

    /**
     * Atomically removes and returns the pending reply for [triageId], ensuring one-shot send semantics.
     */
    @Synchronized
    fun consume(triageId: String, nowMs: Long = System.currentTimeMillis()): PendingReply? {
        pruneLocked(nowMs)
        return entries.remove(triageId)
    }

    /**
     * Removes and returns all unconsumed pending replies tied to an original StatusBarNotification [sourceKey]
     * (used when the user reads or dismisses the original WhatsApp/Slack/Gmail notification).
     */
    @Synchronized
    fun removeBySourceKey(sourceKey: String, nowMs: Long = System.currentTimeMillis()): List<PendingReply> {
        pruneLocked(nowMs)
        if (sourceKey.isBlank()) return emptyList()
        val removed = mutableListOf<PendingReply>()
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val item = it.next()
            if (item.value.sourceKey == sourceKey) {
                removed.add(item.value)
                it.remove()
            }
        }
        return removed
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    private fun pruneLocked(nowMs: Long) {
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val item = it.next()
            if ((nowMs - item.value.createdAtMs) >= TTL_MS) {
                it.remove()
            }
        }
    }
}
