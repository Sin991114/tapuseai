package com.tapuseai.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * Direct xAI Grok Vision API provider (OpenAI-compatible Chat Completions at api.x.ai/v1).
 */
class GrokProvider(
    private val apiKey: String,
    private val model: String,
    private val client: OkHttpClient = GeminiProvider.defaultClient()
) : LlmProvider {

    override val name: String = "xAI Grok ($model)"

    override suspend fun nextDecision(request: LlmTurnRequest): LlmTurnResult = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) throw IllegalStateException("xAI Grok API key is empty. Configure it in Settings.")

        val payload = buildRequestPayload(request)
        val httpReq = Request.Builder()
            .url(ENDPOINT_URL)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        client.executeCancellable(httpReq).use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("xAI Grok API error (${resp.code}): ${bodyStr.take(300)}")
            }
            parseGrokResponse(bodyStr)
        }
    }

    internal fun buildRequestPayload(req: LlmTurnRequest): JsonObject {
        val userPrompt = AgentPrompts.buildUserPrompt(req)
        val hasImage = !req.observation.somImageBase64.isNullOrBlank()
        return buildJsonObject {
            put("model", model)
            put("temperature", 0.2)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", AgentPrompts.systemPromptFor(req))
                })
                add(buildJsonObject {
                    put("role", "user")
                    if (hasImage) {
                        put("content", buildJsonArray {
                            add(buildJsonObject {
                                put("type", "image_url")
                                put("image_url", buildJsonObject {
                                    put("url", "data:image/jpeg;base64,${req.observation.somImageBase64}")
                                    put("detail", "high")
                                })
                            })
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", userPrompt)
                            })
                        })
                    } else {
                        put("content", userPrompt)
                    }
                })
            })
        }
    }

    internal fun parseGrokResponse(bodyStr: String): LlmTurnResult {
        val root = LlmResponseParser.lenientJson.parseToJsonElement(bodyStr) as? JsonObject
            ?: throw IOException("xAI Grok response is not a JSON object: ${bodyStr.take(300)}")
        val choices = root["choices"] as? JsonArray
            ?: throw IOException("xAI Grok response missing choices: ${bodyStr.take(300)}")
        val msg = ((choices.firstOrNull() as? JsonObject)?.get("message") as? JsonObject)
            ?: throw IOException("xAI Grok response missing message")
        val content = LlmResponseParser.extractOpenAiMessageContent(msg)
            ?: throw IOException("xAI Grok message content is empty")

        val usage = root["usage"] as? JsonObject
        val promptTokens = (usage?.get("prompt_tokens") as? JsonPrimitive)?.intOrNull ?: 0
        val outputTokens = (usage?.get("completion_tokens") as? JsonPrimitive)?.intOrNull ?: 0

        val decision = LlmResponseParser.parseDecision(content)
        return LlmTurnResult(
            decision = decision,
            rawResponseText = content,
            promptTokens = promptTokens,
            outputTokens = outputTokens
        )
    }

    companion object {
        const val ENDPOINT_URL = "https://api.x.ai/v1/chat/completions"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
