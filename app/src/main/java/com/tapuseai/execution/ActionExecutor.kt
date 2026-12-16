package com.tapuseai.execution

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.tapuseai.perception.CoordinateMapper
import com.tapuseai.perception.FrameDiffUtils
import com.tapuseai.perception.GameModeUtils
import com.tapuseai.perception.OcrElementBuilder
import com.tapuseai.perception.OnDeviceOcrEngine
import com.tapuseai.perception.ScreenObserver
import com.tapuseai.protocol.ActionResult
import com.tapuseai.protocol.AgentAction
import com.tapuseai.protocol.PixelRect
import com.tapuseai.protocol.ScreenObservation
import com.tapuseai.security.SensitiveAppPolicy
import com.tapuseai.service.TapUseAccessibilityService
import com.tapuseai.util.TextFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Executes high-level atomic actions on the Android via AccessibilityService
 * (no ADB, no root, works over 5G and in Android split-screen).
 */
class ActionExecutor(private val service: AccessibilityService) {

    companion object {
        private val APP_ALIASES = mapOf(
            "google news" to "com.google.android.apps.magazines",
            "news" to "com.google.android.apps.magazines",
            "google keep" to "com.google.android.keep",
            "keep" to "com.google.android.keep",
            "keep notes" to "com.google.android.keep",
            "notes" to "com.google.android.keep",
            "samsung notes" to "com.samsung.android.app.notes",
            "play store" to "com.android.vending",
            "google play" to "com.android.vending",
            "google play store" to "com.android.vending",
            "chrome" to "com.android.chrome",
            "gmail" to "com.google.android.gm",
            "google maps" to "com.google.android.apps.maps",
            "maps" to "com.google.android.apps.maps",
            "youtube" to "com.google.android.youtube",
            "whatsapp" to "com.whatsapp",
            "telegram" to "org.telegram.messenger",
            "x" to "com.twitter.android",
            "twitter" to "com.twitter.android",
            "reddit" to "com.reddit.frontpage",
            "grab" to "com.grabtaxi.passenger",
            "shopee" to "com.shopee.sg",
            "lazada" to "com.lazada.android",
            "settings" to "com.android.settings"
        ) + GameModeUtils.GAME_APP_ALIASES
    }

    suspend fun execute(
        action: AgentAction,
        observation: ScreenObservation,
        preferAdjacentSplit: Boolean,
        onProgress: (String) -> Unit = {}
    ): ActionResult {
        val actionType = action.type.lowercase()
        if (observation.securityBlockedReason != null &&
            actionType in setOf("tap_element", "tap_xy", "type_text", "scroll", "wait_until")
        ) {
            return ActionResult(false, observation.securityBlockedReason)
        }
        return when (actionType) {
            "open_app" -> openApp(
                query = action.app.orEmpty(),
                adjacent = action.adjacent ?: preferAdjacentSplit
            )
            "tap_element" -> tapElement(action.elementId, observation)
            "tap_xy" -> tapNormalized(action.x, action.y, observation)
            "type_text" -> {
                val activePkg = observation.targetWindows.firstOrNull()?.packageName
                val rawText = action.text.orEmpty()
                val cleanedText = if (TextFormatter.shouldCleanMarkdownForPackage(activePkg)) {
                    TextFormatter.markdownToCleanPlainText(rawText)
                } else rawText
                typeText(
                    elementId = action.elementId,
                    text = cleanedText,
                    replace = action.replace,
                    obs = observation
                )
            }
            "scroll" -> scrollWindow(
                direction = action.direction ?: "down",
                amount = action.amount ?: 0.62f,
                windowId = action.windowId,
                obs = observation
            )
            "press_back" -> {
                val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                delay(450)
                ActionResult(ok, if (ok) "Pressed Back" else "Back action failed")
            }
            "press_home" -> {
                val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                delay(450)
                ActionResult(ok, if (ok) "Pressed Home" else "Home action failed")
            }
            "wait" -> {
                val waitMs = GameModeUtils.clampWaitMs(action.ms)
                delay(waitMs)
                ActionResult(true, "Waited ${waitMs}ms")
            }
            "wait_until" -> waitUntilStandard(action, onProgress)
            "finish" -> ActionResult(true, action.message ?: "Task finished")
            "ask_user" -> ActionResult(true, action.message ?: "Paused for user confirmation")
            else -> ActionResult(false, "Unknown action type: ${action.type}")
        }
    }

