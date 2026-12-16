package com.tapuseai.telegram

import com.tapuseai.data.AgentSettings
import com.tapuseai.llm.GeminiProvider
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
import java.util.Base64

/**
 * Transcribes incoming Telegram voice notes (.ogg Opus / audio) into a task prompt
 * using Google Gemini multimodal audio inline_data (using the user's configured encrypted Gemini key).
 */
class TelegramVoiceTranscriber(
    private val client: OkHttpClient = GeminiProvider.defaultClient()
) {

    suspend fun transcribe(
        audioBytes: ByteArray,
        mimeType: String,
        settings: AgentSettings
    ): String = withContext(Dispatchers.IO) {
        val geminiKey = settings.geminiApiKey.trim()
        if (geminiKey.isBlank()) {
            throw IllegalStateException(
                "Voice message transcription requires a Gemini API key in TapUseAI Settings (or send a text message)."
            )
        }
        val model = settings.geminiModel.ifBlank { AgentSettings.DEFAULT_GEMINI_MODEL }.trim()
        val payload = buildTranscriptionPayload(audioBytes, mimeType)

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        val req = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", geminiKey)
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        client.executeCancellable(req).use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Voice transcription API error (${resp.code}): ${bodyStr.take(240)}")
            }
            parseTranscriptResponse(bodyStr)
        }
    }

    internal fun buildTranscriptionPayload(audioBytes: ByteArray, mimeType: String) = buildJsonObject {
        val safeMime = mimeType.ifBlank { "audio/ogg" }
        val encoded = Base64.getEncoder().encodeToString(audioBytes)
        put("contents", buildJsonArray {
            add(buildJsonObject {
                put("role", "user")
                put("parts", buildJsonArray {
                    add(buildJsonObject {
                        put("inline_data", buildJsonObject {
                            put("mime_type", safeMime)
                            put("data", encoded)
                        })
                    })
                    add(buildJsonObject {
                        put(
                            "text",
                            "Transcribe this Telegram voice message accurately into a clear phone-agent task instruction in the speaker's original language (Chinese/English). Return ONLY the transcript text with no markdown or extra commentary."
                        )
                    })
                })
            })
        })
        put("generationConfig", buildJsonObject {
            put("temperature", 0.0)
        })
    }

    internal fun parseTranscriptResponse(bodyStr: String): String {
        val root = LlmResponseParser.lenientJson.parseToJsonElement(bodyStr) as? JsonObject
            ?: throw IOException("Voice transcription response is not a JSON object")
        val parts = ((((root["candidates"] as? JsonArray)
            ?.firstOrNull() as? JsonObject)
            ?.get("content") as? JsonObject)
            ?.get("parts") as? JsonArray)
            ?: throw IOException("Voice transcription missing response parts")
        val nonThought = parts.mapNotNull { part ->
            val obj = part as? JsonObject ?: return@mapNotNull null
            if ((obj["thought"] as? JsonPrimitive)?.booleanOrNull == true) null
            else (obj["text"] as? JsonPrimitive)?.contentOrNull
        }
        val effective = nonThought.ifEmpty {
            parts.mapNotNull { ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull }
        }
        val text = effective
            .joinToString(" ")
            .trim()
        if (text.isEmpty()) throw IOException("Empty voice transcript returned")
        return text
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
