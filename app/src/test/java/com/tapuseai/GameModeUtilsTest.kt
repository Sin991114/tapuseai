package com.tapuseai

import com.tapuseai.perception.CoordinateMapper
import com.tapuseai.perception.GameModeUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GameModeUtilsTest {

    @Test
    fun detectsStarRailAndGameGoalsInChineseAndEnglish() {
        assertTrue(GameModeUtils.isLandscapeGoal("帮我打开 star rail 完成每日任务"))
        assertTrue(GameModeUtils.isLandscapeGoal("打开星铁清一下体力"))
        assertTrue(GameModeUtils.isLandscapeGoal("打开崩坏：星穹铁道领取每日实训"))
        assertTrue(GameModeUtils.isLandscapeGoal("Launch Honkai: Star Rail daily training"))
        assertFalse(GameModeUtils.isLandscapeGoal("打开 Google News 总结今天的新闻"))
        assertFalse(GameModeUtils.isLandscapeGoal("Open Google Keep and write a note"))
    }

    @Test
    fun detectsLandscapePackagesFromComponentOrPackageName() {
        assertTrue(GameModeUtils.isLandscapePackage("com.HoYoverse.hkrpgoversea"))
        assertTrue(GameModeUtils.isLandscapePackage("com.HoYoverse.hkrpgoversea/com.mihoyo.combosdk.ComboSDKActivity"))
        assertFalse(GameModeUtils.isLandscapePackage("com.google.android.keep"))
        assertFalse(GameModeUtils.isLandscapePackage(null))
    }

    @Test
    fun boostsMaxStepsForGameTasksOnly() {
        assertEquals(60, GameModeUtils.effectiveMaxSteps(25, "星铁每日任务"))
        assertEquals(80, GameModeUtils.effectiveMaxSteps(80, "星铁每日任务"))
        assertEquals(25, GameModeUtils.effectiveMaxSteps(25, "Google News summary"))
    }

    @Test
    fun clampsWaitUpTo30Seconds() {
        assertEquals(1200L, GameModeUtils.clampWaitMs(null))
        assertEquals(200L, GameModeUtils.clampWaitMs(10L))
        assertEquals(25_000L, GameModeUtils.clampWaitMs(25_000L))
        assertEquals(30_000L, GameModeUtils.clampWaitMs(90_000L))
    }

    @Test
    fun mapsLandscape1600x900CoordinatesAccurately() {
        val (px, py) = CoordinateMapper.toPixelPoint(
            normX = 880,
            normY = 500,
            screenWidth = GameModeUtils.LANDSCAPE_WIDTH,
            screenHeight = GameModeUtils.LANDSCAPE_HEIGHT
        )
        assertEquals(1408f, px, 0.5f)
        assertEquals(450f, py, 0.5f)
    }

    @Test
    fun gameLlmDownscaleFromLandscapeCaptureFitsTwo512pxVisionTiles() {
        val (capW, capH) = GameModeUtils.computeScaledSize(
            GameModeUtils.LANDSCAPE_WIDTH,
            GameModeUtils.LANDSCAPE_HEIGHT,
            GameModeUtils.GAME_OCR_CAPTURE_LONG_EDGE
        )
        assertEquals(1280, capW)
        assertEquals(720, capH)

        val (outW, outH) = GameModeUtils.computeScaledSize(
            capW,
            capH,
            GameModeUtils.GAME_LLM_MAX_LONG_EDGE
        )
        assertEquals(GameModeUtils.GAME_LLM_MAX_LONG_EDGE, outW)
        assertEquals(511, outH)
        assertTrue("Width must fit within 2x512px vision tiles", outW <= 1024)
        assertTrue("Height must fit within 1x512px vision tile row", outH <= 512)

        // Never upscales smaller images and clamps degenerate inputs safely
        assertEquals(640 to 360, GameModeUtils.computeScaledSize(640, 360, 1280))
        assertEquals(1 to 1, GameModeUtils.computeScaledSize(0, -10, 0))
    }
}
