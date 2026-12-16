package com.tapuseai.perception

import android.graphics.Bitmap
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.tapuseai.protocol.UiElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * On-device offline Chinese + Latin OCR engine backed by bundled ML Kit.
 * Turns 3D Unity / Canvas game screens (where Android Accessibility returns 0 nodes)
 * into precise clickable Set-of-Mark targets at 0 LLM tokens (~30-60ms on Fold 7),
 * and powers 0-token local polling during Auto-Battle and loading screens.
 */
object OnDeviceOcrEngine {

    private const val TAG = "TapUseAI"
    private const val OCR_TIMEOUT_MS = 2500L

    private val recognizer: TextRecognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /**
     * Runs offline OCR on [bitmap] and maps recognized labels to display-space clickable [UiElement]s.
     * Gracefully returns an empty list on any error or timeout so callers fall back cleanly.
     */
    suspend fun recognizeElements(
        bitmap: Bitmap,
        displayWidth: Int,
        displayHeight: Int,
        windowId: Int,
        packageName: String
    ): List<UiElement> = recognizeElementsWithRedactions(
        bitmap = bitmap,
        displayWidth = displayWidth,
        displayHeight = displayHeight,
        windowId = windowId,
        packageName = packageName
    ).elements

    /**
     * Runs offline OCR on [bitmap] and returns both display-space [UiElement]s and any
     * OTP pixel [OcrElementBuilder.OcrBuildResult.redactionRects] collected prior to truncation.
     */
    suspend fun recognizeElementsWithRedactions(
        bitmap: Bitmap,
        displayWidth: Int,
        displayHeight: Int,
        windowId: Int,
        packageName: String
    ): OcrElementBuilder.OcrBuildResult {
        val t0 = System.currentTimeMillis()
        val result = recognizeInternal(bitmap) ?: return OcrElementBuilder.OcrBuildResult(emptyList(), emptyList())
        val rawItems = extractSplitRawItems(result)
        val built = OcrElementBuilder.buildElementsWithRedactions(
            items = rawItems,
            bitmapWidth = bitmap.width,
            bitmapHeight = bitmap.height,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            windowId = windowId,
            packageName = packageName
        )
        Log.i(
            TAG,
            "On-device OCR ok in ${System.currentTimeMillis() - t0}ms: ${built.elements.size} targets (${built.redactionRects.size} redacted) from ${rawItems.size} raw items (${bitmap.width}x${bitmap.height})"
        )
        return built
    }

    /**
     * Fast raw text extraction for zero-token [wait_until] battle/loading polling.
     */
    suspend fun extractTexts(bitmap: Bitmap): List<String> {
        val result = recognizeInternal(bitmap) ?: return emptyList()
        val texts = mutableListOf<String>()
        for (block in result.textBlocks) {
            for (line in block.lines) {
                val t = line.text.trim()
                if (t.isNotEmpty()) texts.add(t)
            }
        }
        return texts
    }

    private suspend fun recognizeInternal(bitmap: Bitmap): Text? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        // Clone the bitmap so ML Kit's asynchronous JNI pipeline never reads a bitmap recycled
        // by the caller if OCR times out or the agent coroutine is cancelled mid-inference.
        val ocrCopy = try {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        } catch (t: Throwable) {
            Log.w(TAG, "On-device OCR bitmap copy failed: ${t.message}")
            null
        } ?: return null

        var completeListenerAttached = false
        return try {
            val image = InputImage.fromBitmap(ocrCopy, 0)
            withTimeoutOrNull(OCR_TIMEOUT_MS) {
                suspendCancellableCoroutine<Text?> { cont ->
                    val task = recognizer.process(image)
                    completeListenerAttached = true
                    task.addOnSuccessListener { text ->
                        if (cont.isActive) cont.resume(text)
                    }.addOnFailureListener { err ->
                        Log.w(TAG, "On-device OCR failed: ${err.message}")
                        if (cont.isActive) cont.resume(null)
                    }.addOnCanceledListener {
                        if (cont.isActive) cont.resume(null)
                    }.addOnCompleteListener {
                        if (!ocrCopy.isRecycled) ocrCopy.recycle()
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            Log.w(TAG, "On-device OCR exception: ${err.message}")
            null
        } finally {
            if (!completeListenerAttached && !ocrCopy.isRecycled) {
                ocrCopy.recycle()
            }
        }
    }

    /**
     * Splits wide horizontal lines into separate button items when ML Kit merges two adjacent
     * game buttons (e.g., "退出关卡" and "再来一次") separated by a wide gap.
     */
    private fun extractSplitRawItems(result: Text): List<OcrElementBuilder.RawOcrItem> {
        val items = mutableListOf<OcrElementBuilder.RawOcrItem>()
        for (block in result.textBlocks) {
            for (line in block.lines) {
                val lineRect = line.boundingBox ?: continue
                val lineElements = line.elements
                if (lineElements.size <= 1) {
                    items.add(
                        OcrElementBuilder.RawOcrItem(
                            text = line.text,
                            left = lineRect.left,
                            top = lineRect.top,
                            right = lineRect.right,
                            bottom = lineRect.bottom
                        )
                    )
                    continue
                }

                val gapThreshold = (lineRect.height().coerceAtLeast(12) * 2.1f).toInt()
                val groups = mutableListOf<MutableList<Text.Element>>()
                for (el in lineElements) {
                    val elBox = el.boundingBox ?: continue
                    val currentGroup = groups.lastOrNull()
                    val prevBox = currentGroup?.lastOrNull()?.boundingBox
                    if (currentGroup != null && prevBox != null && (elBox.left - prevBox.right) <= gapThreshold) {
                        currentGroup.add(el)
                    } else {
                        groups.add(mutableListOf(el))
                    }
                }

                if (groups.size <= 1) {
                    items.add(
                        OcrElementBuilder.RawOcrItem(
                            text = line.text,
                            left = lineRect.left,
                            top = lineRect.top,
                            right = lineRect.right,
                            bottom = lineRect.bottom
                        )
                    )
                } else {
                    for (group in groups) {
                        val boxes = group.mapNotNull { it.boundingBox }
                        if (boxes.isEmpty()) continue
                        val joined = joinSmartTokens(group.map { it.text })
                        items.add(
                            OcrElementBuilder.RawOcrItem(
                                text = joined,
                                left = boxes.minOf { it.left },
                                top = boxes.minOf { it.top },
                                right = boxes.maxOf { it.right },
                                bottom = boxes.maxOf { it.bottom }
                            )
                        )
                    }
                }
            }
        }
        return items
    }

    private fun joinSmartTokens(tokens: List<String>): String {
        val sb = StringBuilder()
        for (raw in tokens) {
            val t = raw.trim()
            if (t.isEmpty()) continue
            if (sb.isNotEmpty()) {
                val prev = sb.last()
                val next = t.first()
                if (prev.code < 128 && next.code < 128 && (prev.isLetterOrDigit() || next.isLetterOrDigit())) {
                    sb.append(' ')
                }
            }
            sb.append(t)
        }
        return sb.toString().trim()
    }
}
