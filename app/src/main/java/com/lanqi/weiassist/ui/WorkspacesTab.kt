package com.lanqi.weiassist.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lanqi.weiassist.AppViewModel
import com.lanqi.weiassist.R
import com.lanqi.weiassist.agent.Workspaces
import com.lanqi.weiassist.workspace.Pane
import com.lanqi.weiassist.workspace.PaneState
import com.lanqi.weiassist.workspace.Snapshot
import com.lanqi.weiassist.workspace.Workspace
import kotlinx.coroutines.launch

/** The agents that run side by side in terminals: every workspace with its panes and their states (docs/AGENT_OS.md). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspacesTab(vm: AppViewModel) {
    val state by vm.workspaceState.collectAsStateWithLifecycle()
    // Looking at it is what starts wei, and again after Termux was set up or came back.
    LifecycleResumeEffect(Unit) { vm.workspaces?.wake(); onPauseOrDispose { } }
    /** The workspace to add to; empty: any. */
    var adding by rememberSaveable { mutableStateOf<String?>(null) }
    var stopping by rememberSaveable { mutableStateOf(false) }
    var setup by rememberSaveable { mutableStateOf(false) }
    var messages by rememberSaveable { mutableStateOf(false) }
    var renaming by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    var notDeleted by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val termux = vm.termux
    if (setup && termux != null) {
        TermuxSetupScreen(termux, workspaces = true) { setup = false; vm.workspaces?.wake() }
        return
    }
    val now = (state as? Workspaces.State.On)?.now
    if (messages && now != null) {
        MessagesScreen(now, null, onOpen = { vm.openPane.value = it }) { messages = false }
        return
    }
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.tab_workspaces)) },
                expandedHeight = 48.dp,
                actions = {
                    if (!now?.panes.isNullOrEmpty()) TextButton(onClick = { stopping = true }) { Text(stringResource(R.string.stop_all)) }
                    if (!now?.messages.isNullOrEmpty()) IconButton(onClick = { messages = true }) { AppIcon(R.drawable.ic_forum, stringResource(R.string.ws_messages)) }
                    // Up here and not floating: a floating button covers rows, or needs an empty strip under the list.
                    if (now != null) IconButton(onClick = { adding = "" }) { AppIcon(R.drawable.ic_add, stringResource(R.string.ws_new)) }
                },
            )
        },
    ) { inner ->
        when (val s = state) {
            is Workspaces.State.Starting -> Box(Modifier.fillMaxSize().padding(inner), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            // What is missing is said in the setup itself, step by step; the problem's own text is for the log and the model.
            is Workspaces.State.Problem -> if (s.needsSetup) Note(stringResource(R.string.ws_setup_title), stringResource(R.string.ws_setup_note), Modifier.padding(inner)) {
                Button(onClick = { setup = true }) { Text(stringResource(R.string.ws_setup_start)) }
            } else Note(stringResource(R.string.ws_problem), s.text, Modifier.padding(inner)) {
                Button(onClick = { vm.workspaces?.wake() }) { Text(stringResource(R.string.ws_retry)) }
                TextButton(onClick = { setup = true }) { Text(stringResource(R.string.ws_setup_check)) }
            }
            is Workspaces.State.On -> if (s.now.workspaces.isEmpty()) Note(stringResource(R.string.ws_empty), stringResource(R.string.ws_empty_hint), Modifier.padding(inner)) {
                Button(onClick = { adding = "" }) { Text(stringResource(R.string.ws_new)) }
            }
            else LazyColumn(Modifier.fillMaxSize().padding(inner), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 12.dp)) {
                items(s.now.workspaces, key = { it.id }, contentType = { "workspace" }) { w ->
                    Column(Modifier.animateItem()) {
                        SectionHeader(w.name) { WorkspaceActions(w, onAdd = { adding = w.id }, onRename = { renaming = w.id }, onDelete = { deleting = w.id }) }
                        Group {
                            val tabs = s.now.tabs(w.id)
                            if (tabs.isEmpty()) Row(
                                Modifier.fillMaxWidth().clickable { adding = w.id }.heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val c = MaterialTheme.colorScheme
                                Text(
                                    w.dir.short(), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                Text(stringResource(R.string.ws_none_here), Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                            }
                            tabs.flatten().forEachIndexed { i, p ->
                                // By pane: its open menu or question must not pass to another one when the list changes.
                                key(p.id) {
                                    if (i > 0) GroupDivider()
                                    PaneRow(vm, p, s.now) { vm.openPane.value = p.id }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    adding?.let { NewPaneSheet(vm, now ?: Snapshot(), it, null) { adding = null } }
    if (stopping) ConfirmDialog(stringResource(R.string.ws_stop_title), stringResource(R.string.ws_stop_text), stringResource(R.string.stop_all), { stopping = false }) { vm.stopWorkspaces() }
    now?.workspaces?.firstOrNull { it.id == renaming }?.let { w ->
        NameDialog(w.name, { renaming = null }) { scope.launch { vm.workspaces?.renameWorkspace(w.id, it) } }
    }
    now?.workspaces?.firstOrNull { it.id == deleting }?.let { w ->
        DeleteWorkspaceDialog(w, { deleting = null }) { files ->
            scope.launch { vm.workspaces?.deleteWorkspace(w.id, files)?.onFailure { notDeleted = it.message ?: it.toString() } }
        }
    }
    notDeleted?.let { why ->
        AlertDialog(
            onDismissRequest = { notDeleted = null }, title = { Text(stringResource(R.string.ws_delete_failed)) }, text = { Text(why) },
            confirmButton = { TextButton(onClick = { notDeleted = null }) { Text(stringResource(android.R.string.ok)) } },
        )
    }
}

/** Its files are deleted only if the user says so here, each time: they may be a project they still work on. */
@Composable
private fun DeleteWorkspaceDialog(w: Workspace, onDismiss: () -> Unit, onDelete: (files: Boolean) -> Unit) {
    var files by rememberSaveable(w.id) { mutableStateOf(false) }
    val deletable = w.files == Workspace.Files.Deletable
    val dir = w.dir.short()
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text(stringResource(R.string.ws_delete_title, w.name)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.ws_delete_text))
                when (w.files) {
                    Workspace.Files.Deletable -> DeleteFilesRow(
                        files, stringResource(R.string.ws_delete_files), stringResource(if (files) R.string.ws_delete_files_on else R.string.ws_delete_files_off, dir),
                    ) { files = it }
                    Workspace.Files.Shared -> Text(stringResource(R.string.ws_delete_shared, dir), Modifier.padding(top = 12.dp))
                    Workspace.Files.Elsewhere -> Text(stringResource(R.string.ws_delete_elsewhere, dir), Modifier.padding(top = 12.dp))
                    Workspace.Files.Gone -> Unit
                }
            }
        },
        confirmButton = { TextButton(onClick = { onDismiss(); onDelete(deletable && files) }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun WorkspaceActions(w: Workspace, onAdd: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    IconButton(onClick = onAdd, Modifier.size(36.dp)) { AppIcon(R.drawable.ic_add, stringResource(R.string.ws_new_in, w.name), Modifier.size(20.dp)) }
    Box {
        IconButton(onClick = { menu = true }, Modifier.size(36.dp)) { AppIcon(R.drawable.ic_more_vert, stringResource(R.string.more), Modifier.size(20.dp)) }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.rename)) }, leadingIcon = { AppIcon(R.drawable.ic_edit, null) }, onClick = { menu = false; onRename() })
            DropdownMenuItem(
                text = { Text(stringResource(R.string.ws_delete), color = MaterialTheme.colorScheme.error) },
                leadingIcon = { AppIcon(R.drawable.ic_delete, null, tint = MaterialTheme.colorScheme.error) }, onClick = { menu = false; onDelete() },
            )
        }
    }
}

@Composable
internal fun ConfirmDialog(title: String, text: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(text) },
    confirmButton = { TextButton(onClick = { onDismiss(); onConfirm() }) { Text(action, color = MaterialTheme.colorScheme.error) } },
    dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
)

@Composable
internal fun NameDialog(old: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf(old) }
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text(stringResource(R.string.rename)) },
        text = { OutlinedTextField(name, { name = it }, singleLine = true) },
        confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { onDismiss(); onSave(name.trim()) }) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** The home folder can't be a workspace: everything is in it, so it is no project, and could never be deleted. */
private fun isHome(dir: String) = dir.trim().trimEnd('/').let { it.isEmpty() || it == "~" || it == TERMUX_HOME }

/** The folder of a new project the user calls [name]: one of that name in Termux's home; a path stays what it is. Pure, for tests. */
internal fun projectFolder(name: String): String {
    val n = name.trim()
    if (n.startsWith("/") || n.startsWith("~")) return n
    // No spaces: programs trip over them. No dot in front: hidden folders belong to programs.
    return "~/" + n.replace(Regex("""[\\/\s:*?"'<>|`&;()$]+"""), "-").trim('-', '.')
}

/** A name nobody took: my-project, my-project-2… [dirs]: the workspaces' folders. Pure, for tests. */
internal fun freeProject(dirs: List<String>, base: String = "my-project"): String {
    val taken = dirs.map { it.trimEnd('/').substringAfterLast('/') }.toSet()
    return generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }.first { it !in taken }
}

