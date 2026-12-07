package com.tapuseai.stealth

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import com.tapuseai.brain.DeviceDriver
import com.tapuseai.perception.CoordinateMapper
import com.tapuseai.perception.GameModeUtils
import com.tapuseai.perception.SomRenderer
import com.tapuseai.perception.UiNodeFilter
import com.tapuseai.protocol.ActionResult
import com.tapuseai.protocol.AgentAction
import com.tapuseai.protocol.NormRect
import com.tapuseai.protocol.PixelRect
import com.tapuseai.protocol.ScreenObservation
import com.tapuseai.protocol.WindowSnapshot
import com.tapuseai.service.TapUseAccessibilityService
import com.tapuseai.util.TextFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Stealth Background Driver powered by Shizuku + VirtualDisplay.
 * Operates target apps inside an isolated hidden display (portrait for standard apps,
 * 1600x900 landscape + 0..1000 pure-vision coordinate grid for 3D Unity games)
 * so the user's physical screen is NEVER hijacked or interrupted.
 */
class VirtualDisplayDriver(
    private val context: Context,
    private val service: IVirtualDisplayService,
    landscape: Boolean = false,
    private val keepAwakeWhileLocked: Boolean = true
) : DeviceDriver {

    private var widthPx: Int = if (landscape) GameModeUtils.LANDSCAPE_WIDTH else GameModeUtils.PORTRAIT_WIDTH
    private var heightPx: Int = if (landscape) GameModeUtils.LANDSCAPE_HEIGHT else GameModeUtils.PORTRAIT_HEIGHT
    private var densityDpi: Int = if (landscape) GameModeUtils.LANDSCAPE_DPI else GameModeUtils.PORTRAIT_DPI
    private var lastLaunchedPackage: String? = null

    val isLandscape: Boolean
        get() = widthPx > heightPx

    var displayId: Int = -1
        private set

    fun isDisplayAlive(): Boolean {
        val currentId = displayId
        if (currentId <= 0) return false
        return runCatching { service.displayId == currentId }.getOrDefault(false)
    }

    fun ensureActiveDisplay(): Int {
        runCatching { service.setKeepAwake(keepAwakeWhileLocked) }
        val id = service.ensureDisplay(widthPx, heightPx, densityDpi)
        displayId = id
        ShizukuBridge.refreshStatus()
        Log.i(TAG, "Stealth VirtualDisplay active: id=$id (${widthPx}x${heightPx} @${densityDpi}dpi, keepAwake=$keepAwakeWhileLocked)")
        return id
    }

    private fun switchToLandscapeIfNeeded(): Int {
        if (!isLandscape) {
            widthPx = GameModeUtils.LANDSCAPE_WIDTH
            heightPx = GameModeUtils.LANDSCAPE_HEIGHT
            densityDpi = GameModeUtils.LANDSCAPE_DPI
            Log.i(TAG, "Switching Stealth VirtualDisplay to Landscape ${widthPx}x${heightPx} @${densityDpi}dpi for game mode")
            return ensureActiveDisplay()
        }
        return if (displayId > 0) displayId else ensureActiveDisplay()
    }

    override suspend fun observe(includeScreenshot: Boolean): ScreenObservation = withContext(Dispatchers.IO) {
        val id = if (displayId > 0) displayId else ensureActiveDisplay()
        if (keepAwakeWhileLocked) {
            runCatching { service.keepDisplayAwake() }
        }

        // 1. Read UI tree strictly scoped to our hidden virtual display (if Accessibility is on)
        val a11y = TapUseAccessibilityService.current()
        val (rawWindows, elements, snippets) = if (a11y != null) {
            a11y.observer.collectForDisplay(id, widthPx, heightPx)
        } else {
            Triple(emptyList(), emptyList(), emptyList())
        }

        // 2. Capture frame directly from the virtual display's ImageReader Surface
        val captureLongEdge = if (isLandscape || elements.isEmpty()) 1280 else 1080
        val captureQuality = if (isLandscape || elements.isEmpty()) 82 else 78
        val rawJpeg = if (includeScreenshot) service.captureJpeg(captureLongEdge, captureQuality) else null
        val hasRenderedFrame = rawJpeg != null && rawJpeg.isNotEmpty()
        val isPureVisionMode = elements.isEmpty() && hasRenderedFrame

        val somBase64 = if (hasRenderedFrame) {
            val bmp = BitmapFactory.decodeByteArray(rawJpeg!!, 0, rawJpeg.size)
            if (bmp != null) {
                try {
                    if (elements.isNotEmpty()) {
                        SomRenderer.renderAnnotatedJpegBase64(
                            sourceBitmap = bmp,
                            elements = elements,
                            maxLongEdge = captureLongEdge,
                            jpegQuality = captureQuality,
                            coordWidthPx = widthPx,
                            coordHeightPx = heightPx
                        )
                    } else {
                        SomRenderer.renderWithCoordinateGrid(
                            sourceBitmap = bmp,
                            maxLongEdge = captureLongEdge,
                            jpegQuality = captureQuality
                        )
                    }
                } finally {
                    bmp.recycle()
                }
            } else {
                Base64.encodeToString(rawJpeg, Base64.NO_WRAP)
            }
        } else {
            if (includeScreenshot) {
                Log.i(TAG, "VirtualDisplay #$id has no rendered frame yet (no app launched yet)")
            }
            null
        }

        // If Unity/3D canvas exposed no Accessibility window yet, synthesize window info when we have a live frame
        val effectiveWindows = if (rawWindows.isEmpty() && hasRenderedFrame && lastLaunchedPackage != null) {
            listOf(
                WindowSnapshot(
                    windowId = id,
                    packageName = lastLaunchedPackage!!,
                    title = "Active Pure-Vision Surface",
                    boundsPx = PixelRect(0, 0, widthPx, heightPx),
                    boundsNorm = NormRect(0, 0, 1000, 1000),
                    isFocused = true
                )
            )
        } else {
            rawWindows
        }

        val compactPrompt = buildString {
            appendLine(
                "EXECUTION_MODE: STEALTH_BACKGROUND_VIRTUAL_DISPLAY " +
                    "(displayId=$id, ${widthPx}x${heightPx} ${if (isLandscape) "LANDSCAPE" else "PORTRAIT"} — isolated from user's physical screen)"
            )
            if (isPureVisionMode) {
                appendLine(
                    "PURE_VISION_GAME_MODE: Accessibility tree is empty (3D/Unity game canvas). " +
                        "Read the cyan 0..1000 coordinate ruler grid drawn on the screenshot (X across top edge, Y down left edge) " +
                        "and use tap_xy(x, y) to click buttons accurately. Do NOT call open_app again if the target game is already visible."
                )
            }
            append(
                UiNodeFilter.formatCompactPrompt(
                    screenWidth = widthPx,
                    screenHeight = heightPx,
                    isWideScreen = isLandscape,
                    isSplitScreen = false,
                    windows = effectiveWindows,
                    elements = elements,
                    snippets = snippets
                )
            )
        }

        ScreenObservation(
            timestampMs = System.currentTimeMillis(),
            screenWidthPx = widthPx,
            screenHeightPx = heightPx,
            isWideScreen = isLandscape,
            isSplitScreen = false,
            targetWindows = effectiveWindows,
            elements = elements,
            textSnippets = snippets,
            compactUiPrompt = compactPrompt,
            somImageBase64 = somBase64
        )
    }

    override suspend fun execute(
        action: AgentAction,
        observation: ScreenObservation,
        preferAdjacentSplit: Boolean
    ): ActionResult = withContext(Dispatchers.IO) {
        var id = if (displayId > 0) displayId else ensureActiveDisplay()
        when (action.type.lowercase()) {
            "open_app" -> {
                val query = action.app.orEmpty().trim()
                val component = resolveComponent(query)
                    ?: return@withContext ActionResult(false, "App '$query' not found")
                val isGame = GameModeUtils.isLandscapePackage(component) ||
                    action.direction.equals("landscape", ignoreCase = true)
                if (isGame) {
                    id = switchToLandscapeIfNeeded()
                }
                val out = service.launchComponent(component)
                val ok = !out.startsWith("ERROR")
                if (ok) {
                    lastLaunchedPackage = component.substringBefore('/')
                }
                delay(if (isGame) 3000L else 1600L)
                ActionResult(
                    ok,
                    if (ok) "Launched $component on hidden display #$id (${widthPx}x${heightPx})" else out
                )
            }
            "tap_element" -> {
                val el = observation.elements.firstOrNull { it.id == action.elementId }
                    ?: return@withContext ActionResult(false, "Element [${action.elementId}] not found")
                val ok = service.tap(el.boundsPx.centerX.toFloat(), el.boundsPx.centerY.toFloat())
                delay(700)
                ActionResult(ok, if (ok) "Stealth tapped [${el.id}] on display #$id" else "Stealth tap failed")
            }
            "tap_xy" -> {
                val x = action.x ?: return@withContext ActionResult(false, "tap_xy missing x")
                val y = action.y ?: return@withContext ActionResult(false, "tap_xy missing y")
                val (px, py) = CoordinateMapper.toPixelPoint(x, y, widthPx, heightPx)
                val ok = service.tap(px, py)
                delay(if (isLandscape) 850L else 700L)
                ActionResult(ok, if (ok) "Stealth tapped ($x,$y) -> px(${px.toInt()},${py.toInt()}) on display #$id" else "Stealth tap_xy failed")
            }
            "scroll" -> {
                val bounds = PixelRect(0, 0, widthPx, heightPx)
                val (start, end) = CoordinateMapper.computeSwipeSegment(
                    bounds,
                    action.direction ?: "down",
                    action.amount ?: 0.62f
                )
                val ok = service.swipe(start.first, start.second, end.first, end.second, 420)
                delay(850)
                ActionResult(ok, if (ok) "Stealth scrolled ${action.direction ?: "down"} on display #$id" else "Stealth scroll failed")
            }
            "type_text" -> {
                val activePkg = observation.targetWindows.firstOrNull()?.packageName
                val rawText = action.text.orEmpty()
                val text = if (TextFormatter.shouldCleanMarkdownForPackage(activePkg)) {
                    TextFormatter.markdownToCleanPlainText(rawText)
                } else rawText
                val el = action.elementId?.let { eid -> observation.elements.firstOrNull { it.id == eid } }
                if (el != null) {
                    service.tap(el.boundsPx.centerX.toFloat(), el.boundsPx.centerY.toFloat())
                    delay(350)
                }
                val a11y = TapUseAccessibilityService.current()
                if (a11y != null) {
                    a11y.executor.typeTextOnDisplay(id, el?.boundsPx, text, action.replace)
                } else {
                    ActionResult(false, "Enable TapUseAI Accessibility Driver for full multilingual text input on virtual display")
                }
            }
            "press_back" -> {
                val ok = service.sendKeyEvent(KeyEvent.KEYCODE_BACK)
                delay(500)
                ActionResult(ok, if (ok) "Sent BACK to display #$id" else "BACK failed")
            }
            "press_home" -> {
                val ok = service.sendKeyEvent(KeyEvent.KEYCODE_HOME)
                delay(500)
                ActionResult(ok, if (ok) "Sent HOME to display #$id" else "HOME failed")
            }
            "wait" -> {
                val ms = GameModeUtils.clampWaitMs(action.ms)
                delay(ms)
                ActionResult(true, "Waited ${ms}ms")
            }
            "finish" -> ActionResult(true, action.message ?: "Completed in stealth background display")
            "ask_user" -> ActionResult(true, action.message ?: "Waiting for confirmation")
            else -> ActionResult(false, "Unsupported action: ${action.type}")
        }
    }

    fun cleanup() {
        runCatching { service.releaseDisplay() }
        displayId = -1
        lastLaunchedPackage = null
        ShizukuBridge.refreshStatus()
    }

    private fun resolveComponent(query: String): String? {
        TapUseAccessibilityService.current()?.executor?.resolveLaunchComponent(query)?.let { return it }

        // Fallback if Accessibility service is off: resolve directly via Context PackageManager
        val pm = context.packageManager
        val normalized = query.lowercase().trim()
        val aliases = mapOf(
            "google news" to "com.google.android.apps.magazines",
            "news" to "com.google.android.apps.magazines",
            "google keep" to "com.google.android.keep",
            "keep" to "com.google.android.keep",
            "notes" to "com.google.android.keep",
            "samsung notes" to "com.samsung.android.app.notes",
            "chrome" to "com.android.chrome",
            "play store" to "com.android.vending",
            "youtube" to "com.google.android.youtube",
            "gmail" to "com.google.android.gm",
            "settings" to "com.android.settings"
        ) + GameModeUtils.GAME_APP_ALIASES
        val directPkg = aliases[normalized] ?: if (normalized.contains('.')) query.trim() else null
        if (directPkg != null) {
            val comp = pm.getLaunchIntentForPackage(directPkg)?.component
            if (comp != null) return "${comp.packageName}/${comp.className}"
        }

        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        val match = apps.firstOrNull { it.loadLabel(pm).toString().lowercase().contains(normalized) }
        return match?.activityInfo?.let { "${it.packageName}/${it.name}" }
    }

    companion object {
        private const val TAG = "TapUseAI"
    }
}
