package com.tapuseai.perception

import com.tapuseai.protocol.PixelRect
import com.tapuseai.protocol.TextSnippet
import com.tapuseai.protocol.UiElement
import com.tapuseai.protocol.WindowSnapshot
import com.tapuseai.security.OtpRedactor
import com.tapuseai.security.SensitiveAppPolicy

/**
 * Pure-Kotlin node pruning, ad tagging, self-window & sensitive-app exclusion,
 * OTP/password redaction, and compact LLM formatting.
 */
object UiNodeFilter {

    private val EXCLUDED_PACKAGES = setOf(
        "com.tapuseai",
        "com.android.systemui",
        "com.samsung.android.app.cocktailbarservice", // Samsung Edge panel
        "com.samsung.android.app.smartcapture",
        "com.google.android.inputmethod.latin",       // Gboard IME window
        "com.samsung.android.honeyboard"              // Samsung Keyboard window
    )

    /**
     * Hardcoded banking, brokerage, government ID, wallet, and password manager packages
     * strictly excluded at code level (cannot be bypassed by prompts).
     */
    val SENSITIVE_BLOCKED_PACKAGES: Set<String> = SensitiveAppPolicy.SENSITIVE_BLOCKED_PACKAGES

    private val AD_EXACT_TOKENS = setOf(
        "ad", "ads", "sponsored", "promoted", "advertisement",
        "广告", "赞助", "推广", "商业推广"
    )

    private val AD_PREFIX_PATTERNS = listOf(
        "sponsored ", "promoted ", "ad ·", "ad •", "ad·", "广告 ·", "广告·"
    )

    data class RawNode(
        val windowId: Int,
        val packageName: String,
        val className: String,
        val text: String,
        val contentDesc: String,
        val hintText: String,
        val resourceId: String,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val visibleToUser: Boolean,
        val boundsPx: PixelRect,
        val ancestorMarkedAd: Boolean = false,
        val isPassword: Boolean = false
    )

    data class FilteredScreen(
        val elements: List<UiElement>,
        val textSnippets: List<TextSnippet>
    )

    fun isSensitiveBlockedPackage(packageName: String?): Boolean {
        return SensitiveAppPolicy.isSensitivePackage(packageName)
    }

    fun isSensitiveBlockedQuery(query: String?): Boolean {
        return SensitiveAppPolicy.isSensitiveQuery(query)
    }

