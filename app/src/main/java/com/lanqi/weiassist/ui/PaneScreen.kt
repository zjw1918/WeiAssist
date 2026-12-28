package com.lanqi.weiassist.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lanqi.weiassist.AppViewModel
import com.lanqi.weiassist.R
import com.lanqi.weiassist.agent.PreviewHub
import com.lanqi.weiassist.agent.Workspaces
import com.lanqi.weiassist.workspace.Pane
import com.lanqi.weiassist.workspace.PaneConnection
import com.lanqi.weiassist.workspace.PaneState
import com.termux.terminal.KeyHandler
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * A workspace's terminals, full screen: its tabs, the panes of the open one, the keys a phone's keyboard lacks and a box for
 * longer messages. [id] is the pane that has them.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PaneScreen(vm: AppViewModel, id: String) {
    val close = { vm.openPane.value = null }
    val workspaces = vm.workspaces ?: return
    val state by vm.workspaceState.collectAsStateWithLifecycle()
    val now = (state as? Workspaces.State.On)?.now
    val pane = now?.pane(id)
    val tab = now?.panes.orEmpty().filter { it.tab == pane?.tab && it.workspace == pane?.workspace }
    var messages by rememberSaveable { mutableStateOf(false) }
    if (messages && now != null) {
        MessagesScreen(now, id, onOpen = { messages = false; vm.openPane.value = it }) { messages = false }
        return
    }
    BackHandler(onBack = close)
    // It ended (exit, or closed elsewhere): on to its neighbour, or back to the list. One just opened isn't listed yet.
    var beside by remember(id) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(now, id) {
        if (pane != null) beside = tab.map { it.id }
        else if (now != null) {
            if (beside == null) delay(NOT_LISTED_MS)
            vm.openPane.value = beside.orEmpty().firstOrNull { it != id && now.pane(it) != null }
        }
    }
    LifecycleResumeEffect(id) { workspaces.wake(); workspaces.viewing = id; onPauseOrDispose { workspaces.viewing = null } }
    val terminals = remember { mutableStateMapOf<String, PaneTerminal>() }
    val terminal = terminals[id]
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var renaming by rememberSaveable { mutableStateOf(false) }
    var ending by rememberSaveable { mutableStateOf(false) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var composing by rememberSaveable { mutableStateOf(false) }
    // Here and not in its bar: that goes for a moment while the terminal is drawn again, as after coming back from the browser.
    var signInOpened by rememberSaveable { mutableStateOf<String?>(null) }
    val message = vm.paneInput[id].orEmpty()
    val typing = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    // Half a phone's screen (split screen) with the keyboard up has a few lines left: they are the terminal's. The rest comes back without it.
    val tight = typing && LocalConfiguration.current.screenHeightDp < TIGHT_DP

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            if (tight) Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars))
            else TopAppBar(
                navigationIcon = { IconButton(onClick = close) { AppIcon(R.drawable.ic_arrow_back, stringResource(R.string.back)) } },
                title = {
                    Column {
                        Text(pane?.name.orEmpty(), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            pane?.dir.orEmpty().short(),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                actions = {
                    pane?.let { PaneBadge(it, Modifier.padding(end = 4.dp)) }
                    Box {
                        IconButton(onClick = { menu = true }) { AppIcon(R.drawable.ic_more_vert, stringResource(R.string.more)) }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.rename)) }, leadingIcon = { AppIcon(R.drawable.ic_edit, null) }, onClick = { menu = false; renaming = true })
                            if (pane?.isAgent == true) DropdownMenuItem(
                                text = { Text(stringResource(R.string.ws_messages)) }, leadingIcon = { AppIcon(R.drawable.ic_forum, null) }, onClick = { menu = false; messages = true },
                            )
                            if (tab.size > 1) DropdownMenuItem(text = { Text(stringResource(R.string.ws_own_tab)) }, onClick = { menu = false; scope.launch { workspaces.move(id, "") } })
                            else now?.tabs(pane?.workspace.orEmpty())?.filter { t -> t.none { it.id == id } }?.forEach { t ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.ws_move_beside, t.joinToString(" + ") { it.name })) },
                                    onClick = { menu = false; scope.launch { workspaces.move(id, t.first().tab) } },
                                )
                            }
                            if (pane?.isAgent == true) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(if (pane.keepAwake) R.string.ws_let_sleep else R.string.ws_keep_awake)) },
                                    onClick = { menu = false; scope.launch { workspaces.keepAwake(id, !pane.keepAwake) } },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.ws_sleep)) }, enabled = pane.state == PaneState.Done || pane.state == PaneState.Idle,
                                    // Looking at it would wake it.
                                    onClick = { menu = false; scope.launch { if (workspaces.sleep(id).isSuccess) close() } },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.ws_end), color = MaterialTheme.colorScheme.error) },
                                leadingIcon = { AppIcon(R.drawable.ic_delete, null, tint = MaterialTheme.colorScheme.error) }, onClick = { menu = false; ending = true },
                            )
                        }
                    }
                },
            )
        },
    ) { inner ->
        Column(Modifier.fillMaxSize().padding(inner).windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))) {
            if (now != null && pane != null && !tight) TabStrip(now.tabs(pane.workspace), pane, onAdd = { adding = true }) { vm.openPane.value = it.first().id }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val wide = maxWidth >= 600.dp
                // With the keyboard up, a phone has room for one.
                val shown = tab.filter { wide || !typing || it.id == id }
                val one = @Composable { p: Pane, m: Modifier ->
                    key(p.id) { PaneBox(vm, p, terminals, titled = tab.size > 1, focused = p.id == id, m) }
                }
                if (wide) Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(2.dp)) { shown.forEach { one(it, Modifier.weight(1f).fillMaxHeight()) } }
                else Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) { shown.forEach { one(it, Modifier.weight(1f).fillMaxWidth()) } }
            }
            val phoneUse by vm.phoneUse.collectAsStateWithLifecycle()
            phoneUse[id]?.let { PhoneBar(vm, id, it.paused) }
            if (pane != null && pane.queued > 0) Text(
                pluralStringResource(R.plurals.ws_queued, pane.queued, pane.queued) + " " + stringResource(
                    when {
                        pane.asleep || pane.waking -> R.string.ws_queued_asleep
                        pane.typing -> R.string.ws_queued_typing
                        pane.menu -> R.string.ws_queued_menu
                        pane.state == PaneState.Blocked -> R.string.ws_queued_blocked
                        else -> R.string.ws_queued_working
                    },
                ),
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer).padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            val link = terminal?.signIn
            // One that may be cut is not opened: without the keyboard there is room for all of it.
            if (link != null && pane?.isAgent == true && !(typing && link.cut)) SignInBar(link.url, opened = signInOpened == link.url, onOpened = { signInOpened = link.url }, onPaste = terminal::submitClipboard)
            if (composing && terminal != null) Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
                DictationBar(vm.dictation, DictationTarget.Pane)
                Composer(
                    message, { vm.paneInput[id] = it }, stringResource(R.string.ws_message),
                    onSend = { terminal.message(message); vm.paneInput.remove(id) }, extra = dictationMic(vm, DictationTarget.Pane),
                )
            }
            if (terminal != null && !tight) KeyBar(terminal, composing) { composing = !composing }
        }
    }
    if (renaming && pane != null) NameDialog(pane.name, { renaming = false }) { scope.launch { workspaces.rename(id, it) } }
    if (ending && pane != null) ConfirmDialog(stringResource(R.string.ws_end_title, pane.name), stringResource(R.string.ws_end_text), stringResource(R.string.ws_end), { ending = false }) {
        scope.launch { workspaces.close(id) }
    }
    if (adding && now != null && pane != null) NewPaneSheet(vm, now, pane.workspace, pane.tab) { adding = false }
}

