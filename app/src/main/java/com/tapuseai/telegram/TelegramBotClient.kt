package com.tapuseai.telegram

import com.tapuseai.llm.LlmResponseParser
import com.tapuseai.security.OtpRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/**
 * Lightweight HTTPS client for the official Telegram Bot API.
 * Strictly sanitizes bot tokens out of any error message so tokens can never leak into logs or UI.
 */
class TelegramBotClient(
    private val botToken: String,
    private val client: OkHttpClient = defaultLongPollClient()
) {

    data class TelegramVoiceAttachment(
        val fileId: String,
        val mimeType: String = "audio/ogg",
        val durationSec: Int = 0,
        val fileSizeBytes: Long = 0L
    )

    data class TelegramIncomingMessage(
        val updateId: Long,
        val chatId: Long,
        val senderName: String,
        val text: String? = null,
        val voice: TelegramVoiceAttachment? = null
    )

    data class UpdatesBatch(
        val messages: List<TelegramIncomingMessage>,
        val maxUpdateId: Long?
    )

    class TelegramAuthException(message: String) : IOException(message)

    suspend fun getMe(): String = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("${apiBase()}/getMe")
            .get()
            .build()
        executeChecked(req) { body ->
            val root = LlmResponseParser.lenientJson.parseToJsonElement(body) as? JsonObject
                ?: throw IOException("Telegram getMe response is not a JSON object")
            val result = root["result"] as? JsonObject
                ?: throw IOException("Telegram getMe missing result")
            val username = (result["username"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val firstName = (result["first_name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            if (username.isNotEmpty()) "@$username ($firstName)" else firstName.ifEmpty { "Bot connected" }
        }
    }

    suspend fun getUpdatesBatch(offset: Long, timeoutSec: Int = 25): UpdatesBatch = withContext(Dispatchers.IO) {
        val safeTimeout = timeoutSec.coerceIn(0, 50)
        val url = "${apiBase()}/getUpdates?offset=$offset&timeout=$safeTimeout&allowed_updates=%5B%22message%22%5D"
        val req = Request.Builder().url(url).get().build()
        executeChecked(req) { body ->
            parseUpdatesBatchJson(body)
        }
    }

    suspend fun getUpdates(offset: Long, timeoutSec: Int = 25): List<TelegramIncomingMessage> =
        getUpdatesBatch(offset, timeoutSec).messages

    suspend fun sendMessage(chatId: Long, text: String): Boolean = withContext(Dispatchers.IO) {
        // Always redact OTPs before sending any summary/status out over Telegram
        val safeText = OtpRedactor.redactText(text).take(MAX_TELEGRAM_MESSAGE_CHARS)
        val payload = buildJsonObject {
            put("chat_id", chatId)
            put("text", safeText)
        }
        val req = Request.Builder()
            .url("${apiBase()}/sendMessage")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        executeChecked(req) { true }
    }

    suspend fun downloadVoiceFile(fileId: String, maxBytes: Long = MAX_VOICE_BYTES): ByteArray = withContext(Dispatchers.IO) {
        val encodedFileId = URLEncoder.encode(fileId, StandardCharsets.UTF_8.name())
        val getFileReq = Request.Builder()
            .url("${apiBase()}/getFile?file_id=$encodedFileId")
            .get()
            .build()
        val filePath = executeChecked(getFileReq) { body ->
            val root = LlmResponseParser.lenientJson.parseToJsonElement(body) as? JsonObject
                ?: throw IOException("Telegram getFile response is not a JSON object")
            val result = root["result"] as? JsonObject
                ?: throw IOException("Telegram getFile missing result")
            val size = (result["file_size"] as? JsonPrimitive)?.longOrNull ?: 0L
            if (size > maxBytes) {
                throw IOException("Voice file too large (${size / 1024}KB > ${maxBytes / 1024}KB limit)")
            }
            (result["file_path"] as? JsonPrimitive)?.contentOrNull
                ?: throw IOException("Telegram getFile missing file_path")
        }

        val cleanToken = botToken.trim()
        val downloadReq = Request.Builder()
            .url("https://api.telegram.org/file/bot$cleanToken/$filePath")
            .get()
            .build()
        try {
            awaitResponse(downloadReq).use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("Telegram file download error (${resp.code})")
                }
                val body = resp.body ?: throw IOException("Empty voice file body")
                val declaredLen = body.contentLength()
                if (declaredLen > maxBytes) {
                    throw IOException("Voice file exceeded size cap ($declaredLen > $maxBytes bytes)")
                }
                body.byteStream().use { stream ->
                    readBoundedBytes(stream, maxBytes)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            throw IOException(sanitizeTokenFromError(t.message ?: t::class.java.simpleName, botToken))
        }
    }

    fun cancelAll() {
        runCatching {
            val dispatcher = client.dispatcher
            dispatcher.queuedCalls()
                .filter { it.request().tag(TelegramBotClient::class.java) === this }
                .forEach { it.cancel() }
            dispatcher.runningCalls()
                .filter { it.request().tag(TelegramBotClient::class.java) === this }
                .forEach { it.cancel() }
        }
    }

    private fun apiBase(): String = "https://api.telegram.org/bot${botToken.trim()}"

    private suspend fun <T> executeChecked(request: Request, parse: (String) -> T): T {
        return try {
            awaitResponse(request).use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.code == 401 || resp.code == 404) {
                    throw TelegramAuthException("Telegram bot token rejected (HTTP ${resp.code})")
                }
                if (!resp.isSuccessful) {
                    throw IOException("Telegram API HTTP ${resp.code}: ${sanitizeTokenFromError(body.take(200), botToken)}")
                }
                parse(body)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (auth: TelegramAuthException) {
            throw auth
        } catch (t: Throwable) {
            throw IOException(sanitizeTokenFromError(t.message ?: t::class.java.simpleName, botToken))
        }
    }

    private suspend fun awaitResponse(request: Request): Response {
        val taggedRequest = request.newBuilder()
            .tag(TelegramBotClient::class.java, this)
            .build()
        val call = client.newCall(taggedRequest)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                runCatching { call.cancel() }
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response) { _, res, _ ->
                            runCatching { res.close() }
                        }
                    } else {
                        runCatching { response.close() }
                    }
                }
            })
        }
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val MAX_TELEGRAM_MESSAGE_CHARS = 3900
        private const val MAX_VOICE_BYTES = 8L * 1024L * 1024L // 8 MB

        private val sharedLongPollClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .build()
        }

        fun defaultLongPollClient(): OkHttpClient = sharedLongPollClient

        fun sanitizeTokenFromError(message: String, token: String): String {
            val cleanTok = token.trim()
            var out = message
            if (cleanTok.isNotEmpty()) {
                out = out.replace(cleanTok, "[REDACTED_TOKEN]")
            }
            return out.replace(Regex("bot\\d+:[A-Za-z0-9_-]+"), "bot[REDACTED_TOKEN]")
        }

        internal fun readBoundedBytes(input: InputStream, maxBytes: Long): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw IOException("Voice file exceeded size cap ($maxBytes bytes)")
                }
                out.write(buf, 0, read)
            }
            return out.toByteArray()
        }

        internal fun parseUpdatesBatchJson(bodyStr: String): UpdatesBatch {
            val root = LlmResponseParser.lenientJson.parseToJsonElement(bodyStr) as? JsonObject
                ?: throw IOException("Telegram response is not a JSON object")
            if ((root["ok"] as? JsonPrimitive)?.booleanOrNull == false) {
                val desc = (root["description"] as? JsonPrimitive)?.contentOrNull ?: "Telegram ok=false"
                throw IOException(desc)
            }
            val arr = root["result"] as? JsonArray ?: return UpdatesBatch(emptyList(), null)
            val out = mutableListOf<TelegramIncomingMessage>()
            var maxUpdateId: Long? = null
            for (item in arr) {
                val obj = item as? JsonObject ?: continue
                val updateId = (obj["update_id"] as? JsonPrimitive)?.longOrNull ?: continue
                // Always track maxUpdateId across ALL updates (stickers, photos, reactions, etc.)
                // so the polling offset advances and never enters a 0ms hot-loop.
                maxUpdateId = if (maxUpdateId == null) updateId else maxOf(maxUpdateId, updateId)
                val msg = obj["message"] as? JsonObject ?: continue
                val chatId = ((msg["chat"] as? JsonObject)?.get("id") as? JsonPrimitive)?.longOrNull ?: continue
                val from = msg["from"] as? JsonObject
                val firstName = (from?.get("first_name") as? JsonPrimitive)?.contentOrNull.orEmpty()
                val username = (from?.get("username") as? JsonPrimitive)?.contentOrNull.orEmpty()
                val sender = firstName.ifBlank { username.ifBlank { "user:$chatId" } }

                val text = (msg["text"] as? JsonPrimitive)?.contentOrNull
                    ?: (msg["caption"] as? JsonPrimitive)?.contentOrNull

                val voiceObj = (msg["voice"] as? JsonObject) ?: (msg["audio"] as? JsonObject)
                val voice = (voiceObj?.get("file_id") as? JsonPrimitive)?.contentOrNull?.let { fid ->
                    TelegramVoiceAttachment(
                        fileId = fid,
                        mimeType = (voiceObj["mime_type"] as? JsonPrimitive)?.contentOrNull ?: "audio/ogg",
                        durationSec = (voiceObj["duration"] as? JsonPrimitive)?.intOrNull ?: 0,
                        fileSizeBytes = (voiceObj["file_size"] as? JsonPrimitive)?.longOrNull ?: 0L
                    )
                }

                if (!text.isNullOrBlank() || voice != null) {
                    out.add(
                        TelegramIncomingMessage(
                            updateId = updateId,
                            chatId = chatId,
                            senderName = sender,
                            text = text?.trim(),
                            voice = voice
                        )
                    )
                }
            }
            return UpdatesBatch(messages = out, maxUpdateId = maxUpdateId)
        }

        internal fun parseUpdatesJson(bodyStr: String): List<TelegramIncomingMessage> =
            parseUpdatesBatchJson(bodyStr).messages
    }
}
