package com.tapuseai.llm

import com.tapuseai.protocol.AgentDecision
import com.tapuseai.protocol.ScreenObservation
import kotlinx.serialization.json.Json
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class LlmTurnRequest(
    val goal: String,
    val stepIndex: Int,
    val maxSteps: Int,
    val observation: ScreenObservation,
    val scratchpad: List<String>,
    val history: List<String>,
    val userReply: String? = null,
    val sessionContext: String? = null
)

data class LlmTurnResult(
    val decision: AgentDecision,
    val rawResponseText: String,
    val promptTokens: Int = 0,
    val outputTokens: Int = 0
)

interface LlmProvider {
    val name: String
    suspend fun nextDecision(request: LlmTurnRequest): LlmTurnResult
}

object AgentPrompts {

    val SYSTEM_PROMPT = """
        You are TapUseAI, an autonomous Android AI agent running natively on any Android 11+ device (phones, foldables, and tablets).
        You observe the phone's target app window(s) via a Set-of-Mark (SoM) annotated screenshot and a structured UI tree, then output ONE exact JSON decision per step.

        WIDE-SCREEN & MULTI-WINDOW RULES:
        - TapUseAI's own control console (com.tapuseai) is automatically excluded from TARGET_WINDOWS and SoM boxes. Never try to interact with TapUseAI itself.
        - If TARGET_WINDOWS is empty, call {"type":"open_app","app":"..."} first.
        - Coordinates are normalized 0..1000 across the full display. Prefer tap_element with SoM [id] whenever a matching interactive element exists; use tap_xy only as a fallback for unlabeled visual elements.

        WORKING MEMORY (SCRATCHPAD) & AD FILTERING:
        - Items tagged [AD] or labeled Sponsored / Ad / Promoted / 广告 are advertisements — NEVER click them and NEVER include them in summaries.
        - When browsing feeds (like Google News), use "scratchpad_append" to save newly spotted clean headlines/summaries IN THE SAME TURN as a "scroll" action! This saves steps and ensures you remember earlier items before switching to Google Keep or another app.
        - Do not re-add items already present in CURRENT_SCRATCHPAD.

        WRITING NOTES & CLEAN FORMATTING (CRITICAL):
        - Use CURRENT_LOCAL_TIME provided in the prompt whenever you need today's date or time — NEVER open Clock or Calendar just to check the date.
        - Never repeat the same open_app or failed tap in a loop; if an action didn't change the screen, try a different button or tap_xy.
        - NEVER use raw Markdown asterisks (* or **) or ### headings when writing text into plain-text Android apps (Google Keep, Samsung Notes, WhatsApp, SMS), or in scratchpad / finish messages. Use clean human-readable typography instead: numbered items (1. 标题：一句话精炼要点) or clean bullets (• 要点), separated by blank lines.
        - When saving summaries to Google Keep: open "Google Keep", tap the "+" / "New text note" button, type a clean title into the Title field, then type the full compiled clean plain-text summary (from CURRENT_SCRATCHPAD) into the Note body field in ONE type_text call. Once written, tap Navigate up / Back so Keep saves and syncs, then call "finish".

        PURE-VISION / GAME MODE RULES:
        - In 3D Unity games (like Honkai: Star Rail) where INTERACTIVE_ELEMENTS is empty, a cyan 0..1000 coordinate ruler grid is overlaid on the screenshot (X labels 100..900 along the top edge, Y labels 100..900 along the left edge, plus 50-unit edge tick marks). Read the grid carefully and use tap_xy(x, y) on the visual center of buttons/icons.
        - During game startup, resource downloads, loading screens, or Auto-Battle combat, use long waits like {"type":"wait","ms":15000} or {"type":"wait","ms":25000} (up to 30000ms) instead of spamming taps.
        - If a tap_xy had no visible effect on the next frame, slightly adjust (x, y) or dismiss an active popup/dialog (such as monthly pass, announcements, or reward popups) by tapping the empty area or X button.
        - Do NOT call open_app again once the game is already visible on screen.

        MULTI-TURN SESSION & COMPLETION VERIFICATION:
        - NEVER call "finish" prematurely while parts of the user's goal remain incomplete. Visually verify on the screenshot that every requested subtask (e.g., claiming all rewards, saving the note, finishing the remaining battles) is actually done before calling "finish".
        - When SESSION_CONTINUATION_CONTEXT is provided, you are continuing an existing session after a user follow-up. Build directly on the current live screen and CURRENT_SCRATCHPAD without redoing already-completed work or restarting an app that is already open.

        SAFETY:
        - Never complete payments, delete important data, or send messages to real contacts without first pausing with {"type":"ask_user","message":"..."}.
        - In games: NEVER pull gacha/Warp, NEVER spend Stellar Jades / Oneiric Shards / Fuel / paid currency, NEVER open Store purchases, and NEVER salvage/delete relics or gear without ask_user.

        AVAILABLE ACTIONS (return strictly ONE JSON object matching this exact schema, no markdown fences, no extra prose):
        {
          "thought": "brief reasoning about what you see and what to do next",
          "scratchpad_append": "optional string of newly collected facts/news items to remember (or null)",
          "action": {
            "type": "open_app | tap_element | tap_xy | type_text | scroll | press_back | press_home | wait | ask_user | finish",
            "app": "app name or package (for open_app)",
            "adjacent": true,
            "element_id": 12,
            "x": 500,
            "y": 500,
            "text": "text to type (for type_text)",
            "replace": false,
            "direction": "down | up | left | right (for scroll; 'down' scrolls further down the feed)",
            "amount": 0.62,
            "window_id": null,
            "ms": 1200,
            "message": "summary for finish or question for ask_user"
          }
        }
    """.trimIndent()

