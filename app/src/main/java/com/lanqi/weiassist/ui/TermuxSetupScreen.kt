package com.lanqi.weiassist.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lanqi.weiassist.R
import com.lanqi.weiassist.agent.Termux
import kotlinx.coroutines.delay

/**
 * Sets Linux commands up (the bash tool, for every engine): Termux itself ([TermuxSteps]), then its basic tools
 * (curl, tmux), installed from here, and a check that Termux reaches the internet. Opened from the
 * Workspaces tab ([workspaces]) it leaves out what they don't need, and closes by itself when the rest is done.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TermuxSetupScreen(termux: Termux, workspaces: Boolean = false, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val view = rememberTermuxView(termux)
    val local = view.local
    val installing by termux.installing.collectAsStateWithLifecycle()
    val installed by termux.installOutput.collectAsStateWithLifecycle()
    val progress by termux.installProgress.collectAsStateWithLifecycle()
    var inspection by remember { mutableStateOf<Termux.Inspection?>(null) }
    // Ask again whenever the screen comes back, a step was fixed, or an install ended.
    var asks by remember { mutableIntStateOf(0) }
    LaunchedEffect(view.seen, asks, installing, local.sendable) {
        if (!local.sendable || installing) return@LaunchedEffect
        inspection = null
        inspection = termux.inspect()
    }
    val i = inspection
    val answers = local.sendable && i != null && i.problem == null
    // A Termux that was installed from here has nothing of the user's in it: its tools need no question. In one they had
    // before, this upgrades their packages, so there they start it.
    LaunchedEffect(answers, i?.tools) { if (answers && i?.tools == false && installed == null && termux.installer.fresh) termux.installTools() }
    val done = answers && i!!.tools
    // Not if nothing was missing: who came to check wants to see it.
    var missing by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(done, i, local) {
        if (!local.sendable || !local.unrestricted || i != null && !done) missing = true
        else if (workspaces && done && missing) onClose()
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.termux_title)) },
                navigationIcon = { IconButton(onClick = onClose) { AppIcon(R.drawable.ic_arrow_back, stringResource(R.string.back)) } },
            )
        },
    ) { inner ->
        Column(Modifier.fillMaxSize().padding(inner).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            Text(
                stringResource(R.string.termux_setup_intro), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
            )

            TermuxSteps(
                termux, local, problem = i?.problem, asking = local.sendable && i == null && !installing,
                onPermission = view.refresh, onRecheck = { asks++ },
            )

            SectionHeader(stringResource(R.string.termux_section_tools))
            Group {
                Step(
                    stringResource(R.string.termux_step_tools),
                    when {
                        installing -> StepState.Running
                        !answers -> StepState.Pending
                        i!!.tools -> StepState.Done
                        else -> StepState.Failed
                    },
                    detail = when {
                        installing -> when (progress?.stage) {
                            Termux.InstallStage.Update -> stringResource(R.string.termux_install_stage_update)
                            Termux.InstallStage.Upgrade -> stringResource(R.string.termux_install_stage_upgrade)
                            Termux.InstallStage.Install -> stringResource(R.string.termux_install_stage_install)
                            Termux.InstallStage.Mirror -> stringResource(R.string.termux_install_stage_mirror, progress?.mirror.orEmpty())
                            null -> stringResource(R.string.termux_installing)
                        }
                        answers && !i!!.tools -> stringResource(R.string.termux_step_tools_hint)
                        else -> null
                    },
                ) {
                    if (installing) InstallProgressLine(progress)
                    if (answers && !i!!.tools && !installing) FilledTonalButton(onClick = termux::installTools) { Text(stringResource(R.string.termux_install)) }
                }
                if (!workspaces) GroupDivider()
                if (!workspaces) Step(
                    stringResource(R.string.termux_step_network),
                    when {
                        !answers || !i!!.curl -> StepState.Pending
                        i.network != null -> StepState.Done
                        else -> StepState.Failed
                    },
                    detail = if (answers && i!!.curl && i.network == null) stringResource(R.string.termux_step_network_hint) else null,
                )
                if (!workspaces) GroupDivider()
                if (!workspaces) StorageStep(local)
            }

            Column(Modifier.padding(horizontal = 4.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                    // Only the battery question is left, which some phones don't let the user settle.
                    workspaces && done -> Button(onClick = onClose) { Text(stringResource(R.string.ws_setup_continue)) }
                    i?.ready == true && local.unrestricted -> Text(stringResource(R.string.termux_ready_all), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
                    i?.ready == true -> Text(stringResource(R.string.termux_ready_restricted), style = MaterialTheme.typography.bodyMedium)
                    installed?.first == false && !installing -> Text(stringResource(R.string.termux_install_failed), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
                if (local.sendable && !installing) TextButton(onClick = { termux.installer.askAnyway(); asks++ }) { Text(stringResource(R.string.termux_check_again)) }
                DetailsLog(if (installing) progress?.log.orEmpty() else installed?.second.orEmpty())
            }
        }
    }
}

/** Under a running install: what Termux printed last, and how long it has been going (ticking each second). */
@Composable
private fun InstallProgressLine(progress: Termux.InstallProgress?) {
    val since = progress?.since ?: return
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(since) { while (true) { now = System.currentTimeMillis(); delay(1_000) } }
    progress.line.takeIf { it.isNotEmpty() }?.let {
        Text(
            it, fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    val sec = ((now - since) / 1000).coerceAtLeast(0)
    Text(
        stringResource(R.string.termux_install_elapsed, "%d:%02d".format(sec / 60, sec % 60)),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
