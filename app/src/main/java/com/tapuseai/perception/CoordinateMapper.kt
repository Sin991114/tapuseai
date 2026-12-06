package com.tapuseai.perception

import com.tapuseai.protocol.NormRect
import com.tapuseai.protocol.PixelRect
import kotlin.math.roundToInt

/**
 * Maps between physical Android pixels (inner 2184x1968, cover screen, or split pane)
 * and resolution-independent 0..1000 normalized coordinates.
 */
object CoordinateMapper {

    const val NORM_MAX = 1000

    fun toNormRect(px: PixelRect, screenWidth: Int, screenHeight: Int): NormRect {
        if (screenWidth <= 0 || screenHeight <= 0) {
            return NormRect(0, 0, 0, 0)
        }
        return NormRect(
            left = toNormX(px.left, screenWidth),
            top = toNormY(px.top, screenHeight),
            right = toNormX(px.right, screenWidth),
            bottom = toNormY(px.bottom, screenHeight)
        )
    }

    fun toNormX(pxX: Int, screenWidth: Int): Int {
        if (screenWidth <= 0) return 0
        return ((pxX.toFloat() / screenWidth) * NORM_MAX).roundToInt().coerceIn(0, NORM_MAX)
    }

    fun toNormY(pxY: Int, screenHeight: Int): Int {
        if (screenHeight <= 0) return 0
        return ((pxY.toFloat() / screenHeight) * NORM_MAX).roundToInt().coerceIn(0, NORM_MAX)
    }

    fun toPixelPoint(normX: Int, normY: Int, screenWidth: Int, screenHeight: Int): Pair<Float, Float> {
        val clampedX = normX.coerceIn(0, NORM_MAX)
        val clampedY = normY.coerceIn(0, NORM_MAX)
        val pxX = (clampedX.toFloat() / NORM_MAX) * screenWidth.coerceAtLeast(1)
        val pxY = (clampedY.toFloat() / NORM_MAX) * screenHeight.coerceAtLeast(1)
        return pxX to pxY
    }

    /**
     * Computes a safe swipe gesture strictly inside [targetBounds] so scrolling
     * never touches the TapUseAI console pane during split-screen operation.
     *
     * Note on gesture direction semantics:
     * - direction="down" means "scroll down the feed" (finger swipes upward from bottom to top).
     * - direction="up" means "scroll up toward top" (finger swipes downward from top to bottom).
     */
    fun computeSwipeSegment(
        targetBounds: PixelRect,
        direction: String,
        amount: Float = 0.62f
    ): Pair<Pair<Float, Float>, Pair<Float, Float>> {
        val clampedAmount = amount.coerceIn(0.20f, 0.80f)
        val padX = (targetBounds.width * 0.12f).coerceAtLeast(24f)
        val padY = (targetBounds.height * 0.14f).coerceAtLeast(48f)

        val safeLeft = targetBounds.left + padX
        val safeRight = (targetBounds.right - padX).coerceAtLeast(safeLeft + 10f)
        val safeTop = targetBounds.top + padY
        val safeBottom = (targetBounds.bottom - padY).coerceAtLeast(safeTop + 10f)

        val midX = (safeLeft + safeRight) / 2f
        val midY = (safeTop + safeBottom) / 2f
        val usableH = safeBottom - safeTop
        val usableW = safeRight - safeLeft

        return when (direction.lowercase()) {
            "down" -> {
                val half = (usableH * clampedAmount) / 2f
                (midX to (midY + half)) to (midX to (midY - half))
            }
            "up" -> {
                val half = (usableH * clampedAmount) / 2f
                (midX to (midY - half)) to (midX to (midY + half))
            }
            "right" -> {
                val half = (usableW * clampedAmount) / 2f
                ((midX + half) to midY) to ((midX - half) to midY)
            }
            "left" -> {
                val half = (usableW * clampedAmount) / 2f
                ((midX - half) to midY) to ((midX + half) to midY)
            }
            else -> {
                val half = (usableH * clampedAmount) / 2f
                (midX to (midY + half)) to (midX to (midY - half))
            }
        }
    }
}
