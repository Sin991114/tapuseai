package com.tapuseai

import com.tapuseai.brain.BrainCallbacks
import com.tapuseai.brain.DeviceDriver
import com.tapuseai.brain.OnDeviceBrain
import com.tapuseai.brain.StepRecord
import com.tapuseai.data.AgentSettings
import com.tapuseai.llm.AgentPrompts
import com.tapuseai.llm.GrokProvider
import com.tapuseai.llm.LlmProvider
import com.tapuseai.llm.LlmResponseParser
import com.tapuseai.llm.LlmTurnRequest
import com.tapuseai.llm.LlmTurnResult
import com.tapuseai.perception.FrameDiffUtils
import com.tapuseai.perception.GameModeUtils
import com.tapuseai.perception.OcrElementBuilder
import com.tapuseai.perception.UiNodeFilter
import com.tapuseai.protocol.ActionResult
import com.tapuseai.protocol.AgentAction
import com.tapuseai.protocol.AgentDecision
import com.tapuseai.protocol.ScreenObservation
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FastGameEngineTest {

    @Test
    fun ocrBuilderScalesCoordinatesFiltersNoiseAndSortsByRows() {
        val raw = listOf(
            // Bottom-right button in 1280x720 bitmap coordinates -> should map to 1600x900
            OcrElementBuilder.RawOcrItem("再来一次", left = 960, top = 600, right = 1152, bottom = 648),
            // Duplicate overlapping box for same text
            OcrElementBuilder.RawOcrItem("再来一次", left = 962, top = 602, right = 1150, bottom = 646),
            // Bottom-left button on same row (slightly offset Y) -> should sort BEFORE 再来一次
            OcrElementBuilder.RawOcrItem("退出关卡", left = 128, top = 606, right = 320, bottom = 650),
            // Top-left header
            OcrElementBuilder.RawOcrItem("挑战成功", left = 560, top = 72, right = 720, bottom = 126),
            // Punctuation noise -> should be filtered out
            OcrElementBuilder.RawOcrItem("...", left = 100, top = 100, right = 140, bottom = 120),
            // Single close marker -> should be kept
            OcrElementBuilder.RawOcrItem("×", left = 1200, top = 36, right = 1240, bottom = 76)
        )

        val elements = OcrElementBuilder.buildElements(
            items = raw,
            bitmapWidth = 1280,
            bitmapHeight = 720,
            displayWidth = 1600,
            displayHeight = 900,
            windowId = 14,
            packageName = "com.HoYoverse.hkrpgoversea"
        )

        assertEquals(4, elements.size)
        // Top row first: × (centerY=70) -> 挑战成功 (centerY=124) -> bottom row left-to-right: 退出关卡 -> 再来一次
        assertEquals("×", elements[0].text)
        assertEquals("挑战成功", elements[1].text)
        assertEquals("退出关卡", elements[2].text)
        assertEquals("再来一次", elements[3].text)

        // Verify exact 1280x720 -> 1600x900 scaling (x1.25) on 再来一次
        val retry = elements[3]
        assertEquals(4, retry.id)
        assertEquals(1200, retry.boundsPx.left)
        assertEquals(750, retry.boundsPx.top)
        assertEquals(1440, retry.boundsPx.right)
        assertEquals(810, retry.boundsPx.bottom)
        assertEquals(825, retry.boundsNorm.centerX)
        assertEquals(866, retry.boundsNorm.centerY)
    }

    @Test
    fun ocrTextMatcherHandlesChineseEnglishSpacesAndWrappedLines() {
        val observed = listOf("战斗胜利", "再 来 一 次", "Challenge", "Again", "退出关卡")
        assertEquals("再来一次", OcrElementBuilder.matchesAnyTarget(observed, listOf("再来一次", "Exit")))
        assertEquals("challenge again", OcrElementBuilder.matchesAnyTarget(observed, listOf("challenge again")))
        assertEquals("Challenge Again", OcrElementBuilder.matchesAnyTarget(listOf("challenge", "again"), listOf("Challenge Again")))
        assertNull(OcrElementBuilder.matchesAnyTarget(observed, listOf("一键领取", "Dispatch Again")))
    }

    @Test
    fun frameDiffDetectsTransitionsWithoutFalsePositives() {
        val baseline = IntArray(32 * 18) { 40 }
        val slightJitter = IntArray(32 * 18) { idx -> if (idx % 2 == 0) 46 else 35 }
        val victoryPopup = IntArray(32 * 18) { idx -> if (idx < 220) 210 else 42 }

        assertEquals(0f, FrameDiffUtils.computeChangedCellRatio(baseline, baseline), 0.001f)
        assertEquals(0f, FrameDiffUtils.computeChangedCellRatio(baseline, slightJitter), 0.001f)
        assertTrue(FrameDiffUtils.computeChangedCellRatio(baseline, victoryPopup) > 0.35f)
    }

    @Test
    fun parsesBatchedActionsAndWaitUntilJson() {
        val batchJson = """
            {
              "thought": "Claim rewards, dismiss banner, dispatch again",
              "actions": [
                {"type": "tap_element", "element_id": 5},
                {"type": "wait", "ms": 700},
                {"type": "tap_xy", "x": 500, "y": 900},
                {"type": "tap_element", "element_id": 6}
              ]
            }
        """.trimIndent()

        val batchDecision = LlmResponseParser.parseDecision(batchJson)
        assertEquals(4, batchDecision.resolvedActions().size)
        assertEquals("tap_element", batchDecision.action.type)
        assertEquals(5, batchDecision.action.elementId)

        val waitUntilJson = """
            {
              "thought": "Wait for Auto-Battle completion at 0 tokens",
              "action": {
                "type": "wait_until",
                "any_text": ["再来一次", "退出关卡", "Challenge Again"],
                "wait_change": false,
                "ms": 180000,
                "poll_ms": 3000
              }
            }
        """.trimIndent()
        val waitDecision = LlmResponseParser.parseDecision(waitUntilJson)
        assertEquals("wait_until", waitDecision.action.type)
        assertEquals(3, waitDecision.action.anyText?.size)
        assertEquals(180_000L, waitDecision.action.ms)
        assertEquals(3000L, waitDecision.action.pollMs)
    }

    @Test
    fun gameSystemPromptAndCompactOcrPromptSaveSignificantTokens() {
        assertTrue(
            "GAME_SYSTEM_PROMPT should be substantially shorter than general SYSTEM_PROMPT",
            AgentPrompts.GAME_SYSTEM_PROMPT.length < AgentPrompts.SYSTEM_PROMPT.length * 0.72
        )

        val ocrElems = OcrElementBuilder.buildElements(
            items = listOf(
                OcrElementBuilder.RawOcrItem("一键领取", 800, 600, 960, 640),
                OcrElementBuilder.RawOcrItem("再次派遣", 1000, 600, 1160, 640)
            ),
            bitmapWidth = 1280,
            bitmapHeight = 720,
            displayWidth = 1600,
            displayHeight = 900,
            windowId = 14,
            packageName = "com.HoYoverse.hkrpgoversea"
        )
        val compact = UiNodeFilter.formatCompactPrompt(
            screenWidth = 1600,
            screenHeight = 900,
            isWideScreen = true,
            isSplitScreen = false,
            windows = emptyList(),
            elements = ocrElems,
            snippets = emptyList()
        )
        assertTrue(compact.contains("green OCR boxes"))
        assertTrue(compact.contains("[1] (687,861) \"一键领取\""))

        // Verify GrokProvider selects GAME_SYSTEM_PROMPT when isGameMode=true
        val obs = ScreenObservation(
            timestampMs = 1L,
            screenWidthPx = 1600,
            screenHeightPx = 900,
            isWideScreen = true,
            isSplitScreen = false,
            targetWindows = emptyList(),
            elements = ocrElems,
            textSnippets = emptyList(),
            compactUiPrompt = compact
        )
        val payload = GrokProvider("xai-key", "grok-4-fast-non-reasoning").buildRequestPayload(
            LlmTurnRequest(
                goal = "星铁每日",
                stepIndex = 1,
                maxSteps = 60,
                observation = obs,
                scratchpad = emptyList(),
                history = emptyList(),
                isGameMode = true
            )
        )
        val sysMsg = payload["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
        assertTrue(sysMsg.contains("TapUseAI Game Agent"))
    }

    @Test
    fun smartWaitClampingSupports3MinuteAutoBattle() {
        assertEquals(60_000L, GameModeUtils.clampSmartWaitMs(null))
        assertEquals(3_000L, GameModeUtils.clampSmartWaitMs(500L))
        assertEquals(180_000L, GameModeUtils.clampSmartWaitMs(180_000L))
        assertEquals(180_000L, GameModeUtils.clampSmartWaitMs(600_000L))
        assertEquals(2_500L, GameModeUtils.clampPollMs(null))
        assertEquals(1_000L, GameModeUtils.clampPollMs(200L))
        assertEquals(10_000L, GameModeUtils.clampPollMs(30_000L))
    }

    @Test
    fun onDeviceBrainExecutesBatchStopsOnFailureAndStreamsWaitProgress() = runTest {
        val executed = mutableListOf<String>()
        val statusUpdates = mutableListOf<String>()
        val recordedSteps = mutableListOf<StepRecord>()
        var observedGameModeFlag = false

        val driver = object : DeviceDriver {
            override suspend fun observe(includeScreenshot: Boolean): ScreenObservation {
                return ScreenObservation(
                    timestampMs = 1L,
                    screenWidthPx = 1600,
                    screenHeightPx = 900,
                    isWideScreen = true,
                    isSplitScreen = false,
                    targetWindows = emptyList(),
                    elements = emptyList(),
                    textSnippets = emptyList(),
                    compactUiPrompt = "OCR_HYBRID_GAME_MODE"
                )
            }

            override suspend fun execute(
                action: AgentAction,
                observation: ScreenObservation,
                preferAdjacentSplit: Boolean
            ): ActionResult = execute(action, observation, preferAdjacentSplit) {}

            override suspend fun execute(
                action: AgentAction,
                observation: ScreenObservation,
                preferAdjacentSplit: Boolean,
                onProgress: (String) -> Unit
            ): ActionResult {
                executed.add(action.type)
                if (action.type == "wait_until") {
                    onProgress("0-token local wait: 3s/180s for [再来一次] (check #1)")
                    return ActionResult(true, "Matched '再来一次' after 3s (1 check, 0 tokens)")
                }
                if (action.type == "tap_xy" && action.x == 999) {
                    return ActionResult(false, "Simulated failure")
                }
                return ActionResult(true, "OK ${action.type}")
            }
        }

        val provider = object : LlmProvider {
            override val name = "MockGrok"
            override suspend fun nextDecision(request: LlmTurnRequest): LlmTurnResult {
                observedGameModeFlag = request.isGameMode
                return when (request.stepIndex) {
                    1 -> LlmTurnResult(
                        decision = AgentDecision(
                            thought = "Start battle and wait locally",
                            actions = listOf(
                                AgentAction(type = "tap_element", elementId = 3),
                                AgentAction(type = "wait_until", anyText = listOf("再来一次"), ms = 180_000L)
                            )
                        ),
                        rawResponseText = "{}",
                        promptTokens = 400,
                        outputTokens = 40
                    )
                    2 -> LlmTurnResult(
                        decision = AgentDecision(
                            thought = "Batch with failure in the middle should halt early",
                            actions = listOf(
                                AgentAction(type = "tap_xy", x = 999, y = 500),
                                AgentAction(type = "tap_xy", x = 100, y = 100) // Must NOT run!
                            )
                        ),
                        rawResponseText = "{}",
                        promptTokens = 400,
                        outputTokens = 40
                    )
                    else -> LlmTurnResult(
                        decision = AgentDecision(
                            thought = "Done",
                            action = AgentAction(type = "finish", message = "Star Rail daily complete")
                        ),
                        rawResponseText = "{}",
                        promptTokens = 350,
                        outputTokens = 30
                    )
                }
            }
        }

        val brain = OnDeviceBrain(
            driver = driver,
            provider = provider,
            settings = AgentSettings(maxSteps = 5, sendScreenshot = false),
            callbacks = object : BrainCallbacks {
                override fun onStatus(banner: String) { statusUpdates.add(banner) }
                override fun onObservation(somBase64: String?, isWideScreen: Boolean, isSplitScreen: Boolean, activeApp: String) {}
                override fun onStep(record: StepRecord, scratchpadSnapshot: List<String>, totalPromptTokens: Int, totalOutputTokens: Int) {
                    recordedSteps.add(record)
                }
                override fun onFinished(summary: String) {}
                override fun onError(errorMessage: String) { throw AssertionError("Unexpected error: $errorMessage") }
                override suspend fun awaitUserConfirmation(question: String): String? = null
            }
        )

        brain.run("帮我清星铁每日任务")

        assertTrue(observedGameModeFlag)
        // Step 1 ran both tap_element and wait_until; Step 2 halted after failing tap_xy(999,500)
        assertEquals(listOf("tap_element", "wait_until", "tap_xy"), executed)
        assertTrue(statusUpdates.any { it.contains("0-token local wait") })
        assertTrue(recordedSteps[0].actionSummary.startsWith("batch(2):"))
        assertEquals(false, recordedSteps[1].success)
    }
}
