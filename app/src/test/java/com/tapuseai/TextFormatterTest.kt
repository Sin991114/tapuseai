package com.tapuseai

import com.tapuseai.util.TextFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextFormatterTest {

    @Test
    fun stripsRawMarkdownForPlainTextNotes() {
        val raw = """
            ### 今日新闻摘要
            * **新柔地铁 RTS Link**：边检将实施机场级安检。
            - **AI 芯片**：`NVIDIA` 公布新一代架构。
            1. **新加坡本地**：*地铁东海岸线* 进展更新。
        """.trimIndent()

        val cleaned = TextFormatter.markdownToCleanPlainText(raw)
        assertFalse("Should contain no double asterisks", cleaned.contains("**"))
        assertFalse("Should contain no raw heading hashes", cleaned.contains("###"))
        assertFalse("Should contain no raw backticks", cleaned.contains("`"))
        assertTrue("Bullets converted cleanly to •", cleaned.contains("• 新柔地铁 RTS Link：边检将实施机场级安检。"))
        assertTrue("Hyphen bullet converted cleanly to •", cleaned.contains("• AI 芯片：NVIDIA 公布新一代架构。"))
        assertTrue("Numbered item preserved cleanly", cleaned.contains("1. 新加坡本地：地铁东海岸线 进展更新。"))
    }

    @Test
    fun identifiesPlainTextNoteApps() {
        assertTrue(TextFormatter.shouldCleanMarkdownForPackage("com.google.android.keep"))
        assertTrue(TextFormatter.shouldCleanMarkdownForPackage("com.samsung.android.app.notes"))
        assertFalse(TextFormatter.shouldCleanMarkdownForPackage("com.android.chrome"))
    }
}
