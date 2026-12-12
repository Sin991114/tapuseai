package com.tapuseai.wake

import com.tapuseai.data.VoiceLanguage
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin Deep Link router for zero-battery wake triggers:
 * - `tapuseai://voice` (optional `?autosubmit=true|false&lang=zh|en|auto&continue=true|false`)
 *   -> Opens QuickAsk hands-free, launches speech recognition immediately, and auto-executes in background.
 * - `tapuseai://run?preset=<id>` or `tapuseai://run?goal=<encoded_prompt>`
 *   -> Resolves preset or custom goal and launches background execution directly (ideal for Bixby Routines / Good Lock Back-Tap).
 * - `tapuseai://ask?text=<optional_prefill>`
 *   -> Opens QuickAsk overlay with optional prefilled text without auto-submitting.
 */
object DeepLinkRouter {

    const val SCHEME = "tapuseai"

    data class PresetSpec(
        val id: String,
        val aliases: Set<String>,
        val label: String,
        val prompt: String
    )

    val PRESETS: List<PresetSpec> = listOf(
        PresetSpec(
            id = "news",
            aliases = setOf("news", "daily_news", "news_keep", "digest"),
            label = "Daily News -> Keep",
            prompt = "打开 Google News，浏览今天的重点新闻（跳过广告和推广内容），整理 5 到 8 条核心中文要点摘要，然后打开 Google Keep 新建一条笔记，以今天的日期和「今日新闻摘要」为标题，把完整摘要写入正文并保存。"
        ),
        PresetSpec(
            id = "headlines",
            aliases = setOf("headlines", "tech_news", "world_news", "news_en"),
            label = "Top Tech & World Headlines",
            prompt = "Open Google News, check today's top technology and world headlines (skip ads), summarize the top 5 stories clearly, and save them into a new Google Keep note."
        ),
        PresetSpec(
            id = "web_news",
            aliases = setOf("web_news", "samsung_notes", "chrome_news"),
            label = "Web News -> Samsung Notes",
            prompt = "打开 Chrome 浏览器，访问 news.google.com 浏览今天的重点新闻（跳过广告），整理 5 条核心中文要点摘要存入工作记忆，然后打开 Samsung Notes 新建一条笔记把摘要写进去保存。"
        ),
        PresetSpec(
            id = "star_rail",
            aliases = setOf("star_rail", "hsr", "star_rail_daily", "崩铁", "星铁"),
            label = "Star Rail Daily (500/500)",
            prompt = "打开崩坏：星穹铁道（Honkai: Star Rail），在后台横屏 OCR 极速模式下完成每日实训 500/500 活跃度任务：\n1. 启动并进入列车（加载时用 wait_until(wait_change=true) 0-Token 本地等待，点「点击进入」/ Start，领取月卡并关闭登录弹窗或公告）。如遇登录密码/验证码或大版本更新下载，用 ask_user 暂停询问。\n2. 点左上角手机菜单 -> 委托（Assignments）-> 一键领取（Claim All）-> 再次派遣（Dispatch Again），可用 actions 批量连点并关闭奖励弹窗返回主界面。\n3. 点右上角星际和平指南 -> 生存索引 -> 拟造花萼（金）-> 传送，选择 6 波（6 Waves）-> 开始挑战。\n4. 进入战斗后确认右上角自动战斗和二倍速已开启，立刻使用 wait_until(any_text=[\"再来一次\",\"退出关卡\",\"挑战成功\",\"Challenge Again\",\"Exit\"], ms=180000, poll_ms=3000) 0-Token 本地等待战斗结束；体力充足且活跃度未满 500 时点再来一次，直到消耗至少 120 点开拓力。\n5. 打开星际和平指南 -> 每日实训，领取所有活跃度点数和顶部 5 个星琼宝箱奖励。\n6. 严禁抽卡/跃迁、严禁消耗星琼/燃料/充值、严禁分解遗器。完成后返回简明中文总结（今日完成项、剩余开拓力、已领取奖励）。"
        )
    )

    sealed class Route {
        data class Voice(
            val autoSubmit: Boolean = true,
            val languageOverride: VoiceLanguage? = null,
            val continueParkedSession: Boolean = false
        ) : Route()

        data class Run(
            val goal: String,
            val presetId: String? = null,
            val autoSubmit: Boolean = true,
            val continueParkedSession: Boolean = false
        ) : Route()

        data class Ask(
            val prefillText: String = ""
        ) : Route()

        data class Invalid(
            val reason: String
        ) : Route()
    }

