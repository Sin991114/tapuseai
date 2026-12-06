package com.tapuseai

import com.tapuseai.llm.ClaudeProvider
import com.tapuseai.llm.GeminiProvider
import com.tapuseai.llm.LlmResponseParser
import com.tapuseai.llm.OpenRouterProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
