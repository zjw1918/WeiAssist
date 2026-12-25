package com.lanqi.weiassist.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lanqi.weiassist.R
import com.lanqi.weiassist.agent.ModelInfo

/** Pi's ThinkingLevel values in plain words. */
private val LEVEL_LABEL = mapOf(
    "off" to R.string.level_off, "minimal" to R.string.level_minimal, "low" to R.string.level_low, "medium" to R.string.level_medium,
    "high" to R.string.level_high, "xhigh" to R.string.level_xhigh, "max" to R.string.level_max,
)

@Composable
private fun ModelInfo.detail(): String {
    val ctx = if (contextWindow > 0) " · " + stringResource(R.string.ctx_window, contextWindow / 1000) else ""
    val img = if (images) " · " + stringResource(R.string.reads_images) else ""
    return id + ctx + img
}

/**
 * Model list and thinking levels both come from Pi: only what this sign-in can use, only what the model supports.
 * The rows of a [Group]; how many models there are is said above it ([modelsTitle]).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ModelPicker(models: List<ModelInfo>, selected: ModelInfo?, thinkingLevel: String, onModel: (String) -> Unit, onThinking: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = open, onExpandedChange = { open = it }) {
        GroupRow(
            title = selected?.name ?: stringResource(R.string.choose_model), description = selected?.detail(),
            modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
            trailing = { ExposedDropdownMenuDefaults.TrailingIcon(open) },
        )
        ExposedDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            models.forEach { m ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(m.name)
                            Text(m.detail(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    onClick = { onModel(m.id); open = false },
                )
            }
        }
    }
    val levels = selected?.thinkingLevels.orEmpty()
    if (levels.size > 1) {
        GroupDivider()
        Column(Modifier.fillMaxWidth().padding(GroupContentPadding), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.thinking), style = MaterialTheme.typography.titleSmall)
            // Laid out at the size they are drawn, so that the usual four fit beside each other; touches still reach further.
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    levels.forEach { lv ->
                        FilterChip(selected = lv == thinkingLevel, onClick = { onThinking(lv) }, label = { Text(LEVEL_LABEL[lv]?.let { stringResource(it) } ?: lv) })
                    }
                }
            }
            Text(stringResource(R.string.thinking_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The heading above a [ModelPicker]. [subscription]: the models are those of a ChatGPT plan. */
@Composable
fun modelsTitle(count: Int, subscription: Boolean = false): String = when {
    count == 0 -> stringResource(R.string.section_model)
    subscription -> stringResource(R.string.models_subscription, count)
    else -> stringResource(R.string.models_count, count)
}