private const val NOT_LISTED_MS = 3_000L

/** Lower than this, a screen has no room for a terminal between its bars and the keyboard. */
private const val TIGHT_DP = 480

/** The workspace's tabs, each with what its panes are doing. */
@Composable
private fun TabStrip(tabs: List<List<Pane>>, open: Pane, onAdd: () -> Unit, onOpen: (List<Pane>) -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        tabs.forEach { t ->
            val here = t.first().tab == open.tab
            Row(
                Modifier.height(40.dp).clip(MaterialTheme.shapes.small).background(if (here) c.surfaceContainerHighest else Color.Transparent)
                    .selectable(here, role = Role.Tab) { if (!here) onOpen(t) }.padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                t.forEach { p ->
                    StateDot(p)
                    Text(p.name, style = MaterialTheme.typography.labelLarge, color = if (here) c.onSurface else c.onSurfaceVariant, maxLines = 1)
                }
            }
        }
        IconButton(onClick = onAdd) { AppIcon(R.drawable.ic_add, stringResource(R.string.ws_new)) }
    }
}

@Composable
private fun StateDot(p: Pane) {
    val c = MaterialTheme.colorScheme
    val color = when (p.need) {
        Pane.Need.You -> c.tertiary
        Pane.Need.Failed -> c.error
        Pane.Need.Working -> c.primary
        Pane.Need.Done -> c.onSurfaceVariant
        Pane.Need.Nothing -> return
    }
    Box(Modifier.size(7.dp).background(color, CircleShape))
}

