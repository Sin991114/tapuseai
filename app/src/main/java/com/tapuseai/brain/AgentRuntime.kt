package com.tapuseai.brain

import android.content.Context
import android.util.Log
import com.tapuseai.data.AgentSettings
import com.tapuseai.data.ExecutionMode
import com.tapuseai.data.ProviderType
import com.tapuseai.data.SessionTurn
import com.tapuseai.data.SettingsRepository
import com.tapuseai.data.TaskHistoryRepository
import com.tapuseai.data.TaskRunRecord
import com.tapuseai.data.TaskRunStatus
import com.tapuseai.llm.ClaudeProvider
import com.tapuseai.llm.GeminiProvider
import com.tapuseai.llm.GrokProvider
import com.tapuseai.llm.LlmProvider
import com.tapuseai.llm.OpenRouterProvider
import com.tapuseai.perception.GameModeUtils
import com.tapuseai.protocol.ActionResult
import com.tapuseai.protocol.AgentAction
import com.tapuseai.protocol.ScreenObservation
import com.tapuseai.service.TapUseAccessibilityService
import com.tapuseai.stealth.ShellServiceBridge
import com.tapuseai.stealth.StealthConnectionState
import com.tapuseai.stealth.VirtualDisplayDriver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

data class AgentUiState(
    val activeRunId: String? = null,
    val parkedStealthSessionId: String? = null,
    val isRunning: Boolean = false,
    val currentGoal: String = "",
    val statusBanner: String = "Ready",
    val activeProviderLabel: String = "",
    val activeTargetApp: String = "",
    val isWideScreen: Boolean = false,
    val isSplitScreen: Boolean = false,
    val isStealthMode: Boolean = true,
    val virtualDisplayId: Int = -1,
    val steps: List<StepRecord> = emptyList(),
    val scratchpad: List<String> = emptyList(),
    val lastSomImageBase64: String? = null,
    val totalPromptTokens: Int = 0,
    val totalOutputTokens: Int = 0,
    val finalSummary: String? = null,
    val errorMessage: String? = null,
    val pendingQuestion: String? = null
)

object AgentRuntime {

    private const val PARKED_DISPLAY_IDLE_TIMEOUT_MS = 5 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var activeJob: Job? = null
    private var idleCleanupJob: Job? = null
    private var activeStealthDriver: VirtualDisplayDriver? = null
    private var activeStealthSessionId: String? = null
    private var confirmationDeferred: CompletableDeferred<String?>? = null

    @Volatile
    private var historyRepo: TaskHistoryRepository? = null

    @Volatile
    private var currentRecord: TaskRunRecord? = null

    private val _state = MutableStateFlow(AgentUiState())
    val state: StateFlow<AgentUiState> = _state.asStateFlow()

    private val _history = MutableStateFlow<List<TaskRunRecord>>(emptyList())
    val history: StateFlow<List<TaskRunRecord>> = _history.asStateFlow()

    private val _selectedRunId = MutableStateFlow<String?>(null)
    val selectedRunId: StateFlow<String?> = _selectedRunId.asStateFlow()

    fun init(context: Context) {
        ShellServiceBridge.ensureInitialized(context)
        if (historyRepo != null) return
        val repo = TaskHistoryRepository(context.applicationContext)
        historyRepo = repo
        val loaded = repo.loadAll().map { rec ->
            if (rec.status == TaskRunStatus.RUNNING) {
                rec.copy(
                    status = TaskRunStatus.STOPPED,
                    finishedAtMs = rec.finishedAtMs ?: System.currentTimeMillis()
                )
            } else rec
        }
        loaded.forEach { if (it.status == TaskRunStatus.STOPPED) repo.upsert(it) }
        _history.value = loaded
    }

    fun selectRun(runId: String?) {
        _selectedRunId.value = runId
    }

    fun deleteRun(runId: String) {
        if (_state.value.isRunning && _state.value.activeRunId == runId) return
        if (activeStealthSessionId == runId) {
            closeBackgroundScreen()
        }
        val updated = historyRepo?.delete(runId) ?: _history.value.filterNot { it.id == runId }
        _history.value = updated
        if (_selectedRunId.value == runId) {
            _selectedRunId.value = null
        }
    }

