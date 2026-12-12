package com.tapuseai

import com.tapuseai.brain.BrainCallbacks
import com.tapuseai.brain.DeviceDriver
import com.tapuseai.brain.OnDeviceBrain
import com.tapuseai.brain.StepLoopGuard
import com.tapuseai.brain.StepRecord
import com.tapuseai.data.AgentSettings
import com.tapuseai.llm.LlmProvider
import com.tapuseai.llm.LlmTurnRequest
import com.tapuseai.llm.LlmTurnResult
import com.tapuseai.perception.FrameDiffUtils
import com.tapuseai.protocol.ActionResult
import com.tapuseai.protocol.AgentAction
import com.tapuseai.protocol.AgentDecision
import com.tapuseai.protocol.LumaFingerprint
import com.tapuseai.protocol.NormRect
import com.tapuseai.protocol.PixelRect
import com.tapuseai.protocol.ScreenObservation
import com.tapuseai.protocol.UiElement
import com.tapuseai.protocol.WindowSnapshot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StepLoopGuardTest {

    private fun solidFingerprint(luma: Int): LumaFingerprint {
        return LumaFingerprint(IntArray(FrameDiffUtils.DEFAULT_GRID_W * FrameDiffUtils.DEFAULT_GRID_H) { luma })
    }

    private fun slightlyChangedFingerprint(baseLuma: Int, changedCells: Int, newLuma: Int = 220): LumaFingerprint {
        val arr = IntArray(FrameDiffUtils.DEFAULT_GRID_W * FrameDiffUtils.DEFAULT_GRID_H) { idx ->
            if (idx < changedCells) newLuma else baseLuma
        }
        return LumaFingerprint(arr)
    }

    private fun makeObs(
        fp: LumaFingerprint?,
        pkg: String = "com.google.android.keep",
        elemText: String = "Note",
        includeWindow: Boolean = true
    ): ScreenObservation {
        val win = if (includeWindow) {
            listOf(WindowSnapshot(1, pkg, "", PixelRect(0, 0, 1080, 2160), NormRect(0, 0, 1000, 1000), true))
        } else emptyList()
        val elems = if (includeWindow) {
            listOf(
                UiElement(
                    id = 1,
                    windowId = 1,
                    packageName = pkg,
                    role = "Input",
                    text = elemText,
                    clickable = true,
                    editable = true,
                    boundsPx = PixelRect(100, 300, 900, 500),
                    boundsNorm = NormRect(92, 138, 833, 231)
                )
            )
        } else emptyList()
        return ScreenObservation(
            timestampMs = 1L,
            screenWidthPx = 1080,
            screenHeightPx = 2160,
            isWideScreen = false,
            isSplitScreen = false,
            targetWindows = win,
            elements = elems,
            textSnippets = emptyList(),
            compactUiPrompt = "SCREEN",
            frameLumaFingerprint = fp
        )
    }

    @Test
    fun circuitBreakerTripsAfterTwoConsecutiveSub3PercentStepsAndHardBlocksRepeat() = runTest {
        val executedOnDevice = mutableListOf<String>()
        val capturedAlerts = mutableListOf<String?>()
        val recordedSteps = mutableListOf<StepRecord>()
        var frameChangedNow = false

        val fpStaticA = solidFingerprint(40)
        // 5 cells out of 576 = 0.87% (< 3%)
        val fpStaticB = slightlyChangedFingerprint(40, changedCells = 5, newLuma = 180)
        // 150 cells out of 576 = 26% (>= 3%)
        val fpChanged = slightlyChangedFingerprint(40, changedCells = 150, newLuma = 210)

        var obsCount = 0
        val driver = object : DeviceDriver {
            override suspend fun observe(includeScreenshot: Boolean): ScreenObservation {
                obsCount++
                val fp = when {
                    frameChangedNow -> fpChanged
                    obsCount % 2 == 0 -> fpStaticB
                    else -> fpStaticA
                }
                return makeObs(fp = fp, elemText = if (frameChangedNow) "Changed Screen" else "Stuck Screen")
            }

            override suspend fun execute(
                action: AgentAction,
                observation: ScreenObservation,
                preferAdjacentSplit: Boolean
            ): ActionResult {
                executedOnDevice.add("${action.type}:${action.x ?: action.elementId ?: action.direction}")
                if (action.type == "scroll") {
                    frameChangedNow = true
                }
                return ActionResult(true, "OK ${action.type}")
            }
        }

        val provider = object : LlmProvider {
            override val name = "MockLoopingLlm"
            override suspend fun nextDecision(request: LlmTurnRequest): LlmTurnResult {
                capturedAlerts.add(request.guardAlert)
                val decision = when (request.stepIndex) {
                    // Step 1: tap_xy(500, 800) -> screen changes < 3%
                    1 -> AgentDecision(thought = "Try tap", action = AgentAction(type = "tap_xy", x = 500, y = 800))
                    // Step 2: tap_xy(505, 804) -> screen STILL changes < 3% (now 2 consecutive stagnant steps!)
                    2 -> AgentDecision(thought = "Try tap again", action = AgentAction(type = "tap_xy", x = 505, y = 804))
                    // Step 3: model stubbornly repeats near-identical tap_xy(502, 801) -> MUST BE HARD-BLOCKED!
                    3 -> AgentDecision(thought = "Repeat stubbornly", action = AgentAction(type = "tap_xy", x = 502, y = 801))
                    // Step 4: model switches strategy to scroll -> ALLOWED & changes frame >= 3%!
                    4 -> AgentDecision(thought = "Switch strategy to scroll", action = AgentAction(type = "scroll", direction = "down"))
                    // Step 5: frame changed 26% -> finish allowed!
                    else -> AgentDecision(thought = "Verified new screen", action = AgentAction(type = "finish", message = "Recovered and finished"))
                }
                return LlmTurnResult(decision, "{}", promptTokens = 100, outputTokens = 20)
            }
        }

        var finishedMsg: String? = null
        val brain = OnDeviceBrain(
            driver = driver,
            provider = provider,
            settings = AgentSettings(maxSteps = 8, sendScreenshot = true),
            callbacks = object : BrainCallbacks {
                override fun onStatus(banner: String) {}
                override fun onObservation(somBase64: String?, isWideScreen: Boolean, isSplitScreen: Boolean, activeApp: String) {}
                override fun onStep(record: StepRecord, scratchpadSnapshot: List<String>, totalPromptTokens: Int, totalOutputTokens: Int) {
                    recordedSteps.add(record)
                }
                override fun onFinished(summary: String) { finishedMsg = summary }
                override fun onError(errorMessage: String) { throw AssertionError("Unexpected error: $errorMessage") }
                override suspend fun awaitUserConfirmation(question: String): String? = null
            }
        )

        brain.run("Open menu and scroll")

        // Step 3's stubborn repeat MUST NOT have executed on device!
        assertEquals(listOf("tap_xy:500", "tap_xy:505", "scroll:down"), executedOnDevice)
        // Step 3 must have received CIRCUIT_BREAKER_TRIPPED alert
        assertNotNull(capturedAlerts[2])
        assertTrue(capturedAlerts[2]!!.contains("CIRCUIT_BREAKER_TRIPPED"))
        // Step 3 recorded a hard-blocked circuit_breaker step
        assertEquals("circuit_breaker(blocked)", recordedSteps[2].actionSummary)
        assertFalse(recordedSteps[2].success)
        assertEquals("Recovered and finished", finishedMsg)
    }

    @Test
    fun typingSmallTextThatUpdatesUiTreeDoesNotFalseTriggerStagnantBreaker() {
        val guard = StepLoopGuard()
        val fpSame = solidFingerprint(240)

        val obs1 = makeObs(fp = fpSame, elemText = "")
        val a1 = guard.onNewObservation(1, obs1)
        assertFalse(a1.isStagnant)
        guard.recordStepExecution(1, obs1, listOf(AgentAction(type = "type_text", elementId = 1, text = "Hi")), true)

        // Pixels changed 0% on 32x18 grid, BUT UI text changed from "" -> "Hi" -> REAL PROGRESS!
        val obs2 = makeObs(fp = fpSame, elemText = "Hi")
        val a2 = guard.onNewObservation(2, obs2)
        assertFalse("UI text progress must not be flagged stagnant", a2.isStagnant)
        assertEquals(0, a2.consecutiveStagnantSteps)
    }

    @Test
    fun rejectsZeroEvidenceStep1FinishAndPostWriteUnverifiedFinish() = runTest {
        val recordedSteps = mutableListOf<StepRecord>()
        var phase = 0
        val fpA = solidFingerprint(30)
        val fpB = solidFingerprint(210) // 100% changed

        val driver = object : DeviceDriver {
            override suspend fun observe(includeScreenshot: Boolean): ScreenObservation {
                return when (phase) {
                    0 -> makeObs(fp = fpA, includeWindow = false) // Blank screen, no app
                    1 -> makeObs(fp = fpA, elemText = "")         // Keep open, empty note
                    2 -> makeObs(fp = fpA, elemText = "")         // Still empty after type_text (silent failure!)
                    else -> makeObs(fp = fpB, elemText = "Saved Summary") // Actually updated!
                }
            }

            override suspend fun execute(
                action: AgentAction,
                observation: ScreenObservation,
                preferAdjacentSplit: Boolean
            ): ActionResult {
                when (action.type) {
                    "open_app" -> phase = 1
                    "type_text" -> phase = if (phase == 1) 2 else 3
                }
                return ActionResult(true, "OK ${action.type}")
            }
        }

        val provider = object : LlmProvider {
            override val name = "MockEarlyStopper"
            override suspend fun nextDecision(request: LlmTurnRequest): LlmTurnResult {
                val decision = when (request.stepIndex) {
                    // Step 1: Hallucinated finish with 0 actions on empty screen -> MUST REJECT!
                    1 -> AgentDecision(thought = "Pretend done", action = AgentAction(type = "finish", message = "All done!"))
                    // Step 2: Same-batch [open_app, finish] without observing -> MUST REJECT finish!
                    2 -> AgentDecision(
                        thought = "Open and immediately finish",
                        actions = listOf(
                            AgentAction(type = "open_app", app = "Google Keep"),
                            AgentAction(type = "finish", message = "Premature batch finish")
                        )
                    )
                    // Step 3: type_text runs, but driver keeps screen static (phase 1 -> 2, 0% diff)
                    3 -> AgentDecision(
                        thought = "Type summary",
                        action = AgentAction(type = "type_text", elementId = 1, text = "Summary")
                    )
                    // Step 4: Model tries to finish even though screen changed 0% after type_text -> MUST REJECT!
                    4 -> AgentDecision(
                        thought = "Assume typed worked",
                        action = AgentAction(type = "finish", message = "Unverified finish")
                    )
                    // Step 5: Model retries type_text -> phase 2 -> 3 (100% diff + text updated)
                    5 -> AgentDecision(
                        thought = "Retry typing properly",
                        action = AgentAction(type = "type_text", elementId = 1, text = "Saved Summary")
                    )
                    // Step 6: Screen genuinely changed -> finish ALLOWED!
                    else -> AgentDecision(
                        thought = "Verified Saved Summary is visible",
                        action = AgentAction(type = "finish", message = "Verified and saved!")
                    )
                }
                return LlmTurnResult(decision, "{}", 50, 10)
            }
        }

        var finishedMsg: String? = null
        val brain = OnDeviceBrain(
            driver = driver,
            provider = provider,
            settings = AgentSettings(maxSteps = 8, sendScreenshot = true),
            callbacks = object : BrainCallbacks {
                override fun onStatus(banner: String) {}
                override fun onObservation(somBase64: String?, isWideScreen: Boolean, isSplitScreen: Boolean, activeApp: String) {}
                override fun onStep(record: StepRecord, scratchpadSnapshot: List<String>, totalPromptTokens: Int, totalOutputTokens: Int) {
                    recordedSteps.add(record)
                }
                override fun onFinished(summary: String) { finishedMsg = summary }
                override fun onError(errorMessage: String) { throw AssertionError("Unexpected error: $errorMessage") }
                override suspend fun awaitUserConfirmation(question: String): String? = null
            }
        )

        brain.run("Write summary to Google Keep")

        assertEquals("finish_rejected", recordedSteps[0].actionSummary)
        assertEquals("finish_rejected", recordedSteps[1].actionSummary)
        assertEquals("finish_rejected", recordedSteps[3].actionSummary)
        assertEquals("Verified and saved!", finishedMsg)
    }

    @Test
    fun circuitBreakerEscalatesToUserAfterRepeatedHardBlocksAndBlocksFinishWhileStuck() = runTest {
        var escalatedQuestion: String? = null
        var finishedMsg: String? = null
        val fpStatic = solidFingerprint(55)

        val driver = object : DeviceDriver {
            override suspend fun observe(includeScreenshot: Boolean): ScreenObservation =
                makeObs(fp = fpStatic, elemText = "Frozen Button")

            override suspend fun execute(
                action: AgentAction,
                observation: ScreenObservation,
                preferAdjacentSplit: Boolean
            ): ActionResult = ActionResult(true, "Tapped")
        }

        val provider = object : LlmProvider {
            override val name = "MockStubbornLlm"
            override suspend fun nextDecision(request: LlmTurnRequest): LlmTurnResult {
                val decision = when (request.stepIndex) {
                    1 -> AgentDecision(thought = "Tap 1", action = AgentAction(type = "tap_element", elementId = 1))
                    2 -> AgentDecision(thought = "Tap 2", action = AgentAction(type = "tap_element", elementId = 1))
                    // Step 3: circuit breaker active -> trying finish MUST be rejected
                    3 -> AgentDecision(thought = "Give up and finish", action = AgentAction(type = "finish", message = "Fake done"))
                    // Step 4: repeat dead tap -> hard block #1
                    4 -> AgentDecision(thought = "Repeat 1", action = AgentAction(type = "tap_element", elementId = 1))
                    // Step 5: repeat dead tap again -> hard block #2 -> escalates to awaitUserConfirmation!
                    else -> AgentDecision(thought = "Repeat 2", action = AgentAction(type = "tap_element", elementId = 1))
                }
                return LlmTurnResult(decision, "{}", 40, 10)
            }
        }

        val brain = OnDeviceBrain(
            driver = driver,
            provider = provider,
            settings = AgentSettings(maxSteps = 8, sendScreenshot = true),
            callbacks = object : BrainCallbacks {
                override fun onStatus(banner: String) {}
                override fun onObservation(somBase64: String?, isWideScreen: Boolean, isSplitScreen: Boolean, activeApp: String) {}
                override fun onStep(record: StepRecord, scratchpadSnapshot: List<String>, totalPromptTokens: Int, totalOutputTokens: Int) {}
                override fun onFinished(summary: String) { finishedMsg = summary }
                override fun onError(errorMessage: String) { throw AssertionError("Unexpected error: $errorMessage") }
                override suspend fun awaitUserConfirmation(question: String): String? {
                    escalatedQuestion = question
                    return null
                }
            }
        )

        brain.run("Click frozen button")

        assertNotNull("Expected circuit breaker escalation to user", escalatedQuestion)
        assertTrue(escalatedQuestion!!.contains("circuit breaker", ignoreCase = true))
        assertTrue(finishedMsg!!.contains("circuit breaker", ignoreCase = true))
    }

    @Test
    fun singleStagnantFinishRejectionDoesNotFalselyTripCircuitBreakerOrDeadlock() = runTest {
        val fpStatic = solidFingerprint(70)
        val recordedSteps = mutableListOf<StepRecord>()
        var finishedMsg: String? = null

        val driver = object : DeviceDriver {
            override suspend fun observe(includeScreenshot: Boolean): ScreenObservation =
                makeObs(fp = fpStatic, elemText = "Checkbox toggled")

            override suspend fun execute(
                action: AgentAction,
                observation: ScreenObservation,
                preferAdjacentSplit: Boolean
            ): ActionResult = ActionResult(true, "Tapped")
        }

        val provider = object : LlmProvider {
            override val name = "MockVerifyAfterSmallTap"
            override suspend fun nextDecision(request: LlmTurnRequest): LlmTurnResult {
                val decision = when (request.stepIndex) {
                    // Step 1: 1 mutating tap whose pixel diff is < 3%
                    1 -> AgentDecision(thought = "Toggle small switch", action = AgentAction(type = "tap_element", elementId = 1))
                    // Step 2: Try to finish -> Rule 4 rejects ONCE to force re-observation
                    2 -> AgentDecision(thought = "Looks done", action = AgentAction(type = "finish", message = "First finish"))
                    // Step 3: Screen is still static (because Step 2 ran NO action!); must NOT falsely trip breaker!
                    // Re-verified finish MUST now be ALLOWED instead of deadlocking until maxSteps!
                    else -> {
                        assertFalse(
                            "Single finish rejection must not falsely trip circuit breaker!",
                            request.guardAlert?.contains("CIRCUIT_BREAKER_TRIPPED") == true
                        )
                        AgentDecision(thought = "Re-verified screen", action = AgentAction(type = "finish", message = "Verified after re-check"))
                    }
                }
                return LlmTurnResult(decision, "{}", 30, 10)
            }
        }

        val brain = OnDeviceBrain(
            driver = driver,
            provider = provider,
            settings = AgentSettings(maxSteps = 6, sendScreenshot = true),
            callbacks = object : BrainCallbacks {
                override fun onStatus(banner: String) {}
                override fun onObservation(somBase64: String?, isWideScreen: Boolean, isSplitScreen: Boolean, activeApp: String) {}
                override fun onStep(record: StepRecord, scratchpadSnapshot: List<String>, totalPromptTokens: Int, totalOutputTokens: Int) {
                    recordedSteps.add(record)
                }
                override fun onFinished(summary: String) { finishedMsg = summary }
                override fun onError(errorMessage: String) { throw AssertionError("Unexpected error: $errorMessage") }
                override suspend fun awaitUserConfirmation(question: String): String? = null
            }
        )

        brain.run("Toggle switch")

        assertEquals("finish_rejected", recordedSteps[1].actionSummary)
        assertEquals("Verified after re-check", finishedMsg)
    }

    @Test
    fun blocksWaitFinishBypassAndStep1ActionGoalVerbalFinishWhileAllowingReadOnlyQuery() {
        val guard = StepLoopGuard()
        val fpA = solidFingerprint(40)
        val obsNonEmpty = makeObs(fp = fpA, elemText = "Home Launcher")

        // Step 1: Action goal ("Open Google News...") on non-empty screen with 0 actions -> REJECTED!
        guard.onNewObservation(1, obsNonEmpty)
        val step1ActionFinish = guard.checkFinishAllowed(
            observation = obsNonEmpty,
            sameTurnExecutedActions = emptyList(),
            scratchpadEmpty = true,
            isContinuation = false,
            stepIndex = 1,
            maxSteps = 10,
            goal = "Open Google News and save headlines"
        )
        assertTrue("Zero-action verbal finish on action goal must be rejected", step1ActionFinish is StepLoopGuard.FinishGateDecision.Rejected)

        // Read-only question on populated screen -> ALLOWED!
        val readOnlyGuard = StepLoopGuard()
        readOnlyGuard.onNewObservation(1, obsNonEmpty)
        val readOnlyFinish = readOnlyGuard.checkFinishAllowed(
            observation = obsNonEmpty,
            sameTurnExecutedActions = emptyList(),
            scratchpadEmpty = true,
            isContinuation = false,
            stepIndex = 1,
            maxSteps = 10,
            goal = "What is currently on my screen?"
        )
        assertTrue("Read-only screen question should be allowed to finish", readOnlyFinish is StepLoopGuard.FinishGateDecision.Allowed)

        // Same-batch [wait_until, finish] without re-observing -> REJECTED!
        val waitUntilFinish = readOnlyGuard.checkFinishAllowed(
            observation = obsNonEmpty,
            sameTurnExecutedActions = listOf(AgentAction(type = "wait_until", waitChange = true)),
            scratchpadEmpty = false,
            isContinuation = false,
            stepIndex = 2,
            maxSteps = 10,
            goal = "Complete battle"
        )
        assertTrue("[wait_until, finish] without observing must be rejected", waitUntilFinish is StepLoopGuard.FinishGateDecision.Rejected)

        // Failed type_text followed by [wait, finish] bypass attempt -> REJECTED!
        val bypassGuard = StepLoopGuard()
        bypassGuard.onNewObservation(1, obsNonEmpty)
        bypassGuard.recordStepExecution(1, obsNonEmpty, listOf(AgentAction(type = "type_text", text = "hi")), allSucceeded = false)
        bypassGuard.onNewObservation(2, obsNonEmpty)
        val waitBypass = bypassGuard.checkFinishAllowed(
            observation = obsNonEmpty,
            sameTurnExecutedActions = listOf(AgentAction(type = "wait", ms = 500)),
            scratchpadEmpty = false,
            isContinuation = false,
            stepIndex = 2,
            maxSteps = 10,
            goal = "Write note"
        )
        assertTrue("[wait, finish] after failed write must be rejected", waitBypass is StepLoopGuard.FinishGateDecision.Rejected)
    }

    @Test
    fun sameTurnScratchpadAppendCannotBypassStep1ZeroActionFinishAndRollingWindowBlocks3StepCycle() = runTest {
        // Part 1: Same-turn scratchpad_append on Step 1 must NOT bypass Rule 2 zero-evidence finish block
        val recordedSteps = mutableListOf<StepRecord>()
        var phase = 0
        val fpA = solidFingerprint(25)
        val fpB = solidFingerprint(200)

        val driver = object : DeviceDriver {
            override suspend fun observe(includeScreenshot: Boolean): ScreenObservation =
                if (phase == 0) makeObs(fp = fpA, includeWindow = false)
                else makeObs(fp = fpB, elemText = "News Loaded")

            override suspend fun execute(
                action: AgentAction,
                observation: ScreenObservation,
                preferAdjacentSplit: Boolean
            ): ActionResult {
                if (action.type == "open_app") phase = 1
                return ActionResult(true, "Opened")
            }
        }

        val provider = object : LlmProvider {
            override val name = "MockScratchpadBypassLlm"
            override suspend fun nextDecision(request: LlmTurnRequest): LlmTurnResult {
                val decision = when (request.stepIndex) {
                    1 -> AgentDecision(
                        thought = "Try bypassing Step 1 finish via scratchpad_append",
                        scratchpadAppend = "Hallucinated note on blank screen",
                        action = AgentAction(type = "finish", message = "Fake done")
                    )
                    2 -> AgentDecision(
                        thought = "Actually open app",
                        action = AgentAction(type = "open_app", app = "Google News")
                    )
                    else -> AgentDecision(
                        thought = "Now verified",
                        action = AgentAction(type = "finish", message = "Actually done")
                    )
                }
                return LlmTurnResult(decision, "{}", 20, 10)
            }
        }

        var finishedMsg: String? = null
        val brain = OnDeviceBrain(
            driver = driver,
            provider = provider,
            settings = AgentSettings(maxSteps = 5, sendScreenshot = true),
            callbacks = object : BrainCallbacks {
                override fun onStatus(banner: String) {}
                override fun onObservation(somBase64: String?, isWideScreen: Boolean, isSplitScreen: Boolean, activeApp: String) {}
                override fun onStep(record: StepRecord, scratchpadSnapshot: List<String>, totalPromptTokens: Int, totalOutputTokens: Int) {
                    recordedSteps.add(record)
                }
                override fun onFinished(summary: String) { finishedMsg = summary }
                override fun onError(errorMessage: String) { throw AssertionError("Unexpected error: $errorMessage") }
                override suspend fun awaitUserConfirmation(question: String): String? = null
            }
        )

        brain.run("Open Google News")
        assertEquals("finish_rejected", recordedSteps[0].actionSummary)
        assertEquals("Actually done", finishedMsg)

        // Part 2: 3-action stagnant cycle (A -> B -> C -> A) must be blocked by the 3-step rolling window
        val guard = StepLoopGuard()
        val staticObs = makeObs(fp = fpA, elemText = "Stuck")
        val actA = AgentAction(type = "tap_element", elementId = 1)
        val actB = AgentAction(type = "scroll", direction = "down")
        val actC = AgentAction(type = "press_back")

        guard.onNewObservation(1, staticObs)
        guard.recordStepExecution(1, staticObs, listOf(actA), true)
        guard.onNewObservation(2, staticObs) // stagnant=1
        guard.recordStepExecution(2, staticObs, listOf(actB), true)
        guard.onNewObservation(3, staticObs) // stagnant=2 (tripped)
        guard.recordStepExecution(3, staticObs, listOf(actC), true)
        val assess4 = guard.onNewObservation(4, staticObs) // stagnant=3
        assertEquals(3, assess4.consecutiveStagnantSteps)
        val cycleDecision = guard.checkActionAllowed(listOf(actA))
        assertTrue("3-step stagnant cycle repeating A must be hard-blocked", cycleDecision is StepLoopGuard.ActionGateDecision.HardBlocked)
    }
}
