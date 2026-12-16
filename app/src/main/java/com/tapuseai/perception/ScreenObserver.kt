package com.tapuseai.perception

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.tapuseai.protocol.LumaFingerprint
import com.tapuseai.protocol.PixelRect
import com.tapuseai.protocol.ScreenObservation
import com.tapuseai.protocol.WindowSnapshot
import com.tapuseai.security.OtpRedactor
import com.tapuseai.security.SensitiveAppPolicy
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Observes Android multi-window accessibility trees and takes popup-free screenshots
 * via Android 11+ AccessibilityService.takeScreenshot().
 */
class ScreenObserver(private val service: AccessibilityService) {

    @Volatile
    private var lastScreenshotAtMs: Long = 0L

    private sealed class ScreenshotOutcome {
        data class Success(val bitmap: Bitmap) : ScreenshotOutcome()
        data object SecureWindowBlocked : ScreenshotOutcome()
        data class Failed(val errorCode: Int) : ScreenshotOutcome()
    }

    internal sealed class PollingFrameOutcome {
        data class Frame(val bitmap: Bitmap) : PollingFrameOutcome()
        data class SecurityBlocked(val reason: String) : PollingFrameOutcome()
        data object Unavailable : PollingFrameOutcome()
    }

    suspend fun observe(includeScreenshot: Boolean = true): ScreenObservation {
        val (screenW, screenH) = getScreenSizePx()
        val isWideScreen = minOf(screenW, screenH) >= 1400 || (screenW.toFloat() / screenH.coerceAtLeast(1) > 0.72f)

        val rawNodes = mutableListOf<UiNodeFilter.RawNode>()
        val systemOverlayNodes = mutableListOf<UiNodeFilter.RawNode>()
        val targetWindows = mutableListOf<WindowSnapshot>()
        var visibleAppWindowCount = 0
        var detectedSensitivePkg: String? = null

        val windows = service.windows ?: emptyList()
        for (win in windows) {
            if (win.type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                // Inspect visible system overlays (e.g. heads-up SMS/WhatsApp OTP banners) ONLY
                // to collect pixel redaction rects so OTP digits never leak in screenshots.
                win.root?.let { sysRoot ->
                    val sysPkg = sysRoot.packageName?.toString().orEmpty()
                    collectNodesRecursive(
                        node = sysRoot,
                        windowId = win.id,
                        fallbackPkg = sysPkg,
                        ancestorAd = false,
                        out = systemOverlayNodes,
                        depth = 0,
                        maxDepth = 14,
                        maxNodes = 160
                    )
                    sysRoot.recycle()
                }
                continue
            }
            if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = win.root ?: continue
            val pkg = root.packageName?.toString() ?: ""
            visibleAppWindowCount++

            if (SensitiveAppPolicy.isSensitivePackage(pkg)) {
                detectedSensitivePkg = pkg
                root.recycle()
                continue
            }

            if (UiNodeFilter.isExcludedPackage(pkg)) {
                root.recycle()
                continue
            }

            val wBounds = Rect()
            win.getBoundsInScreen(wBounds)
            val wPx = PixelRect(wBounds.left, wBounds.top, wBounds.right, wBounds.bottom)
            if (!wPx.isEmpty) {
                targetWindows.add(
                    WindowSnapshot(
                        windowId = win.id,
                        packageName = pkg,
                        title = win.title?.toString().orEmpty(),
                        boundsPx = wPx,
                        boundsNorm = CoordinateMapper.toNormRect(wPx, screenW, screenH),
                        isFocused = win.isFocused
                    )
                )
            }

            collectNodesRecursive(
                node = root,
                windowId = win.id,
                fallbackPkg = pkg,
                ancestorAd = false,
                out = rawNodes,
                depth = 0
            )
            root.recycle()
        }

        // Fallback if windows list yielded nothing (e.g., transient focus change)
        if (targetWindows.isEmpty() && detectedSensitivePkg == null) {
            service.rootInActiveWindow?.let { root ->
                val pkg = root.packageName?.toString() ?: ""
                if (SensitiveAppPolicy.isSensitivePackage(pkg)) {
                    detectedSensitivePkg = pkg
                } else if (!UiNodeFilter.isExcludedPackage(pkg)) {
                    val r = Rect()
                    root.getBoundsInScreen(r)
                    val px = PixelRect(r.left, r.top, r.right, r.bottom)
                    targetWindows.add(
                        WindowSnapshot(
                            windowId = root.windowId,
                            packageName = pkg,
                            boundsPx = px,
                            boundsNorm = CoordinateMapper.toNormRect(px, screenW, screenH),
                            isFocused = true
                        )
                    )
                    collectNodesRecursive(root, root.windowId, pkg, false, rawNodes, 0)
                }
                root.recycle()
            }
        }

        // Code-layer hard security gate: if a sensitive banking/government/vault app is visible,
        // abort BEFORE taking any screenshot or formatting any UI content.
        if (detectedSensitivePkg != null) {
            val reason = SensitiveAppPolicy.blockedReasonForPackage(detectedSensitivePkg)
            Log.w("TapUseAI", "ScreenObserver blocked sensitive package: $detectedSensitivePkg")
            return ScreenObservation(
                timestampMs = System.currentTimeMillis(),
                screenWidthPx = screenW,
                screenHeightPx = screenH,
                isWideScreen = isWideScreen,
                isSplitScreen = visibleAppWindowCount >= 2,
                targetWindows = emptyList(),
                elements = emptyList(),
                textSnippets = emptyList(),
                compactUiPrompt = "SECURITY_GATE_BLOCKED: $reason",
                somImageBase64 = null,
                securityBlockedReason = reason
            )
        }

        val filtered = UiNodeFilter.filterNodes(rawNodes, screenW, screenH)
        val redactionRects = UiNodeFilter.extractRedactionRects(rawNodes) +
            UiNodeFilter.extractRedactionRects(systemOverlayNodes)
        val isSplitScreen = visibleAppWindowCount >= 2

        val isGameCanvas = filtered.elements.isEmpty() &&
            targetWindows.any { GameModeUtils.isLandscapePackage(it.packageName) }
        val activePkg = targetWindows.firstOrNull()?.packageName.orEmpty()
        val activeWinId = targetWindows.firstOrNull()?.windowId ?: Display.DEFAULT_DISPLAY

        var effectiveElements = filtered.elements
        var usedOnDeviceOcr = false
        var frameFingerprint: LumaFingerprint? = null
        var secureWindowBlocked = false

        val somBase64 = if (includeScreenshot) {
            val t0 = System.currentTimeMillis()
            when (val outcome = takeScreenshotRespectingCooldown()) {
                is ScreenshotOutcome.SecureWindowBlocked -> {
                    secureWindowBlocked = true
                    Log.w("TapUseAI", "FLAG_SECURE window blocked screenshot (ERROR_TAKE_SCREENSHOT_SECURE_WINDOW)")
                    null
                }
                is ScreenshotOutcome.Success -> {
                    val bmp = outcome.bitmap
                    try {
                        frameFingerprint = LumaFingerprint(FrameDiffUtils.extractLumaFingerprint(bmp))
                        val encoded = if (isGameCanvas) {
                            val ocrResult = OnDeviceOcrEngine.recognizeElementsWithRedactions(
                                bitmap = bmp,
                                displayWidth = screenW,
                                displayHeight = screenH,
                                windowId = activeWinId,
                                packageName = activePkg
                            )
                            val combinedRedactions = redactionRects + ocrResult.redactionRects
                            if (ocrResult.elements.isNotEmpty()) {
                                effectiveElements = ocrResult.elements
                                usedOnDeviceOcr = true
                                SomRenderer.renderGameHybridJpegBase64(
                                    sourceBitmap = bmp,
                                    ocrElements = ocrResult.elements,
                                    maxLongEdge = GameModeUtils.GAME_LLM_MAX_LONG_EDGE,
                                    jpegQuality = GameModeUtils.GAME_LLM_JPEG_QUALITY,
                                    coordWidthPx = screenW,
                                    coordHeightPx = screenH,
                                    redactionRects = combinedRedactions
                                )
                            } else {
                                SomRenderer.renderWithCoordinateGrid(
                                    sourceBitmap = bmp,
                                    maxLongEdge = GameModeUtils.GAME_LLM_MAX_LONG_EDGE,
                                    jpegQuality = GameModeUtils.GAME_LLM_JPEG_QUALITY,
                                    coordWidthPx = screenW,
                                    coordHeightPx = screenH,
                                    redactionRects = combinedRedactions
                                )
                            }
                        } else {
                            SomRenderer.renderAnnotatedJpegBase64(
                                sourceBitmap = bmp,
                                elements = filtered.elements,
                                coordWidthPx = screenW,
                                coordHeightPx = screenH,
                                redactionRects = redactionRects
                            )
                        }
                        Log.i("TapUseAI", "Screenshot + ${if (usedOnDeviceOcr) "OCR-Hybrid" else if (isGameCanvas) "Grid" else "SoM"} ok in ${System.currentTimeMillis() - t0}ms (${encoded.length / 1024}KB b64, ${effectiveElements.size} elems, ${targetWindows.size} wins)")
                        encoded
                    } finally {
                        bmp.recycle()
                    }
                }
                is ScreenshotOutcome.Failed -> {
                    Log.w("TapUseAI", "Screenshot failed (code=${outcome.errorCode}); falling back to UI tree only (${filtered.elements.size} elems)")
                    null
                }
            }
        } else {
            null
        }

        if (secureWindowBlocked) {
            val reason = "BLOCKED_SECURITY_GATE: FLAG_SECURE protected window detected on screen (ERROR_TAKE_SCREENSHOT_SECURE_WINDOW). Screen content withheld."
            return ScreenObservation(
                timestampMs = System.currentTimeMillis(),
                screenWidthPx = screenW,
                screenHeightPx = screenH,
                isWideScreen = isWideScreen,
                isSplitScreen = isSplitScreen,
                targetWindows = emptyList(),
                elements = emptyList(),
                textSnippets = emptyList(),
                compactUiPrompt = "SECURITY_GATE_BLOCKED: $reason",
                somImageBase64 = null,
                securityBlockedReason = reason
            )
        }

        val compactPrompt = buildString {
            if (usedOnDeviceOcr) {
                appendLine(
                    "OCR_HYBRID_GAME_MODE: On-device offline OCR found ${effectiveElements.size} clickable text buttons (green [id] boxes). " +
                        "Prefer tap_element(element_id) for labeled buttons; use tap_xy(x, y) with the cyan 0..1000 grid for icon-only buttons. " +
                        "Use wait_until(any_text=[...]) during loading or Auto-Battle to wait locally at 0 tokens."
                )
            } else if (isGameCanvas) {
                appendLine(
                    "PURE_VISION_GAME_MODE: Accessibility tree is empty (3D/Unity game canvas). " +
                        "Read the cyan 0..1000 coordinate ruler grid drawn on the screenshot and use tap_xy(x, y), or wait_until(wait_change=true) if loading."
                )
            }
            append(
                UiNodeFilter.formatCompactPrompt(
                    screenWidth = screenW,
                    screenHeight = screenH,
                    isWideScreen = isWideScreen,
                    isSplitScreen = isSplitScreen,
                    windows = targetWindows,
                    elements = effectiveElements,
                    snippets = filtered.textSnippets
                )
            )
        }

        return ScreenObservation(
            timestampMs = System.currentTimeMillis(),
            screenWidthPx = screenW,
            screenHeightPx = screenH,
            isWideScreen = isWideScreen,
            isSplitScreen = isSplitScreen,
            targetWindows = targetWindows,
            elements = effectiveElements,
            textSnippets = filtered.textSnippets,
            compactUiPrompt = compactPrompt,
            somImageBase64 = somBase64,
            frameLumaFingerprint = frameFingerprint
        )
    }

