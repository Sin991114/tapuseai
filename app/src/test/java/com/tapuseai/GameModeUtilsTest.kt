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
}
