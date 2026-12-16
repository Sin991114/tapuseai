package com.tapuseai

import com.tapuseai.brain.BrainCallbacks
import com.tapuseai.brain.DeviceDriver
import com.tapuseai.brain.OnDeviceBrain
import com.tapuseai.brain.StepRecord
import com.tapuseai.data.AgentSettings
import com.tapuseai.llm.AgentPrompts
import com.tapuseai.llm.ClaudeProvider
import com.tapuseai.llm.GeminiProvider
import com.tapuseai.llm.GrokProvider
import com.tapuseai.llm.LlmProvider
import com.tapuseai.llm.LlmTurnRequest
import com.tapuseai.llm.LlmTurnResult
import com.tapuseai.llm.OpenRouterProvider
import com.tapuseai.perception.OcrElementBuilder
import com.tapuseai.perception.UiNodeFilter
import com.tapuseai.protocol.ActionResult
import com.tapuseai.protocol.AgentAction
import com.tapuseai.protocol.AgentDecision
import com.tapuseai.protocol.PixelRect
import com.tapuseai.protocol.ScreenObservation
import com.tapuseai.security.DisplayWindowSecurityParser
import com.tapuseai.security.OtpRedactor
import com.tapuseai.security.SensitiveAppPolicy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityHardGateTest {

    @Test
    fun blocksSensitiveBankingGovernmentBrokerageAndVaultPackages() {
        val mustBlock = listOf(
            "sg.ndi.sp",
            "sg.gov.cpf.cpfmobile",
            "com.dbs.sg.dbsmbanking",
            "com.dbs.dbspaylah",
            "com.dbs.future.wallet", // prefix rule
            "com.ocbc.mobile",
            "com.uob.mighty.app",
            "com.moomoo.trade",
            "cn.futu.trader",
            "com.onepassword.android",
            "com.x8bit.bitwarden",
            "com.google.android.apps.authenticator2",
            "com.samsung.android.samsungpass",
            "com.samsung.android.spay",
            "com.eg.android.AlipayGphone"
        )
        for (pkg in mustBlock) {
            assertTrue("Expected sensitive block for $pkg", SensitiveAppPolicy.isSensitivePackage(pkg))
            assertTrue("UiNodeFilter must exclude $pkg", UiNodeFilter.isExcludedPackage(pkg))
            assertTrue("UiNodeFilter sensitive check for $pkg", UiNodeFilter.isSensitiveBlockedPackage(pkg))
        }

        val mustAllow = listOf(
            "com.google.android.apps.magazines",
            "com.google.android.keep",
            "com.samsung.android.app.notes",
            "com.android.chrome",
            "com.whatsapp",
            "com.Slack",
            "com.google.android.gm",
            "com.HoYoverse.hkrpgoversea",
            "com.android.settings"
        )
        for (pkg in mustAllow) {
            assertFalse("Must NOT block normal app $pkg", SensitiveAppPolicy.isSensitivePackage(pkg))
            assertFalse("UiNodeFilter must NOT exclude normal app $pkg", UiNodeFilter.isExcludedPackage(pkg))
        }
    }

    @Test
    fun blocksSensitiveOpenAppQueriesWithoutFalsePositives() {
        assertTrue(SensitiveAppPolicy.isSensitiveQuery("Singpass"))
        assertTrue(SensitiveAppPolicy.isSensitiveQuery("Open DBS digibank"))
        assertTrue(SensitiveAppPolicy.isSensitiveQuery("moomoo"))
        assertTrue(SensitiveAppPolicy.isSensitiveQuery("支付宝"))
        assertTrue(SensitiveAppPolicy.isSensitiveQuery("1Password"))
        assertTrue(SensitiveAppPolicy.isSensitiveComponent("sg.ndi.sp/.MainActivity"))

        assertFalse(SensitiveAppPolicy.isSensitiveQuery("Google Keep"))
        assertFalse(SensitiveAppPolicy.isSensitiveQuery("Google News"))
        assertFalse(SensitiveAppPolicy.isSensitiveQuery("Honkai: Star Rail"))
        assertFalse(SensitiveAppPolicy.isSensitiveQuery("Samsung Notes"))
        assertFalse(SensitiveAppPolicy.isSensitiveQuery("WhatsApp"))
    }

    @Test
    fun uiNodeFilterExcludesSensitiveAppsMasksPasswordsAndRedactsOtps() {
        val nodes = listOf(
            // Sensitive banking app node -> must be completely dropped
            UiNodeFilter.RawNode(
                windowId = 1,
                packageName = "com.dbs.sg.dbsmbanking",
                className = "android.widget.TextView",
                text = "Account Balance $50,000",
                contentDesc = "",
                hintText = "",
                resourceId = "balance",
                clickable = true,
                editable = false,
                scrollable = false,
                visibleToUser = true,
                boundsPx = PixelRect(100, 100, 600, 200)
            ),
            // Password EditText in a normal app -> text masked
            UiNodeFilter.RawNode(
                windowId = 2,
                packageName = "com.android.chrome",
                className = "android.widget.EditText",
                text = "SuperSecretPass99",
                contentDesc = "",
                hintText = "Password",
                resourceId = "password_input",
                clickable = true,
                editable = true,
                scrollable = false,
                visibleToUser = true,
                boundsPx = PixelRect(100, 300, 900, 420),
                isPassword = true
            ),
            // SMS banner snippet containing an OTP
            UiNodeFilter.RawNode(
                windowId = 2,
                packageName = "com.android.chrome",
                className = "android.widget.TextView",
                text = "Your verification code is 849201. Do not share.",
                contentDesc = "",
                hintText = "",
                resourceId = "",
                clickable = false,
                editable = false,
                scrollable = false,
                visibleToUser = true,
                boundsPx = PixelRect(100, 500, 900, 580)
            )
        )

        val filtered = UiNodeFilter.filterNodes(nodes, 1080, 2160)
        assertEquals(1, filtered.elements.size)
        assertEquals("com.android.chrome", filtered.elements[0].packageName)
        assertEquals(OtpRedactor.REDACTED_PASSWORD, filtered.elements[0].text)
        assertFalse(filtered.elements[0].text.contains("SuperSecret"))

        assertEquals(1, filtered.textSnippets.size)
        assertTrue(filtered.textSnippets[0].text.contains(OtpRedactor.REDACTED_OTP))
        assertFalse(filtered.textSnippets[0].text.contains("849201"))
    }

    @Test
    fun otpRedactorRedactsEnglishAndChineseCodesWithoutFalsePositives() {
        val samples = listOf(
            "Your verification code is 482910" to "482910",
            "OTP: 123 456 (valid 5 mins)" to "123 456",
            "839201 is your DBS OTP" to "839201",
            "G-592014 is your Google verification code" to "592014",
            "【微信】验证码：928374，请勿转发" to "928374",
            "动态口令 123-456 仅限本人使用" to "123-456",
            "84920135 为您的本次登录验证码" to "84920135",
            "交易密码：654321" to "654321",
            "Your WhatsApp code: 482-910" to "482-910",
            "OTP: 112233 and backup OTP: 445566" to "445566"
        )

        for ((input, secret) in samples) {
            val res = OtpRedactor.redact(input)
            assertTrue("Expected OTP redaction for: $input", res.hadRedactions)
            assertTrue("Expected placeholder for: $input -> ${res.redactedText}", res.redactedText.contains(OtpRedactor.REDACTED_OTP))
            assertFalse("Raw secret '$secret' leaked in: ${res.redactedText}", res.redactedText.contains(secret))
        }

        // Must NOT false-positive on normal screen prompts, coordinates, dates, or game instructions
        val cleanTexts = listOf(
            "SCREEN: 1600x900 | wide=true | split=false",
            "[12] win=4 Button(TAP) at=(500,820) text=\"再来一次\"",
            "CURRENT_LOCAL_TIME: 2026-12-13 00:47 (Sunday)",
            "STEP: 14 / 60",
            "如遇登录密码/验证码或大版本更新下载，用 ask_user 暂停询问",
            "完成每日实训 500/500 活跃度，消耗 120 点开拓力"
        )
        for (clean in cleanTexts) {
            val res = OtpRedactor.redact(clean)
            assertFalse("Unexpected false-positive redaction on: $clean -> ${res.redactedText}", res.hadRedactions)
            assertEquals(clean, res.redactedText)
        }
    }

    @Test
    fun allFourLlmProvidersRedactOtpsBeforeSendingPayload() {
        val obs = ScreenObservation(
            timestampMs = 1L,
            screenWidthPx = 1080,
            screenHeightPx = 2160,
            isWideScreen = false,
            isSplitScreen = false,
            targetWindows = emptyList(),
            elements = emptyList(),
            textSnippets = emptyList(),
            compactUiPrompt = "VISIBLE_TEXT: 您的登录验证码为 774920，5分钟有效"
        )
        val req = LlmTurnRequest(
            goal = "Check messages",
            stepIndex = 1,
            maxSteps = 10,
            observation = obs,
            scratchpad = listOf("SMS OTP: 991234"),
            history = emptyList()
        )

        val prompt = AgentPrompts.buildUserPrompt(req)
        assertFalse(prompt.contains("774920"))
        assertFalse(prompt.contains("991234"))
        assertTrue(prompt.contains(OtpRedactor.REDACTED_OTP))

        val payloads = listOf(
            GeminiProvider("k", "m").buildRequestPayload(req).toString(),
            ClaudeProvider("k", "m").buildRequestPayload(req).toString(),
            GrokProvider("k", "m").buildRequestPayload(req).toString(),
            OpenRouterProvider("k", "m").buildRequestPayload(req).toString()
        )
        for (p in payloads) {
            assertFalse("Provider payload leaked UI OTP!", p.contains("774920"))
            assertFalse("Provider payload leaked scratchpad OTP!", p.contains("991234"))
            assertTrue("Provider payload should contain redacted placeholder", p.contains(OtpRedactor.REDACTED_OTP))
        }
    }

    @Test
    fun dumpsysSecurityParserDetectsFlagSecureAndSensitiveAppStrictlyScopedToDisplay() {
        val dump = """
            Window #0 Window{a1b2c3 u0 com.dbs.sg.dbsmbanking/com.dbs.MainActivity}:
              mDisplayId=0 mSession=Session{123}
              mOwnerPackageName=com.dbs.sg.dbsmbanking
              mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION fl=#81812100}
              mViewVisibility=0x0 mHasSurface=true isOnScreen=true

            Window #1 Window{d4e5f6 u0 com.android.chrome/org.chromium.chrome.browser.ChromeTabbedActivity}:
              mDisplayId=14 mSession=Session{456}
              mOwnerPackageName=com.android.chrome
              mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION fl=#81810100}
              mViewVisibility=0x0 mHasSurface=true isOnScreen=true

            Window #2 Window{998877 u0 com.example.incognito/.SecretActivity}:
              mDisplayId=14 mSession=Session{789}
              mOwnerPackageName=com.example.incognito
              mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION fl=#81812100}
              mViewVisibility=0x8 mHasSurface=false isOnScreen=false
        """.trimIndent()

        // Display #0 has DBS + FLAG_SECURE (0x2000 bit set in 0x81812100)
        val disp0 = DisplayWindowSecurityParser.parseDumpsysWindows(dump, targetDisplayId = 0)
        assertTrue(disp0.isBlocked)
        assertTrue(disp0.hasSecureWindow)
        assertEquals("com.dbs.sg.dbsmbanking", disp0.sensitivePackage)
        assertNotNull(disp0.blockedReason())

        // Display #14 has ONLY visible Chrome (no FLAG_SECURE) and a GONE (0x8) window -> NOT blocked!
        val disp14 = DisplayWindowSecurityParser.parseDumpsysWindows(dump, targetDisplayId = 14)
        assertFalse(disp14.isBlocked)
        assertFalse(disp14.hasSecureWindow)
        assertNull(disp14.sensitivePackage)
        assertEquals(listOf("com.android.chrome"), disp14.activePackages)

        // Now test a visible FLAG_SECURE window on Display #14 (e.g. Chrome Incognito)
        val dumpSecure14 = """
            Window #1 Window{d4e5f6 u0 com.android.chrome/org.chromium.chrome.browser.ChromeTabbedActivity}:
              mDisplayId=14
              mOwnerPackageName=com.android.chrome
              mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION fl=0x01812100}
              mViewVisibility=0x0 mHasSurface=true isOnScreen=true
        """.trimIndent()
        val parsedSecure = DisplayWindowSecurityParser.parseDumpsysWindows(dumpSecure14, targetDisplayId = 14)
        assertTrue(parsedSecure.isBlocked)
        assertTrue(parsedSecure.hasSecureWindow)
        assertEquals("com.android.chrome", parsedSecure.secureWindowOwner)

        // AIDL encode/decode round-trip
        val decoded = DisplayWindowSecurityParser.DisplaySecuritySnapshot.decode(parsedSecure.encode())
        assertEquals(parsedSecure, decoded)
    }

    @Test
    fun onDeviceBrainPausesBeforeCallingLlmWhenSecurityGateTriggers() = runTest {
        var llmCalls = 0
        var askedQuestion: String? = null
        var finishedMsg: String? = null
        var lastPreview: String? = "non-null-initial"

        val driver = object : DeviceDriver {
            override suspend fun observe(includeScreenshot: Boolean): ScreenObservation {
                return ScreenObservation(
                    timestampMs = 1L,
                    screenWidthPx = 1080,
                    screenHeightPx = 2160,
                    isWideScreen = false,
                    isSplitScreen = false,
                    targetWindows = emptyList(),
                    elements = emptyList(),
                    textSnippets = emptyList(),
                    compactUiPrompt = "SECURITY_GATE_BLOCKED",
                    somImageBase64 = null,
                    securityBlockedReason = SensitiveAppPolicy.blockedReasonForPackage("sg.ndi.sp")
                )
            }

            override suspend fun execute(
                action: AgentAction,
                observation: ScreenObservation,
                preferAdjacentSplit: Boolean
            ): ActionResult = ActionResult(true, "unused")
        }

        val provider = object : LlmProvider {
            override val name = "ShouldNeverBeCalled"
            override suspend fun nextDecision(request: LlmTurnRequest): LlmTurnResult {
                llmCalls++
                error("LLM must NEVER be invoked on a security-blocked surface!")
            }
        }

        val brain = OnDeviceBrain(
            driver = driver,
            provider = provider,
            settings = AgentSettings(maxSteps = 5, sendScreenshot = true),
            callbacks = object : BrainCallbacks {
                override fun onStatus(banner: String) {}
                override fun onObservation(somBase64: String?, isWideScreen: Boolean, isSplitScreen: Boolean, activeApp: String) {
                    lastPreview = somBase64
                }
                override fun onStep(record: StepRecord, scratchpadSnapshot: List<String>, totalPromptTokens: Int, totalOutputTokens: Int) {}
                override fun onFinished(summary: String) { finishedMsg = summary }
                override fun onError(errorMessage: String) { throw AssertionError("Unexpected error: $errorMessage") }
                override suspend fun awaitUserConfirmation(question: String): String? {
                    askedQuestion = question
                    return null // User cancels
                }
            }
        )

        brain.run("Open Singpass and check profile")

        assertEquals(0, llmCalls)
        assertNull(lastPreview)
        assertNotNull(askedQuestion)
        assertTrue(askedQuestion!!.contains("sg.ndi.sp"))
        assertTrue(finishedMsg!!.contains("security gate", ignoreCase = true))
    }

    @Test
    fun dumpsysParserDetectsAndroid11To16SymbolicSecureFlagWithoutFalsePositives() {
        // Real Android 11-16 WindowManager.LayoutParams.toString() prints symbolic `fl=... SECURE ...`
        val android16SymbolicDump = """
            Window #1 Window{a1b2c3 u0 com.android.chrome/org.chromium.chrome.browser.ChromeTabbedActivity}:
              mDisplayId=14 rootTaskId=77
              mOwnerUid=10234 package=com.android.chrome
              mAttrs={(0,0)(fillxfill) sim={adjust=resize} ty=BASE_APPLICATION fmt=TRANSLUCENT
                fl=LAYOUT_IN_SCREEN LAYOUT_INSET_DECOR SECURE HARDWARE_ACCELERATED DRAWS_SYSTEM_BAR_BACKGROUNDS
                pfl=USE_BLAST}
              mViewVisibility=0x0 mHasSurface=true isOnScreen=true isVisible=true
        """.trimIndent()
        val resSecure = DisplayWindowSecurityParser.parseDumpsysWindows(android16SymbolicDump, targetDisplayId = 14)
        assertTrue("Must detect symbolic `fl=... SECURE ...` on Android 11-16", resSecure.isBlocked)
        assertTrue(resSecure.hasSecureWindow)
        assertEquals("com.android.chrome", resSecure.secureWindowOwner)

        // Window type SECURE_SYSTEM_OVERLAY without FLAG_SECURE in fl= must NOT false-trigger
        val nonSecureOverlayDump = """
            Window #2 Window{d4e5f6 u0 com.android.systemui/Overlay}:
              mDisplayId=14
              mOwnerPackageName=com.android.systemui
              mAttrs={(0,0)(fillxfill) ty=SECURE_SYSTEM_OVERLAY fl=NOT_FOCUSABLE LAYOUT_IN_SCREEN HARDWARE_ACCELERATED}
              mViewVisibility=0x0 mHasSurface=true isOnScreen=true isVisible=true
        """.trimIndent()
        val resOverlay = DisplayWindowSecurityParser.parseDumpsysWindows(nonSecureOverlayDump, targetDisplayId = 14)
        assertFalse("ty=SECURE_SYSTEM_OVERLAY without fl=SECURE must not false-trigger", resOverlay.hasSecureWindow)

        // mIsSecure=true property format must also trigger
        val mIsSecureDump = """
            Window #3 Window{778899 u0 com.example.app/.Main}:
              mDisplayId=14
              mOwnerPackageName=com.example.app
              mIsSecure=true
              mViewVisibility=0x0 mHasSurface=true isOnScreen=true
        """.trimIndent()
        assertTrue(DisplayWindowSecurityParser.parseDumpsysWindows(mIsSecureDump, targetDisplayId = 14).hasSecureWindow)
    }

    @Test
    fun otpRedactorHandlesMultilineInterveningDigitsRangeEdgeCasesAndOcrElements() {
        val advancedSamples = listOf(
            "Verification code\n482910" to "482910",
            "验证码：\n928374" to "928374",
            "Your OTP (valid 5 min): 482910" to "482910",
            "您的短信验证码（5分钟内有效）：482910" to "482910",
            "OTP for \$100 transfer is 482910" to "482910",
            "Your Apple ID code is 482910" to "482910",
            "Your 6-digit code: 482910" to "482910",
            "Use code 482910 to verify" to "482910",
            "482910 is your code" to "482910",
            "1234 is your verification codex" to "1234"
        )
        for ((input, secret) in advancedSamples) {
            val res = OtpRedactor.redact(input)
            assertTrue("Expected redaction for: $input", res.hadRedactions)
            assertFalse("Secret '$secret' leaked in: ${res.redactedText}", res.redactedText.contains(secret))
            assertTrue(res.redactedText.contains(OtpRedactor.REDACTED_OTP))
        }

        // Must NOT false-positive on zip/postal/promo codes or currency amounts
        val safeStrings = listOf(
            "Your zip code is 12345",
            "Use promo code 2026",
            "Verification code valid until 2026-12-13"
        )
        for (safe in safeStrings) {
            assertFalse("Unexpected redaction on safe string: $safe", OtpRedactor.redact(safe).hadRedactions)
        }

        // OcrElementBuilder must redact OTPs before placing them in UiElement.text
        val ocrElems = OcrElementBuilder.buildElements(
            items = listOf(OcrElementBuilder.RawOcrItem("验证码: 749201", 10, 10, 300, 80)),
            bitmapWidth = 1080,
            bitmapHeight = 2160,
            displayWidth = 1080,
            displayHeight = 2160,
            windowId = 1,
            packageName = "com.example.chat"
        )
        assertEquals(1, ocrElems.size)
        assertFalse(ocrElems[0].text.contains("749201"))
        assertTrue(ocrElems[0].text.contains(OtpRedactor.REDACTED_OTP))

        // AgentPrompts.buildUserPrompt must refuse security-blocked observations as defense-in-depth
        val blockedObs = ScreenObservation(
            timestampMs = 1L,
            screenWidthPx = 1080,
            screenHeightPx = 2160,
            isWideScreen = false,
            isSplitScreen = false,
            targetWindows = emptyList(),
            elements = emptyList(),
            textSnippets = emptyList(),
            compactUiPrompt = "BLOCKED",
            securityBlockedReason = "BLOCKED_SECURITY_GATE: FLAG_SECURE"
        )
        var threwSecurity = false
        try {
            AgentPrompts.buildUserPrompt(
                LlmTurnRequest("Test", 1, 5, blockedObs, emptyList(), emptyList())
            )
        } catch (_: SecurityException) {
            threwSecurity = true
        }
        assertTrue("AgentPrompts.buildUserPrompt must throw SecurityException on blocked observation", threwSecurity)
    }

    @Test
    fun otpRedactorDoesNotLeakOtpAfterCurrencyOrDateNumberAndHandlesContextualEditTextAndStackedOcr() {
        // Real-world bank SMS where a currency amount or ISO date precedes the actual OTP
        val bankSamples = listOf(
            "【DBS】Your OTP for transaction of SGD 1200.00 is 849201" to Pair("849201", "1200.00"),
            "Your OTP for \$1000.00 transfer is 482910" to Pair("482910", "\$1000.00"),
            "Verification code (valid until 2026-12-13): 482910" to Pair("482910", "2026-12-13")
        )
        for ((input, pair) in bankSamples) {
            val (secret, preserved) = pair
            val res = OtpRedactor.redact(input)
            assertTrue("Expected OTP redaction for: $input", res.hadRedactions)
            assertFalse("OTP '$secret' leaked in: ${res.redactedText}", res.redactedText.contains(secret))
            assertTrue("Expected preserved non-OTP '$preserved' in: ${res.redactedText}", res.redactedText.contains(preserved))
            assertTrue(res.redactedText.contains(OtpRedactor.REDACTED_OTP))
        }

        // Must NOT jump across sentence boundary to redact unrelated hotline numbers
        val expiredSms = "Your OTP expired. Call 18001234 for help."
        assertFalse("Must not redact hotline number across sentence boundary", OtpRedactor.redact(expiredSms).hadRedactions)

        // Contextual EditText: hint="Enter verification code", text="482910"
        val otpEditText = UiNodeFilter.RawNode(
            windowId = 3,
            packageName = "com.android.chrome",
            className = "android.widget.EditText",
            text = "482910",
            contentDesc = "",
            hintText = "Enter verification code",
            resourceId = "otp_field",
            clickable = true,
            editable = true,
            scrollable = false,
            visibleToUser = true,
            boundsPx = PixelRect(120, 400, 900, 500)
        )
        val filtered = UiNodeFilter.filterNodes(listOf(otpEditText), 1080, 2160)
        assertEquals(1, filtered.elements.size)
        assertEquals(OtpRedactor.REDACTED_OTP, filtered.elements[0].text)
        assertFalse(filtered.elements[0].text.contains("482910"))
        val redactionRects = UiNodeFilter.extractRedactionRects(listOf(otpEditText))
        assertEquals(listOf(PixelRect(120, 400, 900, 500)), redactionRects)

        // Vertically stacked 2-line OCR OTP ("Verification code" directly above "482910") + truncated OTP beyond maxElements
        val stackedItems = listOf(
            OcrElementBuilder.RawOcrItem("Play", 20, 20, 120, 60),
            OcrElementBuilder.RawOcrItem("Settings", 20, 80, 180, 120),
            OcrElementBuilder.RawOcrItem("Verification code", 200, 200, 500, 240),
            OcrElementBuilder.RawOcrItem("482910", 240, 255, 420, 305),
            OcrElementBuilder.RawOcrItem("短信验证码: 739104", 200, 600, 600, 650)
        )
        val ocrRes = OcrElementBuilder.buildElementsWithRedactions(
            items = stackedItems,
            bitmapWidth = 1080,
            bitmapHeight = 1080,
            displayWidth = 1080,
            displayHeight = 1080,
            windowId = 1,
            packageName = "com.example.game",
            maxElements = 4
        )
        // Stacked code element must be redacted in text AND masked in redactionRects
        assertTrue(ocrRes.elements.none { it.text.contains("482910") })
        assertTrue(ocrRes.elements.any { it.text == OtpRedactor.REDACTED_OTP })
        // Both stacked code (index 3) and truncated item beyond maxElements=4 (index 4) must be in redactionRects
        assertTrue("Stacked OCR OTP rect must be masked", ocrRes.redactionRects.contains(PixelRect(240, 255, 420, 305)))
        assertTrue("Truncated OCR OTP rect beyond maxElements must STILL be masked", ocrRes.redactionRects.contains(PixelRect(200, 600, 600, 650)))

        // dumpsys fl=... SECURE at end-of-line followed by non-key= line must still be detected
        val eolSecureDump = """
            Window #1 Window{abc u0 com.example.secure/.Main}:
              mDisplayId=14
              mOwnerPackageName=com.example.secure
              mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION fl=LAYOUT_IN_SCREEN SECURE
              (extra-non-kv-line)}
              mViewVisibility=0x0 mHasSurface=true isOnScreen=true isVisible=true
        """.trimIndent()
        assertTrue(
            "fl=... SECURE at end-of-line must be detected",
            DisplayWindowSecurityParser.parseDumpsysWindows(eolSecureDump, 14).hasSecureWindow
        )
    }

    @Test
    fun dumpsysParserHandlesUnprefixedAllAlphaHexAndSamsungTrailingSection() {
        // Unprefixed lowercase all-alpha hex `fl=feaa` has 0x2000 (FLAG_SECURE) bit set (0xfeaa & 0x2000 != 0)
        val allAlphaSecure = """
            Window #1 Window{abc u0 com.example.alpha/.Main}:
              mDisplayId=14
              mOwnerPackageName=com.example.alpha
              mAttrs={(0,0)(fillxfill) fl=feaa}
              mViewVisibility=0x0 mHasSurface=true isOnScreen=true
        """.trimIndent()
        assertTrue(
            "All-alpha lowercase hex fl=feaa (bit 0x2000 set) must be detected as FLAG_SECURE",
            DisplayWindowSecurityParser.parseDumpsysWindows(allAlphaSecure, 14).hasSecureWindow
        )

        // Unprefixed lowercase all-alpha hex without 0x2000 bit (0xdead & 0x2000 == 0) must NOT trigger
        val allAlphaNonSecure = """
            Window #1 Window{abc u0 com.example.alpha/.Main}:
              mDisplayId=14
              mOwnerPackageName=com.example.alpha
              mAttrs={(0,0)(fillxfill) fl=dead}
              mViewVisibility=0x0 mHasSurface=true isOnScreen=true
        """.trimIndent()
        assertFalse(
            "fl=dead (bit 0x2000 clear) must not trigger FLAG_SECURE",
            DisplayWindowSecurityParser.parseDumpsysWindows(allAlphaNonSecure, 14).hasSecureWindow
        )

        // Uppercase symbolic flag name `FEED` (which happens to be valid hex with 0x2000 set) must NOT false-trigger
        val uppercaseSymbolic = """
            Window #1 Window{abc u0 com.example.sym/.Main}:
              mDisplayId=14
              mOwnerPackageName=com.example.sym
              mAttrs={(0,0)(fillxfill) fl=FEED LAYOUT_IN_SCREEN}
              mViewVisibility=0x0 mHasSurface=true isOnScreen=true
        """.trimIndent()
        assertFalse(
            "Uppercase symbolic token FEED must not be parsed as hex FLAG_SECURE",
            DisplayWindowSecurityParser.parseDumpsysWindows(uppercaseSymbolic, 14).hasSecureWindow
        )

        // Samsung One UI 8 appends `Hiding System Alert Windows:` after the last `Window #N` block;
        // a secure window on another display inside that trailing section must NOT bleed into display #14.
        val samsungTrailingDump = """
            Window #1 Window{abc u0 com.android.settings/.Settings}:
              mDisplayId=14
              mOwnerPackageName=com.android.settings
              mAttrs={(0,0)(fillxfill)
                fl=81810300
                sfl=100001}
              mViewVisibility=0x0 mHasSurface=true isOnScreen=true

              Hiding System Alert Windows:
              #1 Window{def u0 com.example.bank/.Vault}:
                mDisplayId=0
                mOwnerPackageName=com.example.bank
                mAttrs={(0,0)(fillxfill)
                  fl=81812100}
        """.trimIndent()
        val parsed = DisplayWindowSecurityParser.parseDumpsysWindows(samsungTrailingDump, 14)
        assertFalse("Trailing Hiding System Alert Windows section must not contaminate display #14", parsed.isBlocked)
        assertEquals(listOf("com.android.settings"), parsed.activePackages)

        // One UI 8 also appends `WindowContextListenerController:` and `WINDOW MANAGER EXTENSION`
        val samsungExtensionDump = """
            Window #1 Window{abc u0 com.android.settings/.Settings}:
              mDisplayId=14
              mOwnerPackageName=com.android.settings
              mAttrs={(0,0)(fillxfill) fl=81810300}
              mViewVisibility=0x0 mHasSurface=true isOnScreen=true

            WindowContextListenerController:
              mAttrs={(0,0) fl=81812100}
            WINDOW MANAGER EXTENSION
              mSecure=true
        """.trimIndent()
        val parsedExt = DisplayWindowSecurityParser.parseDumpsysWindows(samsungExtensionDump, 14)
        assertFalse("Trailing WindowContextListenerController/WINDOW MANAGER sections must not contaminate display #14", parsedExt.isBlocked)
    }
}
