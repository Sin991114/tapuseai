package com.tapuseai.llm

import com.tapuseai.protocol.AgentDecision
import com.tapuseai.protocol.ScreenObservation
import com.tapuseai.security.OtpRedactor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class LlmTurnRequest(
    val goal: String,
    val stepIndex: Int,
    val maxSteps: Int,
    val observation: ScreenObservation,
    val scratchpad: List<String>,
    val history: List<String>,
    val userReply: String? = null,
    val sessionContext: String? = null,
    val isGameMode: Boolean = false,
    val guardAlert: String? = null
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

internal suspend fun OkHttpClient.executeCancellable(request: Request): Response {
    val call = newCall(request)
    return suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            runCatching { call.cancel() }
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) {
                    cont.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) {
                    cont.resume(response) { _, res, _ ->
                        runCatching { res.close() }
                    }
                } else {
                    runCatching { response.close() }
                }
            }
        })
    }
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
        - In 3D Unity games (like Honkai: Star Rail), on-device offline OCR labels visible text buttons as green numbered [id] boxes (prefer tap_element). Use tap_xy(x, y) on the cyan 0..1000 coordinate ruler grid for icon-only buttons without text.
        - During game startup, loading screens, or Auto-Battle combat, ALWAYS use wait_until (0-token local polling up to 180000ms) instead of repeated wait calls.
        - When 2-5 sequential actions are predictable (e.g. claim reward -> wait 700ms -> tap empty area to dismiss popup), you may return "actions": [...] instead of "action" to execute them in ONE turn.
        - Do NOT call open_app again once the game is already visible on screen.

        MULTI-TURN SESSION & COMPLETION VERIFICATION:
        - NEVER call "finish" prematurely while parts of the user's goal remain incomplete. Visually verify on the screenshot that every requested subtask (e.g., claiming all rewards, saving the note, finishing the remaining battles) is actually done before calling "finish".
        - When SESSION_CONTINUATION_CONTEXT is provided, you are continuing an existing session after a user follow-up. Build directly on the current live screen and CURRENT_SCRATCHPAD without redoing already-completed work or restarting an app that is already open.

        SAFETY:
        - Never complete payments, delete important data, or send messages to real contacts without first pausing with {"type":"ask_user","message":"..."}.
        - In games: NEVER pull gacha/Warp, NEVER spend Stellar Jades / Oneiric Shards / Fuel / paid currency, NEVER open Store purchases, and NEVER salvage/delete relics or gear without ask_user.

        AVAILABLE ACTIONS (return strictly ONE JSON object, no markdown fences, no extra prose):
        Use "action": {...} for 1 action, OR "actions": [{...}, ...] (max 5) to batch deterministic taps/waits in one turn:
        {
          "thought": "brief reasoning",
          "scratchpad_append": "optional fact/progress note (or null)",
          "action": {
            "type": "open_app | tap_element | tap_xy | type_text | scroll | press_back | press_home | wait | wait_until | ask_user | finish",
            "app": "app name or package (for open_app)",
            "adjacent": true,
            "element_id": 12,
            "x": 500,
            "y": 500,
            "text": "text to type (for type_text)",
            "replace": false,
            "direction": "down | up | left | right (for scroll)",
            "amount": 0.62,
            "window_id": null,
            "ms": 1200,
            "any_text": ["再来一次", "退出关卡", "Challenge Again", "Exit"],
            "wait_change": false,
            "poll_ms": 3000,
            "message": "summary for finish or question for ask_user"
          }
        }
    """.trimIndent()

    /**
     * Compact, token-optimized system prompt for Landscape / 3D Unity Game Mode (~45% fewer tokens/turn).
     * Emphasizes on-device OCR tap_element accuracy, 0-token wait_until battle/loading polling, and multi-action batching.
     */
    val GAME_SYSTEM_PROMPT = """
        You are TapUseAI Game Agent operating a 1600x900 landscape Android game on an isolated hidden VirtualDisplay.
        Return strictly ONE JSON object per turn (no markdown fences, no prose). Keep "thought" concise (<= 25 words).

        PRECISION & FAST CONTROL:
        - If TARGET_WINDOWS is empty, call {"type":"open_app","app":"..."} first. Never call open_app again once the game is already visible.
        - On-device offline OCR labels visible text buttons as green numbered [id] boxes in INTERACTIVE_ELEMENTS: ALWAYS prefer {"type":"tap_element","element_id":N} when the button text is listed!
        - For icon-only buttons without text (phone menu, red-dot icons, X close buttons, reward chests), read the faint cyan 0..1000 coordinate ruler grid and use {"type":"tap_xy","x":...,"y":...}.
        - ZERO-TOKEN WAITING (CRITICAL): NEVER spam short waits during loading, shader compile, or Auto-Battle! Use "wait_until" so the phone polls locally at 0 tokens:
          * Auto-Battle: {"type":"wait_until","any_text":["再来一次","退出关卡","挑战成功","Challenge Again","Exit","Victory"],"ms":180000,"poll_ms":3000}
          * Startup / Loading: {"type":"wait_until","wait_change":true,"any_text":["点击进入","进入游戏","Start","Tap to Start"],"ms":60000,"poll_ms":2000}
        - BATCHING (SAVE TOKENS & TIME): When 2-5 sequential actions are predictable (e.g. tap Claim -> wait 700ms -> tap empty area (500,900) to dismiss reward popup -> tap Dispatch Again), return "actions": [...] (max 5) instead of "action"!
        - Track completed subtasks briefly via "scratchpad_append" so you never repeat done items. Visually verify every requested item is complete before calling "finish".

        SAFETY:
        - NEVER pull gacha/Warp, NEVER spend Stellar Jades / Oneiric Shards / Fuel / paid currency, NEVER open Store purchases, and NEVER salvage/delete relics or gear without {"type":"ask_user","message":"..."}.
        - If login credentials, captcha, or a large update download blocks progress, pause with "ask_user".

        SCHEMA (use "action" for 1 step OR "actions" for 2-5 batched steps):
        {"thought":"short plan","scratchpad_append":null,"action":{"type":"open_app|tap_element|tap_xy|scroll|press_back|wait|wait_until|ask_user|finish","app":null,"element_id":null,"x":null,"y":null,"direction":null,"amount":null,"ms":null,"any_text":null,"wait_change":false,"poll_ms":null,"message":null}}
    """.trimIndent()

    fun systemPromptFor(req: LlmTurnRequest): String {
        return if (req.isGameMode) GAME_SYSTEM_PROMPT else SYSTEM_PROMPT
    }

    fun buildUserPrompt(req: LlmTurnRequest): String {
        // Defense-in-depth hard code gate: refuse to construct any outbound LLM prompt
        // for a security-blocked (sensitive package / FLAG_SECURE) screen observation.
        val blocked = req.observation.securityBlockedReason
        if (!blocked.isNullOrBlank()) {
            throw SecurityException("Refused outbound LLM prompt on security-blocked observation: $blocked")
        }
        val nowStr = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm (EEEE)", Locale.ENGLISH))
        val sb = StringBuilder()
        sb.appendLine("USER_GOAL: ${req.goal}")
        if (!req.sessionContext.isNullOrBlank()) {
            sb.appendLine(req.sessionContext)
        }
        if (!req.isGameMode) {
            sb.appendLine("CURRENT_LOCAL_TIME: $nowStr")
        }
        sb.appendLine("STEP: ${req.stepIndex} / ${req.maxSteps}")

        if (!req.userReply.isNullOrBlank()) {
            sb.appendLine("USER_CONFIRMATION_REPLY: ${req.userReply}")
        }

        if (req.scratchpad.isNotEmpty()) {
            sb.appendLine("CURRENT_SCRATCHPAD (${req.scratchpad.size} entries):")
            req.scratchpad.forEachIndexed { idx, entry ->
                sb.appendLine("  ${idx + 1}. $entry")
            }
        } else if (!req.isGameMode) {
            sb.appendLine("CURRENT_SCRATCHPAD: (empty)")
        }

        if (req.history.isNotEmpty()) {
            val maxHist = if (req.isGameMode) 6 else 8
            sb.appendLine("RECENT_ACTIONS:")
            req.history.takeLast(maxHist).forEach { sb.appendLine("  - $it") }
        }

        if (!req.guardAlert.isNullOrBlank()) {
            sb.appendLine()
            sb.appendLine("RUNTIME_GUARD_ALERT (MANDATORY — MUST OBEY):")
            sb.appendLine(req.guardAlert)
        }

        sb.appendLine()
        sb.appendLine(req.observation.compactUiPrompt)
        sb.appendLine()
        sb.appendLine("Return ONLY valid JSON.")
        return OtpRedactor.redactText(sb.toString())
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
        val parsed = lenientJson.decodeFromString(AgentDecision.serializer(), cleaned)
        val batch = parsed.actions?.filter { it.type.isNotBlank() }.orEmpty()
        return if (batch.isNotEmpty()) {
            parsed.copy(action = batch.first(), actions = batch.take(AgentDecision.MAX_BATCH_ACTIONS))
        } else {
            parsed
        }
    }

    /**
     * Extracts text content from an OpenAI-compatible `message` object, handling both
     * standard string `content` and structured multi-part `content` arrays.
     */
    fun extractOpenAiMessageContent(message: JsonObject): String? {
        val contentEl = message["content"] ?: return null
        return when (contentEl) {
            is JsonPrimitive -> contentEl.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            is JsonArray -> contentEl.mapNotNull { part ->
                when (part) {
                    is JsonPrimitive -> part.contentOrNull
                    is JsonObject -> {
                        val type = (part["type"] as? JsonPrimitive)?.contentOrNull
                        if (type == null || type == "text" || type == "output_text") {
                            (part["text"] as? JsonPrimitive)?.contentOrNull
                                ?: ((part["text"] as? JsonObject)?.get("value") as? JsonPrimitive)?.contentOrNull
                        } else null
                    }
                    else -> null
                }
            }.joinToString("\n").trim().takeIf { it.isNotEmpty() }
            else -> null
        }
    }

    /**
     * Robustly extracts the outermost JSON object even if the model wrapped it
     * in ```json ... ``` fences or prepended brief text (even text containing braces or other code fences).
     */
    fun extractJsonObject(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) {
            extractBalancedJsonObjectOrNull(trimmed, 0)?.let { candidate ->
                if (isValidJsonObject(candidate)) return candidate
            }
        }

        // Check fenced code blocks, preferring ```json blocks over arbitrary fences.
        val fencedBlocks = extractFencedBlocks(trimmed)
        for ((lang, body) in fencedBlocks.sortedByDescending { it.first.equals("json", ignoreCase = true) }) {
            findFirstValidJsonObject(body)?.let { return it }
            if (lang.equals("json", ignoreCase = true)) {
                extractBalancedJsonObjectOrNull(body, 0)?.let { return it }
            }
        }

        findFirstValidJsonObject(trimmed)?.let { return it }

        return extractBalancedJsonObjectOrNull(trimmed, 0)
            ?: throw IllegalArgumentException("No valid JSON object found in model output: ${raw.take(200)}")
    }

    private fun extractFencedBlocks(text: String): List<Pair<String, String>> {
        val blocks = mutableListOf<Pair<String, String>>()
        var searchFrom = 0
        while (searchFrom < text.length) {
            val openIdx = text.indexOf("```", searchFrom)
            if (openIdx < 0) break
            val nlIdx = text.indexOf('\n', openIdx + 3)
            val lang: String
            val bodyStart: Int
            if (nlIdx >= 0) {
                lang = text.substring(openIdx + 3, nlIdx).trim()
                bodyStart = nlIdx + 1
            } else {
                val rest = text.substring(openIdx + 3)
                lang = if (rest.startsWith("json", ignoreCase = true)) "json" else ""
                bodyStart = openIdx + 3 + lang.length
            }
            val closeIdx = text.indexOf("```", bodyStart)
            val bodyEnd = if (closeIdx >= 0) closeIdx else text.length
            blocks.add(lang to text.substring(bodyStart, bodyEnd))
            searchFrom = if (closeIdx >= 0) closeIdx + 3 else text.length
        }
        return blocks
    }

    private const val MAX_JSON_CANDIDATE_STARTS = 64

    private fun findFirstValidJsonObject(text: String): String? {
        var idx = text.indexOf('{')
        var attempts = 0
        while (idx >= 0 && idx < text.length && attempts < MAX_JSON_CANDIDATE_STARTS) {
            attempts++
            val candidate = extractBalancedJsonObjectOrNull(text, idx)
            if (candidate != null && isValidJsonObject(candidate)) {
                return candidate
            }
            idx = text.indexOf('{', idx + 1)
        }
        return null
    }

    private fun isValidJsonObject(candidate: String): Boolean {
        return runCatching {
            lenientJson.parseToJsonElement(candidate) is JsonObject
        }.getOrDefault(false)
    }

    private fun extractBalancedJsonObjectOrNull(text: String, fromIndex: Int = 0): String? {
        val start = text.indexOf('{', fromIndex)
        if (start < 0) return null

        var depth = 0
        var inString = false
        var escape = false
        for (i in start until text.length) {
            val c = text[i]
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
                        return text.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }
}
