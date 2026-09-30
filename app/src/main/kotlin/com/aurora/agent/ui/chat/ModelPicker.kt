package com.aurora.agent.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aurora.agent.model.Catalog
import com.aurora.agent.model.Modality
import com.aurora.agent.model.ModelInfo
import com.aurora.agent.model.formatContext
import com.aurora.agent.model.formatPrice
import com.aurora.agent.ui.theme.Aurora
import com.aurora.agent.ui.theme.glass

/** Small pill used for providers, modalities and tags. */
@Composable
private fun Tag(text: String, color: Color = Aurora.InkDim, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
        color = color,
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

@Composable
private fun CapabilityRow(
    label: String,
    modalities: Set<Modality>,
    price: Double?,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = Aurora.InkFaint,
            modifier = Modifier.width(30.dp),
        )
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Modality.entries.filter { it in modalities }.forEach { Tag(it.label, Aurora.Cyan) }
        }
        Text(
            formatPrice(price),
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            color = if (price == 0.0) Aurora.Mint else Aurora.Ink,
        )
        Text(
            if (price != null && price > 0.0) " /1M" else "",
            style = MaterialTheme.typography.labelSmall,
            color = Aurora.InkFaint,
        )
    }
}

@Composable
private fun ModelCard(model: ModelInfo, selected: Boolean, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .glass(RoundedCornerShape(18.dp), tint = 0.5f, glow = if (selected) Aurora.Magenta else null)
            .clickable(onClick = onClick)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    model.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = Aurora.Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    model.id,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = Aurora.InkFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (selected) {
                Box(
                    Modifier.size(26.dp).background(Aurora.Accent, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.Check, "Selected", tint = Color.White, modifier = Modifier.size(16.dp))
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Tag("${formatContext(model.contextTokens)} context", Aurora.Violet)
            if (model.reasoning) Tag("reasoning", Aurora.Magenta)
            model.maxAttachmentBytes?.let { Tag("files ≤ ${it / (1024 * 1024)} MB", Aurora.Amber) }
        }
        CapabilityRow("IN", model.inputs, model.inputPerM)
        CapabilityRow("OUT", model.outputs, model.outputPerM)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelPickerSheet(current: ModelInfo, onSelect: (ModelInfo) -> Unit, onDismiss: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var providerId by remember { mutableStateOf(current.providerId) }
    var query by remember { mutableStateOf("") }
    val provider = Catalog.provider(providerId)
    val models = remember(providerId, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) provider.models
        else provider.models.filter { it.name.lowercase().contains(q) || it.id.lowercase().contains(q) }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color(0xFF0C0719),
        contentColor = Aurora.Ink,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .navigationBarsPadding(),
        ) {
            Text(
                "Choose a model",
                style = MaterialTheme.typography.titleLarge,
                color = Aurora.Ink,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            Text(
                "Sample catalog. Live lists with real prices from each provider arrive with the API adapters.",
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkFaint,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 12.dp),
            )

            // Provider categories
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(Catalog.providers, key = { it.id }) { p ->
                    val sel = p.id == providerId
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .then(
                                if (sel) Modifier.background(Aurora.Accent)
                                else Modifier.border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(50)),
                            )
                            .clickable { providerId = p.id }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            p.name,
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = if (sel) Color.White else Aurora.InkDim,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            p.models.size.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (sel) Color.White.copy(alpha = 0.8f) else Aurora.InkFaint,
                        )
                    }
                }
            }

            Text(
                provider.tagline,
                style = MaterialTheme.typography.bodySmall,
                color = Aurora.InkDim,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
            )

            // Search
            Row(
                Modifier
                    .padding(horizontal = 16.dp)
                    .fillMaxWidth()
                    .glass(RoundedCornerShape(14.dp), tint = 0.5f)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.Search, null, tint = Aurora.InkFaint, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) {
                        Text("Search ${provider.name} models", style = MaterialTheme.typography.bodyMedium, color = Aurora.InkFaint)
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = TextStyle(color = Aurora.Ink, fontSize = 14.sp),
                        cursorBrush = SolidColor(Aurora.Magenta),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            LazyColumn(
                Modifier.weight(1f),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(models, key = { it.id }) { m ->
                    ModelCard(m, selected = m.id == current.id && m.providerId == current.providerId) { onSelect(m) }
                }
                if (models.isEmpty()) {
                    item {
                        Text(
                            "No models match.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Aurora.InkFaint,
                            modifier = Modifier.padding(8.dp),
                        )
                    }
                }
            }
        }
    }
}