    fun closeBackgroundScreen() {
        idleCleanupJob?.cancel()
        idleCleanupJob = null
        cleanupStealthDriver()
        _state.update {
            it.copy(
                parkedStealthSessionId = null,
                virtualDisplayId = -1
            )
        }
        Log.i("TapUseAI", "Closed parked background VirtualDisplay")
    }

    fun startTask(context: Context, goal: String, continueRunId: String? = null) {
        init(context)
        val trimmedGoal = goal.trim()
        if (trimmedGoal.isEmpty()) return

        val settings = SettingsRepository(context).load()
        val apiKey = settings.activeApiKey()
        if (apiKey.isBlank()) {
            recordImmediateError(trimmedGoal, settings, "Missing API key for ${settings.provider.displayName}. Configure it in Settings.")
            return
        }

        val wantsStealth = settings.executionMode == ExecutionMode.STEALTH_VIRTUAL_DISPLAY

        if (!wantsStealth && TapUseAccessibilityService.current() == null) {
            recordImmediateError(trimmedGoal, settings, "Accessibility driver is OFF. Enable 'TapUseAI Accessibility Driver' in Settings.")
            return
        }

        if (wantsStealth) {
            val stealthStatus = ShellServiceBridge.refreshStatus()
            if (!stealthStatus.isReady && !ShellServiceBridge.canAttemptFastRebind()) {
                val msg = when (stealthStatus.connectionState) {
                    StealthConnectionState.UNPAIRED ->
                        "Wireless Debugging is not paired. Open Settings to pair TapUseAI or switch to Standard mode."
                    StealthConnectionState.PAIRED_NEEDS_REACTIVATION ->
                        "Stealth uid=2000 daemon needs activation. Open Settings and tap Reactivate (重新激活), or switch to Standard mode."
                    StealthConnectionState.ERROR ->
                        stealthStatus.lastError?.takeIf { it.isNotBlank() }
                            ?: "Wireless Debugging error. Open Settings and tap Reactivate (重新激活)."
                    StealthConnectionState.CONNECTING, StealthConnectionState.ACTIVE ->
                        "Stealth uid=2000 service is not ready yet. Open Settings to Reactivate (重新激活) or switch to Standard mode."
                }
                recordImmediateError(trimmedGoal, settings, msg)
                return
            }
        }

        val provider = buildProvider(settings)
        val now = System.currentTimeMillis()

        val existingRun = continueRunId?.let { id ->
            _history.value.firstOrNull { it.id == id }
                ?: historyRepo?.loadAll()?.firstOrNull { it.id == id }
        }

        activeJob?.cancel()
        idleCleanupJob?.cancel()
        idleCleanupJob = null
        confirmationDeferred?.cancel()

        val isContinuing = existingRun != null
        val runId = existingRun?.id ?: UUID.randomUUID().toString()

        // If starting a brand-new session or switching to a different session, release any old parked display
        val canReuseParkedDriver = isContinuing &&
            wantsStealth &&
            activeStealthDriver != null &&
            activeStealthSessionId == runId &&
            activeStealthDriver!!.isDisplayAlive()

        if (!canReuseParkedDriver) {
            cleanupStealthDriver()
        }

        val combinedGoalForHeuristics = if (existingRun != null) {
            "${existingRun.goal} $trimmedGoal"
        } else {
            trimmedGoal
        }
        val wantsLandscapeGame = (existingRun?.isLandscapeSession == true) ||
            GameModeUtils.isLandscapeGoal(combinedGoalForHeuristics)
        val effectiveSettings = settings.copy(
            maxSteps = GameModeUtils.effectiveMaxSteps(settings.maxSteps, combinedGoalForHeuristics)
        )

        val previousTurns = existingRun?.effectiveTurns().orEmpty()
        val nextTurnIndex = previousTurns.size + 1
        val newTurn = SessionTurn(
            turnIndex = nextTurnIndex,
            prompt = trimmedGoal,
            startedAtMs = now
        )

        val recordToRun = if (existingRun != null) {
            existingRun.copy(
                status = TaskRunStatus.RUNNING,
                updatedAtMs = now,
                finishedAtMs = null,
                providerLabel = provider.name,
                isStealthMode = wantsStealth,
                isLandscapeSession = wantsLandscapeGame,
                errorMessage = null,
                turns = previousTurns + newTurn
            )
        } else {
            TaskRunRecord(
                id = runId,
                goal = trimmedGoal,
                status = TaskRunStatus.RUNNING,
                startedAtMs = now,
                updatedAtMs = now,
                providerLabel = provider.name,
                isStealthMode = wantsStealth,
                isLandscapeSession = wantsLandscapeGame,
                turns = listOf(newTurn)
            )
        }

        persistRecord(recordToRun)
        _selectedRunId.value = runId

        val previousPreview = if (isContinuing && _state.value.activeRunId == runId) {
            _state.value.lastSomImageBase64
        } else null

        _state.value = AgentUiState(
            activeRunId = runId,
            parkedStealthSessionId = if (canReuseParkedDriver) runId else null,
            isRunning = true,
            currentGoal = trimmedGoal,
            statusBanner = when {
                canReuseParkedDriver -> "Continuing Turn $nextTurnIndex on live Display #${activeStealthDriver?.displayId}..."
                isContinuing && wantsStealth -> "Resuming Turn $nextTurnIndex on hidden VirtualDisplay..."
                isContinuing -> "Continuing Turn $nextTurnIndex (${provider.name})..."
                wantsStealth -> "Starting hidden VirtualDisplay..."
                else -> "Starting (${provider.name})..."
            },
            activeProviderLabel = provider.name,
            activeTargetApp = existingRun?.lastActivePackage.orEmpty(),
            isStealthMode = wantsStealth,
            virtualDisplayId = if (canReuseParkedDriver) activeStealthDriver?.displayId ?: -1 else -1,
            steps = recordToRun.steps,
            scratchpad = recordToRun.scratchpad,
            lastSomImageBase64 = previousPreview,
            totalPromptTokens = recordToRun.totalPromptTokens,
            totalOutputTokens = recordToRun.totalOutputTokens,
            finalSummary = recordToRun.finalSummary
        )

        activeJob = scope.launch {
            var liveScreenReused = false
            val driver: DeviceDriver = if (wantsStealth) {
                val existingDriver = activeStealthDriver
                if (canReuseParkedDriver && existingDriver != null && existingDriver.isDisplayAlive()) {
                    liveScreenReused = true
                    val dispId = existingDriver.displayId
                    Log.i("TapUseAI", "Reusing live Stealth Display #$dispId for session=$runId turn=$nextTurnIndex")
                    _state.update {
                        it.copy(
                            virtualDisplayId = dispId,
                            parkedStealthSessionId = runId,
                            statusBanner = "Turn $nextTurnIndex on live Display #$dispId"
                        )
                    }
                    existingDriver
                } else {
                    val svc = ShellServiceBridge.ensureConnectedService(context.applicationContext)
                    if (svc == null) {
                        val latestStatus = ShellServiceBridge.refreshStatus()
                        val errMsg = latestStatus.lastError?.takeIf { it.isNotBlank() }
                            ?: "Could not bind Stealth uid=2000 VirtualDisplayUserService. Open Settings and tap Reactivate (重新激活)."
                        failCurrentRun(errMsg)
                        return@launch
                    }
                    val stealth = VirtualDisplayDriver(
                        context = context.applicationContext,
                        service = svc,
                        landscape = wantsLandscapeGame,
                        keepAwakeWhileLocked = settings.keepAwakeWhileLocked
                    )
                    val dispId = runCatching { stealth.ensureActiveDisplay() }.getOrElse { err ->
                        failCurrentRun("Failed to create hidden VirtualDisplay: ${err.message}")
                        return@launch
                    }
                    activeStealthDriver = stealth
                    activeStealthSessionId = runId
                    _state.update {
                        it.copy(
                            virtualDisplayId = dispId,
                            parkedStealthSessionId = runId,
                            statusBanner = if (wantsLandscapeGame) {
                                "Stealth Landscape #$dispId active"
                            } else {
                                "Stealth Display #$dispId active"
                            }
                        )
                    }
                    stealth
                }
            } else {
                object : DeviceDriver {
                    override suspend fun observe(includeScreenshot: Boolean): ScreenObservation {
                        val svc = TapUseAccessibilityService.current()
                            ?: throw IllegalStateException("Accessibility service disconnected")
                        return svc.observer.observe(includeScreenshot)
                    }

                    override suspend fun execute(
                        action: AgentAction,
                        observation: ScreenObservation,
                        preferAdjacentSplit: Boolean
                    ): ActionResult = execute(action, observation, preferAdjacentSplit, onProgress = {})

                    override suspend fun execute(
                        action: AgentAction,
                        observation: ScreenObservation,
                        preferAdjacentSplit: Boolean,
                        onProgress: (String) -> Unit
                    ): ActionResult {
                        val svc = TapUseAccessibilityService.current()
                            ?: throw IllegalStateException("Accessibility service disconnected")
                        return svc.executor.execute(action, observation, preferAdjacentSplit, onProgress)
                    }
                }
            }

            val continuation = existingRun?.let { prev ->
                SessionContinuation(
                    originalGoal = prev.goal,
                    previousTurns = previousTurns,
                    initialScratchpad = prev.scratchpad,
                    initialHistory = prev.steps.takeLast(8).map { s ->
                        "Step ${s.stepIndex}: ${s.actionSummary} -> ${if (s.success) "OK" else "FAIL"} (${s.resultSummary.take(70)}) | thought: ${s.thought.take(90)}"
                    },
                    startingStepOffset = prev.steps.size,
                    turnIndex = nextTurnIndex,
                    initialPromptTokens = prev.totalPromptTokens,
                    initialOutputTokens = prev.totalOutputTokens,
                    liveScreenReused = liveScreenReused,
                    lastActivePackage = prev.lastActivePackage
                )
            }

            val brain = OnDeviceBrain(
                driver = driver,
                provider = provider,
                settings = effectiveSettings,
                callbacks = object : BrainCallbacks {
                    override fun onStatus(banner: String) {
                        Log.i("TapUseAI", "STATUS: $banner")
                        _state.update { it.copy(statusBanner = banner) }
                    }

                    override fun onObservation(
                        somBase64: String?,
                        isWideScreen: Boolean,
                        isSplitScreen: Boolean,
                        activeApp: String
                    ) {
                        Log.i("TapUseAI", "OBS: app=$activeApp wide=$isWideScreen split=$isSplitScreen stealth=$wantsStealth img=${somBase64 != null}")
                        if (activeApp.isNotBlank() && activeApp != "TapUseAI") {
                            currentRecord?.let { rec ->
                                if (rec.lastActivePackage != activeApp || (isWideScreen && !rec.isLandscapeSession)) {
                                    persistRecord(
                                        rec.copy(
                                            lastActivePackage = activeApp,
                                            isLandscapeSession = rec.isLandscapeSession || isWideScreen
                                        )
                                    )
                                }
                            }
                        }
                        _state.update {
                            it.copy(
                                lastSomImageBase64 = somBase64 ?: it.lastSomImageBase64,
                                isWideScreen = isWideScreen,
                                isSplitScreen = isSplitScreen,
                                activeTargetApp = activeApp
                            )
                        }
                    }

                    override fun onStep(
                        record: StepRecord,
                        scratchpadSnapshot: List<String>,
                        totalPromptTokens: Int,
                        totalOutputTokens: Int
                    ) {
                        Log.i(
                            "TapUseAI",
                            "T${record.turnIndex} STEP ${record.stepIndex}: ${record.actionSummary} ok=${record.success} | thought=${record.thought.take(120)} | res=${record.resultSummary.take(120)} | tok=${totalPromptTokens + totalOutputTokens}"
                        )
                        _state.update {
                            it.copy(
                                steps = it.steps + record,
                                scratchpad = scratchpadSnapshot,
                                totalPromptTokens = totalPromptTokens,
                                totalOutputTokens = totalOutputTokens
                            )
                        }
                        currentRecord?.let { rec ->
                            persistRecord(
                                rec.copy(
                                    updatedAtMs = System.currentTimeMillis(),
                                    steps = rec.steps + record,
                                    scratchpad = scratchpadSnapshot,
                                    totalPromptTokens = totalPromptTokens,
                                    totalOutputTokens = totalOutputTokens
                                )
                            )
                        }
                    }

                    override fun onFinished(summary: String) {
                        Log.i("TapUseAI", "FINISHED (T$nextTurnIndex): $summary")
                        val endMs = System.currentTimeMillis()
                        val keepParked = wantsStealth && activeStealthDriver?.isDisplayAlive() == true
                        if (keepParked) {
                            scheduleIdleCleanup()
                        } else {
                            cleanupStealthDriver()
                        }
                        currentRecord?.let { rec ->
                            val updatedTurns = updateLatestTurn(rec.effectiveTurns()) { last ->
                                last.copy(finishedAtMs = endMs, summary = summary, errorMessage = null)
                            }
                            persistRecord(
                                rec.copy(
                                    status = TaskRunStatus.COMPLETED,
                                    updatedAtMs = endMs,
                                    finishedAtMs = endMs,
                                    finalSummary = summary,
                                    turns = updatedTurns
                                )
                            )
                        }
                        _state.update {
                            it.copy(
                                isRunning = false,
                                parkedStealthSessionId = if (keepParked) runId else null,
                                virtualDisplayId = if (keepParked) activeStealthDriver?.displayId ?: -1 else -1,
                                statusBanner = if (keepParked) "Completed · Screen parked" else "Completed",
                                finalSummary = summary,
                                pendingQuestion = null
                            )
                        }
                    }

                    override fun onError(errorMessage: String) {
                        failCurrentRun(errorMessage, keepParkedIfAlive = wantsStealth)
                    }

                    override suspend fun awaitUserConfirmation(question: String): String? {
                        val deferred = CompletableDeferred<String?>()
                        confirmationDeferred = deferred
                        _state.update {
                            it.copy(
                                statusBanner = "Waiting for confirmation...",
                                pendingQuestion = question
                            )
                        }
                        return try {
                            deferred.await()
                        } finally {
                            _state.update { it.copy(pendingQuestion = null) }
                        }
                    }
                }
            )

            brain.run(trimmedGoal, continuation)
        }
    }

