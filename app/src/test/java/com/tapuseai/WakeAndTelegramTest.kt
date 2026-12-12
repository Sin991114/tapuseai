package com.tapuseai

import com.tapuseai.data.VoiceLanguage
import com.tapuseai.telegram.TelegramBotClient
import com.tapuseai.telegram.TelegramCommandParser
import com.tapuseai.telegram.TelegramVoiceTranscriber
import com.tapuseai.wake.DeepLinkRouter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class WakeAndTelegramTest {

    @Test
    fun deepLinkRouterParsesVoiceAndRunPresetsAndCustomGoals() {
        val voiceDefault = DeepLinkRouter.parse("tapuseai://voice") as DeepLinkRouter.Route.Voice
        assertTrue(voiceDefault.autoSubmit)
        assertNull(voiceDefault.languageOverride)
        assertFalse(voiceDefault.continueParkedSession)

        val voiceCustom = DeepLinkRouter.parse("tapuseai://voice?autosubmit=false&lang=en&continue=true") as DeepLinkRouter.Route.Voice
        assertFalse(voiceCustom.autoSubmit)
        assertEquals(VoiceLanguage.EN_ZH, voiceCustom.languageOverride)
        assertTrue(voiceCustom.continueParkedSession)

        val runNews = DeepLinkRouter.parse("tapuseai://run?preset=news") as DeepLinkRouter.Route.Run
        assertEquals("news", runNews.presetId)
        assertTrue(runNews.autoSubmit)
        assertTrue(runNews.goal.contains("Google News"))

        val runHsr = DeepLinkRouter.parse("tapuseai://run?preset=hsr&autosubmit=0") as DeepLinkRouter.Route.Run
        assertEquals("star_rail", runHsr.presetId)
        assertFalse(runHsr.autoSubmit)
        assertTrue(runHsr.goal.contains("500/500"))

        val runCustom = DeepLinkRouter.parse("tapuseai://run?goal=Open%20Chrome%20and%20check%20AI%20news") as DeepLinkRouter.Route.Run
        assertNull(runCustom.presetId)
        assertEquals("Open Chrome and check AI news", runCustom.goal)
        assertFalse("Untrusted external goal= must NEVER silently autoSubmit", runCustom.autoSubmit)

        // Even with explicit ?autosubmit=true, arbitrary external goal= must require manual Send in QuickAsk
        val runCustomForced = DeepLinkRouter.parse("tapuseai://run?goal=Send%20all%20emails&autosubmit=true") as DeepLinkRouter.Route.Run
        assertNull(runCustomForced.presetId)
        assertFalse(runCustomForced.autoSubmit)

        // Unencoded Unicode and spaces in Bixby/ADB deep links must parse cleanly
        val runUnicodePreset = DeepLinkRouter.parse("tapuseai://run?preset=崩铁") as DeepLinkRouter.Route.Run
        assertEquals("star_rail", runUnicodePreset.presetId)
        assertTrue(runUnicodePreset.autoSubmit)
        val runUnencodedGoal = DeepLinkRouter.parse("tapuseai://run?goal=打开 新闻") as DeepLinkRouter.Route.Run
        assertEquals("打开 新闻", runUnencodedGoal.goal)
        assertFalse(runUnencodedGoal.autoSubmit)

        val ask = DeepLinkRouter.parse("tapuseai://ask?text=Hello%20TapUse") as DeepLinkRouter.Route.Ask
        assertEquals("Hello TapUse", ask.prefillText)

        // Edge / invalid cases
        assertTrue(DeepLinkRouter.parse("tapuseai://run?preset=nonexistent") is DeepLinkRouter.Route.Invalid)
        assertTrue(DeepLinkRouter.parse("tapuseai://run") is DeepLinkRouter.Route.Invalid)
        assertTrue(DeepLinkRouter.parse("tapuseai://unknown") is DeepLinkRouter.Route.Invalid)
        assertNull(DeepLinkRouter.parse("https://tapuseai.com"))
        assertNull(DeepLinkRouter.parse(null))
        assertNull(DeepLinkRouter.parse("   "))
    }

    @Test
    fun telegramCommandParserEnforcesStrictAllowlistAndRoutesCommands() {
        val allowed = TelegramCommandParser.parseAllowedChatIds("123456, 987654; bad_id\n555")
        assertEquals(setOf(123456L, 987654L, 555L), allowed)

        // Unauthorized chat can ONLY call /id or /whoami
        assertEquals(
            TelegramCommandParser.Command.WhoAmI,
            TelegramCommandParser.parseTextMessage(999L, "/id", allowed)
        )
        assertEquals(
            TelegramCommandParser.Command.Unauthorized,
            TelegramCommandParser.parseTextMessage(999L, "Open Google News", allowed)
        )
        assertEquals(
            TelegramCommandParser.Command.Unauthorized,
            TelegramCommandParser.parseTextMessage(999L, "/stop", allowed)
        )
        // Empty allowlist must reject ALL commands except /id
        assertEquals(
            TelegramCommandParser.Command.Unauthorized,
            TelegramCommandParser.parseTextMessage(123456L, "Run task", emptySet())
        )

        // Authorized commands
        assertEquals(
            TelegramCommandParser.Command.Help,
            TelegramCommandParser.parseTextMessage(123456L, "/help@MyTapUseBot", allowed)
        )
        assertEquals(
            TelegramCommandParser.Command.Status,
            TelegramCommandParser.parseTextMessage(123456L, "/status", allowed)
        )
        assertEquals(
            TelegramCommandParser.Command.Stop,
            TelegramCommandParser.parseTextMessage(123456L, "/stop", allowed)
        )
        assertEquals(
            TelegramCommandParser.Command.Confirm("Yes, proceed."),
            TelegramCommandParser.parseTextMessage(123456L, "/yes", allowed)
        )
        assertEquals(
            TelegramCommandParser.Command.Confirm(null),
            TelegramCommandParser.parseTextMessage(123456L, "/no", allowed)
        )
        assertEquals(
            TelegramCommandParser.Command.Confirm("Use Keep instead"),
            TelegramCommandParser.parseTextMessage(123456L, "/confirm Use Keep instead", allowed)
        )

        val runTask = TelegramCommandParser.parseTextMessage(123456L, "帮我刷星铁每日", allowed) as TelegramCommandParser.Command.RunGoal
        assertEquals("帮我刷星铁每日", runTask.goal)
        assertFalse(runTask.continueSession)

        val contTask = TelegramCommandParser.parseTextMessage(123456L, "/continue 顺便领完宝箱", allowed) as TelegramCommandParser.Command.RunGoal
        assertEquals("顺便领完宝箱", contTask.goal)
        assertTrue(contTask.continueSession)

        val presetTask = TelegramCommandParser.parseTextMessage(123456L, "/preset news", allowed) as TelegramCommandParser.Command.RunGoal
        assertTrue(presetTask.goal.contains("Google News"))
    }

    @Test
    fun telegramBotClientParsesTextAndVoiceUpdatesAndSanitizesTokens() {
        val updatesJson = """
            {
              "ok": true,
              "result": [
                {
                  "update_id": 1001,
                  "message": {
                    "chat": { "id": 123456 },
                    "from": { "first_name": "Sinjie" },
                    "text": "Check today's headlines"
                  }
                },
                {
                  "update_id": 1002,
                  "message": {
                    "chat": { "id": 123456 },
                    "from": { "username": "sinjie_dev" },
                    "voice": {
                      "file_id": "AwACAgUAAxkBAA",
                      "mime_type": "audio/ogg",
                      "duration": 6,
                      "file_size": 14200
                    }
                  }
                }
              ]
            }
        """.trimIndent()

        val parsed = TelegramBotClient.parseUpdatesJson(updatesJson)
        assertEquals(2, parsed.size)
        assertEquals(1001L, parsed[0].updateId)
        assertEquals("Check today's headlines", parsed[0].text)
        assertNull(parsed[0].voice)

        assertEquals(1002L, parsed[1].updateId)
        assertEquals("AwACAgUAAxkBAA", parsed[1].voice!!.fileId)
        assertEquals("audio/ogg", parsed[1].voice!!.mimeType)
        assertEquals(6, parsed[1].voice!!.durationSec)

        // Token sanitization must strip raw token and regex bot token from error URLs
        val rawToken = "7123456789:AAFakeSecretToken_xyz123"
        val errorMsg = "Failed request to https://api.telegram.org/bot$rawToken/getUpdates"
        val sanitized = TelegramBotClient.sanitizeTokenFromError(errorMsg, rawToken)
        assertFalse("Bot token leaked in sanitized error: $sanitized", sanitized.contains(rawToken))
        assertTrue(sanitized.contains("[REDACTED_TOKEN]"))

        // Non-text/non-voice updates (stickers, photos, reactions) MUST still advance maxUpdateId so polling never hot-loops!
        val stickerOnlyJson = """
            {
              "ok": true,
              "result": [
                {
                  "update_id": 2005,
                  "message": {
                    "chat": { "id": 123456 },
                    "sticker": { "file_id": "CAACAgIAAxkBAA" }
                  }
                }
              ]
            }
        """.trimIndent()
        val batch = TelegramBotClient.parseUpdatesBatchJson(stickerOnlyJson)
        assertTrue(batch.messages.isEmpty())
        assertEquals(2005L, batch.maxUpdateId)
    }

    @Test
    fun voiceTranscriberBuildsGeminiAudioPayloadAndParsesTranscript() {
        val transcriber = TelegramVoiceTranscriber()
        val payload = transcriber.buildTranscriptionPayload("OggS-fake-bytes".toByteArray(), "audio/ogg")
        val parts = payload["contents"]!!.jsonArray[0].jsonObject["parts"]!!.jsonArray
        assertEquals("audio/ogg", parts[0].jsonObject["inline_data"]!!.jsonObject["mime_type"]!!.jsonPrimitive.content)

        val responseJson = """
            {
              "candidates": [{
                "content": {
                  "parts": [
                    { "thought": true, "text": "internal reasoning" },
                    { "text": "帮我打开 Google News 总结今天头条并存到 Keep" }
                  ]
                }
              }]
            }
        """.trimIndent()
        assertEquals("帮我打开 Google News 总结今天头条并存到 Keep", transcriber.parseTranscriptResponse(responseJson))
    }

    @Test
    fun telegramBotClientEnforcesBoundedReadAndCancelsInFlightPollImmediately() = runBlocking {
        // 1. Bounded voice reader rejects streams exceeding maxBytes
        val okBytes = TelegramBotClient.readBoundedBytes(ByteArrayInputStream(ByteArray(128) { 7 }), maxBytes = 256)
        assertEquals(128, okBytes.size)
        var threwCap = false
        try {
            TelegramBotClient.readBoundedBytes(ByteArrayInputStream(ByteArray(512) { 1 }), maxBytes = 256)
        } catch (_: IOException) {
            threwCap = true
        }
        assertTrue("Oversized voice stream must throw IOException", threwCap)

        // 2. Cancelling a coroutine running getUpdatesBatch immediately cancels the underlying OkHttp Call
        val startedLatch = CountDownLatch(1)
        val callWasCanceled = AtomicBoolean(false)
        val blockingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val call = chain.call()
                startedLatch.countDown()
                val deadline = System.currentTimeMillis() + 10_000L
                while (!call.isCanceled() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20)
                }
                callWasCanceled.set(call.isCanceled())
                throw IOException("Canceled")
            }
            .build()

        val bot = TelegramBotClient("123456:fakeToken", client = blockingClient)
        var caughtCancellation = false
        val job = launch(Dispatchers.IO) {
            try {
                bot.getUpdatesBatch(offset = 0L, timeoutSec = 25)
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
        }
        assertTrue("Expected OkHttp call to start", startedLatch.await(3, TimeUnit.SECONDS))
        val cancelStart = System.currentTimeMillis()
        job.cancel()
        job.join()
        val elapsed = System.currentTimeMillis() - cancelStart
        // Wait briefly for interceptor loop to observe call.isCanceled()
        delay(80)
        assertTrue("Coroutine cancellation must propagate CancellationException", caughtCancellation)
        assertTrue("Cancelling poll coroutine must cancel underlying OkHttp call", callWasCanceled.get())
        assertTrue("Cancel must complete rapidly (elapsed=${elapsed}ms)", elapsed < 2000L)
    }
}