    private suspend fun waitUntilStandard(
        action: AgentAction,
        onProgress: (String) -> Unit
    ): ActionResult {
        val observer = (service as? TapUseAccessibilityService)?.observer
            ?: return ActionResult(true, "Standard wait fallback").also { delay(GameModeUtils.clampWaitMs(action.ms)) }

        val timeoutMs = GameModeUtils.clampSmartWaitMs(action.ms)
        val pollMs = GameModeUtils.clampPollMs(action.pollMs).coerceAtLeast(2000L)
        val targets = action.anyText?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val watchChange = action.waitChange || targets.isEmpty()

        val startMs = System.currentTimeMillis()
        var baselineThumb: IntArray? = null
        if (watchChange) {
            when (val initOutcome = observer.capturePollingFrame()) {
                is ScreenObserver.PollingFrameOutcome.SecurityBlocked -> {
                    return ActionResult(false, initOutcome.reason)
                }
                is ScreenObserver.PollingFrameOutcome.Frame -> {
                    val bmp = initOutcome.bitmap
                    try {
                        baselineThumb = FrameDiffUtils.extractLumaFingerprint(bmp)
                    } finally {
                        bmp.recycle()
                    }
                }
                ScreenObserver.PollingFrameOutcome.Unavailable -> Unit
            }
        }

        val targetHint = if (targets.isNotEmpty()) targets.take(3).joinToString("/") else "screen change"
        var polls = 0
        delay(minOf(pollMs, 1500L))

        while (true) {
            currentCoroutineContext().ensureActive()
            val elapsedMs = System.currentTimeMillis() - startMs
            val elapsedSec = (elapsedMs / 1000L).coerceAtLeast(1L)
            val totalSec = (timeoutMs / 1000L).coerceAtLeast(1L)

            polls++
            onProgress("0-token local wait: ${elapsedSec}s/${totalSec}s for [$targetHint] (check #$polls)")

            when (val frameOutcome = observer.capturePollingFrame()) {
                is ScreenObserver.PollingFrameOutcome.SecurityBlocked -> {
                    return ActionResult(false, frameOutcome.reason)
                }
                is ScreenObserver.PollingFrameOutcome.Frame -> {
                    val bmp = frameOutcome.bitmap
                    try {
                        if (targets.isNotEmpty()) {
                            val texts = OnDeviceOcrEngine.extractTexts(bmp)
                            val matched = OcrElementBuilder.matchesAnyTarget(texts, targets)
                            if (matched != null) {
                                return ActionResult(true, "Matched '$matched' after ${elapsedSec}s ($polls local checks, 0 tokens)")
                            }
                        }
                        if (watchChange && baselineThumb != null) {
                            val cur = FrameDiffUtils.extractLumaFingerprint(bmp)
                            val ratio = FrameDiffUtils.computeChangedCellRatio(baselineThumb, cur)
                            if (ratio >= 0.22f) {
                                return ActionResult(true, "Screen changed (${(ratio * 100).toInt()}%) after ${elapsedSec}s ($polls local checks, 0 tokens)")
                            }
                        }
                    } finally {
                        bmp.recycle()
                    }
                }
                ScreenObserver.PollingFrameOutcome.Unavailable -> Unit
            }

            if (elapsedMs >= timeoutMs) {
                return ActionResult(true, "Local 0-token wait reached ${totalSec}s ($polls checks); re-observing")
            }
            delay(minOf(pollMs, (timeoutMs - elapsedMs).coerceAtLeast(250L)))
        }
    }