    private fun updateLatestTurn(
        turns: List<SessionTurn>,
        transform: (SessionTurn) -> SessionTurn
    ): List<SessionTurn> {
        if (turns.isEmpty()) return turns
        val mutable = turns.toMutableList()
        mutable[mutable.lastIndex] = transform(mutable.last())
        return mutable
    }

    private fun scheduleIdleCleanup() {
        idleCleanupJob?.cancel()
        idleCleanupJob = scope.launch {
            delay(PARKED_DISPLAY_IDLE_TIMEOUT_MS)
            if (!_state.value.isRunning && activeStealthDriver != null) {
                Log.i("TapUseAI", "Auto-releasing idle parked VirtualDisplay after 5 minutes")
                closeBackgroundScreen()
            }
        }
    }

    private fun recordImmediateError(goal: String, settings: AgentSettings, message: String) {
        val runId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val rec = TaskRunRecord(
            id = runId,
            goal = goal,
            status = TaskRunStatus.ERROR,
            startedAtMs = now,
            updatedAtMs = now,
            finishedAtMs = now,
            providerLabel = "${settings.provider.displayName} (${settings.activeModel()})",
            isStealthMode = settings.executionMode == ExecutionMode.STEALTH_VIRTUAL_DISPLAY,
            errorMessage = message,
            turns = listOf(
                SessionTurn(
                    turnIndex = 1,
                    prompt = goal,
                    startedAtMs = now,
                    finishedAtMs = now,
                    errorMessage = message
                )
            )
        )
        persistRecord(rec)
        _selectedRunId.value = runId
        _state.update {
            it.copy(
                activeRunId = runId,
                isRunning = false,
                currentGoal = goal,
                statusBanner = "Error",
                errorMessage = message
            )
        }
    }

