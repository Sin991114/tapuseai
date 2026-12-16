package com.tapuseai.telegram

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.tapuseai.MainActivity
import com.tapuseai.brain.AgentRuntime
import com.tapuseai.data.SettingsRepository
import com.tapuseai.service.AgentForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class TelegramGatewayStatus(
    val running: Boolean = false,
    val botLabel: String = "",
    val detail: String = "Disconnected"
)

/**
 * Low-battery HTTPS long-polling Telegram Bot gateway for remote voice & text task dispatch.
 *
 * Works even while the phone screen is locked:
 * - Incoming authorized text or voice notes launch [AgentForegroundService] (PARTIAL_WAKE_LOCK + DisplayPowerKeeper).
 * - ask_user pauses & final summaries/errors are pushed straight back to the originating Telegram chat.
 * - Never logs the bot token and strictly enforces the configured allowedChatIds allowlist.
 */
class TelegramGatewayService : Service() {

    private data class PendingTelegramRun(
        val chatId: Long,
        val baselineRunId: String?,
        val baselineStepCount: Int,
        val baselineSummary: String?,
        val baselineError: String?,
        val continueSession: Boolean,
        @Volatile var trackedRunId: String? = null,
        @Volatile var seenRunning: Boolean = false,
        @Volatile var lastSentQuestion: String? = null
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null
    private var runtimeObserverJob: Job? = null
    private val voiceTranscriber = TelegramVoiceTranscriber()
    private var taskWakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var activeClient: TelegramBotClient? = null

    @Volatile
    private var activeToken: String = ""

    @Volatile
    private var currentBotLabel: String = ""

    @Volatile
    private var pendingRun: PendingTelegramRun? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopGateway("Disconnected by user")
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                // Always enter foreground immediately to satisfy Android 12-16 startForegroundService() contract
                // even if settings disable the gateway immediately afterward.
                startForegroundCompat("Connecting Telegram remote gateway...")
                val settings = SettingsRepository(applicationContext).load()
                val token = settings.telegramBotToken.trim()
                if (!settings.telegramEnabled || token.isEmpty()) {
                    stopGateway("Telegram gateway disabled or token missing")
                    return START_NOT_STICKY
                }
                // Avoid tearing down an already-active long-poll loop when unrelated settings are saved
                // (prevents overlapping Telegram getUpdates HTTP 409 Conflict errors).
                if (activeToken == token && pollJob?.isActive == true && runtimeObserverJob?.isActive == true) {
                    restoreListeningNotification()
                    return START_STICKY
                }
                startGatewayLoops(token)
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseTaskWakeLock()
        activeToken = ""
        pollJob?.cancel()
        runtimeObserverJob?.cancel()
        activeClient?.cancelAll()
        activeClient = null
        scope.cancel()
        _status.value = TelegramGatewayStatus(running = false, detail = "Disconnected")
        super.onDestroy()
    }

    private fun startGatewayLoops(token: String) {
        val prevClient = activeClient
        pollJob?.cancel()
        prevClient?.cancelAll()

        val client = TelegramBotClient(token)
        activeToken = token
        activeClient = client

        runtimeObserverJob?.cancel()
        runtimeObserverJob = scope.launch {
            observeRuntimeForTelegramCallbacks(client)
        }

        pollJob = scope.launch {
            runPollingLoop(client)
        }
    }

