package com.lanqi.weiassist.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lanqi.weiassist.R
import com.lanqi.weiassist.agent.Termux
import com.lanqi.weiassist.agent.TermuxApp
import kotlinx.coroutines.launch

/** A setup step's state, as its icon shows it. */
enum class StepState { Pending, Running, Done, Failed }

/** What the setup screens know about Termux on this phone, without asking Termux itself (see [TermuxSteps]). */
class TermuxLocal(
    val installed: Boolean, val runnable: Boolean, val permitted: Boolean, val unrestricted: Boolean,
    /** Termux may read the phone's shared storage (its own storage permission; termux-setup-storage asks for it). */
    val storage: Boolean = false,
    /** Android lets Termux run in the background, but this phone's maker has a switch of its own for that ([TermuxApp.needsBackgroundSwitch]). */
    val makersSwitch: Boolean = false,
) {
    /** Commands can be sent (whether Termux accepts them is another matter). */
    val sendable get() = runnable && permitted
}

/**
 * Termux's state on this phone, read again each time the screen comes back (from installing Termux, the permission
 * screen, Termux's app settings, or Termux), and when [TermuxView.refresh] is called. [TermuxView.seen] counts the reads.
 */
class TermuxView(val seen: Int, val local: TermuxLocal, val refresh: () -> Unit)

@Composable
fun rememberTermuxView(termux: Termux): TermuxView {
    val ctx = LocalContext.current
    var seen by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { seen++; onPauseOrDispose { } }
    val local = remember(seen) {
        val installed = termux.installed()
        val exempt = ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(Termux.PACKAGE)
        TermuxLocal(
            installed = installed, runnable = installed && termux.runnable(), permitted = termux.permitted(),
            unrestricted = exempt && !termux.installer.needsBackgroundSwitch, makersSwitch = exempt && termux.installer.needsBackgroundSwitch,
            storage = installed && ctx.packageManager.checkPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE, Termux.PACKAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED,
        )
    }
    return TermuxView(seen, local) { seen++ }
}

/**
 * The Termux part of a setup: the app itself, the permission, no battery restrictions, and Termux accepting this
 * app's commands. Only the next step shows what to do, so there is one thing to tap at a time. [problem]: why Termux didn't
 * run a command (null: it did, or not asked yet); [asking]: a command is on its way. [onPermission] re-reads the state after
 * the permission dialog; [onRecheck] asks Termux again.
 */
@Composable
fun TermuxSteps(termux: Termux, local: TermuxLocal, problem: String?, asking: Boolean, onPermission: () -> Unit, onRecheck: () -> Unit) {
    val ctx = LocalContext.current
    fun open(intent: Intent) = runCatching { ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    fun settingsOf(pkg: String) = open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null)))
    // Once denied, Android may not ask again: then the button opens this app's permission settings.
    var denied by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> denied = !granted; onPermission() }
    // Here and not in the step: coming back to the screen asks Termux again, and the step shows nothing meanwhile.
    val allow = rememberAllowing(termux, onRecheck)
    var batteryAsked by rememberSaveable { mutableStateOf(false) }
    var switchShown by rememberSaveable { mutableStateOf(false) }

    SectionHeader(stringResource(R.string.termux_section))
    Group {
        Step(
            stringResource(R.string.termux_step_app),
            if (local.runnable) StepState.Done else if (local.installed) StepState.Failed else StepState.Pending,
            detail = if (local.installed && !local.runnable) stringResource(R.string.termux_play_build) else null,
        ) {
            when {
                local.runnable -> LaunchedEffect(Unit) { termux.installer.onInstalled() }
                // It has to go first: Android doesn't install one build over the other.
                local.installed -> FilledTonalButton(onClick = { settingsOf(Termux.PACKAGE) }) { Text(stringResource(R.string.termux_app_settings)) }
                else -> InstallTermux(termux.installer)
            }
        }
        GroupDivider()
        val inSettings = denied && local.runnable && !local.permitted
        Step(
            stringResource(R.string.termux_step_permission), if (local.permitted) StepState.Done else StepState.Pending,
            detail = if (inSettings) stringResource(R.string.termux_permission_denied_hint) else null,
        ) {
            if (local.runnable && !local.permitted) FilledTonalButton(onClick = {
                if (denied) settingsOf(ctx.packageName) else ask.launch(Termux.PERMISSION)
            }) { Text(stringResource(if (inSettings) R.string.termux_permission_settings else R.string.termux_allow)) }
        }
        GroupDivider()
        // Before the first command: realme froze Termux a second into it, and it never answered. A phone may not let the user
        // settle this, so once they were asked, the next step shows too.
        val due = local.sendable && !local.unrestricted
        Step(
            stringResource(R.string.termux_step_battery), if (local.unrestricted) StepState.Done else StepState.Pending,
            detail = if (due) stringResource(if (local.makersSwitch) R.string.termux_makers_switch_hint else R.string.termux_step_battery_hint) else null,
        ) {
            if (due && local.makersSwitch) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val show = { switchShown = true; settingsOf(Termux.PACKAGE); Unit }
                if (switchShown) {
                    FilledTonalButton(onClick = { termux.installer.backgroundSwitchOn(); onPermission() }) { Text(stringResource(R.string.termux_makers_switch_on)) }
                    TextButton(onClick = show) { Text(stringResource(R.string.termux_app_settings)) }
                } else FilledTonalButton(onClick = show) { Text(stringResource(R.string.termux_app_settings)) }
            } else if (due) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // Android's own question, for Termux: it may be asked for any app that has the permission to ask it.
                FilledTonalButton(onClick = {
                    batteryAsked = true
                    @android.annotation.SuppressLint("BatteryLife")
                    val question = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", Termux.PACKAGE, null))
                    if (open(question).isFailure) settingsOf(Termux.PACKAGE)
                }) { Text(stringResource(R.string.termux_allow)) }
                TextButton(onClick = { batteryAsked = true; settingsOf(Termux.PACKAGE) }) { Text(stringResource(R.string.termux_app_settings)) }
            }
        }
        GroupDivider()
        val refused = local.sendable && problem != null && !asking
        Step(
            stringResource(R.string.termux_step_commands),
            when {
                !local.sendable || refused -> StepState.Pending
                asking -> StepState.Running
                else -> StepState.Done
            },
        ) { if (refused && (local.unrestricted || batteryAsked && !local.makersSwitch)) AllowCommands(allow, problem!!) { termux.installer.askAnyway(); onRecheck() } }
    }
}