    fun isExcludedPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return true
        return packageName in EXCLUDED_PACKAGES || SensitiveAppPolicy.isSensitivePackage(packageName)
    }

    fun containsAdMarker(text: String, contentDesc: String, resourceId: String = ""): Boolean {
        val candidates = listOf(text, contentDesc)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }

        for (c in candidates) {
            if (c in AD_EXACT_TOKENS) return true
            if (AD_PREFIX_PATTERNS.any { c.startsWith(it) }) return true
            if (c.endsWith(" · ad") || c.endsWith(" • ad") || c.endsWith(" · sponsored")) return true
        }
        val rid = resourceId.lowercase()
        if (rid.contains("ad_badge") || rid.contains("sponsored_badge") || rid.contains("ad_attribution")) {
            return true
        }
        return false
    }

    fun filterNodes(
        rawNodes: List<RawNode>,
        screenWidth: Int,
        screenHeight: Int,
        maxElements: Int = 85,
        maxSnippets: Int = 65
    ): FilteredScreen {
        val elements = mutableListOf<UiElement>()
        val snippets = mutableListOf<TextSnippet>()
        val seenElementKeys = HashSet<String>()
        val seenSnippets = HashSet<String>()

        var nextId = 1

        for (node in rawNodes) {
            if (!node.visibleToUser) continue
            if (isExcludedPackage(node.packageName)) continue
            if (node.boundsPx.isEmpty) continue
            if (node.boundsPx.width < 12 || node.boundsPx.height < 12) continue

            val clipped = clipToScreen(node.boundsPx, screenWidth, screenHeight)
            if (clipped.isEmpty) continue

            val isAd = node.ancestorMarkedAd || containsAdMarker(node.text, node.contentDesc, node.resourceId)
            val rawText = when {
                node.isPassword && node.text.isNotEmpty() -> OtpRedactor.REDACTED_PASSWORD
                isContextualOtpNode(node) -> OtpRedactor.REDACTED_OTP
                else -> node.text
            }
            val cleanText = sanitizeText(rawText)
            val cleanDesc = sanitizeText(node.contentDesc)
            val cleanHint = sanitizeText(node.hintText)
            val normBounds = CoordinateMapper.toNormRect(clipped, screenWidth, screenHeight)

            val isInteractive = node.clickable || node.editable || node.scrollable
            val hasLabel = cleanText.isNotEmpty() || cleanDesc.isNotEmpty() || cleanHint.isNotEmpty()

            if (isInteractive && (hasLabel || node.editable || isReasonableIconSize(clipped))) {
                // Deduplicate overlapping identical interactive wrappers
                val dedupKey = "${node.windowId}|${normBounds.left / 12}|${normBounds.top / 12}|${normBounds.right / 12}|${normBounds.bottom / 12}|$cleanText|$cleanDesc|${node.editable}"
                if (elements.size < maxElements && seenElementKeys.add(dedupKey)) {
                    elements.add(
                        UiElement(
                            id = nextId++,
                            windowId = node.windowId,
                            packageName = node.packageName,
                            role = simplifyClassName(node.className, node.editable, node.scrollable),
                            text = cleanText,
                            contentDesc = cleanDesc,
                            hintText = cleanHint,
                            resourceId = simplifyResourceId(node.resourceId),
                            clickable = node.clickable,
                            editable = node.editable,
                            scrollable = node.scrollable,
                            isAd = isAd,
                            boundsPx = clipped,
                            boundsNorm = normBounds
                        )
                    )
                }
            } else if (cleanText.length >= 2) {
                val snippetKey = "${node.windowId}|$cleanText"
                if (snippets.size < maxSnippets && seenSnippets.add(snippetKey)) {
                    snippets.add(
                        TextSnippet(
                            windowId = node.windowId,
                            packageName = node.packageName,
                            text = cleanText,
                            isAd = isAd,
                            boundsNorm = normBounds
                        )
                    )
                }
            }
        }

        return FilteredScreen(elements = elements, textSnippets = snippets)
    }

    fun formatCompactPrompt(
        screenWidth: Int,
        screenHeight: Int,
        isWideScreen: Boolean,
        isSplitScreen: Boolean,
        windows: List<WindowSnapshot>,
        elements: List<UiElement>,
        snippets: List<TextSnippet>
    ): String {
        val sb = StringBuilder()
        sb.appendLine("SCREEN: ${screenWidth}x${screenHeight} | wide=$isWideScreen | split=$isSplitScreen")
        sb.appendLine("TARGET_WINDOWS:")
        if (windows.isEmpty()) {
            sb.appendLine("  (none - only TapUseAI console is visible; use open_app to launch the target app)")
        } else {
            for (w in windows) {
                sb.appendLine(
                    "  - win=${w.windowId} pkg=${w.packageName} focused=${w.isFocused} " +
                        "norm=[${w.boundsNorm.left},${w.boundsNorm.top},${w.boundsNorm.right},${w.boundsNorm.bottom}]"
                )
            }
        }

        val isPureOcrList = elements.isNotEmpty() && elements.all { it.role == "OcrText" }
        if (isPureOcrList) {
            sb.appendLine("INTERACTIVE_ELEMENTS (green OCR boxes on screenshot — use tap_element):")
            for (e in elements) {
                sb.appendLine("  [${e.id}] (${e.boundsNorm.centerX},${e.boundsNorm.centerY}) \"${e.text}\"")
            }
        } else {
            sb.appendLine("INTERACTIVE_ELEMENTS (SoM IDs match red boxes on screenshot):")
            for (e in elements) {
                val flags = buildList {
                    if (e.editable) add("EDIT")
                    if (e.clickable) add("TAP")
                    if (e.scrollable) add("SCROLL")
                    if (e.isAd) add("AD")
                }.joinToString(",")
                val label = buildString {
                    if (e.text.isNotEmpty()) append("text=\"${e.text}\" ")
                    if (e.contentDesc.isNotEmpty() && e.contentDesc != e.text) append("desc=\"${e.contentDesc}\" ")
                    if (e.hintText.isNotEmpty()) append("hint=\"${e.hintText}\" ")
                    if (e.resourceId.isNotEmpty()) append("rid=${e.resourceId} ")
                }.trim()
                sb.appendLine(
                    "  [${e.id}] win=${e.windowId} ${e.role}($flags) " +
                        "at=(${e.boundsNorm.centerX},${e.boundsNorm.centerY}) $label"
                )
            }
        }

        if (snippets.isNotEmpty()) {
            sb.appendLine("VISIBLE_TEXT_CONTENT:")
            for (s in snippets) {
                val adPrefix = if (s.isAd) "[AD] " else ""
                sb.appendLine("  - win=${s.windowId} ${adPrefix}${s.text}")
            }
        }
        return OtpRedactor.redactText(sb.toString())
    }

    /**
     * Collects display-space bounding boxes of visible password fields and OTP-bearing nodes
     * (including EditTexts whose hint/contentDesc marks an OTP field and whose text holds the digits)
     * so [SomRenderer] blacks out those pixels before JPEG encoding.
     */
    fun extractRedactionRects(rawNodes: List<RawNode>): List<PixelRect> {
        val rects = mutableListOf<PixelRect>()
        for (node in rawNodes) {
            if (!node.visibleToUser || node.boundsPx.isEmpty) continue
            if (node.isPassword ||
                OtpRedactor.containsOtp(node.text) ||
                OtpRedactor.containsOtp(node.contentDesc) ||
                isContextualOtpNode(node)
            ) {
                rects.add(node.boundsPx)
            }
        }
        return rects
    }

    private fun isContextualOtpNode(node: RawNode): Boolean {
        val t = node.text.trim()
        if (t.isEmpty()) return false
        if (node.hintText.isNotBlank() && OtpRedactor.containsOtp("${node.hintText.trim()}\n$t")) {
            return true
        }
        if (node.contentDesc.isNotBlank() && OtpRedactor.containsOtp("${node.contentDesc.trim()}\n$t")) {
            return true
        }
        return false
    }

    private fun clipToScreen(r: PixelRect, w: Int, h: Int): PixelRect {
        val l = r.left.coerceIn(0, w)
        val t = r.top.coerceIn(0, h)
        val ri = r.right.coerceIn(0, w)
        val b = r.bottom.coerceIn(0, h)
        return PixelRect(l, t, ri, b)
    }

    private fun isReasonableIconSize(r: PixelRect): Boolean {
        return r.width in 36..260 && r.height in 36..260
    }

    private fun sanitizeText(raw: String): String {
        val collapsed = OtpRedactor.redactText(raw.replace(Regex("\\s+"), " ").trim())
        return if (collapsed.length > 220) collapsed.take(217) + "..." else collapsed
    }

    private fun simplifyClassName(className: String, editable: Boolean, scrollable: Boolean): String {
        if (editable) return "Input"
        val short = className.substringAfterLast('.')
        return when {
            short.contains("Button", ignoreCase = true) -> "Button"
            short.contains("Image", ignoreCase = true) -> "Icon"
            short.contains("RecyclerView", ignoreCase = true) || short.contains("ScrollView", ignoreCase = true) -> "Scroll"
            scrollable -> "List"
            short.isBlank() -> "View"
            else -> short
        }
    }

    private fun simplifyResourceId(rid: String): String {
        return rid.substringAfterLast('/').take(40)
    }
}
