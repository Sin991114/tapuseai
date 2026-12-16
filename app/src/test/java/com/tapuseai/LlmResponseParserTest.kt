package com.tapuseai

import com.tapuseai.brain.BrainCallbacks
import com.tapuseai.brain.DeviceDriver
import com.tapuseai.brain.OnDeviceBrain
import com.tapuseai.brain.StepRecord
import com.tapuseai.data.AgentSettings
import com.tapuseai.llm.ClaudeProvider
import com.tapuseai.llm.GeminiProvider
import com.tapuseai.llm.GrokProvider
import com.tapuseai.llm.LlmProvider
import com.tapuseai.llm.LlmResponseParser
import com.tapuseai.llm.LlmTurnRequest
import com.tapuseai.llm.LlmTurnResult
import com.tapuseai.llm.OpenRouterProvider
import com.tapuseai.protocol.ActionResult
import com.tapuseai.protocol.AgentAction
import com.tapuseai.protocol.ScreenObservation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class LlmResponseParserTest {

    @Test
    fun parsesPlainAndMarkdownFencedDecisionJson() {
        val fenced = """
            ```json
            {
              "thought": "Skip the sponsored card and save two headlines while scrolling down.",
              "scratchpad_append": "- SG launches AI hub\n- Chipmakers expand fab capacity",
              "action": {
                "type": "scroll",
                "direction": "down",
                "amount": 0.65
              }
            }
            ```
        """.trimIndent()

        val decision = LlmResponseParser.parseDecision(fenced)
        assertEquals("scroll", decision.action.type)
        assertEquals("down", decision.action.direction)
        assertTrue(decision.scratchpadAppend!!.contains("SG launches AI hub"))
    }

    @Test
    fun parsesGeminiProviderResponseEnvelope() {
        val provider = GeminiProvider(apiKey = "test", model = "gemini-4-hydrogen")
        val body = """
            {
              "candidates": [{
                "content": {
                  "parts": [{
                    "text": "{\"thought\":\"Opening Google Keep\",\"scratchpad_append\":null,\"action\":{\"type\":\"open_app\",\"app\":\"Google Keep\",\"adjacent\":true}}"
                  }]
                }
              }],
              "usageMetadata": {
                "promptTokenCount": 420,
                "candidatesTokenCount": 55
              }
            }
        """.trimIndent()

        val result = provider.parseGeminiResponse(body)
        assertEquals("open_app", result.decision.action.type)
        assertEquals("Google Keep", result.decision.action.app)
        assertEquals(420, result.promptTokens)
        assertEquals(55, result.outputTokens)
    }

    @Test
    fun parsesClaudeProviderResponseEnvelope() {
        val provider = ClaudeProvider(apiKey = "test", model = "claude-sonnet-4-5")
        val body = """
            {
              "content": [{
                "type": "text",
                "text": "{\"thought\":\"Typing summary\",\"action\":{\"type\":\"type_text\",\"element_id\":4,\"text\":\"Daily Brief\"}}"
              }],
              "usage": { "input_tokens": 500, "output_tokens": 60 }
            }
        """.trimIndent()

        val result = provider.parseClaudeResponse(body)
        assertEquals("type_text", result.decision.action.type)
        assertEquals(4, result.decision.action.elementId)
        assertEquals("Daily Brief", result.decision.action.text)
        assertEquals(500, result.promptTokens)
    }

    @Test
    fun parsesOpenRouterProviderResponseEnvelope() {
        val provider = OpenRouterProvider(apiKey = "test", model = "google/gemini-2.5-flash")
        val body = """
            {
              "choices": [{
                "message": {
                  "content": "{\"thought\":\"All done\",\"action\":{\"type\":\"finish\",\"message\":\"Saved 6 headlines to Google Keep.\"}}"
                }
              }],
              "usage": { "prompt_tokens": 310, "completion_tokens": 42 }
            }
        """.trimIndent()

        val result = provider.parseOpenRouterResponse(body)
        assertEquals("finish", result.decision.action.type)
        assertEquals("Saved 6 headlines to Google Keep.", result.decision.action.message)
        assertEquals(310, result.promptTokens)
    }

    @Test
    fun extractsFencedJsonWhenLeadingProseHasBracesAndHandlesPlainJsonWithBackticks() {
        val proseWithBraces = """
            Looking at the {Settings} button on screen:
            ```json
            {"thought":"Tap settings","action":{"type":"tap_xy","x":120,"y":240}}
            ```
        """.trimIndent()
        val d1 = LlmResponseParser.parseDecision(proseWithBraces)
        assertEquals("tap_xy", d1.action.type)
        assertEquals(120, d1.action.x)
        assertEquals(240, d1.action.y)

        val plainWithBackticks = """{"thought":"Write snippet","action":{"type":"type_text","text":"``` {not json} ```"}}"""
        val d2 = LlmResponseParser.parseDecision(plainWithBackticks)
        assertEquals("type_text", d2.action.type)
        assertEquals("``` {not json} ```", d2.action.text)
    }

    @Test
    fun geminiProviderIgnoresThoughtPartsAndSharesDefaultClient() {
        assertSame(GeminiProvider.defaultClient(), GeminiProvider.defaultClient())

        val provider = GeminiProvider(apiKey = "test", model = "gemini-2.5-pro")
        val body = """
            {
              "candidates": [{
                "content": {
                  "parts": [
                    {
                      "thought": true,
                      "text": "Internal reasoning referencing {not_action: 123} before deciding."
                    },
                    {
                      "text": "{\"thought\":\"Press back\",\"action\":{\"type\":\"press_back\"}}"
                    }
                  ]
                }
              }],
              "usageMetadata": { "promptTokenCount": 100, "candidatesTokenCount": 20 }
            }
        """.trimIndent()
        val result = provider.parseGeminiResponse(body)
        assertEquals("press_back", result.decision.action.type)
        assertEquals("Press back", result.decision.thought)
    }

    @Test
    fun grokAndOpenRouterParseStructuredArrayMessageContent() {
        val arrayBody = """
            {
              "choices": [{
                "message": {
                  "role": "assistant",
                  "content": [
                    {"type": "reasoning", "text": "ignoring {reasoning}"},
                    {"type": "text", "text": "{\"thought\":\"Tap ok\",\"action\":{\"type\":\"tap_element\",\"element_id\":7}}"}
                  ]
                }
              }],
              "usage": { "prompt_tokens": 210, "completion_tokens": 30 }
            }
        """.trimIndent()

        val openRouterRes = OpenRouterProvider("k", "m").parseOpenRouterResponse(arrayBody)
        assertEquals("tap_element", openRouterRes.decision.action.type)
        assertEquals(7, openRouterRes.decision.action.elementId)

        val grokRes = GrokProvider("k", "m").parseGrokResponse(arrayBody)
        assertEquals("tap_element", grokRes.decision.action.type)
        assertEquals(7, grokRes.decision.action.elementId)
    }

    @Test
    fun cancelledBrainRunDoesNotEmitSpuriousOnErrorWhenProviderThrowsIoExceptionOnCancel() = runBlocking {
        val inLlm = CompletableDeferred<Unit>()
        val proceedAfterCancel = CompletableDeferred<Unit>()
        var errorReported = false
        var stepCount = 0

        val driver = object : DeviceDriver {
            override suspend fun observe(includeScreenshot: Boolean): ScreenObservation = ScreenObservation(
                timestampMs = 1L,
                screenWidthPx = 1080,
                screenHeightPx = 2160,
                isWideScreen = false,
                isSplitScreen = false,
                targetWindows = emptyList(),
                elements = emptyList(),
                textSnippets = emptyList(),
                compactUiPrompt = "SCREEN"
            )
            override suspend fun execute(
                action: AgentAction,
                observation: ScreenObservation,
                preferAdjacentSplit: Boolean
            ): ActionResult = ActionResult(true, "ok")
        }

        val provider = object : LlmProvider {
            override val name = "CancelTest"
            override suspend fun nextDecision(request: LlmTurnRequest): LlmTurnResult {
                inLlm.complete(Unit)
                try {
                    proceedAfterCancel.await()
                } catch (_: CancellationException) {
                    // Simulate OkHttp throwing IOException("Canceled") right as coroutine cancels
                    throw IOException("Canceled")
                }
                error("unreachable")
            }
        }

        val brain = OnDeviceBrain(
            driver = driver,
            provider = provider,
            settings = AgentSettings(maxSteps = 5, sendScreenshot = false),
            callbacks = object : BrainCallbacks {
                override fun onStatus(banner: String) {}
                override fun onObservation(somBase64: String?, isWideScreen: Boolean, isSplitScreen: Boolean, activeApp: String) {}
                override fun onStep(record: StepRecord, scratchpadSnapshot: List<String>, totalPromptTokens: Int, totalOutputTokens: Int) {
                    stepCount++
                }
                override fun onFinished(summary: String) {}
                override fun onError(errorMessage: String) { errorReported = true }
                override suspend fun awaitUserConfirmation(question: String): String? = null
            }
        )

        val job = launch { brain.run("Open Settings") }
        inLlm.await()
        job.cancel()
        job.join()

        assertFalse("Cancelled brain run must not report spurious onError", errorReported)
        assertEquals("Cancelled brain run must not record spurious LLM retry step", 0, stepCount)
    }

    @Test
    fun cancelledBrainRunOnSecondRetryDoesNotEmitSpuriousOnErrorOrOnStep() = runBlocking {
        val inRetryLlm = CompletableDeferred<Unit>()
        val neverComplete = CompletableDeferred<Unit>()
        var attempts = 0
        var errorReported = false
        var stepCount = 0

        val driver = object : DeviceDriver {
            override suspend fun observe(includeScreenshot: Boolean): ScreenObservation = ScreenObservation(
                timestampMs = 1L,
                screenWidthPx = 1080,
                screenHeightPx = 2160,
                isWideScreen = false,
                isSplitScreen = false,
                targetWindows = emptyList(),
                elements = emptyList(),
                textSnippets = emptyList(),
                compactUiPrompt = "SCREEN"
            )
            override suspend fun execute(
                action: AgentAction,
                observation: ScreenObservation,
                preferAdjacentSplit: Boolean
            ): ActionResult = ActionResult(true, "ok")
        }

        val provider = object : LlmProvider {
            override val name = "RetryCancelTest"
            override suspend fun nextDecision(request: LlmTurnRequest): LlmTurnResult {
                attempts++
                if (attempts == 1) {
                    throw IOException("Transient network timeout")
                }
                inRetryLlm.complete(Unit)
                try {
                    neverComplete.await()
                } catch (_: CancellationException) {
                    throw IOException("Canceled")
                }
                error("unreachable")
            }
        }

        val brain = OnDeviceBrain(
            driver = driver,
            provider = provider,
            settings = AgentSettings(maxSteps = 5, sendScreenshot = false),
            callbacks = object : BrainCallbacks {
                override fun onStatus(banner: String) {}
                override fun onObservation(somBase64: String?, isWideScreen: Boolean, isSplitScreen: Boolean, activeApp: String) {}
                override fun onStep(record: StepRecord, scratchpadSnapshot: List<String>, totalPromptTokens: Int, totalOutputTokens: Int) {
                    stepCount++
                }
                override fun onFinished(summary: String) {}
                override fun onError(errorMessage: String) { errorReported = true }
                override suspend fun awaitUserConfirmation(question: String): String? = null
            }
        )

        val job = launch { brain.run("Open Settings") }
        inRetryLlm.await()
        job.cancel()
        job.join()

        assertFalse("Cancellation during retry must not trigger 2nd-error onError callback", errorReported)
        assertEquals("Only the genuine 1st transient failure should be recorded as a step", 1, stepCount)
    }

    @Test
    fun extractJsonObjectHandlesMultipleFencesLeadingNonJsonBracesAndNestedOpenAiText() {
        val multiFence = """
            I noticed code on screen:
            ```kotlin
            fun demo() { println("hi") }
            ```
            Here is the decision:
            ```json
            {"thought":"Done","action":{"type":"finish","message":"completed"}}
            ```
        """.trimIndent()
        val parsedMulti = LlmResponseParser.parseDecision(multiFence)
        assertEquals("finish", parsedMulti.action.type)
        assertEquals("completed", parsedMulti.action.message)

        val leadingNonJsonBraces = "Step {1} result -> {\"thought\":\"Go back\",\"action\":{\"type\":\"press_back\"}}"
        val parsedLeading = LlmResponseParser.parseDecision(leadingNonJsonBraces)
        assertEquals("press_back", parsedLeading.action.type)

        val nestedOpenAiText = """
            {
              "choices": [{
                "message": {
                  "role": "assistant",
                  "content": [
                    {"type": "text", "text": {"value": "{\"thought\":\"Nested ok\",\"action\":{\"type\":\"finish\",\"message\":\"yes\"}}"}}
                  ]
                }
              }]
            }
        """.trimIndent()
        val res = OpenRouterProvider("k", "m").parseOpenRouterResponse(nestedOpenAiText)
        assertEquals("finish", res.decision.action.type)
        assertEquals("yes", res.decision.action.message)
    }

    @Test
    fun extractJsonObjectSkipsLeadingUnclosedBraceAndUnmatchedQuoteBeforeValidJson() {
        val unclosedLeadingBrace = "Step {1: open settings\n{\"thought\":\"Go back\",\"action\":{\"type\":\"press_back\"}}"
        val d1 = LlmResponseParser.parseDecision(unclosedLeadingBrace)
        assertEquals("press_back", d1.action.type)

        val unclosedBraceWithQuote = "Saw { \"Settings\n{\"thought\":\"Finish\",\"action\":{\"type\":\"finish\",\"message\":\"done\"}}"
        val d2 = LlmResponseParser.parseDecision(unclosedBraceWithQuote)
        assertEquals("finish", d2.action.type)
        assertEquals("done", d2.action.message)
    }
}
