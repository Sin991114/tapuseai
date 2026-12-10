package com.tapuseai.perception

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.tapuseai.protocol.PixelRect
import com.tapuseai.protocol.ScreenObservation
import com.tapuseai.protocol.WindowSnapshot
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

    suspend fun observe(includeScreenshot: Boolean = true): ScreenObservation {
        val (screenW, screenH) = getScreenSizePx()
        val isWideScreen = minOf(screenW, screenH) >= 1400 || (screenW.toFloat() / screenH.coerceAtLeast(1) > 0.72f)

        val rawNodes = mutableListOf<UiNodeFilter.RawNode>()
        val targetWindows = mutableListOf<WindowSnapshot>()
        var visibleAppWindowCount = 0

        val windows = service.windows ?: emptyList()
        for (win in windows) {
            if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = win.root ?: continue
            val pkg = root.packageName?.toString() ?: ""
            visibleAppWindowCount++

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
        if (targetWindows.isEmpty()) {
            service.rootInActiveWindow?.let { root ->
                val pkg = root.packageName?.toString() ?: ""
                if (!UiNodeFilter.isExcludedPackage(pkg)) {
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

        val filtered = UiNodeFilter.filterNodes(rawNodes, screenW, screenH)
        val isSplitScreen = visibleAppWindowCount >= 2

        val isGameCanvas = filtered.elements.isEmpty() &&
            targetWindows.any { GameModeUtils.isLandscapePackage(it.packageName) }
        val activePkg = targetWindows.firstOrNull()?.packageName.orEmpty()
        val activeWinId = targetWindows.firstOrNull()?.windowId ?: Display.DEFAULT_DISPLAY

        var effectiveElements = filtered.elements
        var usedOnDeviceOcr = false

        val somBase64 = if (includeScreenshot) {
            val t0 = System.currentTimeMillis()
            val bmp = takeScreenshotRespectingCooldown()
            if (bmp != null) {
                try {
                    val encoded = if (isGameCanvas) {
                        val ocrElements = OnDeviceOcrEngine.recognizeElements(
                            bitmap = bmp,
                            displayWidth = screenW,
                            displayHeight = screenH,
                            windowId = activeWinId,
                            packageName = activePkg
                        )
                        if (ocrElements.isNotEmpty()) {
                            effectiveElements = ocrElements
                            usedOnDeviceOcr = true
                            SomRenderer.renderGameHybridJpegBase64(
                                sourceBitmap = bmp,
                                ocrElements = ocrElements,
                                maxLongEdge = GameModeUtils.GAME_LLM_MAX_LONG_EDGE,
                                jpegQuality = GameModeUtils.GAME_LLM_JPEG_QUALITY,
                                coordWidthPx = screenW,
                                coordHeightPx = screenH
                            )
                        } else {
                            SomRenderer.renderWithCoordinateGrid(
                                sourceBitmap = bmp,
                                maxLongEdge = GameModeUtils.GAME_LLM_MAX_LONG_EDGE,
                                jpegQuality = GameModeUtils.GAME_LLM_JPEG_QUALITY
                            )
                        }
                    } else {
                        SomRenderer.renderAnnotatedJpegBase64(bmp, filtered.elements)
                    }
                    Log.i("TapUseAI", "Screenshot + ${if (usedOnDeviceOcr) "OCR-Hybrid" else if (isGameCanvas) "Grid" else "SoM"} ok in ${System.currentTimeMillis() - t0}ms (${encoded.length / 1024}KB b64, ${effectiveElements.size} elems, ${targetWindows.size} wins)")
                    encoded
                } finally {
                    bmp.recycle()
                }
            } else {
                Log.w("TapUseAI", "Screenshot returned null; falling back to UI tree only (${filtered.elements.size} elems)")
                null
            }
        } else {
            null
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
            somImageBase64 = somBase64
        )
    }

    /**
     * Collects accessibility windows and nodes strictly for a single [displayId]
     * (used by Stealth VirtualDisplayDriver so the user's physical display is never inspected).
     */
    fun collectForDisplay(
        displayId: Int,
        displayWidthPx: Int,
        displayHeightPx: Int
    ): Triple<List<WindowSnapshot>, List<com.tapuseai.protocol.UiElement>, List<com.tapuseai.protocol.TextSnippet>> {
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
        return Triple(targetWindows, filtered.elements, filtered.textSnippets)
    }

    private fun collectNodesRecursive(
        node: AccessibilityNodeInfo,
        windowId: Int,
        fallbackPkg: String,
        ancestorAd: Boolean,
        out: MutableList<UiNodeFilter.RawNode>,
        depth: Int
    ) {
        if (depth > 40 || out.size > 600) return

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val text = node.text?.toString().orEmpty()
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
                ancestorMarkedAd = thisIsAd
            )
        )

        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = node.getChild(i) ?: continue
            collectNodesRecursive(child, windowId, fallbackPkg, thisIsAd, out, depth + 1)
            child.recycle()
        }
    }

    internal suspend fun captureBitmapForPolling(): Bitmap? = takeScreenshotRespectingCooldown()

    private suspend fun takeScreenshotRespectingCooldown(): Bitmap? {
        val elapsed = System.currentTimeMillis() - lastScreenshotAtMs
        if (elapsed < 1100L) {
            delay(1100L - elapsed)
        }
        val firstAttempt = takeScreenshotOnce()
        if (firstAttempt != null) {
            lastScreenshotAtMs = System.currentTimeMillis()
            return firstAttempt
        }
        // Retry once after Android's screenshot interval throttle
        delay(1200L)
        val secondAttempt = takeScreenshotOnce()
        if (secondAttempt != null) {
            lastScreenshotAtMs = System.currentTimeMillis()
        }
        return secondAttempt
    }

    private suspend fun takeScreenshotOnce(): Bitmap? = withTimeoutOrNull(4500L) {
        suspendCancellableCoroutine { cont ->
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        val bitmap = try {
                            Bitmap.wrapHardwareBuffer(buffer, colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                        } finally {
                            buffer.close()
                        }
                        if (cont.isActive) cont.resume(bitmap)
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w("TapUseAI", "takeScreenshot failed with errorCode=$errorCode")
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
        }
    }

    private fun getScreenSizePx(): Pair<Int, Int> {
        val wm = service.getSystemService(WindowManager::class.java)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }
}
