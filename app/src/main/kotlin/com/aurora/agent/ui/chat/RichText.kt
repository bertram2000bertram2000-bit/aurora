package com.aurora.agent.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.aurora.agent.ui.theme.Aurora

// ------------------------------------------------------------------ parsing

private sealed interface Md {
    data class Para(val text: AnnotatedString) : Md
    data class Heading(val level: Int, val text: AnnotatedString) : Md
    data class Bullet(val marker: String, val text: AnnotatedString) : Md
    data class Code(val lang: String, val code: String) : Md
}

private val NUMBERED = Regex("^(\\d+)[.)]\\s+(.*)$")

private fun parseMarkdown(src: String): List<Md> {
    val out = mutableListOf<Md>()
    val lines = src.split("\n")
    val para = StringBuilder()

    fun flush() {
        if (para.isNotBlank()) out += Md.Para(inlineFormat(para.toString().trimEnd()))
        para.clear()
    }

    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trimStart()
        when {
            trimmed.startsWith("```") -> {
                flush()
                val lang = trimmed.removePrefix("```").trim()
                val code = StringBuilder()
                i++
                while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                    if (code.isNotEmpty()) code.append('\n')
                    code.append(lines[i])
                    i++
                }
                out += Md.Code(lang, code.toString())
                // i now points at the closing fence (or past the end while streaming)
            }
            trimmed.startsWith("#") && trimmed.dropWhile { it == '#' }.startsWith(" ") -> {
                flush()
                val level = trimmed.takeWhile { it == '#' }.length.coerceIn(1, 3)
                out += Md.Heading(level, inlineFormat(trimmed.dropWhile { it == '#' }.trim()))
            }
            trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                flush()
                out += Md.Bullet("•", inlineFormat(trimmed.drop(2)))
            }
            NUMBERED.matches(trimmed) -> {
                flush()
                val m = NUMBERED.find(trimmed)!!
                out += Md.Bullet(m.groupValues[1] + ".", inlineFormat(m.groupValues[2]))
            }
            line.isBlank() -> flush()
            else -> {
                if (para.isNotEmpty()) para.append('\n')
                para.append(line)
            }
        }
        i++
    }
    flush()
    return out
}

/** Inline formatting: **bold** and `code`. Unterminated markers (mid-stream) stay literal. */
private fun inlineFormat(s: String): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < s.length) {
        when {
            s.startsWith("**", i) -> {
                val end = s.indexOf("**", i + 2)
                if (end > i + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = Aurora.Ink)) { append(s.substring(i + 2, end)) }
                    i = end + 2
                } else {
                    append(s[i]); i++
                }
            }
            s[i] == '`' -> {
                val end = s.indexOf('`', i + 1)
                if (end > i + 1) {
                    withStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 0.9.em,
                            color = Aurora.Peach,
                            background = InlineCodeBg,
                        ),
                    ) { append(s.substring(i + 1, end)) }
                    i = end + 1
                } else {
                    append(s[i]); i++
                }
            }
            else -> {
                append(s[i]); i++
            }
        }
    }
}

// ------------------------------------------------------------------ rendering

@Composable
fun RichText(text: String, modifier: Modifier = Modifier) {
    val blocks = remember(text) { parseMarkdown(text) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        blocks.forEach { b ->
            when (b) {
                is Md.Para -> Text(b.text, style = MaterialTheme.typography.bodyLarge, color = Aurora.Ink)
                is Md.Heading -> Text(
                    b.text,
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = (20 - b.level * 1.5f).sp),
                    color = Aurora.Ink,
                )
                is Md.Bullet -> Row {
                    Text(
                        b.marker,
                        style = MaterialTheme.typography.bodyLarge,
                        color = Aurora.Magenta,
                        modifier = Modifier.width(22.dp),
                    )
                    Text(b.text, style = MaterialTheme.typography.bodyLarge, color = Aurora.Ink)
                }
                is Md.Code -> CodeBlock(b.code, b.lang)
            }
        }
    }
}

/** Dark code surface with a language label and copy button. */
@Composable
fun CodeBlock(code: String, lang: String = "", modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Aurora.CodeBg),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(CodeHeaderBg)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                lang.ifBlank { "code" },
                style = MaterialTheme.typography.labelSmall,
                color = Aurora.InkFaint,
                modifier = Modifier.weight(1f),
            )
            Text(
                if (copied) "Copied" else "Copy",
                style = MaterialTheme.typography.labelSmall,
                color = if (copied) Aurora.Mint else Aurora.Cyan,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable {
                        copyToClipboard(context, code)
                        copied = true
                    }
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        Box(Modifier.horizontalScroll(rememberScrollState()).padding(12.dp)) {
            Text(
                code,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                color = Aurora.Ink,
                softWrap = false,
            )
        }
    }
}

private val CodeHeaderBg = androidx.compose.ui.graphics.Color(0x0FFFFFFF)

/** Subtle tint instead of a black box, so inline code reads as part of the sentence. */
private val InlineCodeBg = androidx.compose.ui.graphics.Color(0x1AFFB38A)

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(ClipboardManager::class.java)
    cm?.setPrimaryClip(ClipData.newPlainText("code", text))
}
