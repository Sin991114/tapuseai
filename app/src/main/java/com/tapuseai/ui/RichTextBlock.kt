package com.tapuseai.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Clean native Jetpack Compose renderer for LLM Markdown output:
 * converts raw **bold**, * bullets, numbered lists, ### headings, and `code`
 * into crisp editorial typography with zero stray '*' symbols.
 */
@Composable
fun RichTextBlock(
    text: String,
    modifier: Modifier = Modifier,
    baseColor: Color = TapUseColors.TextPrimary
) {
    val lines = text.trim().lines()
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        lines.forEach { rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                Spacer(Modifier.padding(vertical = 2.dp))
                return@forEach
            }

            when {
                // Headings: #, ##, ###
                trimmed.startsWith("#") -> {
                    val headingText = trimmed.replace(Regex("^#{1,6}\\s*"), "")
                    Text(
                        text = parseInlineStyles(headingText, TapUseColors.TextPrimary),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = TapUseColors.TextPrimary,
                        lineHeight = 22.sp,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }

                // Bullet points: "* ", "- ", "• "
                Regex("^[*\\-•]\\s+.*").matches(trimmed) -> {
                    val body = trimmed.replace(Regex("^[*\\-•]\\s+"), "")
                    Row(
                        verticalAlignment = Alignment.Top,
                        modifier = Modifier.padding(start = 2.dp)
                    ) {
                        Text(
                            text = "•",
                            color = TapUseColors.Emerald,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            lineHeight = 22.sp
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = parseInlineStyles(body, baseColor),
                            style = MaterialTheme.typography.bodyMedium,
                            lineHeight = 22.sp,
                            color = baseColor
                        )
                    }
                }

                // Numbered list: "1. ", "2. "
                Regex("^\\d+[.)]\\s+.*").matches(trimmed) -> {
                    val match = Regex("^(\\d+[.)])\\s+(.*)").find(trimmed)
                    val num = match?.groupValues?.getOrNull(1) ?: ""
                    val body = match?.groupValues?.getOrNull(2) ?: trimmed
                    Row(
                        verticalAlignment = Alignment.Top,
                        modifier = Modifier.padding(start = 2.dp)
                    ) {
                        Text(
                            text = num,
                            color = TapUseColors.Emerald,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp,
                            lineHeight = 22.sp
                        )
                        Spacer(Modifier.width(7.dp))
                        Text(
                            text = parseInlineStyles(body, baseColor),
                            style = MaterialTheme.typography.bodyMedium,
                            lineHeight = 22.sp,
                            color = baseColor
                        )
                    }
                }

                // Regular paragraph
                else -> {
                    Text(
                        text = parseInlineStyles(trimmed, baseColor),
                        style = MaterialTheme.typography.bodyMedium,
                        lineHeight = 22.sp,
                        color = baseColor
                    )
                }
            }
        }
    }
}

private fun parseInlineStyles(input: String, baseColor: Color): AnnotatedString {
    // Strip stray unpaired markdown markers and style **bold**, *italic*, and `code`
    val tokenRegex = Regex("\\*\\*(.+?)\\*\\*|__(.+?)__|`([^`]+)`|(?<!\\*)\\*(?!\\s)([^*\n]+?)(?<!\\s)\\*(?!\\*)")
    return buildAnnotatedString {
        var lastIndex = 0
        for (match in tokenRegex.findAll(input)) {
            if (match.range.first > lastIndex) {
                append(input.substring(lastIndex, match.range.first).replace("**", ""))
            }
            val bold1 = match.groups[1]?.value
            val bold2 = match.groups[2]?.value
            val code = match.groups[3]?.value
            val italic = match.groups[4]?.value

            when {
                bold1 != null || bold2 != null -> {
                    val content = bold1 ?: bold2!!
                    pushStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = TapUseColors.TextPrimary))
                    append(content)
                    pop()
                }
                code != null -> {
                    pushStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            color = TapUseColors.Sky,
                            background = TapUseColors.CardElevated
                        )
                    )
                    append(" $code ")
                    pop()
                }
                italic != null -> {
                    pushStyle(SpanStyle(fontWeight = FontWeight.Medium, color = baseColor))
                    append(italic)
                    pop()
                }
            }
            lastIndex = match.range.last + 1
        }
        if (lastIndex < input.length) {
            append(input.substring(lastIndex).replace("**", ""))
        }
    }
}
