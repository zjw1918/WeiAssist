package com.lanqi.weiassist.ui

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lanqi.weiassist.R
import com.lanqi.weiassist.workspace.Message
import com.lanqi.weiassist.workspace.Snapshot

/** What the agents told each other, newest first; only [pane]'s own if given. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessagesScreen(now: Snapshot, pane: String?, onOpen: (String) -> Unit, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    // A late answer shows with its question already.
    val list = now.messages.filter { it.kind != Message.Kind.Answer && (pane == null || it.from == pane || it.to == pane) }.asReversed()
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onClose) { AppIcon(R.drawable.ic_arrow_back, stringResource(R.string.back)) } },
                title = { Text(now.pane(pane)?.let { stringResource(R.string.ws_messages_of, it.name) } ?: stringResource(R.string.ws_messages)) },
            )
        },
    ) { inner ->
        LazyColumn(Modifier.fillMaxSize().padding(inner), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (list.isEmpty()) item { Text(stringResource(R.string.ws_no_messages), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(list, key = { it.id }) { m -> MessageCard(m, if (now.pane(m.to) != null) ({ onOpen(m.to) }) else null, Modifier.animateItem()) }
        }
    }
}

@Composable
private fun MessageCard(m: Message, onOpen: (() -> Unit)?, modifier: Modifier) {
    val c = MaterialTheme.colorScheme
    var open by rememberSaveable { mutableStateOf(false) }
    val lines = if (open) Int.MAX_VALUE else 4
    Group(modifier) {
        Column(Modifier.fillMaxWidth().clickable { open = !open }.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${m.fromName.ifEmpty { stringResource(R.string.ws_you) }} → ${m.toName}", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val (label, color) = when {
                    m.state == Message.State.Queued -> R.string.ws_msg_queued to c.tertiary
                    m.state == Message.State.Lost -> R.string.ws_msg_lost to c.error
                    m.kind == Message.Kind.Send -> R.string.ws_msg_delivered to c.onSurfaceVariant
                    m.state == Message.State.Delivered -> R.string.ws_msg_answering to c.primary
                    m.state == Message.State.Ended -> R.string.ws_msg_ended to c.tertiary
                    else -> R.string.ws_msg_answered to c.onSurfaceVariant
                }
                Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = color)
            }
            val body = @Composable {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(m.text, style = MaterialTheme.typography.bodyMedium, maxLines = lines, overflow = TextOverflow.Ellipsis)
                    if (m.answer.isNotEmpty()) {
                        HorizontalDivider(color = c.outlineVariant.copy(alpha = 0.5f))
                        Text(m.answer, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, maxLines = lines, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (open) SelectionContainer { body() } else body()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    DateUtils.getRelativeTimeSpanString(m.time * 1000, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString(),
                    Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = c.onSurfaceVariant,
                )
                if (open && onOpen != null) TextButton(onClick = onOpen) { Text(stringResource(R.string.ws_open_pane, m.toName)) }
            }
        }
    }
}
