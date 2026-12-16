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
import java.util.concurrent.atomic.AtomicLong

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
    private val runtimeLock = Any()
    private val runGeneration = AtomicLong(0L)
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
        synchronized(runtimeLock) {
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
    }

    fun selectRun(runId: String?) {
        _selectedRunId.value = runId
    }

    fun deleteRun(runId: String) {
        val shouldCloseParked = synchronized(runtimeLock) {
            if (_state.value.isRunning && _state.value.activeRunId == runId) return
            activeStealthSessionId == runId
        }
        if (shouldCloseParked) {
            closeBackgroundScreen()
        }
        synchronized(runtimeLock) {
            val updated = historyRepo?.delete(runId) ?: _history.value.filterNot { it.id == runId }
            _history.value = updated
            if (currentRecord?.id == runId) {
                currentRecord = null
            }
        }
        if (_selectedRunId.value == runId) {
            _selectedRunId.value = null
        }
    }

    fun closeBackgroundScreen() {
        closeBackgroundScreenInternal(expectedGeneration = null)
    }

    private fun closeBackgroundScreenInternal(expectedGeneration: Long?) {
        val idleJobToCancel: Job?
        val driverToCleanup: VirtualDisplayDriver?
        synchronized(runtimeLock) {
            if (expectedGeneration != null &&
                (runGeneration.get() != expectedGeneration || _state.value.isRunning)
            ) {
                return
            }
            idleJobToCancel = idleCleanupJob
            idleCleanupJob = null
            driverToCleanup = activeStealthDriver
            activeStealthDriver = null
            activeStealthSessionId = null
            _state.update {
                it.copy(
                    parkedStealthSessionId = null,
                    virtualDisplayId = -1
                )
            }
        }
        idleJobToCancel?.cancel()
        driverToCleanup?.let { runCatching { it.cleanup() } }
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

        val myGeneration: Long
        val oldActiveJob: Job?
        val oldIdleJob: Job?
        val oldConfirmation: CompletableDeferred<String?>?
        val candidateParkedDriver: VirtualDisplayDriver?
        val candidateParkedSessionId: String?
        synchronized(runtimeLock) {
            myGeneration = runGeneration.incrementAndGet()
            oldActiveJob = activeJob
            activeJob = null
            oldIdleJob = idleCleanupJob
            idleCleanupJob = null
            oldConfirmation = confirmationDeferred
            confirmationDeferred = null
            candidateParkedDriver = activeStealthDriver
            candidateParkedSessionId = activeStealthSessionId
        }
        oldActiveJob?.cancel()
        oldIdleJob?.cancel()
        oldConfirmation?.cancel()

        val isContinuing = existingRun != null
        val runId = existingRun?.id ?: UUID.randomUUID().toString()

        // If starting a brand-new session or switching to a different session, release any old parked display
        val canReuseParkedDriver = isContinuing &&
            wantsStealth &&
            candidateParkedDriver != null &&
            candidateParkedSessionId == runId &&
            candidateParkedDriver.isDisplayAlive()

        if (!canReuseParkedDriver) {
            cleanupStealthDriverIfGeneration(myGeneration)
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

        val parkedDisplayId = if (canReuseParkedDriver) candidateParkedDriver?.displayId ?: -1 else -1
        val shouldLaunch = synchronized(runtimeLock) {
            if (runGeneration.get() != myGeneration) {
                false
            } else {
                persistRecordLocked(recordToRun)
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
                        canReuseParkedDriver -> "Continuing Turn $nextTurnIndex on live Display #$parkedDisplayId..."
                        isContinuing && wantsStealth -> "Resuming Turn $nextTurnIndex on hidden VirtualDisplay..."
                        isContinuing -> "Continuing Turn $nextTurnIndex (${provider.name})..."
                        wantsStealth -> "Starting hidden VirtualDisplay..."
                        else -> "Starting (${provider.name})..."
                    },
                    activeProviderLabel = provider.name,
                    activeTargetApp = existingRun?.lastActivePackage.orEmpty(),
                    isStealthMode = wantsStealth,
                    virtualDisplayId = parkedDisplayId,
                    steps = recordToRun.steps,
                    scratchpad = recordToRun.scratchpad,
                    lastSomImageBase64 = previousPreview,
                    totalPromptTokens = recordToRun.totalPromptTokens,
                    totalOutputTokens = recordToRun.totalOutputTokens,
                    finalSummary = recordToRun.finalSummary
                )
                true
            }
        }
        if (!shouldLaunch) return

        val launchedJob = scope.launch {
            var liveScreenReused = false
            val driver: DeviceDriver = if (wantsStealth) {
                val existingDriver = synchronized(runtimeLock) {
                    if (runGeneration.get() == myGeneration) activeStealthDriver else null
                }
                if (canReuseParkedDriver && existingDriver != null && existingDriver.isDisplayAlive()) {
                    liveScreenReused = true
                    val dispId = existingDriver.displayId
                    Log.i("TapUseAI", "Reusing live Stealth Display #$dispId for session=$runId turn=$nextTurnIndex")
                    updateStateIfGeneration(myGeneration) {
                        it.copy(
                            virtualDisplayId = dispId,
                            parkedStealthSessionId = runId,
                            statusBanner = "Turn $nextTurnIndex on live Display #$dispId"
                        )
                    }
                    existingDriver
                } else {
                    val svc = ShellServiceBridge.ensureConnectedService(context.applicationContext)
                    if (runGeneration.get() != myGeneration) return@launch
                    if (svc == null) {
                        val latestStatus = ShellServiceBridge.refreshStatus()
                        val errMsg = latestStatus.lastError?.takeIf { it.isNotBlank() }
                            ?: "Could not bind Stealth uid=2000 VirtualDisplayUserService. Open Settings and tap Reactivate (重新激活)."
                        failCurrentRun(
                            errorMessage = errMsg,
                            expectedGeneration = myGeneration,
                            expectedRunId = runId
                        )
                        return@launch
                    }
                    val stealth = VirtualDisplayDriver(
                        context = context.applicationContext,
                        service = svc,
                        landscape = wantsLandscapeGame,
                        keepAwakeWhileLocked = settings.keepAwakeWhileLocked
                    )
                    val dispId = runCatching { stealth.ensureActiveDisplay() }.getOrElse { err ->
                        failCurrentRun(
                            errorMessage = "Failed to create hidden VirtualDisplay: ${err.message}",
                            expectedGeneration = myGeneration,
                            expectedRunId = runId
                        )
                        return@launch
                    }
                    val installed = synchronized(runtimeLock) {
                        if (runGeneration.get() != myGeneration) {
                            false
                        } else {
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
                            true
                        }
                    }
                    if (!installed) {
                        runCatching { stealth.cleanup() }
                        return@launch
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
                    startingStepOffset = prev.steps.maxOfOrNull { it.stepIndex } ?: 0,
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
                        if (runGeneration.get() != myGeneration) return
                        Log.i("TapUseAI", "STATUS: $banner")
                        updateStateIfGeneration(myGeneration) { it.copy(statusBanner = banner) }
                    }

                    override fun onObservation(
                        somBase64: String?,
                        isWideScreen: Boolean,
                        isSplitScreen: Boolean,
                        activeApp: String
                    ) {
                        if (runGeneration.get() != myGeneration) return
                        Log.i("TapUseAI", "OBS: app=$activeApp wide=$isWideScreen split=$isSplitScreen stealth=$wantsStealth img=${somBase64 != null}")
                        synchronized(runtimeLock) {
                            if (runGeneration.get() != myGeneration) return
                            if (activeApp.isNotBlank() && activeApp != "TapUseAI") {
                                updateCurrentRecordLocked(expectedRunId = runId) { rec ->
                                    if (rec.lastActivePackage != activeApp || (isWideScreen && !rec.isLandscapeSession)) {
                                        rec.copy(
                                            lastActivePackage = activeApp,
                                            isLandscapeSession = rec.isLandscapeSession || isWideScreen
                                        )
                                    } else {
                                        null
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
                    }

                    override fun onStep(
                        record: StepRecord,
                        scratchpadSnapshot: List<String>,
                        totalPromptTokens: Int,
                        totalOutputTokens: Int
                    ) {
                        if (runGeneration.get() != myGeneration) return
                        Log.i(
                            "TapUseAI",
                            "T${record.turnIndex} STEP ${record.stepIndex}: ${record.actionSummary} ok=${record.success} | thought=${record.thought.take(120)} | res=${record.resultSummary.take(120)} | tok=${totalPromptTokens + totalOutputTokens}"
                        )
                        synchronized(runtimeLock) {
                            if (runGeneration.get() != myGeneration) return
                            updateCurrentRecordLocked(expectedRunId = runId) { rec ->
                                rec.copy(
                                    updatedAtMs = System.currentTimeMillis(),
                                    steps = rec.steps + record,
                                    scratchpad = scratchpadSnapshot,
                                    totalPromptTokens = totalPromptTokens,
                                    totalOutputTokens = totalOutputTokens
                                )
                            }
                            _state.update {
                                it.copy(
                                    steps = it.steps + record,
                                    scratchpad = scratchpadSnapshot,
                                    totalPromptTokens = totalPromptTokens,
                                    totalOutputTokens = totalOutputTokens
                                )
                            }
                        }
                    }

                    override fun onFinished(summary: String) {
                        if (runGeneration.get() != myGeneration) return
                        Log.i("TapUseAI", "FINISHED (T$nextTurnIndex): $summary")
                        val endMs = System.currentTimeMillis()
                        val driverSnapshot = synchronized(runtimeLock) {
                            if (runGeneration.get() == myGeneration) activeStealthDriver else null
                        }
                        val driverAlive = wantsStealth && driverSnapshot?.isDisplayAlive() == true
                        val driverToCleanup: VirtualDisplayDriver?
                        synchronized(runtimeLock) {
                            if (runGeneration.get() != myGeneration) return
                            val keepParked = driverAlive && activeStealthDriver === driverSnapshot
                            val parkedDispId = if (keepParked) driverSnapshot?.displayId ?: -1 else -1
                            if (keepParked) {
                                scheduleIdleCleanupLocked(myGeneration)
                                driverToCleanup = null
                            } else {
                                driverToCleanup = activeStealthDriver
                                activeStealthDriver = null
                                activeStealthSessionId = null
                            }
                            updateCurrentRecordLocked(expectedRunId = runId) { rec ->
                                val updatedTurns = updateLatestTurn(rec.effectiveTurns()) { last ->
                                    last.copy(finishedAtMs = endMs, summary = summary, errorMessage = null)
                                }
                                rec.copy(
                                    status = TaskRunStatus.COMPLETED,
                                    updatedAtMs = endMs,
                                    finishedAtMs = endMs,
                                    finalSummary = summary,
                                    turns = updatedTurns
                                )
                            }
                            _state.update {
                                it.copy(
                                    isRunning = false,
                                    parkedStealthSessionId = if (keepParked) runId else null,
                                    virtualDisplayId = parkedDispId,
                                    statusBanner = if (keepParked) "Completed · Screen parked" else "Completed",
                                    finalSummary = summary,
                                    pendingQuestion = null
                                )
                            }
                        }
                        driverToCleanup?.let { runCatching { it.cleanup() } }
                    }

                    override fun onError(errorMessage: String) {
                        failCurrentRun(
                            errorMessage = errorMessage,
                            keepParkedIfAlive = wantsStealth,
                            expectedGeneration = myGeneration,
                            expectedRunId = runId
                        )
                    }

                    override suspend fun awaitUserConfirmation(question: String): String? {
                        val deferred = CompletableDeferred<String?>()
                        val registered = synchronized(runtimeLock) {
                            if (runGeneration.get() != myGeneration) {
                                false
                            } else {
                                confirmationDeferred?.cancel()
                                confirmationDeferred = deferred
                                _state.update {
                                    it.copy(
                                        statusBanner = "Waiting for confirmation...",
                                        pendingQuestion = question
                                    )
                                }
                                true
                            }
                        }
                        if (!registered) return null
                        return try {
                            deferred.await()
                        } finally {
                            synchronized(runtimeLock) {
                                if (confirmationDeferred === deferred) {
                                    confirmationDeferred = null
                                }
                                if (runGeneration.get() == myGeneration) {
                                    _state.update { it.copy(pendingQuestion = null) }
                                }
                            }
                        }
                    }
                }
            )

            brain.run(trimmedGoal, continuation)
        }
        val keepLaunched = synchronized(runtimeLock) {
            if (runGeneration.get() == myGeneration) {
                activeJob = launchedJob
                true
            } else {
                false
            }
        }
        if (!keepLaunched) {
            launchedJob.cancel()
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

    private fun scheduleIdleCleanupLocked(expectedGeneration: Long) {
        idleCleanupJob?.cancel()
        idleCleanupJob = scope.launch {
            delay(PARKED_DISPLAY_IDLE_TIMEOUT_MS)
            val shouldClose = synchronized(runtimeLock) {
                runGeneration.get() == expectedGeneration &&
                    !_state.value.isRunning &&
                    activeStealthDriver != null
            }
            if (shouldClose) {
                Log.i("TapUseAI", "Auto-releasing idle parked VirtualDisplay after 5 minutes")
                closeBackgroundScreenInternal(expectedGeneration = expectedGeneration)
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
        val oldActiveJob: Job?
        val oldConfirmation: CompletableDeferred<String?>?
        synchronized(runtimeLock) {
            val errGeneration = runGeneration.incrementAndGet()
            oldActiveJob = activeJob
            activeJob = null
            oldConfirmation = confirmationDeferred
            confirmationDeferred = null
            updateCurrentRecordLocked { prev ->
                if (prev.status == TaskRunStatus.RUNNING) {
                    val updatedTurns = updateLatestTurn(prev.effectiveTurns()) { last ->
                        last.copy(
                            finishedAtMs = now,
                            summary = last.summary ?: "Stopped when next task failed to start."
                        )
                    }
                    prev.copy(
                        status = TaskRunStatus.STOPPED,
                        updatedAtMs = now,
                        finishedAtMs = now,
                        turns = updatedTurns
                    )
                } else {
                    null
                }
            }
            if (activeStealthDriver != null && idleCleanupJob == null) {
                scheduleIdleCleanupLocked(errGeneration)
            }
            persistRecordLocked(rec)
            _selectedRunId.value = runId
            _state.update {
                it.copy(
                    activeRunId = runId,
                    isRunning = false,
                    currentGoal = goal,
                    statusBanner = "Error",
                    errorMessage = message,
                    pendingQuestion = null
                )
            }
        }
        oldConfirmation?.complete(null)
        oldActiveJob?.cancel()
    }

    private fun failCurrentRun(
        errorMessage: String,
        keepParkedIfAlive: Boolean = false,
        expectedGeneration: Long? = null,
        expectedRunId: String? = null
    ) {
        if (expectedGeneration != null && runGeneration.get() != expectedGeneration) return
        Log.e("TapUseAI", "ERROR: $errorMessage")
        val endMs = System.currentTimeMillis()
        val driverSnapshot = synchronized(runtimeLock) {
            if (expectedGeneration != null && runGeneration.get() != expectedGeneration) return
            activeStealthDriver
        }
        val driverAlive = keepParkedIfAlive && driverSnapshot?.isDisplayAlive() == true
        val driverToCleanup: VirtualDisplayDriver?
        synchronized(runtimeLock) {
            if (expectedGeneration != null && runGeneration.get() != expectedGeneration) return
            val keepParked = driverAlive && activeStealthDriver === driverSnapshot
            val parkedSession = if (keepParked) activeStealthSessionId else null
            val parkedDispId = if (keepParked) driverSnapshot?.displayId ?: -1 else -1
            if (keepParked) {
                scheduleIdleCleanupLocked(expectedGeneration ?: runGeneration.get())
                driverToCleanup = null
            } else {
                driverToCleanup = activeStealthDriver
                activeStealthDriver = null
                activeStealthSessionId = null
            }
            updateCurrentRecordLocked(expectedRunId = expectedRunId) { rec ->
                val updatedTurns = updateLatestTurn(rec.effectiveTurns()) { last ->
                    last.copy(finishedAtMs = endMs, errorMessage = errorMessage)
                }
                rec.copy(
                    status = TaskRunStatus.ERROR,
                    updatedAtMs = endMs,
                    finishedAtMs = endMs,
                    errorMessage = errorMessage,
                    turns = updatedTurns
                )
            }
            _state.update {
                it.copy(
                    isRunning = false,
                    parkedStealthSessionId = parkedSession,
                    virtualDisplayId = parkedDispId,
                    statusBanner = "Error",
                    errorMessage = errorMessage,
                    pendingQuestion = null
                )
            }
        }
        driverToCleanup?.let { runCatching { it.cleanup() } }
    }

    fun replyToConfirmation(reply: String?) {
        val deferred = synchronized(runtimeLock) {
            confirmationDeferred.also { confirmationDeferred = null }
        }
        deferred?.complete(reply)
    }

    fun stop(releaseBackgroundScreen: Boolean = false) {
        val stopGeneration: Long
        val oldConfirmation: CompletableDeferred<String?>?
        val oldActiveJob: Job?
        val driverSnapshot: VirtualDisplayDriver?
        synchronized(runtimeLock) {
            stopGeneration = runGeneration.incrementAndGet()
            oldConfirmation = confirmationDeferred
            confirmationDeferred = null
            oldActiveJob = activeJob
            activeJob = null
            driverSnapshot = activeStealthDriver
        }
        oldConfirmation?.complete(null)
        oldActiveJob?.cancel()

        val driverAlive = !releaseBackgroundScreen && driverSnapshot?.isDisplayAlive() == true
        val oldIdleJob: Job?
        val driverToCleanup: VirtualDisplayDriver?
        val endMs = System.currentTimeMillis()
        synchronized(runtimeLock) {
            if (runGeneration.get() != stopGeneration) return
            val keepParked = driverAlive && activeStealthDriver === driverSnapshot
            val parkedSession = if (keepParked) activeStealthSessionId else null
            val parkedDispId = if (keepParked) driverSnapshot?.displayId ?: -1 else -1
            if (keepParked) {
                oldIdleJob = null
                scheduleIdleCleanupLocked(stopGeneration)
                driverToCleanup = null
            } else {
                oldIdleJob = idleCleanupJob
                idleCleanupJob = null
                driverToCleanup = activeStealthDriver
                activeStealthDriver = null
                activeStealthSessionId = null
            }
            updateCurrentRecordLocked { rec ->
                if (rec.status == TaskRunStatus.RUNNING) {
                    val updatedTurns = updateLatestTurn(rec.effectiveTurns()) { last ->
                        last.copy(finishedAtMs = endMs, summary = last.summary ?: "Paused by user. Send a follow-up to continue.")
                    }
                    rec.copy(
                        status = TaskRunStatus.STOPPED,
                        updatedAtMs = endMs,
                        finishedAtMs = endMs,
                        turns = updatedTurns
                    )
                } else {
                    null
                }
            }
            _state.update {
                it.copy(
                    isRunning = false,
                    parkedStealthSessionId = parkedSession,
                    virtualDisplayId = parkedDispId,
                    statusBanner = if (keepParked) "Paused · Screen parked" else "Stopped",
                    pendingQuestion = null
                )
            }
        }
        oldIdleJob?.cancel()
        driverToCleanup?.let { runCatching { it.cleanup() } }
    }

    fun clearHistory() {
        if (_state.value.isRunning) return
        closeBackgroundScreen()
        synchronized(runtimeLock) {
            if (_state.value.isRunning) return
            currentRecord = null
            _history.value = historyRepo?.clearAll() ?: emptyList()
            _selectedRunId.value = null
            _state.value = AgentUiState()
        }
    }

    private fun updateStateIfGeneration(
        expectedGeneration: Long,
        transform: (AgentUiState) -> AgentUiState
    ) {
        synchronized(runtimeLock) {
            if (runGeneration.get() != expectedGeneration) return
            _state.update(transform)
        }
    }

    private fun updateCurrentRecordLocked(
        expectedRunId: String? = null,
        transform: (TaskRunRecord) -> TaskRunRecord?
    ) {
        val rec = currentRecord ?: return
        if (expectedRunId != null && rec.id != expectedRunId) return
        val updated = transform(rec) ?: return
        persistRecordLocked(updated)
    }

    private fun persistRecordLocked(record: TaskRunRecord) {
        currentRecord = record
        val updated = historyRepo?.upsert(record) ?: run {
            val cur = _history.value.toMutableList()
            val idx = cur.indexOfFirst { it.id == record.id }
            if (idx >= 0) cur[idx] = record else cur.add(0, record)
            cur
        }
        _history.value = updated
    }

    private fun cleanupStealthDriverIfGeneration(expectedGeneration: Long? = null) {
        val toCleanup = synchronized(runtimeLock) {
            if (expectedGeneration != null && runGeneration.get() != expectedGeneration) {
                return
            }
            val driver = activeStealthDriver
            activeStealthDriver = null
            activeStealthSessionId = null
            driver
        }
        toCleanup?.let {
            runCatching { it.cleanup() }
        }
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