    private fun failCurrentRun(errorMessage: String, keepParkedIfAlive: Boolean = false) {
        Log.e("TapUseAI", "ERROR: $errorMessage")
        val endMs = System.currentTimeMillis()
        val keepParked = keepParkedIfAlive && activeStealthDriver?.isDisplayAlive() == true
        if (keepParked) {
            scheduleIdleCleanup()
        } else {
            cleanupStealthDriver()
        }
        currentRecord?.let { rec ->
            val updatedTurns = updateLatestTurn(rec.effectiveTurns()) { last ->
                last.copy(finishedAtMs = endMs, errorMessage = errorMessage)
            }
            persistRecord(
                rec.copy(
                    status = TaskRunStatus.ERROR,
                    updatedAtMs = endMs,
                    finishedAtMs = endMs,
                    errorMessage = errorMessage,
                    turns = updatedTurns
                )
            )
        }
        _state.update {
            it.copy(
                isRunning = false,
                parkedStealthSessionId = if (keepParked) activeStealthSessionId else null,
                virtualDisplayId = if (keepParked) activeStealthDriver?.displayId ?: -1 else -1,
                statusBanner = "Error",
                errorMessage = errorMessage,
                pendingQuestion = null
            )
        }
    }

    fun replyToConfirmation(reply: String?) {
        confirmationDeferred?.complete(reply)
        confirmationDeferred = null
    }

