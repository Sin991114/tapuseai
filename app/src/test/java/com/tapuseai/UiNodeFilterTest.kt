package com.tapuseai

import com.tapuseai.perception.UiNodeFilter
import com.tapuseai.protocol.PixelRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiNodeFilterTest {

    @Test
    fun excludesTapUseAIConsoleAndFlagsGoogleNewsAds() {
        val nodes = listOf(
            // Own console button -> MUST be excluded
            UiNodeFilter.RawNode(
                windowId = 1,
                packageName = "com.tapuseai",
                className = "android.widget.Button",
                text = "Emergency Stop",
                contentDesc = "",
                hintText = "",
                resourceId = "",
                clickable = true,
                editable = false,
                scrollable = false,
                visibleToUser = true,
                boundsPx = PixelRect(50, 100, 400, 220)
            ),
            // Real Google News headline
            UiNodeFilter.RawNode(
                windowId = 2,
                packageName = "com.google.android.apps.magazines",
                className = "android.widget.TextView",
                text = "Singapore announces new AI research campus in 2026",
                contentDesc = "",
                hintText = "",
                resourceId = "headline",
                clickable = true,
                editable = false,
                scrollable = false,
                visibleToUser = true,
                boundsPx = PixelRect(1150, 200, 2100, 340)
            ),
            // Sponsored ad badge inside Google News
            UiNodeFilter.RawNode(
                windowId = 2,
                packageName = "com.google.android.apps.magazines",
                className = "android.widget.TextView",
                text = "Sponsored",
                contentDesc = "",
                hintText = "",
                resourceId = "ad_badge",
                clickable = true,
                editable = false,
                scrollable = false,
                visibleToUser = true,
                boundsPx = PixelRect(1150, 400, 1400, 460)
            )
        )

        val result = UiNodeFilter.filterNodes(nodes, screenWidth = 2184, screenHeight = 1968)

        assertEquals(2, result.elements.size)
        assertTrue(result.elements.none { it.packageName == "com.tapuseai" })

        val news = result.elements.first { it.text.contains("Singapore") }
        assertFalse(news.isAd)

        val ad = result.elements.first { it.text == "Sponsored" }
        assertTrue(ad.isAd)
    }

    @Test
    fun detectsChineseAndEnglishAdMarkers() {
        assertTrue(UiNodeFilter.containsAdMarker("Sponsored", ""))
        assertTrue(UiNodeFilter.containsAdMarker("广告", ""))
        assertTrue(UiNodeFilter.containsAdMarker("Ad · Shopee", ""))
        assertFalse(UiNodeFilter.containsAdMarker("Advances in AI hardware", ""))
    }
}
