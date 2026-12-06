package com.tapuseai

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tapuseai.brain.BrainCallbacks
import com.tapuseai.brain.DeviceDriver
import com.tapuseai.brain.OnDeviceBrain
import com.tapuseai.brain.StepRecord
import com.tapuseai.data.AgentSettings
import com.tapuseai.data.ProviderType
import com.tapuseai.data.SettingsRepository
import com.tapuseai.llm.LlmProvider
import com.tapuseai.llm.LlmTurnRequest
import com.tapuseai.llm.LlmTurnResult
import com.tapuseai.perception.CoordinateMapper
import com.tapuseai.perception.SomRenderer
import com.tapuseai.perception.UiNodeFilter
import com.tapuseai.protocol.ActionResult
import com.tapuseai.protocol.AgentAction
import com.tapuseai.protocol.AgentDecision
import com.tapuseai.protocol.NormRect
import com.tapuseai.protocol.PixelRect
import com.tapuseai.protocol.ScreenObservation
import com.tapuseai.protocol.UiElement
import com.tapuseai.protocol.WindowSnapshot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs directly on a connected Android 11+ device
 * to verify real Keystore encryption, wide-screen SoM rendering,
 * PackageManager app resolution, and end-to-end AgentBrain execution.
 */
@RunWith(AndroidJUnit4::class)
class TapUseDeviceInstrumentedTest {

    @Test
    fun encryptedSettingsRoundTripOnAndroidKeystore() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repo = SettingsRepository(context)
        val original = repo.load()

