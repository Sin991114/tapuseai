package com.tapuseai.util

/**
 * Cleans stray raw Markdown syntax (**, *, ###) when writing into plain-text
 * mobile apps like Google Keep, Samsung Notes, or messaging inputs.
 */
object TextFormatter {

    private val PLAIN_TEXT_PACKAGES = setOf(
        "com.google.android.keep",
        "com.samsung.android.app.notes",
        "com.whatsapp",
        "com.google.android.apps.messaging"
    )

    fun shouldCleanMarkdownForPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName in PLAIN_TEXT_PACKAGES
    }

    fun markdownToCleanPlainText(raw: String): String {
        return raw.lines().joinToString("\n") { line ->
            var s = line.trimEnd()
            // Convert Markdown headings "### Title" -> "【Title】" or clean title
            s = s.replace(Regex("^\\s*#{1,6}\\s+"), "")
            // Convert leading "* item" or "- item" bullets to clean "• item"
            s = s.replace(Regex("^(\\s*)[*\\-]\\s+"), "$1• ")
            // Strip bold/italic wrappers (**text**, __text__, *text*) while preserving content
            s = s.replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
            s = s.replace(Regex("__(.+?)__"), "$1")
            s = s.replace(Regex("(?<!\\*)\\*(?!\\s)([^*\n]+?)(?<!\\s)\\*(?!\\*)"), "$1")
            // Strip inline backticks
            s = s.replace(Regex("`([^`]+)`"), "$1")
            s
        }.replace(Regex("\n{3,}"), "\n\n").trim()
    }
}
