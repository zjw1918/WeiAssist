package com.lanqi.weiassist.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lanqi.weiassist.AppViewModel
import com.lanqi.weiassist.R
import com.lanqi.weiassist.agent.Workspaces
import com.lanqi.weiassist.workspace.Pane
import com.lanqi.weiassist.workspace.PaneState
import kotlinx.coroutines.launch

/** The agents that run side by side in terminals, by what they need from the user (docs/AGENT_OS.md). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspacesTab(vm: AppViewModel) {
    val state by vm.workspaceState.collectAsStateWithLifecycle()
    // Looking at it is what starts wei, and again after Termux was set up or came back.
    LifecycleResumeEffect(Unit) { vm.workspaces?.wake(); onPauseOrDispose { } }
    var adding by rememberSaveable { mutableStateOf(false) }
    var stopping by rememberSaveable { mutableStateOf(false) }
    var setup by rememberSaveable { mutableStateOf(false) }
    val termux = vm.termux
    if (setup && termux != null) {
        TermuxSetupScreen(termux) { setup = false; vm.workspaces?.wake() }
        return
    }
    val panes = (state as? Workspaces.State.On)?.panes
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.tab_workspaces)) },
                actions = { if (!panes.isNullOrEmpty()) TextButton(onClick = { stopping = true }) { Text(stringResource(R.string.stop_all)) } },
            )
        },
        floatingActionButton = {
            if (panes != null) ExtendedFloatingActionButton(
                onClick = { adding = true }, icon = { AppIcon(R.drawable.ic_add, stringResource(R.string.ws_new)) }, text = { Text(stringResource(R.string.ws_new)) },
            )
        },
    ) { inner ->
        when (val s = state) {
            is Workspaces.State.Starting -> Box(Modifier.fillMaxSize().padding(inner), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            is Workspaces.State.Problem -> Note(stringResource(R.string.ws_problem), s.text, Modifier.padding(inner)) {
                Button(onClick = { if (s.needsSetup) setup = true else vm.workspaces?.wake() }) {
                    Text(stringResource(if (s.needsSetup) R.string.ws_setup_termux else R.string.ws_retry))
                }
            }
            is Workspaces.State.On -> if (s.panes.isEmpty()) Note(stringResource(R.string.ws_empty), stringResource(R.string.ws_empty_hint), Modifier.padding(inner))
            else LazyColumn(Modifier.fillMaxSize().padding(inner), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp)) {
                Pane.Need.entries.forEach { need ->
                    val group = s.panes.filter { it.need == need }
                    if (group.isEmpty()) return@forEach
                    item(key = need, contentType = "header") { SectionHeader(stringResource(needLabel(need))) }
                    items(group, key = { it.id }, contentType = { "pane" }) { PaneRow(it, Modifier.animateItem().padding(bottom = 8.dp)) { vm.openPane.value = it.id } }
                }
            }
        }
    }
    if (adding) NewPaneSheet(vm) { adding = false }
    if (stopping) AlertDialog(
        onDismissRequest = { stopping = false },
        title = { Text(stringResource(R.string.ws_stop_title)) }, text = { Text(stringResource(R.string.ws_stop_text)) },
        confirmButton = { TextButton(onClick = { stopping = false; vm.stopWorkspaces() }) { Text(stringResource(R.string.stop_all), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { stopping = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

private fun needLabel(n: Pane.Need) = when (n) {
    Pane.Need.You -> R.string.ws_needs_you
    Pane.Need.Failed -> R.string.ws_failed
    Pane.Need.Done -> R.string.ws_done
    Pane.Need.Working -> R.string.ws_working
    Pane.Need.Nothing -> R.string.ws_open
}

@Composable
private fun Note(title: String, text: String, modifier: Modifier, action: (@Composable () -> Unit)? = null) {
    Column(
        modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        AppIcon(R.drawable.ic_terminal, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        action?.invoke()
    }
}

@Composable
private fun PaneRow(p: Pane, modifier: Modifier, onOpen: () -> Unit) {
    Group(modifier) {
        GroupRow(
            title = p.name, icon = if (p.type == "shell") R.drawable.ic_terminal else R.drawable.ic_sparkle, onClick = onOpen,
            description = listOfNotNull(p.msg.takeIf { it.isNotEmpty() }, p.dir.replace(TERMUX_HOME, "~")).joinToString("\n"),
            trailing = { PaneBadge(p) },
        )
    }
}

/** What a pane says it is doing, as a dot and a word. Still, never a spinner (see [StatusBadge]). */
@Composable
fun PaneBadge(p: Pane, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    val (label, color) = when {
        p.exited -> stringResource(R.string.ws_exited, p.code) to c.error
        p.state == PaneState.Error -> stringResource(R.string.ws_failed) to c.error
        p.state == PaneState.Blocked -> stringResource(
            when (p.kind) {
                "permission" -> R.string.ws_asks_permission
                "auth" -> R.string.ws_asks_sign_in
                else -> R.string.ws_needs_you
            },
        ) to c.tertiary
        p.state == PaneState.Working -> stringResource(R.string.ws_working) to c.primary
        p.state == PaneState.Done -> stringResource(R.string.ws_done) to c.onSurfaceVariant
        else -> return
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).background(color, CircleShape))
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

