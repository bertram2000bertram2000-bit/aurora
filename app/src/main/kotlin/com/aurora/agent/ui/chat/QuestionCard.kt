package com.aurora.agent.ui.chat

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.aurora.agent.model.ToolBlock
import com.aurora.agent.model.ToolStatus
import com.aurora.agent.tools.ToolCatalog
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass
import org.json.JSONObject

/** One question from an ask_user call. */
data class AskQuestion(
    val question: String,
    val header: String?,
    val options: List<Pair<String, String?>>,
    val multi: Boolean,
)

/** Reads the questions out of an ask_user call's arguments; empty if they can't be read. */
fun parseQuestions(args: String): List<AskQuestion> = runCatching {
    val arr = JSONObject(args).optJSONArray("questions") ?: return emptyList()
    (0 until arr.length()).mapNotNull { i ->
        val o = arr.optJSONObject(i) ?: return@mapNotNull null
        val opts = o.optJSONArray("options") ?: return@mapNotNull null
        AskQuestion(
            question = o.optString("question").ifBlank { return@mapNotNull null },
            header = o.optString("header").takeIf { it.isNotBlank() && !o.isNull("header") },
            options = (0 until opts.length()).mapNotNull { j ->
                when (val v = opts.opt(j)) {
                    is JSONObject -> v.optString("label").takeIf { it.isNotBlank() }?.let { it to v.optString("description").takeIf { d -> d.isNotBlank() && !v.isNull("description") } }
                    is String -> v.takeIf { it.isNotBlank() }?.let { it to null }
                    else -> null
                }
            },
            multi = o.optBoolean("multi_select", false),
        )
    }
}.getOrDefault(emptyList())

/** True while this card should take the user's answer. */
fun isOpenQuestion(b: ToolBlock): Boolean =
    b.name == "ask_user" && (b.status == ToolStatus.RUNNING || (b.status == ToolStatus.BACKGROUND && b.jobState == "running"))

/**
 * The form for an ask_user call: each question with its options as buttons, plus "Other" to type
 * an answer. Sends one text answer for all questions, or skips them.
 */
@Composable
fun QuestionForm(block: ToolBlock, onAnswer: (String, String?) -> Unit) {
    val questions = remember(block.args) { parseQuestions(block.args) }
    // Selected option labels per question; OTHER means the typed answer is used.
    val picked = remember(block.id) { mutableStateMapOf<Int, List<String>>() }
    val other = remember(block.id) { mutableStateMapOf<Int, String>() }
    val otherOpen = remember(block.id) { mutableStateListOf<Int>() }

    if (questions.isEmpty()) {
        Text("The question couldn't be read.", style = MaterialTheme.typography.bodySmall, color = Aurora.Danger)
        PillButton("Skip", { onAnswer(block.id, null) }, filled = false)
        return
    }

    val complete = questions.indices.all { i ->
        if (i in otherOpen) other[i].orEmpty().isNotBlank() else picked[i].orEmpty().isNotEmpty()
    }
    val timeout = remember(block.args) {
        runCatching { JSONObject(block.args).optInt("timeout_seconds", 0) }.getOrDefault(0).takeIf { it > 0 } ?: ToolCatalog.ASK_DEFAULT_TIMEOUT_SEC
    }

    Column(Modifier.fillMaxWidth().animateContentSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        questions.forEachIndexed { i, q ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                q.header?.let {
                    Text(
                        it.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = Aurora.Magenta,
                        modifier = Modifier
                            .background(Aurora.Magenta.copy(alpha = 0.14f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                Text(q.question, style = MaterialTheme.typography.titleMedium, color = Aurora.Ink)
                if (q.multi) Text("Pick any", style = MaterialTheme.typography.labelSmall, color = Aurora.InkFaint)
                q.options.forEach { (label, desc) ->
                    val selected = i !in otherOpen && label in picked[i].orEmpty()
                    OptionRow(label, desc, selected) {
                        otherOpen.remove(i)
                        val cur = picked[i].orEmpty()
                        picked[i] = when {
                            !q.multi -> listOf(label)
                            label in cur -> cur - label
                            else -> cur + label
                        }
                    }
                }
                OptionRow("Other…", "Type your own answer", i in otherOpen) {
                    if (i in otherOpen) otherOpen.remove(i) else otherOpen.add(i)
                }
                if (i in otherOpen) {
                    OutlinedTextField(
                        value = other[i].orEmpty(),
                        onValueChange = { other[i] = it },
                        placeholder = { Text("Your answer", color = Aurora.InkFaint) },
                        modifier = Modifier.fillMaxWidth(),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = Aurora.Ink),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Aurora.Magenta,
                            unfocusedBorderColor = Aurora.InkFaint.copy(alpha = 0.5f),
                            cursorColor = Aurora.Magenta,
                        ),
                    )
                }
            }
        }
        Text(
            "If you don't answer within ${if (timeout >= 120) "${timeout / 60} min" else "${timeout}s"}, the agent continues on its own. " +
                "You can also just type your answer in the message box.",
            style = MaterialTheme.typography.labelSmall,
            color = Aurora.InkFaint,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
            PillButton("Skip", { onAnswer(block.id, null) }, filled = false)
            PillButton("Send answer" + if (questions.size > 1) "s" else "", {
                val text = buildString {
                    append("The user answered:\n")
                    questions.forEachIndexed { i, q ->
                        append("\n").append(i + 1).append(". ").append(q.question).append("\n   → ")
                        if (i in otherOpen) {
                            append("(own words) ").append(other[i].orEmpty().trim())
                        } else {
                            append(picked[i].orEmpty().joinToString(", "))
                        }
                    }
                }
                onAnswer(block.id, text)
            }, enabled = complete)
        }
    }
}

@Composable
private fun OptionRow(label: String, description: String?, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .then(
                if (selected) Modifier.background(Aurora.Magenta.copy(alpha = 0.16f)).border(1.dp, Aurora.Magenta.copy(alpha = 0.8f), shape)
                else Modifier.glass(shape, tint = 0.35f),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(20.dp)
                .clip(CircleShape)
                .then(
                    if (selected) Modifier.background(Aurora.Accent)
                    else Modifier.border(1.5.dp, Aurora.InkFaint, CircleShape),
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) Icon(Icons.Default.Check, null, tint = Color.White, modifier = Modifier.size(13.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge, color = Aurora.Ink)
            description?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Aurora.InkDim) }
        }
    }
}