    private suspend fun openApp(query: String, adjacent: Boolean): ActionResult {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return ActionResult(false, "open_app missing app name or package")
        if (SensitiveAppPolicy.isSensitiveQuery(trimmed)) {
            return ActionResult(false, SensitiveAppPolicy.blockedReasonForQuery(trimmed))
        }

        val pkg = resolvePackageName(trimmed)
            ?: return ActionResult(false, "Could not find installed app matching '$trimmed'")
        if (SensitiveAppPolicy.isSensitivePackage(pkg)) {
            return ActionResult(false, SensitiveAppPolicy.blockedReasonForQuery(trimmed, pkg))
        }

        val launchIntent = service.packageManager.getLaunchIntentForPackage(pkg)
            ?: return ActionResult(false, "No launchable Activity found for $pkg")

        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (adjacent) {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
        }

        return try {
            withContext(Dispatchers.Main) {
                service.startActivity(launchIntent)
            }
            delay(1300)
            ActionResult(true, "Opened $pkg (adjacent=$adjacent)")
        } catch (e: Exception) {
            ActionResult(false, "Failed to open $pkg: ${e.message}")
        }
    }

    fun resolveLaunchComponent(query: String): String? {
        if (SensitiveAppPolicy.isSensitiveQuery(query)) return null
        val pkg = resolvePackageName(query) ?: return null
        if (SensitiveAppPolicy.isSensitivePackage(pkg)) return null
        val launchIntent = service.packageManager.getLaunchIntentForPackage(pkg) ?: return null
        val comp = launchIntent.component ?: return pkg
        return "${comp.packageName}/${comp.className}"
    }

    suspend fun typeTextOnDisplay(
        displayId: Int,
        expectedBounds: PixelRect?,
        text: String,
        replace: Boolean
    ): ActionResult {
        val windows = try {
            service.windowsOnAllDisplays.get(displayId) ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }

        var targetNode: AccessibilityNodeInfo? = null
        // 1. Focused input node on the virtual display (blocking sensitive packages & password fields)
        for (win in windows) {
            val root = win.root ?: continue
            val pkg = root.packageName?.toString().orEmpty()
            if (SensitiveAppPolicy.isSensitivePackage(pkg)) {
                root.recycle()
                return ActionResult(false, SensitiveAppPolicy.blockedReasonForPackage(pkg))
            }
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) {
                root.recycle()
                targetNode = focused
                break
            }
            focused?.recycle()
            root.recycle()
        }

        // 2. Fallback: editable node matching expectedBounds on that virtual display
        if (targetNode == null && expectedBounds != null) {
            for (win in windows) {
                val root = win.root ?: continue
                val pkg = root.packageName?.toString().orEmpty()
                if (SensitiveAppPolicy.isSensitivePackage(pkg)) {
                    root.recycle()
                    return ActionResult(false, SensitiveAppPolicy.blockedReasonForPackage(pkg))
                }
                val found = findEditableByBounds(root, expectedBounds)
                root.recycle()
                if (found != null) {
                    targetNode = found
                    break
                }
            }
        }

