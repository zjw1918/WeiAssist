package com.lanqi.weiassist.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lanqi.weiassist.AppViewModel
import com.lanqi.weiassist.R
import com.lanqi.weiassist.agent.AgySetup
import com.lanqi.weiassist.agent.Termux
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Sets Google's Antigravity up from the app: Termux itself ([TermuxSteps]), agy's own installer, and agy's tool
 * permission ([AgySetup]). Its Google account and model are provider business: AI providers, with Antigravity chosen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgySetupScreen(vm: AppViewModel, termux: Termux, setup: AgySetup, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val view = rememberTermuxView(termux)
    val local = view.local
    var resumed by remember { mutableStateOf(true) }
    LifecycleResumeEffect(Unit) { resumed = true; onPauseOrDispose { resumed = false } }

    val launching by setup.launching.collectAsStateWithLifecycle()
    var status by remember { mutableStateOf<AgySetup.Status?>(null) }
    LaunchedEffect(view.seen, resumed, launching, local.sendable) {
        while (resumed && local.sendable) {
            val s = setup.status()
            status = s
            if (!launching && !s.installing) break
            delay(3_000)
        }
    }
    val s = status
    val installing = launching || s?.installing == true
    val installed = s?.version != null && !installing

    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.agy_setup_title)) },
                navigationIcon = { IconButton(onClick = onClose) { AppIcon(R.drawable.ic_arrow_back, stringResource(R.string.back)) } },
            )
        },
    ) { inner ->
        Column(Modifier.fillMaxSize().padding(inner).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            Text(
                stringResource(R.string.agy_setup_intro), style = MaterialTheme.typography.bodyMedium, color = muted,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
            )

            TermuxSteps(
                termux, local, problem = s?.termuxProblem, asking = local.sendable && s == null,
                onPermission = view.refresh, onRecheck = { status = null; view.refresh() },
            )

            val answers = local.sendable && s != null && s.termuxProblem == null
            SectionHeader(stringResource(R.string.agy_title))
            Group {
                Step(
                    s?.version?.let { stringResource(R.string.agy_step_installed, it) } ?: stringResource(R.string.agy_step_install),
                    when {
                        installing -> StepState.Running
                        s?.failedCode != null -> StepState.Failed
                        installed -> StepState.Done
                        else -> StepState.Pending
                    },
                    detail = when {
                        installing -> stringResource(R.string.agy_installing)
                        s?.failedCode != null -> stringResource(R.string.agy_install_failed, s.failedCode!!)
                        else -> null
                    },
                ) {
                    if (answers && !installing) {
                        if (s?.version == null) Button(onClick = { vm.installAgy() }) { Text(stringResource(if (s?.failedCode != null) R.string.agy_retry else R.string.agy_install)) }
                        else TextButton(onClick = { vm.installAgy() }) { Text(stringResource(R.string.agy_update)) }
                    }
                }
            }
            DetailsLog(s?.log.orEmpty())

            if (installed && answers) ToolPermission(vm, setup)
            if (installed) Text(
                stringResource(R.string.agy_next_providers), style = MaterialTheme.typography.bodyMedium, color = muted,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 16.dp),
            )
        }
    }
}

/** agy's own tool permission: what it does without asking first. In its settings file, for all its sessions. */
@Composable
private fun ToolPermission(vm: AppViewModel, setup: AgySetup) {
    val current by setup.toolPermission.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    // Read the file each time: the user may have changed it in agy itself.
    LaunchedEffect(Unit) { setup.readToolPermission() }
    SectionHeader(stringResource(R.string.agy_tool_permission))
    Group {
        AgySetup.TOOL_PERMISSIONS.forEachIndexed { i, v ->
            if (i > 0) GroupDivider()
            val (title, description) = TOOL_PERMISSION_TEXT[v] ?: (null to null)
            GroupRow(
                title = title?.let { stringResource(it) } ?: v,
                description = description?.let { stringResource(it) },
                onClick = if (saving != null || v == current) null else { {
                    saving = v
                    error = null
                    scope.launch { error = vm.setAgyToolPermission(v); saving = null }
                } },
                trailing = {
                    if (saving == v) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else RadioButton(selected = v == current, onClick = null, enabled = saving == null)
                },
            )
        }
    }
    Column(Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        error?.let { Text(stringResource(R.string.agy_tool_permission_failed, it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        // Set in agy itself to something the app doesn't list.
        current?.takeIf { it !in AgySetup.TOOL_PERMISSIONS }?.let {
            Text(stringResource(R.string.agy_tool_permission_other, it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(stringResource(R.string.agy_tool_permission_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** agy's tool permissions in the user's words: name and what it does. */
private val TOOL_PERMISSION_TEXT = mapOf(
    "request-review" to (R.string.agy_tp_request_review to R.string.agy_tp_request_review_desc),
    "always-proceed" to (R.string.agy_tp_always_proceed to R.string.agy_tp_always_proceed_desc),
    "strict" to (R.string.agy_tp_strict to R.string.agy_tp_strict_desc),
    "proceed-in-sandbox" to (R.string.agy_tp_sandbox to R.string.agy_tp_sandbox_desc),
)

internal const val AGY_ENGINE = "agy"