    /**
     * Collects accessibility windows and nodes strictly for a single [displayId]
     * (used by Stealth VirtualDisplayDriver so the user's physical display is never inspected).
     * Returns [blockedPackage] if a sensitive banking/government/vault app is visible on [displayId].
     */
    data class DisplayCollectionResult(
        val windows: List<WindowSnapshot>,
        val elements: List<com.tapuseai.protocol.UiElement>,
        val snippets: List<com.tapuseai.protocol.TextSnippet>,
        val blockedSensitivePackage: String? = null,
        val redactionRects: List<PixelRect> = emptyList()
    )

    fun collectForDisplayChecked(
        displayId: Int,
        displayWidthPx: Int,
        displayHeightPx: Int
    ): DisplayCollectionResult {
        val rawNodes = mutableListOf<UiNodeFilter.RawNode>()
        val targetWindows = mutableListOf<WindowSnapshot>()

        val displayWindows = try {
            service.windowsOnAllDisplays.get(displayId) ?: emptyList()
        } catch (t: Throwable) {
            Log.w("TapUseAI", "windowsOnAllDisplays($displayId) unavailable: ${t.message}")
            emptyList()
        }

        for (win in displayWindows) {
            if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = win.root ?: continue
            val pkg = root.packageName?.toString() ?: ""
            if (SensitiveAppPolicy.isSensitivePackage(pkg)) {
                root.recycle()
                return DisplayCollectionResult(
                    windows = emptyList(),
                    elements = emptyList(),
                    snippets = emptyList(),
                    blockedSensitivePackage = pkg
                )
            }
            if (UiNodeFilter.isExcludedPackage(pkg)) {
                root.recycle()
                continue
            }

            val wBounds = Rect()
            win.getBoundsInScreen(wBounds)
            val wPx = PixelRect(wBounds.left, wBounds.top, wBounds.right, wBounds.bottom)
            if (!wPx.isEmpty) {
                targetWindows.add(
                    WindowSnapshot(
                        windowId = win.id,
                        packageName = pkg,
                        title = win.title?.toString().orEmpty(),
                        boundsPx = wPx,
                        boundsNorm = CoordinateMapper.toNormRect(wPx, displayWidthPx, displayHeightPx),
                        isFocused = win.isFocused
                    )
                )
            }

            collectNodesRecursive(
                node = root,
                windowId = win.id,
                fallbackPkg = pkg,
                ancestorAd = false,
                out = rawNodes,
                depth = 0
            )
            root.recycle()
        }

        val filtered = UiNodeFilter.filterNodes(rawNodes, displayWidthPx, displayHeightPx)
        return DisplayCollectionResult(
            windows = targetWindows,
            elements = filtered.elements,
            snippets = filtered.textSnippets,
            redactionRects = UiNodeFilter.extractRedactionRects(rawNodes)
        )
    }

