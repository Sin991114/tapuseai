package com.tapuseai.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * Direct Anthropic Claude Messages API provider.
 */
class ClaudeProvider(
    private val apiKey: String,
    private val model: String,
    private val client: OkHttpClient = GeminiProvider.defaultClient()
) : LlmProvider {

    override val name: String = "Claude ($model)"

    override suspend fun nextDecision(request: LlmTurnRequest): LlmTurnResult = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) throw IllegalStateException("Claude API key is empty. Configure it in Settings.")

        val payload = buildRequestPayload(request)
        val httpReq = Request.Builder()
            .url("https://api.anthropic.com/v1/messages")
            .addHeader("x-api-key", apiKey)
            .addHeader("anthropic-version", "2023-06-01")
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        client.executeCancellable(httpReq).use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Claude API error (${resp.code}): ${bodyStr.take(300)}")
            }
            parseClaudeResponse(bodyStr)
        }
    }

    internal fun buildRequestPayload(req: LlmTurnRequest): JsonObject {
        val userPrompt = AgentPrompts.buildUserPrompt(req)
        return buildJsonObject {
            put("model", model)
            put("max_tokens", 1024)
            put("temperature", 0.2)
            put("system", AgentPrompts.systemPromptFor(req))
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", buildJsonArray {
                        if (!req.observation.somImageBase64.isNullOrBlank()) {
                            add(buildJsonObject {
                                put("type", "image")
                                put("source", buildJsonObject {
                                    put("type", "base64")
                                    put("media_type", "image/jpeg")
                                    put("data", req.observation.somImageBase64)
                                })
                            })
                        }
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", userPrompt)
                        })
                    })
                })
            })
        }
    }

    internal fun parseClaudeResponse(bodyStr: String): LlmTurnResult {
        val root = LlmResponseParser.lenientJson.parseToJsonElement(bodyStr) as? JsonObject
            ?: throw IOException("Claude response is not a JSON object: ${bodyStr.take(300)}")
        val contentArr = root["content"] as? JsonArray
            ?: throw IOException("Claude response missing content: ${bodyStr.take(300)}")
        val combinedText = contentArr.mapNotNull { block ->
            val obj = block as? JsonObject ?: return@mapNotNull null
            if ((obj["type"] as? JsonPrimitive)?.contentOrNull == "text") {
                (obj["text"] as? JsonPrimitive)?.contentOrNull
            } else null
        }.joinToString("\n").trim()

        val usage = root["usage"] as? JsonObject
        val promptTokens = (usage?.get("input_tokens") as? JsonPrimitive)?.intOrNull ?: 0
        val outputTokens = (usage?.get("output_tokens") as? JsonPrimitive)?.intOrNull ?: 0

        val decision = LlmResponseParser.parseDecision(combinedText)
        return LlmTurnResult(
            decision = decision,
            rawResponseText = combinedText,
            promptTokens = promptTokens,
            outputTokens = outputTokens
        )
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