/** One pane's terminal, or how to start it again when it has ended. */
@Composable
private fun PaneBox(vm: AppViewModel, p: Pane, terminals: MutableMap<String, PaneTerminal>, titled: Boolean, focused: Boolean, modifier: Modifier) {
    val workspaces = vm.workspaces ?: return
    val c = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    Column(modifier) {
        if (titled) Row(
            Modifier.fillMaxWidth().background(if (focused) c.primaryContainer else c.surfaceContainer).clickable { vm.openPane.value = p.id }.padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(p.name, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, maxLines = 1, color = if (focused) c.onPrimaryContainer else c.onSurfaceVariant)
            PaneBadge(p)
        }
        if (p.stopped) Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.ws_stopped_text), color = c.onSurfaceVariant, textAlign = TextAlign.Center)
        } else {
            val ctx = LocalContext.current
            val terminal = remember(p.id) { PaneTerminal(ctx, workspaces, p.id) { vm.openPane.value = p.id } }
            DisposableEffect(terminal) {
                terminals[p.id] = terminal
                onDispose { if (terminals[p.id] === terminal) terminals.remove(p.id); terminal.close() }
            }
            LifecycleStartEffect(terminal) { terminal.connection.show(true); onStopOrDispose { terminal.connection.show(false) } }
            LaunchedEffect(focused) { if (focused) terminal.view.requestFocus() }
            val status by terminal.connection.status.collectAsStateWithLifecycle()
            Box(Modifier.weight(1f).fillMaxWidth()) {
                AndroidView({ terminal.view }, Modifier.fillMaxSize().background(Color.Black).padding(horizontal = 4.dp))
                if (p.asleep || p.waking || status == PaneConnection.Status.Connecting) Text(
                    stringResource(if (p.asleep || p.waking) R.string.ws_waking else R.string.ws_connecting), Modifier.align(Alignment.TopEnd).padding(8.dp), style = MaterialTheme.typography.labelMedium, color = Color.LightGray,
                )
            }
        }
        if (p.stopped || p.exited) Row(Modifier.fillMaxWidth().background(c.surfaceContainer).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            PaneBadge(p, Modifier.weight(1f))
            TextButton(onClick = { scope.launch { workspaces.close(p.id) } }) { Text(stringResource(R.string.ws_remove)) }
            TextButton(onClick = { scope.launch { workspaces.again(p.id) } }) { Text(stringResource(R.string.ws_again)) }
        }
    }
}