    fun resolvePreset(key: String?): PresetSpec? {
        val norm = key?.trim()?.lowercase()?.replace('-', '_').orEmpty()
        if (norm.isEmpty()) return null
        return PRESETS.firstOrNull { norm == it.id || norm in it.aliases }
    }

    fun availablePresetIds(): List<String> = PRESETS.map { it.id }

    /**
     * Parses a raw URI string (`tapuseai://...`) into a typed [Route].
     * Returns null if the URI is null, empty, or does not use the `tapuseai` scheme.
     *
     * Security policy:
     * - Built-in safe presets (`tapuseai://run?preset=...`) support hands-free auto-submit.
     * - Arbitrary external `goal=` prompts NEVER auto-submit silently (always prefill QuickAsk
     *   for 1-tap human review so BROWSABLE web links cannot silently trigger arbitrary actions).
     */
    fun parse(uriString: String?): Route? {
        val raw = uriString?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val schemeSep = raw.indexOf("://")
        if (schemeSep <= 0) return null
        val scheme = raw.substring(0, schemeSep)
        if (!SCHEME.equals(scheme, ignoreCase = true)) return null

        val afterScheme = raw.substring(schemeSep + 3)
        val withoutFragment = afterScheme.substringBefore('#')
        val authorityAndPath = withoutFragment.substringBefore('?')
        val rawQuery = withoutFragment.substringAfter('?', missingDelimiterValue = "")
        val host = authorityAndPath.substringBefore('/').trim().lowercase()
        val queryParams = parseQueryParams(rawQuery.ifEmpty { null })

        return when (host) {
            "voice" -> {
                val autoSubmit = parseBool(queryParams["autosubmit"] ?: queryParams["auto"], default = true)
                val continueParked = parseBool(queryParams["continue"], default = false)
                val lang = parseLanguage(queryParams["lang"])
                Route.Voice(
                    autoSubmit = autoSubmit,
                    languageOverride = lang,
                    continueParkedSession = continueParked
                )
            }

            "run" -> {
                val autoSubmit = parseBool(queryParams["autosubmit"] ?: queryParams["auto"], default = true)
                val continueParked = parseBool(queryParams["continue"], default = false)
                val presetKey = queryParams["preset"]?.trim()
                val rawGoal = (queryParams["goal"] ?: queryParams["prompt"] ?: queryParams["text"])?.trim()

                if (!presetKey.isNullOrEmpty()) {
                    val preset = resolvePreset(presetKey)
                        ?: return Route.Invalid(
                            "Unknown preset '$presetKey'. Available presets: ${availablePresetIds().joinToString(", ")}"
                        )
                    Route.Run(
                        goal = preset.prompt,
                        presetId = preset.id,
                        autoSubmit = autoSubmit,
                        continueParkedSession = continueParked
                    )
                } else if (!rawGoal.isNullOrEmpty()) {
                    // Never allow untrusted BROWSABLE deep links to silently execute arbitrary goals
                    Route.Run(
                        goal = rawGoal,
                        presetId = null,
                        autoSubmit = false,
                        continueParkedSession = continueParked
                    )
                } else {
                    Route.Invalid("tapuseai://run requires ?preset=<id> or ?goal=<prompt>")
                }
            }

            "ask", "" -> {
                val prefill = (queryParams["text"] ?: queryParams["goal"] ?: queryParams["prompt"]).orEmpty().trim()
                Route.Ask(prefillText = prefill)
            }

            else -> Route.Invalid("Unsupported deep link host: '$host' (expected voice, run, or ask)")
        }
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isBlank()) continue
            val eq = pair.indexOf('=')
            val key = if (eq >= 0) pair.substring(0, eq) else pair
            val value = if (eq >= 0) pair.substring(eq + 1) else ""
            val decodedKey = urlDecode(key).trim().lowercase()
            if (decodedKey.isNotEmpty()) {
                out[decodedKey] = urlDecode(value)
            }
        }
        return out
    }

    private fun urlDecode(s: String): String {
        return runCatching {
            URLDecoder.decode(s, StandardCharsets.UTF_8.name())
        }.getOrDefault(s)
    }

    private fun parseBool(raw: String?, default: Boolean): Boolean {
        return when (raw?.trim()?.lowercase()) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> default
        }
    }

    private fun parseLanguage(raw: String?): VoiceLanguage? {
        return when (raw?.trim()?.lowercase()) {
            "zh", "zh-cn", "zh_en", "cn" -> VoiceLanguage.ZH_EN
            "en", "en-sg", "en-us", "en_zh" -> VoiceLanguage.EN_ZH
            "auto", "system" -> VoiceLanguage.SYSTEM
            else -> null
        }
    }
}