    fun collectForDisplay(
        displayId: Int,
        displayWidthPx: Int,
        displayHeightPx: Int
    ): Triple<List<WindowSnapshot>, List<com.tapuseai.protocol.UiElement>, List<com.tapuseai.protocol.TextSnippet>> {
        val res = collectForDisplayChecked(displayId, displayWidthPx, displayHeightPx)
        return Triple(res.windows, res.elements, res.snippets)
    }

    private fun collectNodesRecursive(
        node: AccessibilityNodeInfo,
        windowId: Int,
        fallbackPkg: String,
        ancestorAd: Boolean,
        out: MutableList<UiNodeFilter.RawNode>,
        depth: Int,
        maxDepth: Int = 40,
        maxNodes: Int = 600
    ) {
        if (depth > maxDepth || out.size > maxNodes) return

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val isPasswordNode = node.isPassword
        val text = when {
            isPasswordNode -> if (node.text.isNullOrEmpty()) "" else OtpRedactor.REDACTED_PASSWORD
            node.isShowingHintText -> ""
            else -> node.text?.toString().orEmpty()
        }
        val desc = node.contentDescription?.toString().orEmpty()
        val hint = node.hintText?.toString().orEmpty()
        val rid = node.viewIdResourceName.orEmpty()
        val pkg = node.packageName?.toString() ?: fallbackPkg
        val cls = node.className?.toString().orEmpty()

        val thisIsAd = ancestorAd || UiNodeFilter.containsAdMarker(text, desc, rid)

        out.add(
            UiNodeFilter.RawNode(
                windowId = windowId,
                packageName = pkg,
                className = cls,
                text = text,
                contentDesc = desc,
                hintText = hint,
                resourceId = rid,
                clickable = node.isClickable,
                editable = node.isEditable,
                scrollable = node.isScrollable,
                visibleToUser = node.isVisibleToUser,
                boundsPx = PixelRect(bounds.left, bounds.top, bounds.right, bounds.bottom),
                ancestorMarkedAd = thisIsAd,
                isPassword = isPasswordNode
            )
        )

        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = node.getChild(i) ?: continue
            collectNodesRecursive(child, windowId, fallbackPkg, thisIsAd, out, depth + 1, maxDepth, maxNodes)
            child.recycle()
        }
    }

    private fun detectSensitiveVisiblePackageOnDefaultDisplay(): String? {
        val windows = service.windows ?: emptyList()
        for (win in windows) {
            if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = win.root ?: continue
            val pkg = root.packageName?.toString().orEmpty()
            root.recycle()
            if (SensitiveAppPolicy.isSensitivePackage(pkg)) return pkg
        }
        service.rootInActiveWindow?.let { root ->
            val pkg = root.packageName?.toString().orEmpty()
            root.recycle()
            if (SensitiveAppPolicy.isSensitivePackage(pkg)) return pkg
        }
        return null
    }

    internal suspend fun capturePollingFrame(): PollingFrameOutcome {
        val sensitivePkg = detectSensitiveVisiblePackageOnDefaultDisplay()
        if (sensitivePkg != null) {
            return PollingFrameOutcome.SecurityBlocked(
                SensitiveAppPolicy.blockedReasonForPackage(sensitivePkg)
            )
        }
        return when (val outcome = takeScreenshotRespectingCooldown()) {
            is ScreenshotOutcome.Success -> PollingFrameOutcome.Frame(outcome.bitmap)
            is ScreenshotOutcome.SecureWindowBlocked -> PollingFrameOutcome.SecurityBlocked(
                "BLOCKED_SECURITY_GATE: FLAG_SECURE protected window detected on screen (ERROR_TAKE_SCREENSHOT_SECURE_WINDOW). Polling aborted."
            )
            is ScreenshotOutcome.Failed -> PollingFrameOutcome.Unavailable
        }
    }

    internal suspend fun captureBitmapForPolling(): Bitmap? {
        return when (val outcome = capturePollingFrame()) {
            is PollingFrameOutcome.Frame -> outcome.bitmap
            else -> null
        }
    }

    private suspend fun takeScreenshotRespectingCooldown(): ScreenshotOutcome {
        val elapsed = System.currentTimeMillis() - lastScreenshotAtMs
        if (elapsed < 1100L) {
            delay(1100L - elapsed)
        }
        val firstAttempt = takeScreenshotOnce()
        if (firstAttempt is ScreenshotOutcome.Success) {
            lastScreenshotAtMs = System.currentTimeMillis()
            return firstAttempt
        }
        // Never retry or attempt to bypass FLAG_SECURE windows
        if (firstAttempt is ScreenshotOutcome.SecureWindowBlocked) {
            return firstAttempt
        }
        // Retry once after Android's screenshot interval throttle
        delay(1200L)
        val secondAttempt = takeScreenshotOnce()
        if (secondAttempt is ScreenshotOutcome.Success) {
            lastScreenshotAtMs = System.currentTimeMillis()
        }
        return secondAttempt
    }

    private suspend fun takeScreenshotOnce(): ScreenshotOutcome = withTimeoutOrNull(4500L) {
        suspendCancellableCoroutine { cont ->
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        val bitmap = try {
                            val wrapped = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                            try {
                                wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                            } finally {
                                wrapped?.recycle()
                            }
                        } finally {
                            buffer.close()
                        }
                        if (cont.isActive) {
                            if (bitmap != null) {
                                cont.resume(ScreenshotOutcome.Success(bitmap)) { _, outcome, _ ->
                                    runCatching { outcome.bitmap.recycle() }
                                }
                            } else {
                                cont.resume(ScreenshotOutcome.Failed(-1))
                            }
                        } else {
                            bitmap?.recycle()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w("TapUseAI", "takeScreenshot failed with errorCode=$errorCode")
                        if (cont.isActive) {
                            if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                                cont.resume(ScreenshotOutcome.SecureWindowBlocked)
                            } else {
                                cont.resume(ScreenshotOutcome.Failed(errorCode))
                            }
                        }
                    }
                }
            )
        }
    } ?: ScreenshotOutcome.Failed(-2)

    private fun getScreenSizePx(): Pair<Int, Int> {
        val wm = service.getSystemService(WindowManager::class.java)
        val bounds = wm.currentWindowMetrics.bounds
        return bounds.width() to bounds.height()
    }
}