internal fun String.short() = replace(TERMUX_HOME, "~")

/** What a kind of pane is called: the agents by their own names. */
@Composable
internal fun kindName(type: String): String = when (type) {
    "claude" -> "Claude Code"
    "codex" -> "Codex"
    "pi" -> "Pi"
    "agy" -> stringResource(R.string.agy_title)
    "ubuntu" -> stringResource(R.string.ws_ubuntu)
    "shell" -> stringResource(R.string.ws_shell)
    else -> type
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

/**
 * Two lines at most: who it is and its state, then its own message, or else the last one between it and another agent.
 * Tap to open; long-press to rename or delete (opening one that sleeps would wake it).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PaneRow(vm: AppViewModel, p: Pane, now: Snapshot, onOpen: () -> Unit) {
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var renaming by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    val last = if (p.isAgent) now.lastMessage(p.id)?.takeIf { it.from.isNotEmpty() } else null
    val c = MaterialTheme.colorScheme
    val about = listOfNotNull(kindName(p.type), now.pane(p.parent)?.let { stringResource(R.string.ws_started_by, it.name) }).joinToString(" · ")
    Box {
        Row(Modifier.fillMaxWidth().combinedClickable(onLongClickLabel = stringResource(R.string.more), onLongClick = { menu = true }, onClick = onOpen).heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            AppIcon(if (p.isAgent) R.drawable.ic_sparkle else R.drawable.ic_terminal, null, Modifier.size(18.dp), tint = c.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // One text, so that a narrow screen cuts what it is before its name.
                    Text(
                        buildAnnotatedString {
                            withStyle(MaterialTheme.typography.titleSmall.toSpanStyle()) { append(p.name) }
                            withStyle(MaterialTheme.typography.bodySmall.toSpanStyle().copy(color = c.onSurfaceVariant)) { append("  $about") }
                        },
                        Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    PaneBadge(p, Modifier.padding(start = 8.dp))
                }
                val line = p.msg.ifEmpty { last?.let { "${it.fromName} → ${it.toName}: ${it.text.lineSequence().first()}" }.orEmpty() }
                // What it asks of the user may take a second line.
                if (line.isNotEmpty()) Text(
                    line, style = MaterialTheme.typography.bodySmall, color = if (p.msg.isNotEmpty()) c.onSurface else c.onSurfaceVariant,
                    maxLines = if (p.need == Pane.Need.You) 2 else 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.rename)) }, leadingIcon = { AppIcon(R.drawable.ic_edit, null) }, onClick = { menu = false; renaming = true })
            DropdownMenuItem(
                text = { Text(stringResource(R.string.ws_end), color = c.error) },
                leadingIcon = { AppIcon(R.drawable.ic_delete, null, tint = c.error) }, onClick = { menu = false; deleting = true },
            )
        }
    }
    if (renaming) NameDialog(p.name, { renaming = false }) { scope.launch { vm.workspaces?.rename(p.id, it) } }
    if (deleting) ConfirmDialog(stringResource(R.string.ws_end_title, p.name), stringResource(R.string.ws_end_text), stringResource(R.string.ws_end), { deleting = false }) {
        scope.launch { vm.workspaces?.close(p.id) }
    }
}

/** What a pane says it is doing, as a dot and a word. Still, never a spinner (see [StatusBadge]). */
@Composable
fun PaneBadge(p: Pane, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    val (label, color) = when {
        p.stopped -> stringResource(R.string.ws_stopped) to c.onSurfaceVariant
        p.asleep -> stringResource(if (p.need == Pane.Need.Done) R.string.ws_done_asleep else R.string.ws_asleep) to c.outline
        p.waking -> stringResource(R.string.ws_waking) to c.primary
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

private val KINDS = listOf("claude", "codex", "pi", "agy", "shell", "ubuntu")

/** Start an agent or a shell: in [workspace], or in a folder of the user's choice (empty); beside the panes of [tab] if they want. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun NewPaneSheet(vm: AppViewModel, now: Snapshot, workspace: String, tab: String?, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var type by rememberSaveable { mutableStateOf("claude") }
    var name by rememberSaveable { mutableStateOf("") }
    var where by rememberSaveable { mutableStateOf(workspace.ifEmpty { now.workspaces.lastOrNull()?.id.orEmpty() }) }
    // Filled in, so that Start is all it takes.
    var project by rememberSaveable { mutableStateOf(freeProject(now.workspaces.map { it.dir })) }
    val dir = projectFolder(project)
    var beside by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.ws_new), style = MaterialTheme.typography.titleLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                KINDS.forEach { k -> FilterChip(selected = type == k, onClick = { type = k }, label = { Text(kindName(k)) }) }
            }
            // An agent that isn't there yet installs itself in its terminal, where the user sees it.
            if (now.agents[type] == false) Text(
                stringResource(when (type) { "claude" -> R.string.ws_installs_ubuntu; else -> R.string.ws_installs }, kindName(type)),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (type == "codex") Text(
                stringResource(R.string.ws_codex_full_access), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (now.workspaces.isNotEmpty()) Text(stringResource(R.string.ws_where), style = MaterialTheme.typography.titleSmall)
            if (now.workspaces.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                now.workspaces.forEach { w -> FilterChip(selected = where == w.id, onClick = { where = w.id }, label = { Text(w.name) }) }
                FilterChip(selected = where.isEmpty(), onClick = { where = "" }, label = { Text(stringResource(R.string.ws_other_folder)) })
            }
            if (where.isEmpty()) OutlinedTextField(
                project, { project = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.ws_project)) }, singleLine = true,
                supportingText = { Text(if (isHome(dir)) stringResource(R.string.ws_project_needed) else stringResource(R.string.ws_project_hint, dir)) },
            )
            // The very first one has no need of a name: there is nobody else to tell it from.
            if (now.workspaces.isNotEmpty()) OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.ws_name)) }, singleLine = true)
            if (tab != null && where == workspace) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.ws_beside), Modifier.weight(1f))
                SmallSwitch(beside, { beside = it })
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            Button(
                enabled = !busy && (where.isNotEmpty() || !isHome(dir)), modifier = Modifier.align(Alignment.End),
                onClick = {
                    busy = true; error = null
                    scope.launch {
                        val besideTab = tab.takeIf { beside && where == workspace }.orEmpty()
                        vm.workspaces?.open(type, name, if (where.isEmpty()) dir else "", where, besideTab)?.fold({ onClose(); vm.openPane.value = it }, { error = it.message ?: it.toString() })
                        busy = false
                    }
                },
            ) { Text(stringResource(if (now.agents[type] == false) R.string.ws_install_start else R.string.ws_start)) }
        }
    }
}

/** Settings → Agent workspaces: off until the user turns it on, which leads there ([onOpen]): the rest of the setup is in the tab. */
@Composable
fun WorkspacesSection(vm: AppViewModel, onOpen: () -> Unit) {
    val on by vm.workspacesOn.collectAsStateWithLifecycle()
    val w = vm.workspaces ?: return
    val end by w.endWithApp.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var turnOff by rememberSaveable { mutableStateOf(false) }
    val panes = (vm.workspaceState.collectAsStateWithLifecycle().value as? Workspaces.State.On)?.now?.panes.orEmpty()
    val set = { v: Boolean -> if (!v && panes.isNotEmpty()) turnOff = true else { w.setEnabled(v); if (v) onOpen() } }
    Group {
        GroupRow(
            title = stringResource(R.string.ws_enable), description = stringResource(R.string.ws_enable_hint),
            onClick = { set(!on) }, trailing = { SmallSwitch(checked = on, onCheckedChange = set) },
        )
        if (on) {
            val phone by w.phone.collectAsStateWithLifecycle()
            GroupDivider()
            GroupRow(
                title = stringResource(R.string.ws_phone), description = stringResource(R.string.ws_phone_hint),
                onClick = { w.setPhone(!phone) }, trailing = { SmallSwitch(checked = phone, onCheckedChange = w::setPhone) },
            )
            if (phone) {
                val free by w.actFreely.collectAsStateWithLifecycle()
                GroupDivider()
                GroupRow(
                    title = stringResource(R.string.ws_act_freely), description = stringResource(R.string.ws_act_freely_hint),
                    onClick = { w.setActFreely(!free) }, trailing = { SmallSwitch(checked = free, onCheckedChange = w::setActFreely) },
                )
            }
            GroupDivider()
            GroupRow(
                title = stringResource(R.string.ws_end_with_app), description = stringResource(R.string.ws_end_with_app_hint),
                onClick = { scope.launch { w.setEndWithApp(!end) } },
                trailing = { SmallSwitch(checked = end, onCheckedChange = { v -> scope.launch { w.setEndWithApp(v) } }) },
            )
        }
    }
    Text(
        stringResource(R.string.ws_trust_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp),
    )
    if (turnOff) AlertDialog(
        onDismissRequest = { turnOff = false },
        title = { Text(stringResource(R.string.ws_stop_title)) }, text = { Text(stringResource(R.string.ws_stop_text)) },
        confirmButton = { TextButton(onClick = { turnOff = false; w.setEnabled(false) }) { Text(stringResource(R.string.ws_turn_off), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { turnOff = false }) { Text(stringResource(R.string.cancel)) } },
    )
}
