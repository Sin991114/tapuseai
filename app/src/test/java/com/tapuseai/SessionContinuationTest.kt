package com.tapuseai

import com.tapuseai.brain.BrainCallbacks
import com.tapuseai.brain.DeviceDriver
import com.tapuseai.brain.OnDeviceBrain
import com.tapuseai.brain.SessionContinuation
import com.tapuseai.brain.StepRecord
import com.tapuseai.data.AgentSettings
import com.tapuseai.data.SessionTurn
import com.tapuseai.data.TaskRunRecord
import com.tapuseai.data.TaskRunStatus
import com.tapuseai.llm.AgentPrompts
import com.tapuseai.llm.LlmProvider
import com.tapuseai.llm.LlmTurnRequest
import com.tapuseai.llm.LlmTurnResult
import com.tapuseai.protocol.ActionResult
import com.tapuseai.protocol.AgentAction
import com.tapuseai.protocol.AgentDecision
import com.tapuseai.protocol.ScreenObservation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionContinuationTest {

    @Test
    fun legacyTaskRunRecordSynthesizesSingleTurn() {
        val legacy = TaskRunRecord(
            id = "legacy-1",
            goal = "Open Star Rail dailies",
            status = TaskRunStatus.COMPLETED,
            startedAtMs = 1000L,
            finishedAtMs = 2000L,
            finalSummary = "Claimed assignments"
        )
        val turns = legacy.effectiveTurns()
        assertEquals(1, turns.size)
        assertEquals(1, turns[0].turnIndex)
        assertEquals("Open Star Rail dailies", turns[0].prompt)
        assertEquals("Claimed assignments", turns[0].summary)
    }

    @Test
    fun onDeviceBrainCarriesContextAndStepOffsetsAcrossTurns() = runTest {
        var capturedPrompt = ""
        val recordedSteps = mutableListOf<StepRecord>()
        var finalSummary: String? = null
        var finalTotalPromptTokens = 0
        var finalTotalOutputTokens = 0

        val driver = object : DeviceDriver {
            override suspend fun observe(includeScreenshot: Boolean): ScreenObservation {
                return ScreenObservation(
                    timestampMs = 1000L,
                    screenWidthPx = 1600,
                    screenHeightPx = 900,
                    isWideScreen = true,
                    isSplitScreen = false,
                    targetWindows = emptyList(),
                    elements = emptyList(),
                    textSnippets = emptyList(),
                    compactUiPrompt = "PURE_VISION_GAME_MODE"
                )
            }

            override suspend fun execute(
                action: AgentAction,
                observation: ScreenObservation,
                preferAdjacentSplit: Boolean
            ): ActionResult = ActionResult(true, "Tapped (${action.x}, ${action.y})")
        }

        val provider = object : LlmProvider {
            override val name = "MockGemini"
            override suspend fun nextDecision(request: LlmTurnRequest): LlmTurnResult {
                if (request.stepIndex == 1) {
                    capturedPrompt = AgentPrompts.buildUserPrompt(request)
                    assertEquals(listOf("Assignments claimed"), request.scratchpad)
                    return LlmTurnResult(
                        decision = AgentDecision(
                            thought = "Tap Daily Training chest",
                            scratchpadAppend = "Claimed 500/500 Daily Training rewards",
                            action = AgentAction(type = "tap_xy", x = 880, y = 120)
                        ),
                        rawResponseText = "{}",
                        promptTokens = 50,
                        outputTokens = 20
                    )
                }
                return LlmTurnResult(
                    decision = AgentDecision(
                        thought = "All rewards claimed",
                        action = AgentAction(type = "finish", message = "All 500/500 rewards claimed!")
                    ),
                    rawResponseText = "{}",
                    promptTokens = 40,
                    outputTokens = 15
                )
            }
        }

        val continuation = SessionContinuation(
            originalGoal = "Complete Star Rail dailies",
            previousTurns = listOf(
                SessionTurn(
                    turnIndex = 1,
                    prompt = "Complete Star Rail dailies",
                    startedAtMs = 1000L,
                    finishedAtMs = 5000L,
                    summary = "Claimed assignments but stopped before Daily Training."
                )
            ),
            initialScratchpad = listOf("Assignments claimed"),
            initialHistory = listOf("Step 12: tap_xy(500, 800) -> OK"),
            startingStepOffset = 12,
            turnIndex = 2,
            initialPromptTokens = 1000,
            initialOutputTokens = 200,
            liveScreenReused = true,
            lastActivePackage = "com.HoYoverse.hkrpgoversea"
        )

        val brain = OnDeviceBrain(
            driver = driver,
            provider = provider,
            settings = AgentSettings(maxSteps = 5, sendScreenshot = false),
            callbacks = object : BrainCallbacks {
                override fun onStatus(banner: String) {}
                override fun onObservation(somBase64: String?, isWideScreen: Boolean, isSplitScreen: Boolean, activeApp: String) {}
                override fun onStep(record: StepRecord, scratchpadSnapshot: List<String>, totalPromptTokens: Int, totalOutputTokens: Int) {
                    recordedSteps.add(record)
                    finalTotalPromptTokens = totalPromptTokens
                    finalTotalOutputTokens = totalOutputTokens
                }
                override fun onFinished(summary: String) { finalSummary = summary }
                override fun onError(errorMessage: String) { throw AssertionError("Unexpected error: $errorMessage") }
                override suspend fun awaitUserConfirmation(question: String): String? = null
            }
        )

        brain.run("还没领每日实训宝箱，继续领完", continuation)

        assertTrue(capturedPrompt.contains("SESSION_CONTINUATION_CONTEXT"))
        assertTrue(capturedPrompt.contains("SAME hidden VirtualDisplay is STILL ACTIVE"))
        assertTrue(capturedPrompt.contains("Assignments claimed"))
        assertEquals(2, recordedSteps.size)
        assertEquals(13, recordedSteps[0].stepIndex)
        assertEquals(2, recordedSteps[0].turnIndex)
        assertEquals(14, recordedSteps[1].stepIndex)
        assertEquals(2, recordedSteps[1].turnIndex)
        assertEquals("All 500/500 rewards claimed!", finalSummary)
        assertEquals(1090, finalTotalPromptTokens)
        assertEquals(235, finalTotalOutputTokens)
    }
}
