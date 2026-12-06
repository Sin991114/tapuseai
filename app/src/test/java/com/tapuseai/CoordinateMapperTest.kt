package com.tapuseai

import com.tapuseai.perception.CoordinateMapper
import com.tapuseai.protocol.PixelRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoordinateMapperTest {

    @Test
    fun normalizesWideScreenBoundsCorrectly() {
        // Galaxy Z Android inner display ~2184 x 1968
        val rightPane = PixelRect(left = 1092, top = 0, right = 2184, bottom = 1968)
        val norm = CoordinateMapper.toNormRect(rightPane, screenWidth = 2184, screenHeight = 1968)

        assertEquals(500, norm.left)
        assertEquals(0, norm.top)
        assertEquals(1000, norm.right)
        assertEquals(1000, norm.bottom)
    }

    @Test
    fun mapsNormalizedPointBackToPixelsAndClamps() {
        val (x, y) = CoordinateMapper.toPixelPoint(750, 500, screenWidth = 2000, screenHeight = 2000)
        assertEquals(1500f, x, 0.5f)
        assertEquals(1000f, y, 0.5f)

        val (clampedX, clampedY) = CoordinateMapper.toPixelPoint(1500, -100, screenWidth = 2000, screenHeight = 2000)
        assertEquals(2000f, clampedX, 0.5f)
        assertEquals(0f, clampedY, 0.5f)
    }

    @Test
    fun splitScreenScrollStaysStrictlyInsideRightPane() {
        val rightPane = PixelRect(left = 1100, top = 100, right = 2184, bottom = 1900)
        val (start, end) = CoordinateMapper.computeSwipeSegment(rightPane, direction = "down", amount = 0.6f)

        // Swiping down the feed means finger moves upward (startY > endY), X stays inside right pane
        assertTrue(start.first > rightPane.left && start.first < rightPane.right)
        assertTrue(end.first > rightPane.left && end.first < rightPane.right)
        assertTrue(start.second > end.second)
        assertTrue(end.second > rightPane.top)
        assertTrue(start.second < rightPane.bottom)
    }
}
