package com.tapuseai.perception

import com.tapuseai.protocol.PixelRect
import com.tapuseai.protocol.UiElement
import com.tapuseai.security.OtpRedactor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin OCR post-processing and text matching utilities.
 * Keeps coordinate mapping, noise filtering, deduplication, and wait_until target
 * matching 100% JVM unit-testable with zero Android framework dependencies.
 */
object OcrElementBuilder {

    data class RawOcrItem(
        val text: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
    }

    data class OcrBuildResult(
        val elements: List<UiElement>,
        val redactionRects: List<PixelRect>
    )

    /**
     * Converts raw bitmap-space OCR bounding boxes into display-space clickable [UiElement]s
     * numbered 1..N, sorted top-to-bottom (row-quantized) and left-to-right.
     */
    fun buildElements(
        items: List<RawOcrItem>,
        bitmapWidth: Int,
        bitmapHeight: Int,
        displayWidth: Int,
        displayHeight: Int,
        windowId: Int,
        packageName: String,
        maxElements: Int = 60
    ): List<UiElement> = buildElementsWithRedactions(
        items = items,
        bitmapWidth = bitmapWidth,
        bitmapHeight = bitmapHeight,
        displayWidth = displayWidth,
        displayHeight = displayHeight,
        windowId = windowId,
        packageName = packageName,
        maxElements = maxElements
    ).elements

    /**
     * Same as [buildElements], plus returns all display-space OTP [redactionRects] collected
     * BEFORE [maxElements] truncation (including vertically stacked or side-by-side label+code
     * OCR pairs such as "Verification code" above "482910").
     */
    fun buildElementsWithRedactions(
        items: List<RawOcrItem>,
        bitmapWidth: Int,
        bitmapHeight: Int,
        displayWidth: Int,
        displayHeight: Int,
        windowId: Int,
        packageName: String,
        maxElements: Int = 60
    ): OcrBuildResult {
        if (items.isEmpty() || bitmapWidth <= 0 || bitmapHeight <= 0 || displayWidth <= 0 || displayHeight <= 0) {
            return OcrBuildResult(emptyList(), emptyList())
        }

        val scaleX = displayWidth.toFloat() / bitmapWidth.toFloat()
        val scaleY = displayHeight.toFloat() / bitmapHeight.toFloat()

        data class ScaledRaw(
            val rawText: String,
            val pxRect: PixelRect
        )

        val scaledItems = mutableListOf<ScaledRaw>()
        for (raw in items) {
            if (raw.width < 6 || raw.height < 6) continue
            val normalizedText = raw.text.trim().replace(Regex("\\s+"), " ")
            if (normalizedText.isEmpty()) continue
            val left = (raw.left * scaleX).roundToInt().coerceIn(0, displayWidth)
            val top = (raw.top * scaleY).roundToInt().coerceIn(0, displayHeight)
            val right = (raw.right * scaleX).roundToInt().coerceIn(0, displayWidth)
            val bottom = (raw.bottom * scaleY).roundToInt().coerceIn(0, displayHeight)
            val rect = PixelRect(left, top, right, bottom)
            if (rect.width < 8 || rect.height < 8) continue
            scaledItems.add(ScaledRaw(normalizedText, rect))
        }

        data class Candidate(
            val text: String,
            val pxRect: PixelRect
        )

        val maxStackedGapPx = max(140, (displayHeight * 0.12f).roundToInt())
        val maxInlineGapPx = max(180, displayWidth / 4)
        val redactionRects = mutableListOf<PixelRect>()
        val candidates = mutableListOf<Candidate>()

        for (item in scaledItems) {
            val direct = OtpRedactor.redact(item.rawText)
            val cleaned = if (direct.hadRedactions) {
                redactionRects.add(item.pxRect)
                direct.redactedText
            } else {
                val hasAdjacentOtpLabel = scaledItems.any { label ->
                    if (label === item) return@any false
                    val stackedAbove = label.pxRect.bottom <= item.pxRect.top + max(16, item.pxRect.height / 2) &&
                        (item.pxRect.top - label.pxRect.bottom) <= maxStackedGapPx &&
                        abs(label.pxRect.centerX - item.pxRect.centerX) <= max(max(label.pxRect.width, item.pxRect.width), displayWidth / 3)
                    val inlineLeft = abs(label.pxRect.centerY - item.pxRect.centerY) <= max(24, max(label.pxRect.height, item.pxRect.height)) &&
                        label.pxRect.right <= item.pxRect.left + 16 &&
                        (item.pxRect.left - label.pxRect.right) <= maxInlineGapPx
                    (stackedAbove || inlineLeft) && OtpRedactor.containsOtp("${label.rawText}\n${item.rawText}")
                }
                if (hasAdjacentOtpLabel) {
                    redactionRects.add(item.pxRect)
                    OtpRedactor.REDACTED_OTP
                } else {
                    item.rawText
                }
            }

            if (!isMeaningfulGameLabel(cleaned)) continue

            // Deduplicate near-identical overlapping boxes with the same normalized label
            val duplicate = candidates.any { existing ->
                normalizeForMatch(existing.text) == normalizeForMatch(cleaned) &&
                    overlapRatio(existing.pxRect, item.pxRect) >= 0.55f
            }
            if (!duplicate) {
                candidates.add(Candidate(cleaned.take(64), item.pxRect))
            }
        }

        // Cluster vertically aligned buttons (~3% of display height tolerance) without fixed bucket boundary jitter,
        // then order left-to-right within each visual row.
        val rowTolerancePx = max(20, (displayHeight * 0.03f).roundToInt())
        val byY = candidates.sortedBy { it.pxRect.centerY }
        val rows = mutableListOf<MutableList<Candidate>>()
        for (c in byY) {
            val currentRow = rows.lastOrNull()
            val anchorY = currentRow?.firstOrNull()?.pxRect?.centerY
            if (currentRow != null && anchorY != null && (c.pxRect.centerY - anchorY) <= rowTolerancePx) {
                currentRow.add(c)
            } else {
                rows.add(mutableListOf(c))
            }
        }
        val sorted = rows.flatMap { row -> row.sortedBy { it.pxRect.left } }.take(maxElements)

        val elements = sorted.mapIndexed { idx, c ->
            UiElement(
                id = idx + 1,
                windowId = windowId,
                packageName = packageName,
                role = "OcrText",
                text = c.text,
                clickable = true,
                editable = false,
                scrollable = false,
                isAd = false,
                boundsPx = c.pxRect,
                boundsNorm = CoordinateMapper.toNormRect(c.pxRect, displayWidth, displayHeight)
            )
        }
        return OcrBuildResult(elements = elements, redactionRects = redactionRects)
    }

