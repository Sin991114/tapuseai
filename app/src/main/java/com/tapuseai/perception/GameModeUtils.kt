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
    const val MIN_SMART_WAIT_MS = 3_000L
    const val DEFAULT_SMART_WAIT_MS = 60_000L
    const val MAX_SMART_WAIT_MS = 180_000L
    const val MIN_POLL_MS = 1_000L
    const val DEFAULT_POLL_MS = 2_500L
    const val MAX_POLL_MS = 10_000L
    const val MIN_GAME_MAX_STEPS = 60

    /** Capture high-sharpness frame for local 0-token ML Kit OCR */
    const val GAME_OCR_CAPTURE_LONG_EDGE = 1280
    const val GAME_OCR_CAPTURE_QUALITY = 80

    /**
     * Token-optimized 16:9 image size sent to Vision LLMs:
     * 910x511 (<= 910x512) fits inside strictly 2x1 (2) 512px vision tiles (~425 tokens vs 6 tiles ~1,105 tokens at 1280x720).
     */
    const val GAME_LLM_MAX_LONG_EDGE = 910
    const val GAME_LLM_JPEG_QUALITY = 72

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

    fun clampSmartWaitMs(requestedMs: Long?): Long {
        return (requestedMs ?: DEFAULT_SMART_WAIT_MS).coerceIn(MIN_SMART_WAIT_MS, MAX_SMART_WAIT_MS)
    }

    fun clampPollMs(requestedMs: Long?): Long {
        return (requestedMs ?: DEFAULT_POLL_MS).coerceIn(MIN_POLL_MS, MAX_POLL_MS)
    }

    /**
     * Matches the exact integer-truncating downscale math used by VirtualDisplayUserService.captureJpeg()
     * and SomRenderer (never upscales beyond 1.0x).
     */
    fun computeScaledSize(width: Int, height: Int, maxLongEdge: Int): Pair<Int, Int> {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val cap = maxLongEdge.coerceAtLeast(1)
        val scale = minOf(1f, cap.toFloat() / maxOf(w, h).toFloat())
        val outW = (w * scale).toInt().coerceAtLeast(1)
        val outH = (h * scale).toInt().coerceAtLeast(1)
        return outW to outH
    }
}
