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
import com.tapuseai.perception.FrameDiffUtils
import com.tapuseai.perception.GameModeUtils
import com.tapuseai.perception.OcrElementBuilder
import com.tapuseai.perception.OnDeviceOcrEngine
import com.tapuseai.perception.SomRenderer
import com.tapuseai.perception.UiNodeFilter
import com.tapuseai.protocol.ActionResult
import com.tapuseai.protocol.AgentAction
import com.tapuseai.protocol.LumaFingerprint
import com.tapuseai.protocol.NormRect
import com.tapuseai.protocol.PixelRect
import com.tapuseai.protocol.ScreenObservation
import com.tapuseai.protocol.UiElement
import com.tapuseai.protocol.WindowSnapshot
import com.tapuseai.security.DisplayWindowSecurityParser
import com.tapuseai.security.SensitiveAppPolicy
import com.tapuseai.service.TapUseAccessibilityService
import com.tapuseai.util.TextFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Stealth Background Driver powered by uid=2000 ShellServiceBridge + VirtualDisplay.
 * Operates target apps inside an isolated hidden display (portrait for standard apps,
 * 1600x900 landscape + 0..1000 pure-vision coordinate grid for 3D Unity games)
 * so the user's physical screen is NEVER hijacked or interrupted.
 */
class VirtualDisplayDriver(
    context: Context,
    private val service: IVirtualDisplayService,
    landscape: Boolean = false,
    private val keepAwakeWhileLocked: Boolean = true
) : DeviceDriver {

    private val appContext: Context = context.applicationContext

    @Volatile
    private var widthPx: Int = if (landscape) GameModeUtils.LANDSCAPE_WIDTH else GameModeUtils.PORTRAIT_WIDTH
    @Volatile
    private var heightPx: Int = if (landscape) GameModeUtils.LANDSCAPE_HEIGHT else GameModeUtils.PORTRAIT_HEIGHT
    @Volatile
    private var densityDpi: Int = if (landscape) GameModeUtils.LANDSCAPE_DPI else GameModeUtils.PORTRAIT_DPI
    @Volatile
    private var lastLaunchedPackage: String? = null

    val isLandscape: Boolean
        get() = widthPx > heightPx

    @Volatile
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
        ShellServiceBridge.refreshStatus()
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

        // 1. Pre-flight code-layer security check on the hidden VirtualDisplay (uid=2000 dumpsys)
        val shellSecurity = runCatching {
            DisplayWindowSecurityParser.DisplaySecuritySnapshot.decode(service.inspectDisplaySecurity())
        }.getOrNull()
        val shellBlockedReason = shellSecurity?.blockedReason()
        if (shellBlockedReason != null) {
            Log.w(TAG, "VirtualDisplayDriver observe blocked by Shell security gate: $shellBlockedReason")
            return@withContext ScreenObservation(
                timestampMs = System.currentTimeMillis(),
                screenWidthPx = widthPx,
                screenHeightPx = heightPx,
                isWideScreen = isLandscape,
                isSplitScreen = false,
                targetWindows = emptyList(),
                elements = emptyList(),
                textSnippets = emptyList(),
                compactUiPrompt = "SECURITY_GATE_BLOCKED: $shellBlockedReason",
                somImageBase64 = null,
                securityBlockedReason = shellBlockedReason
            )
        }

        // 2. Read UI tree strictly scoped to our hidden virtual display (if Accessibility is on)
        val a11y = TapUseAccessibilityService.current()
        val collected = if (a11y != null) {
            a11y.observer.collectForDisplayChecked(id, widthPx, heightPx)
        } else {
            null
        }
        if (collected?.blockedSensitivePackage != null) {
            val reason = SensitiveAppPolicy.blockedReasonForPackage(collected.blockedSensitivePackage)
            Log.w(TAG, "VirtualDisplayDriver observe blocked sensitive A11y package: ${collected.blockedSensitivePackage}")
            return@withContext ScreenObservation(
                timestampMs = System.currentTimeMillis(),
                screenWidthPx = widthPx,
                screenHeightPx = heightPx,
                isWideScreen = isLandscape,
                isSplitScreen = false,
                targetWindows = emptyList(),
                elements = emptyList(),
                textSnippets = emptyList(),
                compactUiPrompt = "SECURITY_GATE_BLOCKED: $reason",
                somImageBase64 = null,
                securityBlockedReason = reason
            )
        }
        val rawWindows = collected?.windows.orEmpty()
        val a11yElements = collected?.elements.orEmpty()
        val snippets = collected?.snippets.orEmpty()
        val a11yRedactionRects = collected?.redactionRects.orEmpty()

        // 3. Capture frame directly from the virtual display's ImageReader Surface.
        // In Game / Pure-Vision mode (0 Accessibility elements), capture sharp 1280px for local 0-token ML Kit OCR,
        // then downscale the annotated JPEG to 910x512 (strictly 2 vision tiles -> ~61% fewer image tokens!).
        val isCanvasSurface = isLandscape || a11yElements.isEmpty()
        val captureLongEdge = if (isCanvasSurface) GameModeUtils.GAME_OCR_CAPTURE_LONG_EDGE else 1080
        val captureQuality = if (isCanvasSurface) GameModeUtils.GAME_OCR_CAPTURE_QUALITY else 78
        val rawJpeg = if (includeScreenshot) service.captureJpeg(captureLongEdge, captureQuality) else null
        if (includeScreenshot && rawJpeg == null) {
            // Re-verify if captureJpeg returned null because a FLAG_SECURE or sensitive window opened asynchronously
            val postCaptureBlocked = runCatching {
                DisplayWindowSecurityParser.DisplaySecuritySnapshot.decode(service.inspectDisplaySecurity())
                    ?.blockedReason()
            }.getOrNull()
            if (postCaptureBlocked != null) {
                Log.w(TAG, "VirtualDisplayDriver observe blocked post-capture: $postCaptureBlocked")
                return@withContext ScreenObservation(
                    timestampMs = System.currentTimeMillis(),
                    screenWidthPx = widthPx,
                    screenHeightPx = heightPx,
                    isWideScreen = isLandscape,
                    isSplitScreen = false,
                    targetWindows = emptyList(),
                    elements = emptyList(),
                    textSnippets = emptyList(),
                    compactUiPrompt = "SECURITY_GATE_BLOCKED: $postCaptureBlocked",
                    somImageBase64 = null,
                    securityBlockedReason = postCaptureBlocked
                )
            }
        }
        val hasRenderedFrame = rawJpeg != null && rawJpeg.isNotEmpty()

        // If Unity/3D canvas exposed no Accessibility window yet, synthesize window info when we have a live frame
        val effectivePkgFromShell = shellSecurity?.activePackages?.firstOrNull { !UiNodeFilter.isExcludedPackage(it) }
        val fallbackPkg = effectivePkgFromShell ?: lastLaunchedPackage
        val effectiveWindows = if (rawWindows.isEmpty() && hasRenderedFrame && fallbackPkg != null) {
            listOf(
                WindowSnapshot(
                    windowId = id,
                    packageName = fallbackPkg,
                    title = "Active Game / Vision Surface",
                    boundsPx = PixelRect(0, 0, widthPx, heightPx),
                    boundsNorm = NormRect(0, 0, 1000, 1000),
                    isFocused = true
                )
            )
        } else {
            rawWindows
        }
        val activePackageName = effectiveWindows.firstOrNull()?.packageName ?: fallbackPkg.orEmpty()

        var effectiveElements: List<UiElement> = a11yElements
        var usedOnDeviceOcr = false
        var frameFingerprint: LumaFingerprint? = null

        val somBase64 = if (hasRenderedFrame) {
            val bmp = BitmapFactory.decodeByteArray(rawJpeg!!, 0, rawJpeg.size)
            if (bmp != null) {
                try {
                    frameFingerprint = LumaFingerprint(FrameDiffUtils.extractLumaFingerprint(bmp))
                    if (a11yElements.isNotEmpty()) {
                        SomRenderer.renderAnnotatedJpegBase64(
                            sourceBitmap = bmp,
                            elements = a11yElements,
                            maxLongEdge = captureLongEdge,
                            jpegQuality = captureQuality,
                            coordWidthPx = widthPx,
                            coordHeightPx = heightPx,
                            redactionRects = a11yRedactionRects
                        )
                    } else {
                        // Run offline on-device Chinese + Latin OCR (0 tokens, ~35ms)
                        val ocrResult = OnDeviceOcrEngine.recognizeElementsWithRedactions(
                            bitmap = bmp,
                            displayWidth = widthPx,
                            displayHeight = heightPx,
                            windowId = id,
                            packageName = activePackageName
                        )
                        val combinedRedactions = a11yRedactionRects + ocrResult.redactionRects
                        if (ocrResult.elements.isNotEmpty()) {
                            effectiveElements = ocrResult.elements
                            usedOnDeviceOcr = true
                            SomRenderer.renderGameHybridJpegBase64(
                                sourceBitmap = bmp,
                                ocrElements = ocrResult.elements,
                                maxLongEdge = GameModeUtils.GAME_LLM_MAX_LONG_EDGE,
                                jpegQuality = GameModeUtils.GAME_LLM_JPEG_QUALITY,
                                coordWidthPx = widthPx,
                                coordHeightPx = heightPx,
                                redactionRects = combinedRedactions
                            )
                        } else {
                            SomRenderer.renderWithCoordinateGrid(
                                sourceBitmap = bmp,
                                maxLongEdge = GameModeUtils.GAME_LLM_MAX_LONG_EDGE,
                                jpegQuality = GameModeUtils.GAME_LLM_JPEG_QUALITY,
                                coordWidthPx = widthPx,
                                coordHeightPx = heightPx,
                                redactionRects = combinedRedactions
                            )
                        }
                    }
                } finally {
                    bmp.recycle()
                }
            } else {
                Log.w(TAG, "Bitmap decode failed for captured VirtualDisplay JPEG (${rawJpeg.size} bytes); omitting unverified image")
                null
            }
        } else {
            if (includeScreenshot) {
                Log.i(TAG, "VirtualDisplay #$id has no rendered frame yet (no app launched yet)")
            }
            null
        }

        val isPureVisionMode = a11yElements.isEmpty() && somBase64 != null

        val compactPrompt = buildString {
            appendLine(
                "EXECUTION_MODE: STEALTH_BACKGROUND_VIRTUAL_DISPLAY " +
                    "(displayId=$id, ${widthPx}x${heightPx} ${if (isLandscape) "LANDSCAPE" else "PORTRAIT"})"
            )
            if (usedOnDeviceOcr) {
                appendLine(
                    "OCR_HYBRID_GAME_MODE: On-device offline OCR found ${effectiveElements.size} exact clickable text labels (green [id] boxes). " +
                        "Prefer tap_element(element_id) for labeled buttons; use tap_xy(x, y) with the faint cyan 0..1000 grid ONLY for icon-only buttons without text. " +
                        "For loading or Auto-Battle, use wait_until(any_text=[...]) so the phone waits locally at 0 tokens."
                )
            } else if (isPureVisionMode) {
                appendLine(
                    "PURE_VISION_GAME_MODE: No Accessibility or OCR text detected yet (3D/Unity loading or graphics screen). " +
                        "Use tap_xy(x, y) on the cyan 0..1000 grid, or wait_until(wait_change=true) while loading."
                )
            }
            append(
                UiNodeFilter.formatCompactPrompt(
                    screenWidth = widthPx,
                    screenHeight = heightPx,
                    isWideScreen = isLandscape,
                    isSplitScreen = false,
                    windows = effectiveWindows,
                    elements = effectiveElements,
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
            elements = effectiveElements,
            textSnippets = snippets,
            compactUiPrompt = compactPrompt,
            somImageBase64 = somBase64,
            frameLumaFingerprint = frameFingerprint
        )
    }

    override suspend fun execute(
        action: AgentAction,
        observation: ScreenObservation,
        preferAdjacentSplit: Boolean
    ): ActionResult = execute(action, observation, preferAdjacentSplit, onProgress = {})

    override suspend fun execute(
        action: AgentAction,
        observation: ScreenObservation,
        preferAdjacentSplit: Boolean,
        onProgress: (String) -> Unit
    ): ActionResult = withContext(Dispatchers.IO) {
        var id = if (displayId > 0) displayId else ensureActiveDisplay()
        val actionType = action.type.lowercase()
        if (observation.securityBlockedReason != null &&
            actionType in setOf("tap_element", "tap_xy", "type_text", "scroll", "wait_until")
        ) {
            return@withContext ActionResult(false, observation.securityBlockedReason)
        }
        when (actionType) {
            "open_app" -> {
                val query = action.app.orEmpty().trim()
                if (SensitiveAppPolicy.isSensitiveQuery(query)) {
                    return@withContext ActionResult(false, SensitiveAppPolicy.blockedReasonForQuery(query))
                }
                val component = resolveComponent(query)
                    ?: return@withContext ActionResult(false, "App '$query' not found")
                if (SensitiveAppPolicy.isSensitiveComponent(component)) {
                    return@withContext ActionResult(
                        false,
                        SensitiveAppPolicy.blockedReasonForQuery(query, component.substringBefore('/'))
                    )
                }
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
                delay(if (isLandscape) 550L else 650L)
                val label = el.text.ifEmpty { el.contentDesc }.take(24)
                ActionResult(
                    ok,
                    if (ok) "Stealth tapped [${el.id}]${if (label.isNotEmpty()) " '$label'" else ""} on display #$id" else "Stealth tap failed"
                )
            }
            "tap_xy" -> {
                val x = action.x ?: return@withContext ActionResult(false, "tap_xy missing x")
                val y = action.y ?: return@withContext ActionResult(false, "tap_xy missing y")
                val (px, py) = CoordinateMapper.toPixelPoint(x, y, widthPx, heightPx)
                val ok = service.tap(px, py)
                delay(if (isLandscape) 600L else 650L)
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
            "wait_until" -> executeLocalSmartWait(action, onProgress)
            "finish" -> ActionResult(true, action.message ?: "Completed in stealth background display")
            "ask_user" -> ActionResult(true, action.message ?: "Waiting for confirmation")
            else -> ActionResult(false, "Unsupported action: ${action.type}")
        }
    }

    /**
     * Zero-token local polling wait for Auto-Battle, loading screens, and reward animations.
     * Polls Display #id locally with ML Kit OCR and/or 32x18 luminance frame diffing without
     * spending a single LLM token until a target phrase appears or the screen visibly transitions.
     */
    private suspend fun executeLocalSmartWait(
        action: AgentAction,
        onProgress: (String) -> Unit
    ): ActionResult {
        val timeoutMs = GameModeUtils.clampSmartWaitMs(action.ms)
        val pollMs = GameModeUtils.clampPollMs(action.pollMs)
        val targets = action.anyText?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val watchChange = action.waitChange || targets.isEmpty()

        val startMs = System.currentTimeMillis()
        var baselineThumb: IntArray? = null

        if (watchChange) {
            val baseJpeg = runCatching { service.captureJpeg(640, 65) }.getOrNull()
            if (baseJpeg == null) {
                val blocked = runCatching {
                    DisplayWindowSecurityParser.DisplaySecuritySnapshot.decode(service.inspectDisplaySecurity())
                        ?.blockedReason()
                }.getOrNull()
                if (blocked != null) {
                    Log.w(TAG, "wait_until aborted before baseline capture by security gate: $blocked")
                    return ActionResult(false, blocked)
                }
            } else if (baseJpeg.isNotEmpty()) {
                val bmp = BitmapFactory.decodeByteArray(baseJpeg, 0, baseJpeg.size)
                if (bmp != null) {
                    try {
                        baselineThumb = FrameDiffUtils.extractLumaFingerprint(bmp)
                    } finally {
                        bmp.recycle()
                    }
                }
            }
        }

        val targetHint = if (targets.isNotEmpty()) {
            targets.take(3).joinToString("/")
        } else {
            "screen change"
        }

        var polls = 0
        // Initial brief settle before first poll so immediate post-tap animations have started
        delay(minOf(pollMs, 1500L))

        while (true) {
            currentCoroutineContext().ensureActive()
            val elapsedMs = System.currentTimeMillis() - startMs
            val elapsedSec = (elapsedMs / 1000L).coerceAtLeast(1L)
            val totalSec = (timeoutMs / 1000L).coerceAtLeast(1L)

            if (keepAwakeWhileLocked) {
                runCatching { service.keepDisplayAwake() }
            }

            polls++
            onProgress("0-token local wait: ${elapsedSec}s/${totalSec}s for [$targetHint] (check #$polls)")

            val capLongEdge = if (targets.isNotEmpty()) GameModeUtils.GAME_OCR_CAPTURE_LONG_EDGE else 640
            val jpeg = runCatching { service.captureJpeg(capLongEdge, 70) }.getOrNull()
            if (jpeg == null) {
                val sec = runCatching {
                    DisplayWindowSecurityParser.DisplaySecuritySnapshot.decode(service.inspectDisplaySecurity())
                }.getOrNull()
                val blocked = sec?.blockedReason()
                if (blocked != null) {
                    Log.w(TAG, "wait_until aborted by security gate: $blocked")
                    return ActionResult(false, blocked)
                }
            }
            if (jpeg != null && jpeg.isNotEmpty()) {
                val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                if (bmp != null) {
                    try {
                        if (targets.isNotEmpty()) {
                            val texts = OnDeviceOcrEngine.extractTexts(bmp)
                            val matched = OcrElementBuilder.matchesAnyTarget(texts, targets)
                            if (matched != null) {
                                Log.i(TAG, "wait_until matched '$matched' in ${elapsedSec}s ($polls local checks, 0 tokens)")
                                return ActionResult(
                                    true,
                                    "Matched '$matched' after ${elapsedSec}s ($polls local checks, 0 tokens)"
                                )
                            }
                        }

                        if (watchChange && baselineThumb != null) {
                            val currentThumb = FrameDiffUtils.extractLumaFingerprint(bmp)
                            val changedRatio = FrameDiffUtils.computeChangedCellRatio(baselineThumb, currentThumb)
                            if (changedRatio >= 0.22f) {
                                Log.i(TAG, "wait_until detected ${(changedRatio * 100).toInt()}% screen change in ${elapsedSec}s ($polls checks, 0 tokens)")
                                return ActionResult(
                                    true,
                                    "Screen changed (${(changedRatio * 100).toInt()}%) after ${elapsedSec}s ($polls local checks, 0 tokens)"
                                )
                            }
                        }
                    } finally {
                        bmp.recycle()
                    }
                }
            }

            if (elapsedMs >= timeoutMs) {
                return ActionResult(
                    true,
                    "Local 0-token wait reached ${totalSec}s ($polls checks) without matching [$targetHint]; re-observing"
                )
            }

            val remaining = (timeoutMs - elapsedMs).coerceAtLeast(250L)
            delay(minOf(pollMs, remaining))
        }
    }

    fun cleanup() {
        runCatching { service.releaseDisplay() }
        displayId = -1
        lastLaunchedPackage = null
        ShellServiceBridge.refreshStatus()
    }

    private fun resolveComponent(query: String): String? {
        TapUseAccessibilityService.current()?.executor?.resolveLaunchComponent(query)?.let { return it }

        // Fallback if Accessibility service is off: resolve directly via Context PackageManager
        val pm = appContext.packageManager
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