/** Termux isn't there: one button downloads it, and Android's installer asks the user. */
@Composable
private fun InstallTermux(installer: TermuxApp) {
    val ctx = LocalContext.current
    val state by installer.state.collectAsStateWithLifecycle()
    // Android sent the user to its settings first, to allow installing from this app.
    var blocked by rememberSaveable { mutableStateOf(false) }
    fun install(file: java.io.File) {
        installer.onInstalling()
        blocked = !ctx.packageManager.canRequestPackageInstalls()
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
        runCatching {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
    LifecycleResumeEffect(state) {
        // Downloaded: straight on to Android's question, once. Or the user allowed it in the settings: go on with it.
        (state as? TermuxApp.Download.Ready)?.let {
            if (installer.offer() || blocked && ctx.packageManager.canRequestPackageInstalls()) install(it.file)
        }
        onPauseOrDispose { }
    }
    val small = MaterialTheme.typography.bodySmall
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    when (val s = state) {
        is TermuxApp.Download.Running -> {
            val p = s.percent
            Text(if (p == null) stringResource(R.string.termux_downloading) else stringResource(R.string.termux_downloading_percent, p), style = small, color = muted)
            if (p == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else LinearProgressIndicator({ p / 100f }, Modifier.fillMaxWidth())
        }
        is TermuxApp.Download.Ready -> {
            Text(stringResource(R.string.termux_install_hint), style = small, color = muted)
            FilledTonalButton(onClick = { install(s.file) }) { Text(stringResource(R.string.termux_install)) }
        }
        else -> {
            if (s is TermuxApp.Download.Failed) Text(stringResource(R.string.termux_download_failed, s.why), style = small, color = MaterialTheme.colorScheme.error)
            else Text(stringResource(R.string.termux_get_hint), style = small, color = muted)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { installer.download(mirror = false) }) { Text(stringResource(R.string.termux_get)) }
                // GitHub is slow or blocked in some places (mainland China).
                TextButton(onClick = { installer.download(mirror = true) }) { Text(stringResource(R.string.termux_download_mirror)) }
            }
            if (s is TermuxApp.Download.Failed) TextButton(onClick = { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(TERMUX_DOWNLOAD))) } }) {
                Text(stringResource(R.string.termux_download_browser))
            }
        }
    }
}

/** How far [AllowCommands] is. */
private class Allowing(
    val opened: Boolean, val written: Boolean, val wrong: String?, val openTermux: () -> Unit,
    /** Shows Android's folder picker; false: this phone has none. */
    val choose: () -> Boolean,
)

@Composable
private fun rememberAllowing(termux: Termux, onWritten: () -> Unit): Allowing {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var opened by rememberSaveable { mutableStateOf(false) }
    var written by rememberSaveable { mutableStateOf(false) }
    var wrong by rememberSaveable { mutableStateOf<String?>(null) }
    val other = stringResource(R.string.termux_other_folder)
    val done by rememberUpdatedState(onWritten)
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) scope.launch {
            when (val r = termux.installer.allowCommands(tree)) {
                TermuxApp.Allowed.Yes -> { wrong = null; written = true; done() }
                TermuxApp.Allowed.OtherFolder -> wrong = other
                is TermuxApp.Allowed.Failed -> wrong = r.why
            }
        }
    }
    return Allowing(
        opened, written, wrong,
        openTermux = { opened = true; ctx.packageManager.getLaunchIntentForPackage(Termux.PACKAGE)?.let { runCatching { ctx.startActivity(it) } } },
        choose = { runCatching { pick.launch(termux.installer.home) }.isSuccess },
    )
}

