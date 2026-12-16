package com.tapuseai

import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tapuseai.perception.GameModeUtils
import com.tapuseai.protocol.AgentAction
import com.tapuseai.protocol.ScreenObservation
import com.tapuseai.stealth.ShellServiceBridge
import com.tapuseai.stealth.VirtualDisplayDriver
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Live hardware smoke test on an Android 11+ device with built-in Wireless ADB uid=2000 active:
 * Verifies Stealth VirtualDisplay (1600x900 landscape, imePolicy=2),
 * launching a landscape 3D game strictly inside the hidden display,
 * and rendering the v0.8+ hybrid OCR / pure-vision 0..1000 coordinate ruler grid
 * scaled to [GameModeUtils.GAME_LLM_MAX_LONG_EDGE] (<= 2 vision tiles).
 */
@RunWith(AndroidJUnit4::class)
class StealthLandscapeGameTest {

    @Test
    fun starRailLaunchesInStealthLandscapeWithCoordinateGrid(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ShellServiceBridge.init(context)
        val svc = ShellServiceBridge.ensureConnectedService(context)
        val status = ShellServiceBridge.refreshStatus()
        assertTrue("Stealth uid=2000 service must be active on device: $status", status.isReady)
        assertNotNull("VirtualDisplayUserService should bind", svc)

        val driver = VirtualDisplayDriver(context, svc!!, landscape = true)
        try {
            val dispId = driver.ensureActiveDisplay()
            assertTrue("Virtual display ID must be > 0", dispId > 0)

            val diag = svc.getDiagnostics()
            Log.i(TAG, "Landscape VirtualDisplay diagnostics: $diag")
            assertTrue(
                "Expected ${GameModeUtils.LANDSCAPE_WIDTH}x${GameModeUtils.LANDSCAPE_HEIGHT} display: $diag",
                diag.contains("${GameModeUtils.LANDSCAPE_WIDTH}x${GameModeUtils.LANDSCAPE_HEIGHT}")
            )
            assertTrue("Expected imePolicy=2: $diag", diag.contains("imePolicy=2"))

            val emptyObs = ScreenObservation(
                timestampMs = System.currentTimeMillis(),
                screenWidthPx = GameModeUtils.LANDSCAPE_WIDTH,
                screenHeightPx = GameModeUtils.LANDSCAPE_HEIGHT,
                isWideScreen = true,
                isSplitScreen = false,
                targetWindows = emptyList(),
                elements = emptyList(),
                textSnippets = emptyList(),
                compactUiPrompt = ""
            )

            val launchRes = driver.execute(
                action = AgentAction(type = "open_app", app = "Star Rail"),
                observation = emptyObs,
                preferAdjacentSplit = false
            )
            Log.i(TAG, "Launch result: ok=${launchRes.success} msg=${launchRes.message}")
            assertTrue("Star Rail launch should succeed: ${launchRes.message}", launchRes.success)

            var finalObs: ScreenObservation? = null
            // Wait up to ~12s for Unity SurfaceView to paint splash/login screen
            for (attempt in 1..5) {
                delay(2400L)
                val obs = driver.observe(includeScreenshot = true)
                Log.i(
                    TAG,
                    "Attempt $attempt: img=${obs.somImageBase64?.length ?: 0}B elems=${obs.elements.size} wins=${obs.targetWindows.size}"
                )
                if (!obs.somImageBase64.isNullOrBlank()) {
                    finalObs = obs
                    if (attempt >= 4) break
                }
            }

            assertNotNull("Should capture a rendered Star Rail frame on hidden display", finalObs)
            val obs = finalObs!!
            assertEquals(GameModeUtils.LANDSCAPE_WIDTH, obs.screenWidthPx)
            assertEquals(GameModeUtils.LANDSCAPE_HEIGHT, obs.screenHeightPx)
            assertTrue(
                "Prompt should announce OCR_HYBRID_GAME_MODE or PURE_VISION_GAME_MODE: ${obs.compactUiPrompt.take(200)}",
                obs.compactUiPrompt.contains("OCR_HYBRID_GAME_MODE") ||
                    obs.compactUiPrompt.contains("PURE_VISION_GAME_MODE")
            )

            val bytes = Base64.decode(obs.somImageBase64!!, Base64.DEFAULT)
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertNotNull("Decoded JPEG must be valid", bmp)
            val decoded = bmp!!
            try {
                Log.i(TAG, "Captured Star Rail Grid JPEG: ${decoded.width}x${decoded.height}, ${bytes.size / 1024}KB")
                // Exact two-stage VirtualDisplayDriver pipeline:
                // 1600x900 -> captureJpeg(1280) = 1280x720 -> SomRenderer(910) = 910x511 (<= 512px tile row)
                val (capW, capH) = GameModeUtils.computeScaledSize(
                    GameModeUtils.LANDSCAPE_WIDTH,
                    GameModeUtils.LANDSCAPE_HEIGHT,
                    GameModeUtils.GAME_OCR_CAPTURE_LONG_EDGE
                )
                val (expectedWidth, expectedHeight) = GameModeUtils.computeScaledSize(
                    capW,
                    capH,
                    GameModeUtils.GAME_LLM_MAX_LONG_EDGE
                )
                assertEquals(expectedWidth, decoded.width)
                assertEquals(expectedHeight, decoded.height)
                assertTrue("Scaled width must fit within 2x512px vision tiles: ${decoded.width}", decoded.width <= 1024)
                assertTrue("Scaled height must fit within a single 512px vision tile row: ${decoded.height}", decoded.height <= 512)
            } finally {
                decoded.recycle()
            }

            val outDir = context.getExternalFilesDir(null) ?: context.cacheDir
            val outFile = File(outDir, "hsr_stealth_grid_preview.jpg")
            outFile.writeBytes(bytes)
            Log.i(TAG, "Saved preview JPEG to ${outFile.absolutePath}")
        } finally {
            driver.cleanup()
        }
    }

    companion object {
        private const val TAG = "TapUseAI-GameTest"
    }
}
