package com.lanqi.weiassist.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lanqi.weiassist.AppViewModel
import com.lanqi.weiassist.R
import com.lanqi.weiassist.agent.AgySetup
import com.lanqi.weiassist.agent.ModelInfo
import com.lanqi.weiassist.agy.AgyChoice
import kotlinx.coroutines.delay

/**
 * Where Antigravity stands as a provider source, for its row in AI providers; null while it is being checked. Asked
 * again while it is being installed, and when its sign-in changes.
 */
@Composable
fun rememberAgyReadiness(vm: AppViewModel, setup: AgySetup): AgySetup.Readiness? {
    val signedIn by setup.signedIn.collectAsStateWithLifecycle()
    val launching by setup.launching.collectAsStateWithLifecycle()
    var readiness by remember { mutableStateOf<AgySetup.Readiness?>(null) }
    LaunchedEffect(signedIn, launching) {
        while (true) {
            readiness = vm.agyReadiness()
            if (readiness != AgySetup.Readiness.Installing) break
            delay(5_000)
        }
    }
    return readiness
}

/** Antigravity's description in the source list: what it is, or what it needs first. */
@Composable
fun agySourceDescription(r: AgySetup.Readiness?): String = stringResource(
    when (r) {
        null -> R.string.engine_checking
        is AgySetup.Readiness.Termux -> R.string.source_agy_termux
        AgySetup.Readiness.NotInstalled -> R.string.source_agy_install
        AgySetup.Readiness.Installing -> R.string.engine_agy_installing
        AgySetup.Readiness.SignedOut, AgySetup.Readiness.Ready -> R.string.source_agy_desc
    },
)

/**
 * AI providers with Antigravity as the source: its Google account (the sign-in, in the browser with a code to bring
 * back) and the model and thinking level its sessions use, from those the account offers. Installing it is in Settings.
 */
@Composable
fun AgyProviderSections(vm: AppViewModel, setup: AgySetup, readiness: AgySetup.Readiness?) {
    val signedIn by setup.signedIn.collectAsStateWithLifecycle()
    val signIn by setup.signIn.collectAsStateWithLifecycle()
    val options by setup.options.collectAsStateWithLifecycle()
    val choice by setup.choice.collectAsStateWithLifecycle()
    val installed = readiness == AgySetup.Readiness.Ready || readiness == AgySetup.Readiness.SignedOut
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    // Ask agy for its models (also how it says whether it is signed in), and the levels of the chosen one.
    var asking by remember { mutableStateOf(false) }
    var askError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(installed, signedIn, choice.model) {
        if (!installed || signedIn == false) return@LaunchedEffect
        asking = true
        askError = null
        try { vm.agyOptions() } catch (e: kotlinx.coroutines.CancellationException) {
            if (e !is kotlinx.coroutines.TimeoutCancellationException) throw e
            askError = e.message
        } catch (e: Exception) {
            if (setup.signedIn.value != false) askError = e.message ?: e.javaClass.simpleName
        } finally { asking = false }
    }

    SectionHeader(stringResource(R.string.section_provider))
    Group { AgySignIn(vm, setup, installed, signedIn, signIn) }
    if (!installed && readiness != null) Text(
        stringResource(R.string.agy_install_in_settings), style = MaterialTheme.typography.bodySmall, color = muted,
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp),
    )

    if (installed && signedIn != false) {
        SectionHeader(modelsTitle(options?.models?.size ?: 0))
        Group {
            val o = options
            if (o != null) {
                val model = choice.model?.takeIf { m -> o.models.any { it.value == m } } ?: o.model
                // The levels are those of the model agy last answered for: none for another until it has.
                val levels = o.levels.map { it.value }
                val models = o.models.map { m -> ModelInfo(m.value, m.name, if (m.value == o.model) levels else emptyList(), 0, false) }
                ModelPicker(
                    models = models, selected = models.firstOrNull { it.id == model },
                    thinkingLevel = choice.level?.takeIf { it in levels } ?: o.level,
                    onModel = { setup.choose(AgyChoice(it)) },
                    onThinking = { setup.choose(AgyChoice(o.model, it)) },
                )
            }
            if (asking) Text(stringResource(R.string.agy_asking_models), Modifier.padding(GroupContentPadding), style = MaterialTheme.typography.bodySmall, color = muted)
            askError?.let { Text(it, Modifier.padding(GroupContentPadding), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        }
        Text(
            stringResource(R.string.agy_model_hint), style = MaterialTheme.typography.bodySmall, color = muted,
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp),
        )
    }
}

/** The Google sign-in: a page in the browser, then the code it ends with. */
@Composable
private fun AgySignIn(vm: AppViewModel, setup: AgySetup, installed: Boolean, signedIn: Boolean?, signIn: AgySetup.SignIn) {
    val state = when {
        signIn is AgySetup.SignIn.Starting || signIn is AgySetup.SignIn.Waiting -> StepState.Running
        signIn is AgySetup.SignIn.Failed -> StepState.Failed
        signedIn == true -> StepState.Done
        else -> StepState.Pending
    }
    if (installed && state == StepState.Done) {
        GroupRow(
            title = stringResource(R.string.agy_signed_in), icon = R.drawable.ic_check_circle, iconTint = MaterialTheme.colorScheme.primary,
            trailing = { TextButton(onClick = { vm.signInAgy() }, Modifier.height(36.dp), contentPadding = PaddingValues(horizontal = 12.dp)) { Text(stringResource(R.string.agy_sign_in_again)) } },
        )
        return
    }
    val detail = when (signIn) {
        is AgySetup.SignIn.Waiting -> stringResource(R.string.agy_sign_in_waiting)
        is AgySetup.SignIn.Failed -> signIn.message
        else -> null
    }
    Step(stringResource(if (signedIn == true) R.string.agy_signed_in else R.string.agy_sign_in_step), state, detail) {
        if (!installed) return@Step
        if (signIn is AgySetup.SignIn.Waiting) {
            // Not saved with the screen's state: it is a credential.
            var code by remember { mutableStateOf("") }
            val send = { if (code.isNotBlank() && !signIn.checking) vm.finishAgySignIn(code) }
            OutlinedTextField(
                code, { code = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = !signIn.checking,
                label = { Text(stringResource(R.string.agy_code)) },
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { send() }),
            )
            Button(onClick = send, enabled = code.isNotBlank() && !signIn.checking) {
                Text(stringResource(if (signIn.checking) R.string.agy_code_checking else R.string.agy_code_send))
            }
            if (!signIn.checking) {
                TextButton(onClick = { vm.openUrl(signIn.url) }) { Text(stringResource(R.string.agy_open_again)) }
                TextButton(onClick = { vm.cancelAgySignIn() }) { Text(stringResource(R.string.cancel)) }
            }
        } else if (signIn !is AgySetup.SignIn.Starting) {
            if (signedIn == true) TextButton(onClick = { vm.signInAgy() }) { Text(stringResource(R.string.agy_sign_in_again)) }
            else Button(onClick = { vm.signInAgy() }) { Text(stringResource(R.string.agy_sign_in)) }
        }
    }
}