/**
 * Termux runs no commands for other apps until its settings file says so. Its first start makes the folder that file is in;
 * then the user points Android's folder picker at it, and the app writes the line ([TermuxApp.allowCommands]). By hand is the
 * way out, for phones whose picker doesn't show Termux.
 */
@Composable
private fun AllowCommands(a: Allowing, problem: String, onRecheck: () -> Unit) {
    val ctx = LocalContext.current
    val small = MaterialTheme.typography.bodySmall
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    var byHand by rememberSaveable { mutableStateOf(false) }
    // Allowed, and still no: Termux hasn't unpacked itself yet, or a newer one reads the file only when it starts.
    Text(stringResource(if (a.written) R.string.termux_restart_hint else if (a.opened) R.string.termux_folder_hint else R.string.termux_first_open_hint), style = small, color = muted)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val choose = { if (!a.choose()) byHand = true }
        val first = a.openTermux
        when {
            a.written -> {
                FilledTonalButton(onClick = first) { Text(stringResource(R.string.termux_open)) }
                TextButton(onClick = onRecheck) { Text(stringResource(R.string.termux_check)) }
            }
            a.opened -> {
                FilledTonalButton(onClick = choose) { Text(stringResource(R.string.termux_choose_folder)) }
                TextButton(onClick = first) { Text(stringResource(R.string.termux_open)) }
            }
            else -> {
                FilledTonalButton(onClick = first) { Text(stringResource(R.string.termux_open)) }
                TextButton(onClick = choose) { Text(stringResource(R.string.termux_opened_already)) }
            }
        }
    }
    a.wrong?.let { Text(it, style = small, color = MaterialTheme.colorScheme.error) }
    TextButton(onClick = { byHand = !byHand }) { Text(stringResource(R.string.termux_by_hand)) }
    if (byHand) {
        var copied by remember { mutableStateOf(false) }
        Text(stringResource(R.string.termux_step_commands_hint), style = small, color = muted)
        SelectionContainer { Text(ALLOW_COMMAND, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
        Text(problem, style = small, color = muted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = {
                ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Termux", ALLOW_COMMAND))
                copied = true
                a.openTermux()
            }) { Text(stringResource(if (copied) R.string.termux_copied else R.string.termux_copy_open)) }
            TextButton(onClick = onRecheck) { Text(stringResource(R.string.termux_check)) }
        }
    }
}

/** One step: what it is, whether it's done, and what to do about it ([actions]). */
@Composable
fun Step(title: String, state: StepState, detail: String? = null, actions: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.Top) {
        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
            when (state) {
                StepState.Done -> AppIcon(R.drawable.ic_check_circle, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                StepState.Failed -> AppIcon(R.drawable.ic_cancel, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.error)
                StepState.Running -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                StepState.Pending -> Box(Modifier.size(16.dp).border(2.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape))
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = if (state == StepState.Pending) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
            detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            actions()
        }
    }
}

/** A command's output behind "Show details": its last [lines] lines, scrollable sideways. */
@Composable
fun DetailsLog(text: String, lines: Int = 60) {
    if (text.isBlank()) return
    var show by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { show = !show }) { Text(stringResource(if (show) R.string.hide_details else R.string.show_details)) }
    if (show) Group {
        SelectionContainer {
            Text(
                text.lines().takeLast(lines).joinToString("\n"), fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                softWrap = false, modifier = Modifier.horizontalScroll(rememberScrollState()).padding(GroupContentPadding),
            )
        }
    }
}

private const val TERMUX_DOWNLOAD = "https://github.com/termux/termux-app/releases/latest"
/** Lets other apps (this one) run commands in Termux. */
private const val ALLOW_COMMAND = "mkdir -p ~/.termux && echo \"allow-external-apps=true\" >> ~/.termux/termux.properties && termux-reload-settings"

/**
 * Optional: Termux sees the phone's shared storage (Downloads, photos), so commands can work on the user's files. Not
 * needed for the app's own file transfers. An app installed from a downloaded file is under Android's "restricted
 * settings" first, which can block the permission until the user allows them in its app info.
 */
@Composable
fun StorageStep(local: TermuxLocal) {
    val ctx = LocalContext.current
    fun open(intent: Intent) = runCatching { ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    Step(
        stringResource(R.string.termux_step_storage),
        if (local.storage) StepState.Done else StepState.Pending,
        detail = if (local.installed && !local.storage) stringResource(R.string.termux_step_storage_hint) else null,
    ) {
        if (local.installed && !local.storage) {
            var copied by remember { mutableStateOf(false) }
            SelectionContainer { Text(STORAGE_COMMAND, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FilledTonalButton(onClick = {
                    open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", Termux.PACKAGE, null)))
                }) { Text(stringResource(R.string.termux_app_info)) }
                TextButton(onClick = {
                    ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Termux", STORAGE_COMMAND))
                    copied = true
                    ctx.packageManager.getLaunchIntentForPackage(Termux.PACKAGE)?.let(::open)
                }) { Text(stringResource(if (copied) R.string.termux_copied else R.string.termux_copy_open)) }
            }
        }
    }
}

private const val STORAGE_COMMAND = "termux-setup-storage"