    fun stop(releaseBackgroundScreen: Boolean = false) {
        confirmationDeferred?.complete(null)
        confirmationDeferred = null
        activeJob?.cancel()
        activeJob = null
        val keepParked = !releaseBackgroundScreen && activeStealthDriver?.isDisplayAlive() == true
        if (keepParked) {
            scheduleIdleCleanup()
        } else {
            idleCleanupJob?.cancel()
            idleCleanupJob = null
            cleanupStealthDriver()
        }
        val endMs = System.currentTimeMillis()
        currentRecord?.let { rec ->
            if (rec.status == TaskRunStatus.RUNNING) {
                val updatedTurns = updateLatestTurn(rec.effectiveTurns()) { last ->
                    last.copy(finishedAtMs = endMs, summary = last.summary ?: "Paused by user. Send a follow-up to continue.")
                }
                persistRecord(
                    rec.copy(
                        status = TaskRunStatus.STOPPED,
                        updatedAtMs = endMs,
                        finishedAtMs = endMs,
                        turns = updatedTurns
                    )
                )
            }
        }
        _state.update {
            it.copy(
                isRunning = false,
                parkedStealthSessionId = if (keepParked) activeStealthSessionId else null,
                virtualDisplayId = if (keepParked) activeStealthDriver?.displayId ?: -1 else -1,
                statusBanner = if (keepParked) "Paused · Screen parked" else "Stopped",
                pendingQuestion = null
            )
        }
    }