        if (targetNode != null) {
            try {
                if (targetNode.isPassword) {
                    return ActionResult(false, "BLOCKED_SECURITY_GATE: Refused to automate password input field on virtual display #$displayId.")
                }
                targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                val existing = if (targetNode.isShowingHintText) "" else targetNode.text?.toString().orEmpty()
                val finalPayload = if (replace || existing.isEmpty()) text else "$existing\n$text"
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalPayload)
                }
                if (targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    delay(400)
                    return ActionResult(true, "Typed ${text.length} chars into virtual display #$displayId")
                }
                copyToClipboard(text)
                delay(150)
                if (targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                    delay(400)
                    return ActionResult(true, "Pasted ${text.length} chars into virtual display #$displayId")
                }
            } finally {
                targetNode.recycle()
            }
        }

        copyToClipboard(text)
        return ActionResult(false, "Could not find editable node on virtual display #$displayId; copied to clipboard")
    }

    private fun resolvePackageName(query: String): String? {
        val pm = service.packageManager
        val normalized = query.lowercase().trim()

        // 1. Direct package name
        if (normalized.contains('.') && pm.getLaunchIntentForPackage(trimmedPackage(query)) != null) {
            return trimmedPackage(query)
        }

        // 2. Known alias map
        APP_ALIASES[normalized]?.let { aliasedPkg ->
            if (pm.getLaunchIntentForPackage(aliasedPkg) != null) return aliasedPkg
        }

        // 3. Fuzzy match installed launcher apps
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        var bestPkg: String? = null
        var bestScore = 0

        for (ri in apps) {
            val label = ri.loadLabel(pm).toString().lowercase()
            val pkg = ri.activityInfo.packageName
            val score = when {
                label == normalized -> 100
                label.startsWith(normalized) -> 80
                label.contains(normalized) -> 60
                pkg.lowercase().contains(normalized.replace(" ", "")) -> 40
                else -> 0
            }
            if (score > bestScore) {
                bestScore = score
                bestPkg = pkg
            }
        }
        return bestPkg
    }

    private fun trimmedPackage(s: String): String = s.trim()

    private suspend fun tapElement(elementId: Int?, obs: ScreenObservation): ActionResult {
        if (elementId == null) return ActionResult(false, "tap_element missing element_id")
        val el = obs.elements.firstOrNull { it.id == elementId }
            ?: return ActionResult(false, "Element [$elementId] not found in current observation")

        val ok = dispatchTap(el.boundsPx.centerX.toFloat(), el.boundsPx.centerY.toFloat())
        delay(650)
        return ActionResult(ok, if (ok) "Tapped [$elementId] (${el.text.ifEmpty { el.contentDesc }})" else "Gesture tap failed on [$elementId]")
    }

    private suspend fun tapNormalized(x: Int?, y: Int?, obs: ScreenObservation): ActionResult {
        if (x == null || y == null) return ActionResult(false, "tap_xy missing x or y")
        val (px, py) = CoordinateMapper.toPixelPoint(x, y, obs.screenWidthPx, obs.screenHeightPx)
        val ok = dispatchTap(px, py)
        delay(650)
        return ActionResult(ok, if (ok) "Tapped norm($x,$y) -> px(${px.toInt()},${py.toInt()})" else "Gesture tap failed at ($x,$y)")
    }

    private suspend fun typeText(
        elementId: Int?,
        text: String,
        replace: Boolean,
        obs: ScreenObservation
    ): ActionResult {
        val el = elementId?.let { id -> obs.elements.firstOrNull { it.id == id } }
        if (el != null) {
            dispatchTap(el.boundsPx.centerX.toFloat(), el.boundsPx.centerY.toFloat())
            delay(350)
        }

        // Find focused editable node (or match by bounds in target windows)
        val targetNode = findTargetEditableNode(el?.boundsPx)

        if (targetNode != null) {
            try {
                val nodePkg = targetNode.packageName?.toString().orEmpty()
                if (SensitiveAppPolicy.isSensitivePackage(nodePkg)) {
                    return ActionResult(false, SensitiveAppPolicy.blockedReasonForPackage(nodePkg))
                }
                if (targetNode.isPassword) {
                    return ActionResult(false, "BLOCKED_SECURITY_GATE: Refused to automate password input field.")
                }
                targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                val existing = if (targetNode.isShowingHintText) "" else targetNode.text?.toString().orEmpty()
                val finalPayload = if (replace || existing.isEmpty()) text else "$existing\n$text"

                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalPayload)
                }
                val setOk = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (setOk) {
                    delay(450)
                    return ActionResult(true, "Typed ${text.length} chars via ACTION_SET_TEXT")
                }

                // Fallback: clipboard paste (handles Samsung Notes & custom rich editors)
                copyToClipboard(text)
                delay(150)
                val pasteOk = targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                delay(450)
                if (pasteOk) {
                    return ActionResult(true, "Typed ${text.length} chars via clipboard ACTION_PASTE")
                }
            } finally {
                targetNode.recycle()
            }
        }

        // Last-resort fallback: copy to clipboard so user/agent can paste
        copyToClipboard(text)
        return ActionResult(false, "Could not locate editable field; text copied to clipboard as fallback")
    }

    private fun findTargetEditableNode(expectedBounds: PixelRect?): AccessibilityNodeInfo? {
        val windows = service.windows ?: emptyList()

        // 1. Check currently input-focused node in non-TapUseAI, non-sensitive windows
        for (win in windows) {
            val root = win.root ?: continue
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg == "com.tapuseai" || SensitiveAppPolicy.isSensitivePackage(pkg)) {
                root.recycle()
                continue
            }
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) {
                root.recycle()
                return focused
            }
            focused?.recycle()
            root.recycle()
        }

        // 2. Match editable node overlapping expectedBounds
        if (expectedBounds != null) {
            for (win in windows) {
                val root = win.root ?: continue
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg == "com.tapuseai" || SensitiveAppPolicy.isSensitivePackage(pkg)) {
                    root.recycle()
                    continue
                }
                val found = findEditableByBounds(root, expectedBounds)
                root.recycle()
                if (found != null) return found
            }
        }
        return null
    }

    private fun findEditableByBounds(node: AccessibilityNodeInfo, target: PixelRect): AccessibilityNodeInfo? {
        val r = Rect()
        node.getBoundsInScreen(r)
        if (node.isEditable && r.contains(target.centerX, target.centerY)) {
            return AccessibilityNodeInfo.obtain(node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val match = findEditableByBounds(child, target)
            child.recycle()
            if (match != null) return match
        }
        return null
    }

    private suspend fun copyToClipboard(text: String) {
        withContext(Dispatchers.Main) {
            val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("TapUseAI", text))
        }
    }

    private suspend fun scrollWindow(
        direction: String,
        amount: Float,
        windowId: Int?,
        obs: ScreenObservation
    ): ActionResult {
        val targetWin = obs.targetWindows.firstOrNull { windowId != null && it.windowId == windowId }
            ?: obs.targetWindows.firstOrNull { it.isFocused }
            ?: obs.targetWindows.firstOrNull()

        val bounds = targetWin?.boundsPx ?: PixelRect(0, 0, obs.screenWidthPx, obs.screenHeightPx)
        val (start, end) = CoordinateMapper.computeSwipeSegment(bounds, direction, amount)

        val ok = dispatchSwipe(start.first, start.second, end.first, end.second, durationMs = 420L)
        delay(850)
        return ActionResult(
            ok,
            if (ok) "Scrolled $direction in ${targetWin?.packageName ?: "screen"}" else "Scroll gesture failed"
        )
    }

    private suspend fun dispatchTap(x: Float, y: Float): Boolean {
        val safeX = x.coerceAtLeast(0f)
        val safeY = y.coerceAtLeast(0f)
        return withTimeoutOrNull(3_000L) {
            suspendCancellableCoroutine<Boolean> { cont ->
                val dispatched = try {
                    val path = Path().apply { moveTo(safeX, safeY) }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, 65L)
                    val gesture = GestureDescription.Builder().addStroke(stroke).build()
                    service.dispatchGesture(
                        gesture,
                        object : AccessibilityService.GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(true)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(false)
                            }
                        },
                        null
                    )
                } catch (_: Throwable) {
                    false
                }
                if (!dispatched && cont.isActive) {
                    cont.resume(false)
                }
            }
        } ?: false
    }

    private suspend fun dispatchSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean {
        val sx = startX.coerceAtLeast(0f)
        val sy = startY.coerceAtLeast(0f)
        val ex = endX.coerceAtLeast(0f)
        val ey = endY.coerceAtLeast(0f)
        val safeDuration = durationMs.coerceIn(1L, 5_000L)
        return withTimeoutOrNull(safeDuration + 3_000L) {
            suspendCancellableCoroutine<Boolean> { cont ->
                val dispatched = try {
                    val path = Path().apply {
                        moveTo(sx, sy)
                        // Slight mid-curve looks natural and avoids Android edge-back triggers
                        val ctrlX = ((sx + ex) / 2f + 8f).coerceAtLeast(0f)
                        val ctrlY = ((sy + ey) / 2f).coerceAtLeast(0f)
                        quadTo(ctrlX, ctrlY, ex, ey)
                    }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
                    val gesture = GestureDescription.Builder().addStroke(stroke).build()
                    service.dispatchGesture(
                        gesture,
                        object : AccessibilityService.GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(true)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(false)
                            }
                        },
                        null
                    )
                } catch (_: Throwable) {
                    false
                }
                if (!dispatched && cont.isActive) {
                    cont.resume(false)
                }
            }
        } ?: false
    }
}