    /**
     * Matches any target phrase against OCR-detected screen text (case/whitespace insensitive).
     * Returns the first matched target string, or null if none matched.
     */
    fun matchesAnyTarget(observedTexts: List<String>, targets: List<String>): String? {
        val cleanedTargets = targets.mapNotNull { t ->
            val raw = t.trim()
            val norm = normalizeForMatch(raw)
            if (norm.isEmpty()) null else raw to norm
        }
        if (cleanedTargets.isEmpty() || observedTexts.isEmpty()) return null

        val normObserved = observedTexts.map { normalizeForMatch(it) }.filter { it.isNotEmpty() }
        if (normObserved.isEmpty()) return null

        // Direct line match first
        for ((rawTarget, normTarget) in cleanedTargets) {
            if (normObserved.any { it.contains(normTarget) }) {
                return rawTarget
            }
        }

        // Also match across joined lines in case a 2-word button wrapped across lines
        val joined = normObserved.joinToString("")
        for ((rawTarget, normTarget) in cleanedTargets) {
            if (normTarget.length >= 2 && joined.contains(normTarget)) {
                return rawTarget
            }
        }
        return null
    }

    internal fun normalizeForMatch(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            if (ch.isWhitespace() || ch == '\u3000' || ch == '·' || ch == '•' || ch == ':' || ch == '：') {
                continue
            }
            sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }

    internal fun isMeaningfulGameLabel(text: String): Boolean {
        if (text.isEmpty()) return false
        if (text.length == 1) {
            val ch = text[0]
            // Keep single CJK characters (e.g. 领, 战, 关), digits, and X/× close markers
            return isCjk(ch) || ch.isDigit() || ch == 'X' || ch == 'x' || ch == '×' || ch == '+'
        }
        // Reject pure punctuation noise like "...", "---", "||"
        return text.any { it.isLetterOrDigit() || isCjk(it) }
    }

    private fun isCjk(ch: Char): Boolean {
        val code = ch.code
        return code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF || code in 0x3040..0x30FF || code in 0xAC00..0xD7AF
    }

    private fun overlapRatio(a: PixelRect, b: PixelRect): Float {
        val interL = max(a.left, b.left)
        val interT = max(a.top, b.top)
        val interR = min(a.right, b.right)
        val interB = min(a.bottom, b.bottom)
        val interW = (interR - interL).coerceAtLeast(0)
        val interH = (interB - interT).coerceAtLeast(0)
        val interArea = interW.toFloat() * interH.toFloat()
        if (interArea <= 0f) return 0f
        val minArea = min(a.width * a.height, b.width * b.height).coerceAtLeast(1).toFloat()
        return interArea / minArea
    }
}

/**
 * Ultra-fast zero-token visual screen-change detector for loading screens and battle transitions.
 */
object FrameDiffUtils {

    const val DEFAULT_GRID_W = 32
    const val DEFAULT_GRID_H = 18

    /**
     * Computes fraction (0.0 .. 1.0) of sampled grid cells whose luminance changed
     * by at least [cellThreshold] (0..255).
     */
    fun computeChangedCellRatio(
        frameA: IntArray,
        frameB: IntArray,
        cellThreshold: Int = 18
    ): Float {
        val n = min(frameA.size, frameB.size)
        if (n == 0) return 0f
        var changed = 0
        for (i in 0 until n) {
            if (abs(frameA[i] - frameB[i]) >= cellThreshold) {
                changed++
            }
        }
        return changed.toFloat() / n.toFloat()
    }

    fun computeMeanAbsDiff(frameA: IntArray, frameB: IntArray): Float {
        val n = min(frameA.size, frameB.size)
        if (n == 0) return 0f
        var sum = 0L
        for (i in 0 until n) {
            sum += abs(frameA[i] - frameB[i])
        }
        return sum.toFloat() / n.toFloat()
    }

    /**
     * Samples a tiny [gridW]x[gridH] grayscale fingerprint directly from an Android Bitmap (< 0.3ms).
     */
    fun extractLumaFingerprint(
        bitmap: android.graphics.Bitmap,
        gridW: Int = DEFAULT_GRID_W,
        gridH: Int = DEFAULT_GRID_H
    ): IntArray {
        val w = bitmap.width.coerceAtLeast(1)
        val h = bitmap.height.coerceAtLeast(1)
        val out = IntArray(gridW * gridH)
        var idx = 0
        for (gy in 0 until gridH) {
            val py = (((gy + 0.5f) / gridH) * h).toInt().coerceIn(0, h - 1)
            for (gx in 0 until gridW) {
                val px = (((gx + 0.5f) / gridW) * w).toInt().coerceIn(0, w - 1)
                val c = bitmap.getPixel(px, py)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                out[idx++] = (r * 30 + g * 59 + b * 11) / 100
            }
        }
        return out
    }
}
