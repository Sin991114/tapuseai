package com.tapuseai.perception

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Base64
import com.tapuseai.protocol.PixelRect
import com.tapuseai.protocol.UiElement
import java.io.ByteArrayOutputStream
import kotlin.math.min

/**
 * Renders Set-of-Mark (SoM) numbered bounding boxes onto a scaled JPEG screenshot.
 * Keeps payload lean (~80-160 KB) for fast 5G upload while preserving Android readability.
 */
object SomRenderer {

    fun renderAnnotatedJpegBase64(
        sourceBitmap: Bitmap,
        elements: List<UiElement>,
        maxLongEdge: Int = 1080,
        jpegQuality: Int = 76,
        coordWidthPx: Int = sourceBitmap.width,
        coordHeightPx: Int = sourceBitmap.height,
        redactionRects: List<PixelRect> = emptyList()
    ): String {
        val origW = sourceBitmap.width.coerceAtLeast(1)
        val origH = sourceBitmap.height.coerceAtLeast(1)
        val scale = min(1f, maxLongEdge.toFloat() / maxOf(origW, origH).toFloat())
        val outW = (origW * scale).toInt().coerceAtLeast(1)
        val outH = (origH * scale).toInt().coerceAtLeast(1)
        val scaleX = outW.toFloat() / coordWidthPx.coerceAtLeast(1).toFloat()
        val scaleY = outH.toFloat() / coordHeightPx.coerceAtLeast(1).toFloat()

        val working = prepareMutableWorkingBitmap(sourceBitmap, outW, outH)
        try {
            val canvas = Canvas(working)
            drawRedactionMasks(canvas, redactionRects, scaleX, scaleY)
            val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2.5f
            }
            val tagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
            }
            val tagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 20f
                isFakeBoldText = true
            }

            for (el in elements) {
                // Skip huge full-screen scroll containers from cluttering the screenshot
                val scaledW = el.boundsPx.width * scaleX
                val scaledH = el.boundsPx.height * scaleY
                if (el.scrollable && !el.clickable && !el.editable && scaledW > outW * 0.7f && scaledH > outH * 0.6f) {
                    continue
                }

                val color = when {
                    el.isAd -> Color.rgb(180, 83, 9)      // Amber for Ad
                    el.editable -> Color.rgb(16, 185, 129) // Emerald for Input
                    else -> Color.rgb(239, 68, 68)         // Red for Tap
                }
                boxPaint.color = color
                tagBgPaint.color = color

                val left = el.boundsPx.left * scaleX
                val top = el.boundsPx.top * scaleY
                val right = el.boundsPx.right * scaleX
                val bottom = el.boundsPx.bottom * scaleY

                canvas.drawRect(left, top, right, bottom, boxPaint)

                val label = el.id.toString()
                val textW = tagTextPaint.measureText(label)
                val padX = 6f
                val tagH = 24f
                val tagW = textW + padX * 2
                val tagLeft = left.coerceIn(0f, (outW - tagW).coerceAtLeast(0f))
                val tagTop = (top - tagH).coerceAtLeast(0f)

                canvas.drawRoundRect(
                    RectF(tagLeft, tagTop, tagLeft + tagW, tagTop + tagH),
                    4f,
                    4f,
                    tagBgPaint
                )
                canvas.drawText(label, tagLeft + padX, tagTop + tagH - 5f, tagTextPaint)
            }

            val baos = ByteArrayOutputStream()
            working.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos)
            return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } finally {
            working.recycle()
        }
    }

    /**
     * Pure-Vision Game Mode overlay: draws a subtle 0..1000 cyan coordinate ruler grid
     * (with 100-unit hairlines, 50-unit edge ticks, and compact edge coordinate badges)
     * when a 3D Unity / canvas app exposes zero Accessibility elements.
     */
    fun renderWithCoordinateGrid(
        sourceBitmap: Bitmap,
        maxLongEdge: Int = 1280,
        jpegQuality: Int = 82,
        coordWidthPx: Int = sourceBitmap.width,
        coordHeightPx: Int = sourceBitmap.height,
        redactionRects: List<PixelRect> = emptyList()
    ): String {
        val origW = sourceBitmap.width.coerceAtLeast(1)
        val origH = sourceBitmap.height.coerceAtLeast(1)
        val scale = min(1f, maxLongEdge.toFloat() / maxOf(origW, origH).toFloat())
        val outW = (origW * scale).toInt().coerceAtLeast(1)
        val outH = (origH * scale).toInt().coerceAtLeast(1)
        val scaleX = outW.toFloat() / coordWidthPx.coerceAtLeast(1).toFloat()
        val scaleY = outH.toFloat() / coordHeightPx.coerceAtLeast(1).toFloat()

        val working = prepareMutableWorkingBitmap(sourceBitmap, outW, outH)
        try {
            val canvas = Canvas(working)
            drawRedactionMasks(canvas, redactionRects, scaleX, scaleY)
            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = Color.argb(72, 34, 211, 238)
                strokeWidth = 1.2f
            }
            val centerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = Color.argb(108, 56, 189, 248)
                strokeWidth = 1.6f
            }
            val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = Color.argb(165, 103, 232, 249)
                strokeWidth = 1.5f
            }
            val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.argb(185, 8, 13, 24)
            }
            val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(103, 232, 249)
                textSize = 14f
                isFakeBoldText = true
                textAlign = Paint.Align.CENTER
            }

            // Major 100-unit grid lines + top/left coordinate badges
            for (n in 100..900 step 100) {
                val x = outW * (n / 1000f)
                val y = outH * (n / 1000f)
                val paint = if (n == 500) centerLinePaint else linePaint

                canvas.drawLine(x, 0f, x, outH.toFloat(), paint)
                canvas.drawLine(0f, y, outW.toFloat(), y, paint)

                val label = n.toString()
                val textW = badgeTextPaint.measureText(label)
                val badgeW = textW + 8f
                val badgeH = 18f

                // Top X-axis badge (strictly in top 20px margin)
                val topLeft = (x - badgeW / 2f).coerceIn(2f, (outW - badgeW - 2f).coerceAtLeast(2f))
                canvas.drawRoundRect(RectF(topLeft, 2f, topLeft + badgeW, 2f + badgeH), 4f, 4f, badgeBgPaint)
                canvas.drawText(label, topLeft + badgeW / 2f, 2f + badgeH - 4f, badgeTextPaint)

                // Left Y-axis badge (strictly in left 36px margin)
                val leftTop = (y - badgeH / 2f).coerceIn(24f, (outH - badgeH - 2f).coerceAtLeast(24f))
                canvas.drawRoundRect(RectF(2f, leftTop, 2f + badgeW, leftTop + badgeH), 4f, 4f, badgeBgPaint)
                canvas.drawText(label, 2f + badgeW / 2f, leftTop + badgeH - 4f, badgeTextPaint)
            }

            // Minor 50-unit edge tick marks for fine visual interpolation
            val tickLen = 8f
            for (n in 50..950 step 100) {
                val x = outW * (n / 1000f)
                val y = outH * (n / 1000f)
                canvas.drawLine(x, 0f, x, tickLen, tickPaint)
                canvas.drawLine(x, outH - tickLen, x, outH.toFloat(), tickPaint)
                canvas.drawLine(0f, y, tickLen, y, tickPaint)
                canvas.drawLine(outW - tickLen, y, outW.toFloat(), y, tickPaint)
            }

            val baos = ByteArrayOutputStream()
            working.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos)
            return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } finally {
            working.recycle()
        }
    }

    /**
     * Hybrid Game Mode overlay: draws BOTH subtle 0..1000 cyan ruler gridlines (for icon-only
     * buttons with no text) AND compact numbered OCR Set-of-Mark badges (for text buttons),
     * scaled to a token-efficient 910x512 (max 2 vision tiles) JPEG.
     */
    fun renderGameHybridJpegBase64(
        sourceBitmap: Bitmap,
        ocrElements: List<UiElement>,
        maxLongEdge: Int = GameModeUtils.GAME_LLM_MAX_LONG_EDGE,
        jpegQuality: Int = GameModeUtils.GAME_LLM_JPEG_QUALITY,
        coordWidthPx: Int = sourceBitmap.width,
        coordHeightPx: Int = sourceBitmap.height,
        redactionRects: List<PixelRect> = emptyList()
    ): String {
        if (ocrElements.isEmpty()) {
            return renderWithCoordinateGrid(
                sourceBitmap = sourceBitmap,
                maxLongEdge = maxLongEdge,
                jpegQuality = jpegQuality,
                coordWidthPx = coordWidthPx,
                coordHeightPx = coordHeightPx,
                redactionRects = redactionRects
            )
        }

        val origW = sourceBitmap.width.coerceAtLeast(1)
        val origH = sourceBitmap.height.coerceAtLeast(1)
        val scale = min(1f, maxLongEdge.toFloat() / maxOf(origW, origH).toFloat())
        val outW = (origW * scale).toInt().coerceAtLeast(1)
        val outH = (origH * scale).toInt().coerceAtLeast(1)
        val scaleX = outW.toFloat() / coordWidthPx.coerceAtLeast(1).toFloat()
        val scaleY = outH.toFloat() / coordHeightPx.coerceAtLeast(1).toFloat()

        val working = prepareMutableWorkingBitmap(sourceBitmap, outW, outH)
        try {
            val canvas = Canvas(working)
            drawRedactionMasks(canvas, redactionRects, scaleX, scaleY)

            // 1. Subtle coordinate ruler grid (lighter alpha so OCR tags remain clean)
            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = Color.argb(46, 34, 211, 238)
                strokeWidth = 1.0f
            }
            val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.argb(165, 8, 13, 24)
            }
            val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(103, 232, 249)
                textSize = 11f
                isFakeBoldText = true
                textAlign = Paint.Align.CENTER
            }
            for (n in 100..900 step 100) {
                val x = outW * (n / 1000f)
                val y = outH * (n / 1000f)
                canvas.drawLine(x, 0f, x, outH.toFloat(), linePaint)
                canvas.drawLine(0f, y, outW.toFloat(), y, linePaint)

                val label = n.toString()
                val badgeW = badgeTextPaint.measureText(label) + 6f
                val badgeH = 14f
                val topLeft = (x - badgeW / 2f).coerceIn(2f, (outW - badgeW - 2f).coerceAtLeast(2f))
                canvas.drawRoundRect(RectF(topLeft, 1f, topLeft + badgeW, 1f + badgeH), 3f, 3f, badgeBgPaint)
                canvas.drawText(label, topLeft + badgeW / 2f, 1f + badgeH - 3f, badgeTextPaint)

                val leftTop = (y - badgeH / 2f).coerceIn(18f, (outH - badgeH - 2f).coerceAtLeast(18f))
                canvas.drawRoundRect(RectF(1f, leftTop, 1f + badgeW, leftTop + badgeH), 3f, 3f, badgeBgPaint)
                canvas.drawText(label, 1f + badgeW / 2f, leftTop + badgeH - 3f, badgeTextPaint)
            }

            // 2. Compact numbered OCR SoM boxes (emerald border + small high-contrast ID pill)
            val ocrBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = Color.argb(215, 16, 185, 129)
                strokeWidth = 1.8f
            }
            val ocrTagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.argb(225, 5, 150, 105)
            }
            val ocrTagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 13f
                isFakeBoldText = true
            }

            for (el in ocrElements) {
                val left = el.boundsPx.left * scaleX
                val top = el.boundsPx.top * scaleY
                val right = el.boundsPx.right * scaleX
                val bottom = el.boundsPx.bottom * scaleY

                canvas.drawRect(left, top, right, bottom, ocrBoxPaint)

                val label = el.id.toString()
                val textW = ocrTagTextPaint.measureText(label)
                val padX = 4f
                val tagH = 16f
                val tagW = textW + padX * 2
                val tagLeft = left.coerceIn(0f, (outW - tagW).coerceAtLeast(0f))
                val tagTop = (top - tagH).coerceAtLeast(0f)

                canvas.drawRoundRect(
                    RectF(tagLeft, tagTop, tagLeft + tagW, tagTop + tagH),
                    3f,
                    3f,
                    ocrTagBgPaint
                )
                canvas.drawText(label, tagLeft + padX, tagTop + tagH - 3.5f, ocrTagTextPaint)
            }

            val baos = ByteArrayOutputStream()
            working.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos)
            return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } finally {
            working.recycle()
        }
    }

    private fun prepareMutableWorkingBitmap(sourceBitmap: Bitmap, outW: Int, outH: Int): Bitmap {
        val origW = sourceBitmap.width.coerceAtLeast(1)
        val origH = sourceBitmap.height.coerceAtLeast(1)
        val softwareCopy = if (sourceBitmap.config == Bitmap.Config.HARDWARE) {
            sourceBitmap.copy(Bitmap.Config.ARGB_8888, false)
                ?: throw IllegalStateException("Failed to copy HARDWARE bitmap to ARGB_8888")
        } else {
            sourceBitmap
        }
        try {
            val scaled = if (outW == origW && outH == origH) {
                softwareCopy.copy(Bitmap.Config.ARGB_8888, true)
                    ?: throw IllegalStateException("Failed to copy bitmap to mutable ARGB_8888")
            } else {
                Bitmap.createScaledBitmap(softwareCopy, outW, outH, true)
            }
            return if (scaled.isMutable) {
                scaled
            } else {
                try {
                    scaled.copy(Bitmap.Config.ARGB_8888, true)
                        ?: throw IllegalStateException("Failed to copy scaled bitmap to mutable ARGB_8888")
                } finally {
                    if (scaled !== softwareCopy && scaled !== sourceBitmap) scaled.recycle()
                }
            }
        } finally {
            if (softwareCopy !== sourceBitmap) {
                softwareCopy.recycle()
            }
        }
    }

    /**
     * Paints opaque privacy masks over OTP / password bounding boxes before JPEG encoding
     * so sensitive digits never leave the device inside screenshot pixels.
     */
    private fun drawRedactionMasks(
        canvas: Canvas,
        redactionRects: List<PixelRect>,
        scaleX: Float,
        scaleY: Float
    ) {
        if (redactionRects.isEmpty()) return
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.BLACK
        }
        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 16f
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }
        for (r in redactionRects) {
            if (r.isEmpty) continue
            val left = (r.left * scaleX - 4f).coerceAtLeast(0f)
            val top = (r.top * scaleY - 4f).coerceAtLeast(0f)
            val right = r.right * scaleX + 4f
            val bottom = r.bottom * scaleY + 4f
            canvas.drawRect(left, top, right, bottom, maskPaint)
            if ((right - left) >= 80f && (bottom - top) >= 20f) {
                canvas.drawText("[REDACTED]", (left + right) / 2f, (top + bottom) / 2f + 5f, labelPaint)
            }
        }
    }
}