/** The agent uses the phone: hold it, take the phone from it, and watch it where it has a screen of its own. */
@Composable
private fun PhoneBar(vm: AppViewModel, pane: String, paused: Boolean) {
    val c = MaterialTheme.colorScheme
    val displays by vm.displays.collectAsStateWithLifecycle()
    val display = displays[pane]
    var watching by rememberSaveable(pane) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(c.secondaryContainer).padding(start = 16.dp, end = 4.dp)) {
        if (display != null && watching) LivePreview(
            vm, display, PreviewHub.Purpose.Page, Modifier.padding(top = 8.dp).height(240.dp).align(Alignment.CenterHorizontally), stringResource(R.string.ws_phone_using),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(if (paused) R.string.ws_phone_paused else R.string.ws_phone_using), Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall, color = c.onSecondaryContainer, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            if (display != null) TextButton(onClick = { watching = !watching }) { Text(stringResource(if (watching) R.string.hide else R.string.show)) }
            TextButton(onClick = { vm.pausePhone(pane, !paused) }) { Text(stringResource(if (paused) R.string.resume else R.string.pause)) }
            TextButton(onClick = { vm.stopPhone(pane) }) { Text(stringResource(R.string.stop), color = c.error) }
        }
    }
}

/** An agent shows a sign-in link: too long to select on a phone. Open it, and bring back the code it may end with. */
@Composable
private fun SignInBar(link: String, opened: Boolean, onOpened: () -> Unit, onPaste: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val uri = LocalUriHandler.current
    Column(Modifier.fillMaxWidth().background(c.secondaryContainer).padding(horizontal = 16.dp, vertical = 8.dp)) {
        // Whose page it is, before it is opened: the address comes from the terminal.
        val site = remember(link) { runCatching { java.net.URI(link).host }.getOrNull() ?: link.removePrefix("https://").takeWhile { it != '/' && it != '?' } }
        Text(
            stringResource(if (opened) R.string.ws_sign_in_paste_hint else R.string.ws_sign_in_hint, site),
            style = MaterialTheme.typography.bodySmall, color = c.onSecondaryContainer,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (opened) {
                Button(onClick = onPaste) { Text(stringResource(R.string.ws_sign_in_paste)) }
                TextButton(onClick = { runCatching { uri.openUri(link) } }) { Text(stringResource(R.string.ws_sign_in_again)) }
            } else Button(onClick = { if (runCatching { uri.openUri(link) }.isSuccess) onOpened() }) { Text(stringResource(R.string.ws_sign_in_open)) }
        }
    }
}

/** The keys agents need and a phone's keyboard lacks. Ctrl holds for the next key. An arrow at the edge tells there are more. */
@Composable
private fun KeyBar(t: PaneTerminal, composing: Boolean, onCompose: () -> Unit) {
    val scroll = rememberScrollState()
    Box(Modifier.fillMaxWidth().height(44.dp).background(MaterialTheme.colorScheme.surfaceContainer)) {
        Row(Modifier.fillMaxSize().horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
            Key(stringResource(R.string.ws_key_message), on = composing, onTap = onCompose)
            // First what answers an agent's question or moves in its menus (←/→ set the effort): up to Esc, clear of the
            // arrow on a 360dp wide phone.
            Key("↑") { t.key(KeyEvent.KEYCODE_DPAD_UP) }
            Key("↓") { t.key(KeyEvent.KEYCODE_DPAD_DOWN) }
            Key("←") { t.key(KeyEvent.KEYCODE_DPAD_LEFT) }
            Key("→") { t.key(KeyEvent.KEYCODE_DPAD_RIGHT) }
            Key("Enter") { t.type("\r") }
            Key("Esc") { t.type("\u001b") }
            Key("Ctrl", on = t.ctrl) { t.ctrl = !t.ctrl }
            Key("Tab") { t.type("\t") }
            Key("⇧Tab") { t.type("\u001b[Z") }
            Key("^C") { t.type("\u0003") }
            Key(stringResource(R.string.ws_key_paste)) { t.paste() }
        }
        if (scroll.canScrollBackward) MoreKeys(scroll, forward = false, Modifier.align(Alignment.CenterStart))
        if (scroll.canScrollForward) MoreKeys(scroll, forward = true, Modifier.align(Alignment.CenterEnd))
    }
}

