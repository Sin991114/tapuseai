package com.tapuseai.telegram

import com.tapuseai.wake.DeepLinkRouter

/**
 * Pure-Kotlin command & allowlist parser for the Telegram remote dispatch gateway.
 * Ensures strict chat_id allowlist enforcement and clean routing of text & voice commands.
 */
object TelegramCommandParser {

    sealed class Command {
        data object Help : Command()
        data object WhoAmI : Command()
        data object Status : Command()
        data object Stop : Command()
        data class Confirm(val reply: String?) : Command()
        data class RunGoal(val goal: String, val continueSession: Boolean = false) : Command()
        data class Invalid(val message: String) : Command()
        data object Unauthorized : Command()
    }

    /**
     * Parses a comma/space/newline-separated string of numeric Telegram chat IDs.
     */
    fun parseAllowedChatIds(raw: String?): Set<Long> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw.split(',', ';', ' ', '\n', '\t')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { it.toLongOrNull() }
            .toSet()
    }

    fun isAuthorized(chatId: Long, allowedChatIds: Set<Long>): Boolean {
        return allowedChatIds.isNotEmpty() && chatId in allowedChatIds
    }

    fun parseTextMessage(
        chatId: Long,
        rawText: String,
        allowedChatIds: Set<Long>
    ): Command {
        val text = rawText.trim()
        if (text.isEmpty()) return Command.Invalid("Empty message")

        // Normalize /cmd@MyBotName -> /cmd
        val firstToken = text.substringBefore(' ').substringBefore('@').lowercase()
        val remainder = text.substringAfter(' ', missingDelimiterValue = "").trim()

        // /id and /whoami are always safe bootstrap helpers so the owner can learn their numeric chat_id
        if (firstToken == "/id" || firstToken == "/whoami") {
            return Command.WhoAmI
        }

        if (!isAuthorized(chatId, allowedChatIds)) {
            return Command.Unauthorized
        }

        return when (firstToken) {
            "/start", "/help" -> Command.Help
            "/status" -> Command.Status
            "/stop", "/cancel" -> Command.Stop
            "/yes", "/approve" -> Command.Confirm(reply = "Yes, proceed.")
            "/no", "/reject" -> Command.Confirm(reply = null)
            "/confirm", "/reply" -> {
                if (remainder.isEmpty()) {
                    Command.Invalid("Usage: /confirm <your reply> (or /yes / /no)")
                } else {
                    Command.Confirm(reply = remainder)
                }
            }
            "/continue", "/c" -> {
                if (remainder.isEmpty()) {
                    Command.Invalid("Usage: /continue <follow-up instruction>")
                } else {
                    Command.RunGoal(goal = remainder, continueSession = true)
                }
            }
            "/preset", "/p" -> {
                val spec = DeepLinkRouter.resolvePreset(remainder)
                if (spec == null) {
                    Command.Invalid(
                        "Unknown preset '${remainder.ifEmpty { "(empty)" }}'. Available: ${DeepLinkRouter.availablePresetIds().joinToString(", ")}"
                    )
                } else {
                    Command.RunGoal(goal = spec.prompt, continueSession = false)
                }
            }
            "/run" -> {
                if (remainder.isEmpty()) {
                    Command.Invalid("Usage: /run <task instruction>")
                } else {
                    Command.RunGoal(goal = remainder, continueSession = false)
                }
            }
            else -> {
                if (firstToken.startsWith("/")) {
                    Command.Invalid("Unknown command '$firstToken'. Send /help for available commands.")
                } else {
                    Command.RunGoal(goal = text, continueSession = false)
                }
            }
        }
    }

    fun helpText(): String = buildString {
        appendLine("TapUseAI Remote Gateway (Lock-Screen Ready)")
        appendLine("• Send any text or voice message -> runs in Stealth background")
        appendLine("• /continue <msg> -> follow up on active/parked screen")
        appendLine("• /preset <news|headlines|web_news|star_rail> -> run preset")
        appendLine("• /status -> current status & step count")
        appendLine("• /stop -> stop active task")
        appendLine("• /yes | /no | /confirm <text> -> answer ask_user prompt")
        append("• /id -> show your chat_id")
    }
}