    private suspend fun runPollingLoop(client: TelegramBotClient) {
        var botLabel = ""
        var nextOffset = 0L
        var drainedInitial = false
        var backoffMs = 2_000L

        try {
            botLabel = client.getMe()
            currentBotLabel = botLabel
            _status.value = TelegramGatewayStatus(
                running = true,
                botLabel = botLabel,
                detail = "Connected as $botLabel"
            )
            updateNotification("Listening ($botLabel)")

            // Drain any stale pre-start updates so restarting the app does not re-run old tasks
            try {
                val initial = client.getUpdatesBatch(offset = -1L, timeoutSec = 0)
                if (initial.maxUpdateId != null) {
                    nextOffset = initial.maxUpdateId + 1L
                }
                drainedInitial = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Retry drain in main loop
            }
        } catch (auth: TelegramBotClient.TelegramAuthException) {
            Log.w(TAG, "Telegram auth error: ${auth.message}")
            stopGateway("Auth failed: check Bot Token")
            return
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Telegram initial getMe warning: ${t.message}")
            _status.value = TelegramGatewayStatus(
                running = true,
                detail = "Retrying connection (${t.message?.take(60)})"
            )
        }

        while (currentCoroutineContext().isActive) {
            try {
                if (!drainedInitial) {
                    val initial = client.getUpdatesBatch(offset = -1L, timeoutSec = 0)
                    if (initial.maxUpdateId != null) {
                        nextOffset = initial.maxUpdateId + 1L
                    }
                    drainedInitial = true
                }
                val batch = client.getUpdatesBatch(offset = nextOffset, timeoutSec = 25)
                backoffMs = 2_000L
                if (batch.maxUpdateId != null) {
                    nextOffset = maxOf(nextOffset, batch.maxUpdateId + 1L)
                }
                if (botLabel.isEmpty()) {
                    botLabel = runCatching { client.getMe() }.getOrDefault("Bot")
                    currentBotLabel = botLabel
                    _status.value = TelegramGatewayStatus(
                        running = true,
                        botLabel = botLabel,
                        detail = "Connected as $botLabel"
                    )
                    updateNotification("Listening ($botLabel)")
                }
                for (msg in batch.messages) {
                    nextOffset = maxOf(nextOffset, msg.updateId + 1L)
                    handleIncomingMessage(client, msg)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (auth: TelegramBotClient.TelegramAuthException) {
                Log.w(TAG, "Telegram token invalid during poll: ${auth.message}")
                stopGateway("Bot token invalid (HTTP 401/404)")
                return
            } catch (t: Throwable) {
                Log.w(TAG, "Telegram poll warning: ${t.message}")
                _status.value = TelegramGatewayStatus(
                    running = true,
                    botLabel = botLabel,
                    detail = "Reconnecting in ${backoffMs / 1000}s..."
                )
                delay(backoffMs)
                backoffMs = (backoffMs * 2L).coerceAtMost(30_000L)
            }
        }
    }

    private suspend fun handleIncomingMessage(
        client: TelegramBotClient,
        msg: TelegramBotClient.TelegramIncomingMessage
    ) {
        val settings = SettingsRepository(applicationContext).load()
        val allowedChats = TelegramCommandParser.parseAllowedChatIds(settings.telegramAllowedChatIds)

        // Handle voice / audio note first if present
        if (msg.voice != null) {
            if (!TelegramCommandParser.isAuthorized(msg.chatId, allowedChats)) {
                Log.w(TAG, "Ignored unauthorized Telegram voice from chat=${msg.chatId}")
                return
            }
            val current = AgentRuntime.state.value
            if (current.isRunning || pendingRun != null) {
                val busyDesc = current.currentGoal.ifBlank { "previous remote request" }
                runCatching {
                    client.sendMessage(
                        msg.chatId,
                        "⏳ TapUseAI is already running: ${busyDesc.take(120)}\nSend /stop first to cancel it, or /status to check progress."
                    )
                }
                return
            }
            runCatching { client.sendMessage(msg.chatId, "🎙️ Voice note received (${msg.voice.durationSec}s). Transcribing...") }
            val transcript = try {
                val audioBytes = client.downloadVoiceFile(msg.voice.fileId)
                voiceTranscriber.transcribe(audioBytes, msg.voice.mimeType, settings)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                runCatching {
                    client.sendMessage(msg.chatId, "⚠️ Voice transcription failed: ${t.message}")
                }
                return
            }
            val postTranscribe = AgentRuntime.state.value
            if (postTranscribe.isRunning || pendingRun != null) {
                val busyDesc = postTranscribe.currentGoal.ifBlank { "active task" }
                runCatching {
                    client.sendMessage(
                        msg.chatId,
                        "⏳ TapUseAI became busy while transcribing: ${busyDesc.take(120)}\nSend /stop first, then resend."
                    )
                }
                return
            }
            val combinedGoal = if (!msg.text.isNullOrBlank()) {
                "$transcript\n${msg.text}"
            } else {
                transcript
            }.trim()
            if (combinedGoal.isEmpty()) {
                runCatching {
                    client.sendMessage(msg.chatId, "⚠️ Voice note produced an empty transcript; nothing was dispatched.")
                }
                return
            }
            runCatching {
                client.sendMessage(msg.chatId, "🎤 Heard:\n$combinedGoal\n\n🚀 Dispatching in Stealth background...")
            }
            dispatchTaskFromTelegram(client, msg.chatId, combinedGoal, continueSession = false)
            return
        }

        val text = msg.text.orEmpty()
        if (text.isBlank()) return

        when (val cmd = TelegramCommandParser.parseTextMessage(msg.chatId, text, allowedChats)) {
            TelegramCommandParser.Command.WhoAmI -> {
                val authNote = if (TelegramCommandParser.isAuthorized(msg.chatId, allowedChats)) {
                    "Authorized ✅"
                } else {
                    "Not yet in Allowed Chat IDs. Add ${msg.chatId} in TapUseAI Settings -> Telegram Remote Gateway."
                }
                runCatching {
                    client.sendMessage(msg.chatId, "Your chat_id: ${msg.chatId}\nStatus: $authNote")
                }
            }

            TelegramCommandParser.Command.Unauthorized -> {
                Log.w(TAG, "Blocked unauthorized Telegram message from chat=${msg.chatId}")
                if (text.startsWith("/start", ignoreCase = true)) {
                    runCatching {
                        client.sendMessage(
                            msg.chatId,
                            "🔒 Unauthorized chat (${msg.chatId}). Add this chat_id to TapUseAI Settings -> Allowed Chat IDs."
                        )
                    }
                }
            }

            TelegramCommandParser.Command.Help -> {
                runCatching { client.sendMessage(msg.chatId, TelegramCommandParser.helpText()) }
            }

            TelegramCommandParser.Command.Status -> {
                val st = AgentRuntime.state.value
                val summary = buildString {
                    appendLine("📱 TapUseAI Status: ${if (st.isRunning) "RUNNING" else "IDLE"}")
                    appendLine("Banner: ${st.statusBanner}")
                    if (st.currentGoal.isNotBlank()) appendLine("Goal: ${st.currentGoal.take(160)}")
                    if (st.steps.isNotEmpty()) appendLine("Steps: ${st.steps.size} | Tokens: ${st.totalPromptTokens + st.totalOutputTokens}")
                    if (st.virtualDisplayId > 0) appendLine("Stealth Display: #${st.virtualDisplayId}")
                    if (st.pendingQuestion != null) appendLine("⏸️ Pending question: ${st.pendingQuestion}")
                }
                runCatching { client.sendMessage(msg.chatId, summary.trim()) }
            }

            TelegramCommandParser.Command.Stop -> {
                AgentRuntime.stop(releaseBackgroundScreen = false)
                runCatching { AgentForegroundService.stop(applicationContext, releaseBackgroundScreen = false) }
                releaseTaskWakeLock()
                pendingRun = null
                restoreListeningNotification()
                runCatching { client.sendMessage(msg.chatId, "🛑 Stop signal sent to TapUseAI.") }
            }

            is TelegramCommandParser.Command.Confirm -> {
                val st = AgentRuntime.state.value
                if (st.pendingQuestion == null) {
                    runCatching { client.sendMessage(msg.chatId, "No confirmation prompt is currently waiting.") }
                } else {
                    AgentRuntime.replyToConfirmation(cmd.reply)
                    val ack = if (cmd.reply == null) "Cancelled pending confirmation." else "Sent confirmation: ${cmd.reply}"
                    runCatching { client.sendMessage(msg.chatId, "✅ $ack") }
                }
            }

            is TelegramCommandParser.Command.Invalid -> {
                runCatching { client.sendMessage(msg.chatId, "⚠️ ${cmd.message}") }
            }

            is TelegramCommandParser.Command.RunGoal -> {
                val st = AgentRuntime.state.value
                if (st.isRunning || pendingRun != null) {
                    val busyDesc = st.currentGoal.ifBlank { "previous remote request" }
                    runCatching {
                        client.sendMessage(
                            msg.chatId,
                            "⏳ TapUseAI is already running: ${busyDesc.take(120)}\nSend /stop first to cancel it, or /status to check progress."
                        )
                    }
                    return
                }
                runCatching {
                    val modeTag = if (cmd.continueSession) "Continuing session" else "Starting in background"
                    client.sendMessage(msg.chatId, "🚀 $modeTag:\n${cmd.goal.take(200)}")
                }
                dispatchTaskFromTelegram(client, msg.chatId, cmd.goal, cmd.continueSession)
            }
        }
    }

    private fun dispatchTaskFromTelegram(
        client: TelegramBotClient,
        chatId: Long,
        goal: String,
        continueSession: Boolean
    ) {
        val trimmedGoal = goal.trim()
        if (trimmedGoal.isEmpty()) return
        val preState = AgentRuntime.state.value
        val continueId = if (continueSession) {
            preState.parkedStealthSessionId
                ?: preState.activeRunId
                ?: AgentRuntime.history.value.firstOrNull()?.id
        } else null

        pendingRun = PendingTelegramRun(
            chatId = chatId,
            baselineRunId = preState.activeRunId,
            baselineStepCount = preState.steps.size,
            baselineSummary = preState.finalSummary,
            baselineError = preState.errorMessage,
            continueSession = continueSession && continueId != null
        )

        val startedViaAgentFgs = runCatching {
            AgentForegroundService.start(
                context = applicationContext,
                goal = trimmedGoal,
                continueRunId = continueId
            )
            true
        }.getOrElse { err ->
            // On Android 12-16 while the phone screen is locked (app in background), starting a
            // second ForegroundService may throw ForegroundServiceStartNotAllowedException.
            // Because TelegramGatewayService is ALREADY a running specialUse ForegroundService,
            // fall back seamlessly to holding our own CPU PARTIAL_WAKE_LOCK and running AgentRuntime directly.
            Log.i(TAG, "AgentForegroundService.start unavailable while locked (${err.javaClass.simpleName}); executing directly inside TelegramGatewayService")
            false
        }

        if (!startedViaAgentFgs) {
            runCatching {
                val keepAwake = runCatching {
                    SettingsRepository(applicationContext).load().keepAwakeWhileLocked
                }.getOrDefault(true)
                if (keepAwake) {
                    acquireTaskWakeLock()
                }
                updateNotification("Running remote task: ${trimmedGoal.take(50)}")
                AgentRuntime.startTask(applicationContext, trimmedGoal, continueRunId = continueId)
            }.onFailure { err ->
                releaseTaskWakeLock()
                pendingRun = null
                restoreListeningNotification()
                scope.launch {
                    runCatching {
                        client.sendMessage(chatId, "❌ Failed to start TapUseAI task: ${err.message}")
                    }
                }
            }
        }
    }

    private suspend fun observeRuntimeForTelegramCallbacks(client: TelegramBotClient) {
        AgentRuntime.state.collect { uiState ->
            val active = pendingRun ?: return@collect

            if (uiState.isRunning) {
                active.seenRunning = true
                active.trackedRunId = uiState.activeRunId
                if (taskWakeLock?.isHeld == true) {
                    updateNotification("Remote task: ${uiState.statusBanner}")
                }

                val q = uiState.pendingQuestion
                if (!q.isNullOrBlank() && q != active.lastSentQuestion) {
                    active.lastSentQuestion = q
                    runCatching {
                        client.sendMessage(
                            active.chatId,
                            "⏸️ TapUseAI Confirmation Needed:\n$q\n\nReply with /yes, /no, or /confirm <reply>"
                        )
                    }
                } else if (q == null) {
                    active.lastSentQuestion = null
                }
                return@collect
            }

            // Determine whether this non-running emission represents the completion/error of our dispatched run
            // (never firing on the stale pre-dispatch StateFlow snapshot that existed before startTask ran).
            val isNewRunId = uiState.activeRunId != null && uiState.activeRunId != active.baselineRunId
            val isContinueTerminalChange = active.continueSession &&
                uiState.activeRunId == active.baselineRunId &&
                (uiState.steps.size != active.baselineStepCount ||
                    uiState.finalSummary != active.baselineSummary ||
                    uiState.errorMessage != active.baselineError)

            val isTerminalForPending = active.seenRunning || isNewRunId || isContinueTerminalChange
            if (!isTerminalForPending) return@collect

            val matchesTracked = active.trackedRunId == null || uiState.activeRunId == active.trackedRunId
            if (!matchesTracked) return@collect

            val stepsCount = uiState.steps.size
            val totalTokens = uiState.totalPromptTokens + uiState.totalOutputTokens
            val replyText = when {
                !uiState.errorMessage.isNullOrBlank() ->
                    "❌ TapUseAI Error ($stepsCount steps, $totalTokens tok):\n${uiState.errorMessage}"
                !uiState.finalSummary.isNullOrBlank() ->
                    "✅ TapUseAI Completed ($stepsCount steps, $totalTokens tok):\n${uiState.finalSummary}"
                else ->
                    "ℹ️ TapUseAI Finished (${uiState.statusBanner}, $stepsCount steps)."
            }

            pendingRun = null
            releaseTaskWakeLock()
            restoreListeningNotification()

            runCatching { client.sendMessage(active.chatId, replyText) }
        }
    }

    private fun acquireTaskWakeLock() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            val wl = taskWakeLock ?: pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "TapUseAI:TelegramTask"
            ).apply {
                setReferenceCounted(false)
                taskWakeLock = this
            }
            if (!wl.isHeld) {
                wl.acquire(MAX_TASK_WAKELOCK_MS)
                Log.i(TAG, "Acquired CPU PARTIAL_WAKE_LOCK for lock-screen Telegram task")
            }
        }.onFailure {
            Log.w(TAG, "Unable to acquire Telegram task wake lock: ${it.message}")
        }
    }

    private fun releaseTaskWakeLock() {
        runCatching {
            taskWakeLock?.let { wl ->
                if (wl.isHeld) wl.release()
            }
        }
        taskWakeLock = null
    }

    private fun restoreListeningNotification() {
        val label = currentBotLabel
        val text = if (label.isNotEmpty()) "Listening ($label)" else "Telegram gateway active"
        runCatching { updateNotification(text) }
    }

    private fun stopGateway(reason: String) {
        releaseTaskWakeLock()
        activeToken = ""
        pollJob?.cancel()
        pollJob = null
        runtimeObserverJob?.cancel()
        runtimeObserverJob = null
        activeClient?.cancelAll()
        activeClient = null
        pendingRun = null
        _status.value = TelegramGatewayStatus(running = false, detail = reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startForegroundCompat(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, TelegramGatewayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle("TapUseAI Telegram Gateway")
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Disconnect", stopIntent)
            .build()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "TapUseAI Remote Gateway",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "Keeps the Telegram remote command listener active while the screen is locked."
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "TapUseAI-Telegram"
        private const val CHANNEL_ID = "tapuseai_telegram_gateway"
        private const val NOTIFICATION_ID = 4202
        private const val MAX_TASK_WAKELOCK_MS = 30 * 60_000L
        const val ACTION_START = "com.tapuseai.telegram.START"
        const val ACTION_STOP = "com.tapuseai.telegram.STOP"

        private val _status = MutableStateFlow(TelegramGatewayStatus())
        val status: StateFlow<TelegramGatewayStatus> = _status.asStateFlow()

        fun syncWithSettings(context: Context) {
            val settings = SettingsRepository(context.applicationContext).load()
            if (settings.telegramEnabled && settings.telegramBotToken.isNotBlank()) {
                start(context)
            } else {
                stop(context)
            }
        }

        fun start(context: Context) {
            val intent = Intent(context, TelegramGatewayService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                context.startForegroundService(intent)
            }.onFailure { err ->
                Log.w(TAG, "Unable to start TelegramGatewayService from current state: ${err.message}")
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, TelegramGatewayService::class.java))
            }
        }
    }
}
