package com.lanqi.weiassist.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lanqi.weiassist.AppViewModel
import com.lanqi.weiassist.R
import com.lanqi.weiassist.agent.GatewayLink
import com.lanqi.weiassist.agent.MagpieSetup
import com.lanqi.weiassist.agent.Termux
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Sets the AI gateway up: Termux itself ([TermuxSteps]), magpie's own installer and updates, turning it on and off, and
 * where to reach it. Its providers and sign-ins are in its own console, opened from here.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GatewaySetupScreen(vm: AppViewModel, termux: Termux, setup: MagpieSetup, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val view = rememberTermuxView(termux)
    val local = view.local
    var resumed by remember { mutableStateOf(true) }
    LifecycleResumeEffect(Unit) { resumed = true; onPauseOrDispose { resumed = false } }

    val launching by setup.launching.collectAsStateWithLifecycle()
    val enabled by setup.enabled.collectAsStateWithLifecycle()
    var status by remember { mutableStateOf<MagpieSetup.Status?>(null) }
    var serving by remember { mutableStateOf<Boolean?>(null) }
    var switching by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // Asked again every few seconds while the screen is in front: an install or update runs, or the gateway starts.
    LaunchedEffect(view.seen, resumed, local.sendable) {
        while (resumed && local.sendable) {
            status = setup.status()
            serving = withContext(Dispatchers.IO) { GatewayLink.serving() }
            delay(3_000)
        }
    }
    val s = status
    val installing = launching || s?.installing == true
    val installed = s?.version != null && !installing
    val scope = rememberCoroutineScope()

    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.gateway_title)) },
                navigationIcon = { IconButton(onClick = onClose) { AppIcon(R.drawable.ic_arrow_back, stringResource(R.string.back)) } },
            )
        },
    ) { inner ->
        Column(Modifier.fillMaxSize().padding(inner).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            Text(
                stringResource(R.string.gateway_setup_intro), style = MaterialTheme.typography.bodyMedium, color = muted,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
            )

            TermuxSteps(
                termux, local, problem = s?.termuxProblem, asking = local.sendable && s == null,
                onPermission = view.refresh, onRecheck = { status = null; view.refresh() },
            )

            val answers = local.sendable && s != null && s.termuxProblem == null
            SectionHeader(stringResource(R.string.gateway_row))
            Group {
                Step(
                    s?.version?.let { stringResource(R.string.gateway_step_installed, it) } ?: stringResource(R.string.gateway_step_install),
                    when {
                        installing -> StepState.Running
                        s?.failedCode != null -> StepState.Failed
                        installed -> StepState.Done
                        else -> StepState.Pending
                    },
                    detail = when {
                        installing -> stringResource(R.string.gateway_installing)
                        s?.failedCode != null -> stringResource(R.string.gateway_install_failed, s.failedCode!!)
                        else -> null
                    },
                ) {
                    if (answers && !installing) {
                        if (s?.version == null) Button(onClick = { vm.installMagpie() }) { Text(stringResource(if (s?.failedCode != null) R.string.gateway_retry else R.string.gateway_install)) }
                        else TextButton(onClick = { vm.installMagpie() }) { Text(stringResource(R.string.gateway_update)) }
                    }
                }
            }
            DetailsLog(s?.log.orEmpty())

            if (installed && answers) {
                SectionHeader(stringResource(R.string.gateway_section_serve))
                Group {
                    GroupRow(
                        title = stringResource(R.string.gateway_switch),
                        description = when {
                            !enabled -> stringResource(R.string.gateway_switch_hint)
                            // Something answers, but not the app's magpie: the old Gateway app, or one the user started.
                            serving == true && !s.running -> stringResource(R.string.gateway_state_other)
                            serving == true -> stringResource(R.string.gateway_running)
                            s.running -> stringResource(R.string.gateway_state_not_answering)
                            else -> stringResource(R.string.gateway_state_starting)
                        },
                        descriptionColor = if (enabled && serving == true && !s.running) MaterialTheme.colorScheme.error else muted,
                        onClick = if (switching) null else { {
                            switching = true
                            error = null
                            scope.launch { error = vm.setGatewayOn(!enabled); status = setup.status(); switching = false }
                        } },
                        trailing = {
                            if (switching) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            else Switch(checked = enabled, onCheckedChange = null)
                        },
                    )
                }
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp))
                }
                if (enabled && serving == true && s.running) Addresses()
                if (enabled && serving == true) {
                    Column(Modifier.padding(horizontal = 4.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilledTonalButton(onClick = vm::openGatewayConsole) { Text(stringResource(R.string.gateway_console)) }
                        Text(stringResource(R.string.gateway_console_hint), style = MaterialTheme.typography.bodySmall, color = muted)
                    }
                }
                if (s.serveLog.isNotBlank()) {
                    Text(
                        stringResource(R.string.gateway_serve_output), style = MaterialTheme.typography.bodySmall, color = muted,
                        modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                    )
                    DetailsLog(s.serveLog)
                }
            }
        }
    }
}

/** Where this phone and the devices on its network reach the gateway. */
@Composable
private fun Addresses() {
    val mono = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp)
    val lan = remember { lanAddress() }
    SelectionContainer {
        Column(Modifier.padding(horizontal = 4.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.gateway_this_phone, GatewayLink.ORIGIN), style = mono)
            Text(
                if (lan != null) stringResource(R.string.gateway_network, "http://$lan:${GatewayLink.PORT}")
                else stringResource(R.string.gateway_no_network),
                style = mono,
            )
        }
    }
}