internal const val TERMUX_HOME = "/data/data/com.termux/files/home"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NewPaneSheet(vm: AppViewModel, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var type by rememberSaveable { mutableStateOf("shell") }
    var name by rememberSaveable { mutableStateOf("") }
    var dir by rememberSaveable { mutableStateOf("~") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().imePadding().padding(start = 24.dp, end = 24.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.ws_new), style = MaterialTheme.typography.titleLarge)
            val types = listOf("shell" to stringResource(R.string.ws_shell), "agy" to stringResource(R.string.agy_title))
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                types.forEachIndexed { i, (id, label) ->
                    SegmentedButton(selected = type == id, onClick = { type = id }, shape = SegmentedButtonDefaults.itemShape(i, types.size)) { Text(label) }
                }
            }
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.ws_name)) }, singleLine = true)
            OutlinedTextField(
                dir, { dir = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.ws_folder)) }, singleLine = true,
                supportingText = { Text(stringResource(R.string.ws_folder_hint)) },
            )
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            Button(
                enabled = !busy, modifier = Modifier.align(Alignment.End),
                onClick = {
                    busy = true; error = null
                    scope.launch {
                        vm.workspaces?.open(type, name, dir)?.fold({ onClose(); vm.openPane.value = it }, { error = it.message ?: it.toString() })
                        busy = false
                    }
                },
            ) { Text(stringResource(R.string.ws_start)) }
        }
    }
}

/** Settings → Agent workspaces: off until the user turns it on. */
@Composable
fun WorkspacesSection(vm: AppViewModel) {
    val on by vm.workspacesOn.collectAsStateWithLifecycle()
    val w = vm.workspaces ?: return
    val end by w.endWithApp.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var turnOff by rememberSaveable { mutableStateOf(false) }
    val panes = (vm.workspaceState.collectAsStateWithLifecycle().value as? Workspaces.State.On)?.panes.orEmpty()
    val set = { v: Boolean -> if (!v && panes.isNotEmpty()) turnOff = true else w.setEnabled(v) }
    Group {
        GroupRow(
            title = stringResource(R.string.ws_enable), description = stringResource(R.string.ws_enable_hint),
            onClick = { set(!on) }, trailing = { Switch(checked = on, onCheckedChange = set) },
        )
        if (on) {
            GroupDivider()
            GroupRow(
                title = stringResource(R.string.ws_end_with_app), description = stringResource(R.string.ws_end_with_app_hint),
                onClick = { scope.launch { w.setEndWithApp(!end) } },
                trailing = { Switch(checked = end, onCheckedChange = { v -> scope.launch { w.setEndWithApp(v) } }) },
            )
        }
    }
    Text(
        stringResource(R.string.ws_trust_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp),
    )
    if (turnOff) AlertDialog(
        onDismissRequest = { turnOff = false },
        title = { Text(stringResource(R.string.ws_stop_title)) }, text = { Text(stringResource(R.string.ws_stop_text)) },
        confirmButton = { TextButton(onClick = { turnOff = false; w.setEnabled(false) }) { Text(stringResource(R.string.ws_turn_off), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { turnOff = false }) { Text(stringResource(R.string.cancel)) } },
    )
}
