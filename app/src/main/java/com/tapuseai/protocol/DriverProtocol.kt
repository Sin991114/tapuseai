package com.tapuseai.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * Shared protocol between the Android native driver and any AgentBrain:
 * - Phase 1: OnDeviceBrain (direct Gemini / Claude / OpenRouter API)
 * - Phase 2: RemoteMacBrain (outbound WebSocket / Tailscale from Mac orchestrating 1..N phones)
 */

@Serializable
data class PixelRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val isEmpty: Boolean get() = width <= 0 || height <= 0
}

@Serializable
data class NormRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

@Serializable
data class WindowSnapshot(
    val windowId: Int,
    val packageName: String,
    val title: String = "",
    val boundsPx: PixelRect,
    val boundsNorm: NormRect,
    val isFocused: Boolean = false
)

@Serializable
data class UiElement(
    val id: Int,
    val windowId: Int,
    val packageName: String,
    val role: String,
    val text: String = "",
    val contentDesc: String = "",
    val hintText: String = "",
    val resourceId: String = "",
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val isAd: Boolean = false,
    val boundsPx: PixelRect,
    val boundsNorm: NormRect
)

@Serializable
data class TextSnippet(
    val windowId: Int,
    val packageName: String,
    val text: String,
    val isAd: Boolean = false,
    val boundsNorm: NormRect
)

/**
 * Compact 32x18 luminance fingerprint wrapper with structural value equality for [ScreenObservation].
 */
class LumaFingerprint(val cells: IntArray) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LumaFingerprint) return false
        return cells.contentEquals(other.cells)
    }

    override fun hashCode(): Int = cells.contentHashCode()
}

@Serializable
data class ScreenObservation(
    val timestampMs: Long,
    val screenWidthPx: Int,
    val screenHeightPx: Int,
    val isWideScreen: Boolean,
    val isSplitScreen: Boolean,
    val targetWindows: List<WindowSnapshot>,
    val elements: List<UiElement>,
    val textSnippets: List<TextSnippet>,
    val compactUiPrompt: String,
    val somImageBase64: String? = null,
    val securityBlockedReason: String? = null,
    @Transient val frameLumaFingerprint: LumaFingerprint? = null
)

@Serializable
data class AgentAction(
    val type: String,
    @SerialName("element_id") val elementId: Int? = null,
    val x: Int? = null,
    val y: Int? = null,
    val text: String? = null,
    val replace: Boolean = false,
    val direction: String? = null, // "down" | "up" | "left" | "right"
    val amount: Float? = null,     // 0.2 .. 0.85
    val app: String? = null,
    val adjacent: Boolean? = null,
    @SerialName("window_id") val windowId: Int? = null,
    val ms: Long? = null,
    val message: String? = null,
    @SerialName("any_text") val anyText: List<String>? = null,
    @SerialName("wait_change") val waitChange: Boolean = false,
    @SerialName("poll_ms") val pollMs: Long? = null
)

@Serializable
data class AgentDecision(
    val thought: String = "",
    @SerialName("scratchpad_append") val scratchpadAppend: String? = null,
    val action: AgentAction = AgentAction(type = "wait", ms = 1000),
    val actions: List<AgentAction>? = null
) {
    /**
     * Resolves an optional multi-action batch (up to [MAX_BATCH_ACTIONS]) or falls back to single [action].
     */
    fun resolvedActions(): List<AgentAction> {
        val batch = actions?.filter { it.type.isNotBlank() }.orEmpty()
        return if (batch.isNotEmpty()) batch.take(MAX_BATCH_ACTIONS) else listOf(action)
    }

    companion object {
        const val MAX_BATCH_ACTIONS = 5
    }
}

@Serializable
data class ActionResult(
    val success: Boolean,
    val message: String
)

/**
 * Envelope reserved for Phase 2 (Mac Central Brain over WebSocket).
 */
@Serializable
data class RemoteRpcEnvelope(
    val deviceId: String,
    val requestId: String,
    val method: String, // "observe" | "act" | "ping"
    val action: AgentAction? = null,
    val observation: ScreenObservation? = null,
    val result: ActionResult? = null
)