    fun clearHistory() {
        if (_state.value.isRunning) return
        closeBackgroundScreen()
        _history.value = historyRepo?.clearAll() ?: emptyList()
        _selectedRunId.value = null
        _state.value = AgentUiState()
    }

    private fun persistRecord(record: TaskRunRecord) {
        currentRecord = record
        val updated = historyRepo?.upsert(record) ?: run {
            val cur = _history.value.toMutableList()
            val idx = cur.indexOfFirst { it.id == record.id }
            if (idx >= 0) cur[idx] = record else cur.add(0, record)
            cur
        }
        _history.value = updated
    }

    private fun cleanupStealthDriver() {
        activeStealthDriver?.let {
            runCatching { it.cleanup() }
        }
        activeStealthDriver = null
        activeStealthSessionId = null
    }

    private fun buildProvider(settings: AgentSettings): LlmProvider {
        return when (settings.provider) {
            ProviderType.GEMINI -> GeminiProvider(settings.activeApiKey(), settings.activeModel())
            ProviderType.GROK -> GrokProvider(settings.activeApiKey(), settings.activeModel())
            ProviderType.CLAUDE -> ClaudeProvider(settings.activeApiKey(), settings.activeModel())
            ProviderType.OPENROUTER -> OpenRouterProvider(settings.activeApiKey(), settings.activeModel())
        }
    }
}
