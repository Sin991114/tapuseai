package com.tapuseai.data

import android.content.Context
import com.tapuseai.brain.StepRecord
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
enum class TaskRunStatus {
    RUNNING,
    COMPLETED,
    STOPPED,
    ERROR
}

@Serializable
data class SessionTurn(
    val turnIndex: Int,
    val prompt: String,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
    val summary: String? = null,
    val errorMessage: String? = null
)

@Serializable
data class TaskRunRecord(
    val id: String,
    val goal: String,
    val status: TaskRunStatus,
    val startedAtMs: Long,
    val updatedAtMs: Long = startedAtMs,
    val finishedAtMs: Long? = null,
    val providerLabel: String = "",
    val isStealthMode: Boolean = true,
    val isLandscapeSession: Boolean = false,
    val lastActivePackage: String? = null,
    val finalSummary: String? = null,
    val errorMessage: String? = null,
    val turns: List<SessionTurn> = emptyList(),
    val scratchpad: List<String> = emptyList(),
    val steps: List<StepRecord> = emptyList(),
    val totalPromptTokens: Int = 0,
    val totalOutputTokens: Int = 0
) {
    val totalTokens: Int get() = totalPromptTokens + totalOutputTokens
    val durationSec: Long
        get() = (((finishedAtMs ?: System.currentTimeMillis()) - startedAtMs) / 1000L).coerceAtLeast(0L)

    fun effectiveTurns(): List<SessionTurn> {
        if (turns.isNotEmpty()) return turns
        return listOf(
            SessionTurn(
                turnIndex = 1,
                prompt = goal,
                startedAtMs = startedAtMs,
                finishedAtMs = finishedAtMs,
                summary = finalSummary,
                errorMessage = errorMessage
            )
        )
    }
}

/**
 * Persists task execution history to app-private JSON storage so every question,
 * step trace, Working Memory note, and final result survives app restarts.
 */
class TaskHistoryRepository(context: Context) {

    private val file = File(context.applicationContext.filesDir, "task_history.json")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    @Synchronized
    fun loadAll(): List<TaskRunRecord> {
        if (!file.exists()) return emptyList()
        return runCatching {
            val raw = file.readText(Charsets.UTF_8)
            json.decodeFromString(ListSerializer(TaskRunRecord.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun upsert(record: TaskRunRecord, maxItems: Int = 50): List<TaskRunRecord> {
        val current = loadAll().toMutableList()
        val idx = current.indexOfFirst { it.id == record.id }
        if (idx >= 0) {
            current[idx] = record
        } else {
            current.add(0, record)
        }
        val trimmed = current.sortedByDescending { maxOf(it.updatedAtMs, it.startedAtMs) }.take(maxItems)
        saveAll(trimmed)
        return trimmed
    }

    @Synchronized
    fun delete(id: String): List<TaskRunRecord> {
        val updated = loadAll().filterNot { it.id == id }
        saveAll(updated)
        return updated
    }

    @Synchronized
    fun clearAll(): List<TaskRunRecord> {
        saveAll(emptyList())
        return emptyList()
    }

    private fun saveAll(list: List<TaskRunRecord>) {
        runCatching {
            val tmp = File(file.parentFile, "task_history.json.tmp")
            tmp.writeText(json.encodeToString(ListSerializer(TaskRunRecord.serializer()), list), Charsets.UTF_8)
            tmp.renameTo(file)
        }
    }
}
