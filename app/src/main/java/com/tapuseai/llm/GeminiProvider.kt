package com.tapuseai.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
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
import java.util.concurrent.TimeUnit

/**
 * Direct Google Gemini REST API provider.
 * Supports Gemini 4 series (gemini-4-hydrogen, gemini-4-neon, gemini-4-carbon)
 * and any custom Gemini model string.
 */
class GeminiProvider(
    private val apiKey: String,
    private val model: String,
    private val client: OkHttpClient = defaultClient()
) : LlmProvider {

    override val name: String = "Gemini ($model)"

    override suspend fun nextDecision(request: LlmTurnRequest): LlmTurnResult = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) throw IllegalStateException("Gemini API key is empty. Configure it in Settings.")

        val payload = buildRequestPayload(request)
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"

        val httpReq = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        client.executeCancellable(httpReq).use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Gemini API error (${resp.code}): ${extractApiError(bodyStr)}")
            }
            parseGeminiResponse(bodyStr)
        }
    }

    internal fun buildRequestPayload(req: LlmTurnRequest): JsonObject {
        val userPrompt = AgentPrompts.buildUserPrompt(req)
        return buildJsonObject {
            put("systemInstruction", buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", AgentPrompts.systemPromptFor(req)) })
                })
            })
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", buildJsonArray {
                        if (!req.observation.somImageBase64.isNullOrBlank()) {
                            add(buildJsonObject {
                                put("inline_data", buildJsonObject {
                                    put("mime_type", "image/jpeg")
                                    put("data", req.observation.somImageBase64)
                                })
                            })
                        }
                        add(buildJsonObject { put("text", userPrompt) })
                    })
                })
            })
            put("generationConfig", buildJsonObject {
                put("temperature", 0.2)
                put("responseMimeType", "application/json")
            })
        }
    }

    internal fun parseGeminiResponse(bodyStr: String): LlmTurnResult {
        val root = LlmResponseParser.lenientJson.parseToJsonElement(bodyStr) as? JsonObject
            ?: throw IOException("Gemini response is not a JSON object: ${bodyStr.take(300)}")
        val candidates = root["candidates"] as? JsonArray
            ?: throw IOException("Gemini response missing candidates: ${bodyStr.take(300)}")
        val first = candidates.firstOrNull() as? JsonObject
            ?: throw IOException("Gemini response has empty candidates")
        val parts = ((first["content"] as? JsonObject)?.get("parts") as? JsonArray)
            ?: throw IOException("Gemini response missing content parts")

        val nonThought = parts.mapNotNull { part ->
            val obj = part as? JsonObject ?: return@mapNotNull null
            if ((obj["thought"] as? JsonPrimitive)?.booleanOrNull == true) null
            else (obj["text"] as? JsonPrimitive)?.contentOrNull
        }
        val effective = nonThought.ifEmpty {
            parts.mapNotNull { ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull }
        }
        val combinedText = effective
            .joinToString("\n")
            .trim()

        val usage = root["usageMetadata"] as? JsonObject
        val promptTokens = (usage?.get("promptTokenCount") as? JsonPrimitive)?.intOrNull ?: 0
        val outputTokens = (usage?.get("candidatesTokenCount") as? JsonPrimitive)?.intOrNull ?: 0

        val decision = LlmResponseParser.parseDecision(combinedText)
        return LlmTurnResult(
            decision = decision,
            rawResponseText = combinedText,
            promptTokens = promptTokens,
            outputTokens = outputTokens
        )
    }

    private fun extractApiError(body: String): String {
        return runCatching {
            val obj = LlmResponseParser.lenientJson.parseToJsonElement(body) as? JsonObject
            ((obj?.get("error") as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull
        }.getOrNull() ?: body.take(300)
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()
        }
        fun defaultClient(): OkHttpClient = sharedClient
    }
}
