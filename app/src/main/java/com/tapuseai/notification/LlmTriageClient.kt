package com.tapuseai.notification

import com.tapuseai.data.AgentSettings
import com.tapuseai.data.ProviderType
import com.tapuseai.llm.GeminiProvider
import com.tapuseai.llm.GrokProvider
import com.tapuseai.llm.LlmResponseParser
import com.tapuseai.llm.executeCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * Text-only, zero-screenshot Quarantined Reader LLM client for L0 Notification Triage.
 * Reuses the user's already-configured provider and encrypted API key (Gemini, Grok, Claude, or OpenRouter).
 */
class LlmTriageClient(
    private val client: OkHttpClient = GeminiProvider.defaultClient()
) {

    suspend fun triage(
        eligible: NotificationTriageEngine.FilterResult.Eligible,
        hasDirectReply: Boolean,
        settings: AgentSettings
    ): NotificationTriageEngine.TriageDecision = withContext(Dispatchers.IO) {
        val apiKey = settings.activeApiKey()
        if (apiKey.isBlank()) {
            throw IllegalStateException("Missing API key for ${settings.provider.displayName}")
        }
        val model = settings.activeModel()
        val systemPrompt = NotificationTriageEngine.QUARANTINED_SYSTEM_PROMPT
        val userPrompt = NotificationTriageEngine.buildQuarantinedUserPrompt(eligible, hasDirectReply)

        val rawText = when (settings.provider) {
            ProviderType.GEMINI -> callGemini(apiKey, model, systemPrompt, userPrompt)
            ProviderType.GROK -> callOpenAiCompatible(
                url = GrokProvider.ENDPOINT_URL,
                apiKey = apiKey,
                model = model,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt
            )
            ProviderType.OPENROUTER -> callOpenAiCompatible(
                url = "https://openrouter.ai/api/v1/chat/completions",
                apiKey = apiKey,
                model = model,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                extraHeaders = mapOf("HTTP-Referer" to "https://tapuseai.com", "X-Title" to "TapUseAI")
            )
            ProviderType.CLAUDE -> callClaude(apiKey, model, systemPrompt, userPrompt)
        }
        NotificationTriageEngine.parseDecision(rawText)
    }

    private suspend fun callGemini(apiKey: String, model: String, sys: String, user: String): String {
        val payload = buildJsonObject {
            put("systemInstruction", buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", sys) })
                })
            })
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", user) })
                    })
                })
            })
            put("generationConfig", buildJsonObject {
                put("temperature", 0.2)
                put("responseMimeType", "application/json")
            })
        }
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        client.executeCancellable(req).use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Gemini triage HTTP ${resp.code}: ${body.take(200)}")
            val root = LlmResponseParser.lenientJson.parseToJsonElement(body) as? JsonObject
                ?: throw IOException("Gemini triage response is not a JSON object")
            val parts = ((((root["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject)
                ?.get("content") as? JsonObject)?.get("parts") as? JsonArray)
                ?: throw IOException("Gemini triage missing content parts")
            val nonThought = parts.mapNotNull { part ->
                val obj = part as? JsonObject ?: return@mapNotNull null
                if ((obj["thought"] as? JsonPrimitive)?.booleanOrNull == true) null
                else (obj["text"] as? JsonPrimitive)?.contentOrNull
            }
            val effective = nonThought.ifEmpty {
                parts.mapNotNull { ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull }
            }
            return effective.joinToString("\n").trim()
        }
    }

    private suspend fun callClaude(apiKey: String, model: String, sys: String, user: String): String {
        val payload = buildJsonObject {
            put("model", model)
            put("max_tokens", 350)
            put("temperature", 0.2)
            put("system", sys)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", user)
                })
            })
        }
        val req = Request.Builder()
            .url("https://api.anthropic.com/v1/messages")
            .addHeader("x-api-key", apiKey)
            .addHeader("anthropic-version", "2023-06-01")
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        client.executeCancellable(req).use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Claude triage HTTP ${resp.code}: ${body.take(200)}")
            val root = LlmResponseParser.lenientJson.parseToJsonElement(body) as? JsonObject
                ?: throw IOException("Claude triage response is not a JSON object")
            val arr = root["content"] as? JsonArray ?: throw IOException("Claude triage missing content")
            return arr.mapNotNull { block ->
                val obj = block as? JsonObject ?: return@mapNotNull null
                if ((obj["type"] as? JsonPrimitive)?.contentOrNull == "text") {
                    (obj["text"] as? JsonPrimitive)?.contentOrNull
                } else null
            }.joinToString("\n").trim()
        }
    }

    private suspend fun callOpenAiCompatible(
        url: String,
        apiKey: String,
        model: String,
        systemPrompt: String,
        userPrompt: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        val payload = buildJsonObject {
            put("model", model)
            put("temperature", 0.2)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", userPrompt)
                })
            })
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
        extraHeaders.forEach { (k, v) -> reqBuilder.addHeader(k, v) }

        client.executeCancellable(reqBuilder.build()).use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Triage API HTTP ${resp.code}: ${body.take(200)}")
            val root = LlmResponseParser.lenientJson.parseToJsonElement(body) as? JsonObject
                ?: throw IOException("Triage API response is not a JSON object")
            val msgObj = (((root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)
                ?.get("message") as? JsonObject)
                ?: throw IOException("Triage API missing choice message")
            return LlmResponseParser.extractOpenAiMessageContent(msgObj)
                ?: throw IOException("Triage API missing choice message")
        }
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