/** Over the edge of the key bar that hides keys: a tap slides to them, for who doesn't know the bar slides. */
@Composable
private fun MoreKeys(scroll: ScrollState, forward: Boolean, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val bar = MaterialTheme.colorScheme.surfaceContainer
    val fade = listOf(bar.copy(alpha = 0f), bar, bar)
    Box(
        modifier.height(44.dp).width(28.dp).background(Brush.horizontalGradient(if (forward) fade else fade.reversed()))
            .clickable { scope.launch { scroll.animateScrollBy(scroll.viewportSize * if (forward) 0.7f else -0.7f) } },
        contentAlignment = if (forward) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        AppIcon(
            R.drawable.ic_chevron_right, stringResource(R.string.ws_key_more),
            Modifier.size(24.dp).rotate(if (forward) 0f else 180f), tint = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun Key(label: String, on: Boolean = false, onTap: () -> Unit) {
    Box(
        Modifier.height(44.dp).widthIn(min = 44.dp).background(if (on) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .clickable(onClick = onTap).padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = if (on) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface, maxLines = 1)
    }
}

/** Termux's terminal view, showing one pane over a [PaneConnection]. Lives as long as its screen. */
class PaneTerminal(private val ctx: Context, workspaces: Workspaces, pane: String, private val onTap: () -> Unit) : TerminalSession.Remote, TerminalSessionClient, TerminalViewClient {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val prefs = ctx.getSharedPreferences("workspaces", Context.MODE_PRIVATE)
    private val session = TerminalSession(this, 200, this) // tmux keeps the history
    val connection = PaneConnection(scope, pane, workspaces::address) { session.receive(it, 0, it.size) }
    /** The sign-in link on the screen now, if there is one. */
    internal var signIn by mutableStateOf<SignInLink?>(null)
        private set
    private var lastLink: SignInLink? = null
    private var looking = false

    /** Look for a sign-in link once the screen has settled a little: programs draw in many small steps. */
    private fun lookForLink() {
        if (looking) return
        looking = true
        scope.launch {
            delay(LOOK_AFTER_MS)
            looking = false
            val e = session.emulator ?: return@launch
            signIn = signInLink(List(e.mRows) { e.screen.getSelectedText(0, it, e.mColumns, it) }, e.mColumns)?.orWhole(lastLink)?.also { lastLink = it }
        }
    }

    /** The user copied a sign-in code: into the terminal, and Enter. */
    fun submitClipboard() { clipboard().primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let(::message) }

    /** The Ctrl key of the key bar is down, for one key. */
    var ctrl by mutableStateOf(false)
    private var textSize = prefs.getInt(KEY_TEXT_SIZE, (12 * ctx.resources.displayMetrics.scaledDensity).toInt())

    val view = TerminalView(ctx, null).apply {
        setTerminalViewClient(this@PaneTerminal)
        setTextSize(textSize)
        setTypeface(Typeface.MONOSPACE)
        isFocusable = true
        isFocusableInTouchMode = true
        attachSession(session)
    }

    fun close() {
        scope.cancel()
        // The keyboard stays for the pane that took over, if one did.
        if (view.hasFocus()) keyboard(false)
        session.close()
    }

    fun type(s: String) { ctrl = false; session.write(s) }

    fun key(code: Int) {
        view.handleKeyCode(code, if (ctrl) KeyHandler.KEYMOD_CTRL else 0)
        ctrl = false
    }

    fun paste() { clipboard().primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()?.takeIf { it.isNotEmpty() }?.let { session.emulator?.paste(it) } }

    /** A whole message: pasted as one, so its line breaks don't send it early, then Enter. */
    fun message(text: String) {
        session.emulator?.paste(text)
        // Agents tell a paste from typing by its speed: an Enter right behind it would become part of it.
        scope.launch { delay(ENTER_AFTER_MS); session.write("\r") }
    }

    private fun clipboard() = ctx.getSystemService(ClipboardManager::class.java)
    private fun keyboard(show: Boolean) {
        val imm = ctx.getSystemService(InputMethodManager::class.java)
        if (show) { view.requestFocus(); imm.showSoftInput(view, 0) } else imm.hideSoftInputFromWindow(view.windowToken, 0)
    }

    // To the program.
    override fun write(data: ByteArray) = connection.write(data)
    override fun resize(columns: Int, rows: Int) = connection.resize(columns, rows)

    // From the terminal.
    override fun onTextChanged(s: TerminalSession) { view.onScreenUpdated(); lookForLink() }
    override fun onTitleChanged(s: TerminalSession) = Unit
    override fun onCopyTextToClipboard(s: TerminalSession?, text: String?) { if (!text.isNullOrEmpty()) clipboard().setPrimaryClip(ClipData.newPlainText("terminal", text)) }
    override fun onPasteTextFromClipboard(s: TerminalSession?) = paste()
    override fun onBell(s: TerminalSession) = Unit
    override fun onColorsChanged(s: TerminalSession) = view.invalidate()
    override fun onTerminalCursorStateChange(state: Boolean) = Unit
    override fun getTerminalCursorStyle(): Int? = null

    // From the view.
    override fun onScale(scale: Float): Float {
        if (scale in 0.9f..1.1f) return scale
        val density = ctx.resources.displayMetrics.scaledDensity
        textSize = (textSize + (if (scale > 1f) 1 else -1) * density.toInt().coerceAtLeast(1)).coerceIn((6 * density).toInt(), (28 * density).toInt())
        view.setTextSize(textSize)
        prefs.edit().putInt(KEY_TEXT_SIZE, textSize).apply()
        return 1f
    }
    override fun onSingleTapUp(e: MotionEvent) { onTap(); keyboard(true) }
    override fun shouldBackButtonBeMappedToEscape() = false
    override fun shouldEnforceCharBasedInput() = true
    override fun shouldUseCtrlSpaceWorkaround() = false
    override fun isTerminalViewSelected() = true
    override fun copyModeChanged(copyMode: Boolean) = Unit
    override fun onKeyDown(keyCode: Int, e: KeyEvent, s: TerminalSession) = false
    override fun onKeyUp(keyCode: Int, e: KeyEvent) = false
    override fun onLongPress(event: MotionEvent) = false
    override fun readControlKey() = ctrl
    override fun readAltKey() = false
    override fun readShiftKey() = false
    override fun readFnKey() = false
    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, s: TerminalSession): Boolean { ctrl = false; return false }
    override fun onEmulatorSet() = Unit

    override fun logError(tag: String?, message: String?) { Log.e(TAG, message.orEmpty()) }
    override fun logWarn(tag: String?, message: String?) { Log.w(TAG, message.orEmpty()) }
    // What programs print could be in these: not logged.
    override fun logInfo(tag: String?, message: String?) = Unit
    override fun logDebug(tag: String?, message: String?) = Unit
    override fun logVerbose(tag: String?, message: String?) = Unit
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) { Log.w(TAG, message, e) }
    override fun logStackTrace(tag: String?, e: Exception?) { Log.w(TAG, e) }

    private companion object {
        const val TAG = "PaneTerminal"
        const val KEY_TEXT_SIZE = "text_size"
        const val ENTER_AFTER_MS = 300L
        const val LOOK_AFTER_MS = 700L
    }
}
