package com.tapuseai.perception

/**
 * Shared pure-Kotlin configuration & heuristics for Landscape / Pure-Vision Game Mode
 * (e.g., Honkai: Star Rail, Genshin Impact, Zenless Zone Zero, Wuthering Waves).
 */
object GameModeUtils {

    const val PORTRAIT_WIDTH = 1080
    const val PORTRAIT_HEIGHT = 2160
    const val PORTRAIT_DPI = 420

    const val LANDSCAPE_WIDTH = 1600
    const val LANDSCAPE_HEIGHT = 900
    const val LANDSCAPE_DPI = 320

    const val MAX_WAIT_MS = 30_000L
    const val MIN_WAIT_MS = 200L
    const val MIN_GAME_MAX_STEPS = 60

    val LANDSCAPE_GAME_PACKAGES: Set<String> = setOf(
        "com.HoYoverse.hkrpgoversea",
        "com.miHoYo.hkrpg",
        "com.HoYoverse.hkrpgcb",
        "com.miHoYo.GenshinImpact",
        "com.miHoYo.Yuanshen",
        "com.HoYoverse.Nap",
        "com.miHoYo.Nap",
        "com.kurogame.wutheringwaves.global",
        "com.kurogame.mingchao",
        "com.levelinfinite.sgameGlobal",
        "com.tencent.tmgp.sgame"
    )

    val GAME_APP_ALIASES: Map<String, String> = mapOf(
        "star rail" to "com.HoYoverse.hkrpgoversea",
        "honkai star rail" to "com.HoYoverse.hkrpgoversea",
        "honkai: star rail" to "com.HoYoverse.hkrpgoversea",
        "honkai:star rail" to "com.HoYoverse.hkrpgoversea",
        "hsr" to "com.HoYoverse.hkrpgoversea",
        "星铁" to "com.HoYoverse.hkrpgoversea",
        "崩铁" to "com.HoYoverse.hkrpgoversea",
        "星穹铁道" to "com.HoYoverse.hkrpgoversea",
        "崩坏星穹铁道" to "com.HoYoverse.hkrpgoversea",
        "崩坏：星穹铁道" to "com.HoYoverse.hkrpgoversea",
        "genshin" to "com.miHoYo.GenshinImpact",
        "genshin impact" to "com.miHoYo.GenshinImpact",
        "原神" to "com.miHoYo.GenshinImpact",
        "zzz" to "com.HoYoverse.Nap",
        "zenless zone zero" to "com.HoYoverse.Nap",
        "绝区零" to "com.HoYoverse.Nap",
        "wuthering waves" to "com.kurogame.wutheringwaves.global",
        "鸣潮" to "com.kurogame.wutheringwaves.global"
    )

    private val LANDSCAPE_GOAL_KEYWORDS = listOf(
        "star rail",
        "honkai",
        "hsr",
        "星铁",
        "崩铁",
        "星穹铁道",
        "hkrpgoversea",
        "genshin",
        "原神",
        "zenless",
        "绝区零",
        "wuthering waves",
        "鸣潮",
        "横屏游戏",
        "landscape game"
    )

    fun isLandscapeGoal(goal: String): Boolean {
        val lower = goal.lowercase()
        return LANDSCAPE_GOAL_KEYWORDS.any { lower.contains(it) }
    }

    fun isLandscapePackage(packageOrComponent: String?): Boolean {
        if (packageOrComponent.isNullOrBlank()) return false
        val pkg = packageOrComponent.trim().substringBefore('/')
        return pkg in LANDSCAPE_GAME_PACKAGES
    }

    fun effectiveMaxSteps(configuredMaxSteps: Int, goal: String): Int {
        return if (isLandscapeGoal(goal)) {
            maxOf(configuredMaxSteps, MIN_GAME_MAX_STEPS)
        } else {
            configuredMaxSteps
        }
    }

    fun clampWaitMs(requestedMs: Long?): Long {
        return (requestedMs ?: 1200L).coerceIn(MIN_WAIT_MS, MAX_WAIT_MS)
    }
}