    fun buildUserPrompt(req: LlmTurnRequest): String {
        val nowStr = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm (EEEE)", Locale.ENGLISH))
        val sb = StringBuilder()
        sb.appendLine("USER_GOAL: ${req.goal}")
        if (!req.sessionContext.isNullOrBlank()) {
            sb.appendLine(req.sessionContext)
        }
        sb.appendLine("CURRENT_LOCAL_TIME: $nowStr")
        sb.appendLine("STEP: ${req.stepIndex} / ${req.maxSteps}")

        if (!req.userReply.isNullOrBlank()) {
            sb.appendLine("USER_CONFIRMATION_REPLY: ${req.userReply}")
        }

        if (req.scratchpad.isNotEmpty()) {
            sb.appendLine("CURRENT_SCRATCHPAD (${req.scratchpad.size} entries):")
            req.scratchpad.forEachIndexed { idx, entry ->
                sb.appendLine("  ${idx + 1}. $entry")
            }
        } else {
            sb.appendLine("CURRENT_SCRATCHPAD: (empty)")
        }

        if (req.history.isNotEmpty()) {
            sb.appendLine("RECENT_ACTIONS:")
            req.history.takeLast(8).forEach { sb.appendLine("  - $it") }
        }

        sb.appendLine()
        sb.appendLine(req.observation.compactUiPrompt)
        sb.appendLine()
        sb.appendLine("Return ONLY the valid JSON object for your next step.")
        return sb.toString()
    }
}

object LlmResponseParser {

    val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    fun parseDecision(rawText: String): AgentDecision {
        val cleaned = extractJsonObject(rawText)
        return lenientJson.decodeFromString(AgentDecision.serializer(), cleaned)
    }

    /**
     * Robustly extracts the outermost JSON object even if the model wrapped it
     * in ```json ... ``` fences or prepended brief text.
     */
    fun extractJsonObject(raw: String): String {
        val trimmed = raw.trim()
        // Strip markdown code fences if present
        val unfenced = trimmed
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val start = unfenced.indexOf('{')
        if (start < 0) throw IllegalArgumentException("No JSON object found in model output: ${raw.take(200)}")

        var depth = 0
        var inString = false
        var escape = false
        for (i in start until unfenced.length) {
            val c = unfenced[i]
            if (escape) {
                escape = false
                continue
            }
            if (c == '\\' && inString) {
                escape = true
                continue
            }
            if (c == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (c == '{') depth++
                else if (c == '}') {
                    depth--
                    if (depth == 0) {
                        return unfenced.substring(start, i + 1)
                    }
                }
            }
        }
        throw IllegalArgumentException("Unclosed JSON object in model output: ${raw.take(200)}")
    }
}
