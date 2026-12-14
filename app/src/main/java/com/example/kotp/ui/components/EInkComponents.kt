package com.example.kotp.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalKotpColors

/**
 * 電子紙風格細框卡片（1.dp 銳利線框、零厚重陰影）。
 */
@Composable
fun PaperCard(
    modifier: Modifier = Modifier,
    emphasized: Boolean = false,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    content: @Composable () -> Unit
) {
    val borderColor = if (emphasized) {
        MaterialTheme.colorScheme.primary
    } else {
        LocalKotpColors.current.hairline
    }
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
        border = BorderStroke(if (emphasized) 1.5.dp else 1.dp, borderColor),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        content()
    }
}

/**
 * 等寬字體技術標籤（頁碼、模式、SHA-256 摘要等）。
 */
@Composable
fun MonoBadge(
    text: String,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceVariant,
    contentColor: Color = MaterialTheme.colorScheme.onSurface
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(containerColor)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            maxLines = 1
        )
    }
}

/**
 * 多頁接收進度膠囊列（例如 P1 ✓, P2 ○, P3 ✓）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PageProgressPills(
    totalPages: Int,
    receivedPageIndices: Set<Int>,
    modifier: Modifier = Modifier
) {
    val semantic = LocalKotpColors.current
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        for (i in 0 until totalPages) {
            val done = receivedPageIndices.contains(i)
            val bg = if (done) semantic.verifiedContainer else MaterialTheme.colorScheme.surfaceVariant
            val fg = if (done) semantic.verified else MaterialTheme.colorScheme.onSurfaceVariant
            val border = if (done) semantic.verified else LocalKotpColors.current.hairline
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(bg)
                    .border(1.dp, border, RoundedCornerShape(4.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "P${i + 1}",
                    style = MaterialTheme.typography.labelMedium,
                    color = fg
                )
                if (done) {
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(13.dp)
                    )
                }
            }
        }
    }
}

/**
 * 印刷電子紙質感 Markdown 閱讀預覽元件，支援標題、清單、引言、程式碼區塊、分隔線與行內粗體／斜體／程式碼。
 */
@Composable
fun MarkdownPreviewView(
    markdown: String,
    modifier: Modifier = Modifier
) {
    val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }
    val codeBg = MaterialTheme.colorScheme.surfaceVariant
    val hairline = LocalKotpColors.current.hairline

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        for (block in blocks) {
            when (block) {
                is MdBlock.Heading -> {
                    val style = when (block.level) {
                        1 -> MaterialTheme.typography.headlineMedium
                        2 -> MaterialTheme.typography.headlineSmall
                        else -> MaterialTheme.typography.titleLarge
                    }
                    Text(
                        text = parseInlineStyles(block.text, codeBg),
                        style = style,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(top = if (block.level == 1) 4.dp else 8.dp)
                    )
                    if (block.level == 1) {
                        HorizontalDivider(thickness = 1.dp, color = hairline)
                    }
                }
                is MdBlock.Paragraph -> {
                    Text(
                        text = parseInlineStyles(block.text, codeBg),
                        style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 26.sp),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                is MdBlock.BulletItem -> {
                    Row(modifier = Modifier.fillMaxWidth().padding(start = 6.dp)) {
                        Text(
                            text = block.marker,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp, end = 10.dp)
                        )
                        Text(
                            text = parseInlineStyles(block.text, codeBg),
                            style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 25.sp),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                is MdBlock.Quote -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                            .padding(vertical = 8.dp, horizontal = 12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .height(22.dp)
                                .background(MaterialTheme.colorScheme.primary)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = parseInlineStyles(block.text, codeBg),
                            style = MaterialTheme.typography.bodyLarge.copy(fontStyle = FontStyle.Italic),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                is MdBlock.CodeFence -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(codeBg)
                            .border(1.dp, hairline, RoundedCornerShape(6.dp))
                            .padding(12.dp)
                    ) {
                        Text(
                            text = block.code,
                            fontFamily = JetBrainsMonoFontFamily,
                            fontSize = 12.5.sp,
                            lineHeight = 19.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
                MdBlock.HorizontalRule -> {
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 6.dp),
                        thickness = 1.dp,
                        color = hairline
                    )
                }
            }
        }
    }
}

private sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock
    data class Paragraph(val text: String) : MdBlock
    data class BulletItem(val marker: String, val text: String) : MdBlock
    data class Quote(val text: String) : MdBlock
    data class CodeFence(val code: String) : MdBlock
    data object HorizontalRule : MdBlock
}

private fun parseMarkdownBlocks(markdown: String): List<MdBlock> {
    val result = mutableListOf<MdBlock>()
    val lines = markdown.replace("\r\n", "\n").split("\n")
    var i = 0
    while (i < lines.size) {
        val raw = lines[i]
        val trimmed = raw.trim()
        when {
            trimmed.isEmpty() -> i++
            trimmed.startsWith("```") -> {
                val sb = StringBuilder()
                i++
                while (i < lines.size && !lines[i].trim().startsWith("```")) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(lines[i])
                    i++
                }
                if (i < lines.size) i++
                result.add(MdBlock.CodeFence(sb.toString()))
            }
            trimmed == "---" || trimmed == "***" || trimmed == "___" -> {
                result.add(MdBlock.HorizontalRule)
                i++
            }
            trimmed.startsWith("### ") -> {
                result.add(MdBlock.Heading(3, trimmed.removePrefix("### ").trim()))
                i++
            }
            trimmed.startsWith("## ") -> {
                result.add(MdBlock.Heading(2, trimmed.removePrefix("## ").trim()))
                i++
            }
            trimmed.startsWith("# ") -> {
                result.add(MdBlock.Heading(1, trimmed.removePrefix("# ").trim()))
                i++
            }
            trimmed.startsWith("> ") -> {
                result.add(MdBlock.Quote(trimmed.removePrefix("> ").trim()))
                i++
            }
            trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                result.add(MdBlock.BulletItem("•", trimmed.substring(2).trim()))
                i++
            }
            Regex("^\\d+\\.\\s+.*").matches(trimmed) -> {
                val dotIdx = trimmed.indexOf('.')
                val marker = trimmed.substring(0, dotIdx + 1)
                val body = trimmed.substring(dotIdx + 1).trim()
                result.add(MdBlock.BulletItem(marker, body))
                i++
            }
            else -> {
                val sb = StringBuilder(trimmed)
                i++
                while (i < lines.size) {
                    val next = lines[i].trim()
                    if (next.isEmpty() || next.startsWith("#") || next.startsWith("```") ||
                        next.startsWith("> ") || next.startsWith("- ") || next.startsWith("* ") ||
                        next == "---" || Regex("^\\d+\\.\\s+.*").matches(next)
                    ) {
                        break
                    }
                    sb.append('\n').append(next)
                    i++
                }
                result.add(MdBlock.Paragraph(sb.toString()))
            }
        }
    }
    return result
}

private fun parseInlineStyles(text: String, codeBg: Color): AnnotatedString = buildAnnotatedString {
    var i = 0
    val n = text.length
    while (i < n) {
        when {
            text.startsWith("**", i) -> {
                val end = text.indexOf("**", i + 2)
                if (end > i + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        append(text.substring(i + 2, end))
                    }
                    i = end + 2
                } else {
                    append("**")
                    i += 2
                }
            }
            text[i] == '`' -> {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    withStyle(
                        SpanStyle(
                            fontFamily = JetBrainsMonoFontFamily,
                            fontSize = 13.sp,
                            background = codeBg
                        )
                    ) {
                        append(" ${text.substring(i + 1, end)} ")
                    }
                    i = end + 1
                } else {
                    append('`')
                    i++
                }
            }
            else -> {
                append(text[i])
                i++
            }
        }
    }
}
