package com.tapuseai

import com.tapuseai.llm.GrokProvider
import com.tapuseai.llm.LlmTurnRequest
import com.tapuseai.protocol.ScreenObservation
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GrokProviderTest {

    @Test
    fun buildsMultimodalPayloadWithScreenshot() {
        val provider = GrokProvider(apiKey = "xai-test", model = "grok-4-fast-non-reasoning")
        val obs = ScreenObservation(
            timestampMs = 1000L,
            screenWidthPx = 1600,
            screenHeightPx = 900,
            isWideScreen = true,
            isSplitScreen = false,
            targetWindows = emptyList(),
            elements = emptyList(),
            textSnippets = emptyList(),
            compactUiPrompt = "PURE_VISION_GAME_MODE",
            somImageBase64 = "ZmFrZQ=="
        )
        val payload = provider.buildRequestPayload(
            LlmTurnRequest(
                goal = "Test Grok vision",
                stepIndex = 1,
                maxSteps = 10,
                observation = obs,
                scratchpad = emptyList(),
                history = emptyList()
            )
        )
        assertEquals("grok-4-fast-non-reasoning", payload["model"]?.jsonPrimitive?.content)
        val userContent = payload["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonArray
        assertEquals("image_url", userContent[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertTrue(userContent[0].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content.startsWith("data:image/jpeg;base64,"))
        assertEquals("text", userContent[1].jsonObject["type"]?.jsonPrimitive?.content)
    }

    @Test
    fun parsesOpenAiCompatibleGrokResponse() {
        val provider = GrokProvider(apiKey = "xai-test", model = "grok-4")
        val raw = """
            {
              "choices": [
                {
                  "message": {
                    "role": "assistant",
                    "content": "{\"thought\":\"Click Start\",\"action\":{\"type\":\"tap_xy\",\"x\":500,\"y\":820}}"
                  }
                }
              ],
              "usage": {
                "prompt_tokens": 320,
                "completion_tokens": 45
              }
            }
        """.trimIndent()

        val result = provider.parseGrokResponse(raw)
        assertEquals("tap_xy", result.decision.action.type)
        assertEquals(500, result.decision.action.x)
        assertEquals(820, result.decision.action.y)
        assertEquals(320, result.promptTokens)
        assertEquals(45, result.outputTokens)
    }
}