        try {
            val testConfig = AgentSettings(
                provider = ProviderType.GEMINI,
                geminiApiKey = "test-gemini-key-tapuseai",
                geminiModel = "gemini-4-hydrogen",
                claudeApiKey = "test-claude-key",
                claudeModel = "claude-sonnet-4-5",
                openRouterApiKey = "test-openrouter-key",
                openRouterModel = "google/gemini-2.5-flash",
                maxSteps = 30,
                preferSplitScreen = true,
                sendScreenshot = true,
                remoteMacBrainUrl = "wss://mac-brain.tailnet.ts.net/ws"
            )
            repo.save(testConfig)
            val loaded = repo.load()

            assertEquals(ProviderType.GEMINI, loaded.provider)
            assertEquals("test-gemini-key-tapuseai", loaded.geminiApiKey)
            assertEquals("gemini-4-hydrogen", loaded.geminiModel)
            assertEquals("test-claude-key", loaded.claudeApiKey)
            assertEquals("test-openrouter-key", loaded.openRouterApiKey)
            assertEquals(30, loaded.maxSteps)
            assertEquals("wss://mac-brain.tailnet.ts.net/ws", loaded.remoteMacBrainUrl)
        } finally {
            repo.save(original)
        }
    }

    @Test
    fun somRendererProducesValidCompactJpegForWideScreen() {
        // Wide-screen display dimensions (e.g. Galaxy Z Fold 7 inner display 1968 x 2184)
        val width = 1968
        val height = 2184
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawColor(Color.rgb(245, 247, 250))

        val elements = listOf(
            UiElement(
                id = 1, windowId = 2, packageName = "com.google.android.apps.magazines",
                role = "TextView", text = "Top SG Headline", clickable = true,
                boundsPx = PixelRect(1020, 220, 1920, 380),
                boundsNorm = CoordinateMapper.toNormRect(PixelRect(1020, 220, 1920, 380), width, height)
            ),
            UiElement(
                id = 2, windowId = 2, packageName = "com.google.android.apps.magazines",
                role = "TextView", text = "Sponsored", clickable = true, isAd = true,
                boundsPx = PixelRect(1020, 420, 1920, 560),
                boundsNorm = CoordinateMapper.toNormRect(PixelRect(1020, 420, 1920, 560), width, height)
            ),
            UiElement(
                id = 3, windowId = 2, packageName = "com.google.android.keep",
                role = "Input", hintText = "Note", editable = true,
                boundsPx = PixelRect(1020, 620, 1920, 920),
                boundsNorm = CoordinateMapper.toNormRect(PixelRect(1020, 620, 1920, 920), width, height)
            )
        )

        val base64 = SomRenderer.renderAnnotatedJpegBase64(bitmap, elements)
        bitmap.recycle()

        val jpegBytes = Base64.decode(base64, Base64.DEFAULT)
        assertTrue("JPEG payload should be non-empty", jpegBytes.size > 2_000)
        assertTrue("JPEG payload should stay compact for 5G (<250KB)", jpegBytes.size < 250_000)

        val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
        assertNotNull("Decoded JPEG bitmap must be valid", decoded)
        assertTrue("Long edge should scale down to <= 1080", maxOf(decoded.width, decoded.height) <= 1080)
        decoded.recycle()
    }

    @Test
    fun packageDiscoveryFindsInstalledApps() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pm = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
        val packages = apps.map { it.activityInfo.packageName }.toSet()

        assertTrue("Should discover TapUseAI itself", "com.tapuseai" in packages)
        assertTrue("Should discover Android Settings", "com.android.settings" in packages)
        assertTrue("Should discover multiple apps via QUERY_ALL_PACKAGES", packages.size >= 10)
    }

    @Test
    fun onDeviceBrainCompletesGoogleNewsToKeepWorkflowWithAdFiltering() = runTest {
        val executedActions = mutableListOf<AgentAction>()
        var currentPhase = 0

        val mockDriver = object : DeviceDriver {
            override suspend fun observe(includeScreenshot: Boolean): ScreenObservation {
                val (pkg, rawNodes) = when (currentPhase) {
                    0 -> "" to emptyList()
                    1 -> "com.google.android.apps.magazines" to listOf(
                        UiNodeFilter.RawNode(
                            windowId = 10, packageName = "com.google.android.apps.magazines",
                            className = "android.widget.TextView", text = "Singapore launches national AI testbed",
                            contentDesc = "", hintText = "", resourceId = "headline_1",
                            clickable = true, editable = false, scrollable = false, visibleToUser = true,
                            boundsPx = PixelRect(1020, 200, 1920, 340)
                        ),
                        UiNodeFilter.RawNode(
                            windowId = 10, packageName = "com.google.android.apps.magazines",
                            className = "android.widget.TextView", text = "Sponsored",
                            contentDesc = "", hintText = "", resourceId = "ad_badge",
                            clickable = true, editable = false, scrollable = false, visibleToUser = true,
                            boundsPx = PixelRect(1020, 380, 1400, 440)
                        )
                    )
                    2 -> "com.google.android.apps.magazines" to listOf(
                        UiNodeFilter.RawNode(
                            windowId = 10, packageName = "com.google.android.apps.magazines",
                            className = "android.widget.TextView", text = "Global semiconductor demand rises 18%",
                            contentDesc = "", hintText = "", resourceId = "headline_2",
                            clickable = true, editable = false, scrollable = false, visibleToUser = true,
                            boundsPx = PixelRect(1020, 200, 1920, 340)
                        )
                    )
                    else -> "com.google.android.keep" to listOf(
                        UiNodeFilter.RawNode(
                            windowId = 11, packageName = "com.google.android.keep",
                            className = "android.widget.EditText", text = "",
                            contentDesc = "", hintText = "Note", resourceId = "edit_note_text",
                            clickable = true, editable = true, scrollable = false, visibleToUser = true,
                            boundsPx = PixelRect(1020, 300, 1920, 900)
                        )
                    )
                }

                val filtered = UiNodeFilter.filterNodes(rawNodes, 1968, 2184)
                val windows = if (pkg.isEmpty()) emptyList() else listOf(
                    WindowSnapshot(10, pkg, "", PixelRect(984, 0, 1968, 2184), NormRect(500, 0, 1000, 1000), true)
                )
                return ScreenObservation(
                    timestampMs = System.currentTimeMillis(),
                    screenWidthPx = 1968,
                    screenHeightPx = 2184,
                    isWideScreen = true,
                    isSplitScreen = true,
                    targetWindows = windows,
                    elements = filtered.elements,
                    textSnippets = filtered.textSnippets,
                    compactUiPrompt = UiNodeFilter.formatCompactPrompt(1968, 2184, true, true, windows, filtered.elements, filtered.textSnippets)
                )
            }

            override suspend fun execute(
                action: AgentAction,
                observation: ScreenObservation,
                preferAdjacentSplit: Boolean
            ): ActionResult {
                executedActions.add(action)
                currentPhase++
                return ActionResult(true, "Executed ${action.type}")
            }
        }

        val scriptedLlm = object : LlmProvider {
            override val name = "MockGemini4Hydrogen"
            override suspend fun nextDecision(request: LlmTurnRequest): LlmTurnResult {
                val decision = when (request.stepIndex) {
                    1 -> AgentDecision(
                        thought = "Open Google News on adjacent Android right pane",
                        action = AgentAction(type = "open_app", app = "Google News", adjacent = true)
                    )
                    2 -> {
                        // Verify ad badge was flagged in prompt
                        assertTrue(request.observation.compactUiPrompt.contains("AD"))
                        AgentDecision(
                            thought = "Skip sponsored ad, save headline 1 and scroll down",
                            scratchpadAppend = "1. Singapore launches national AI testbed",
                            action = AgentAction(type = "scroll", direction = "down", amount = 0.6f)
                        )
                    }
                    3 -> AgentDecision(
                        thought = "Save headline 2 and switch right pane to Google Keep",
                        scratchpadAppend = "2. Global semiconductor demand rises 18%",
                        action = AgentAction(type = "open_app", app = "Google Keep", adjacent = true)
                    )
                    4 -> {
                        assertEquals(2, request.scratchpad.size)
                        AgentDecision(
                            thought = "Write compiled daily digest into Google Keep note",
                            action = AgentAction(
                                type = "type_text",
                                elementId = 1,
                                text = request.scratchpad.joinToString("\n")
                            )
                        )
                    }
                    else -> AgentDecision(
                        thought = "Summary saved in Google Keep",
                        action = AgentAction(type = "finish", message = "Saved 2 clean news headlines to Google Keep.")
                    )
                }
                return LlmTurnResult(decision, "{}", promptTokens = 100, outputTokens = 25)
            }
        }

        var finishedMsg: String? = null
        var errorMsg: String? = null
        val collectedScratchpad = mutableListOf<String>()

        val brain = OnDeviceBrain(
            driver = mockDriver,
            provider = scriptedLlm,
            settings = AgentSettings(maxSteps = 10, preferSplitScreen = true, sendScreenshot = false),
            callbacks = object : BrainCallbacks {
                override fun onStatus(banner: String) {}
                override fun onObservation(somBase64: String?, isWideScreen: Boolean, isSplitScreen: Boolean, activeApp: String) {}
                override fun onStep(record: StepRecord, scratchpadSnapshot: List<String>, totalPromptTokens: Int, totalOutputTokens: Int) {
                    collectedScratchpad.clear()
                    collectedScratchpad.addAll(scratchpadSnapshot)
                }
                override fun onFinished(summary: String) { finishedMsg = summary }
                override fun onError(errorMessage: String) { errorMsg = errorMessage }
                override suspend fun awaitUserConfirmation(question: String): String? = "yes"
            }
        )

        brain.run("Browse Google News, skip ads, summarize into Google Keep")

        assertEquals(null, errorMsg)
        assertEquals("Saved 2 clean news headlines to Google Keep.", finishedMsg)
        assertEquals(2, collectedScratchpad.size)
        assertEquals(listOf("open_app", "scroll", "open_app", "type_text"), executedActions.map { it.type })
        assertFalse("Should never tap sponsored ad", executedActions.any { it.type == "tap_element" })
    }
}
