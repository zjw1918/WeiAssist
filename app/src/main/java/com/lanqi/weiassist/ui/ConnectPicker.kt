package com.lanqi.weiassist.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.lanqi.weiassist.R
import com.lanqi.weiassist.agent.AuthMethod
import com.lanqi.weiassist.agent.ProviderInfo

/** Where [ConnectPicker] starts: account or API key. Its other steps are "oauth" and "api_key". */
const val CONNECT_START = ""
/** A list longer than this gets a search field. */
private const val SEARCH_FROM = 8

/**
 * Connecting a provider, one short question at a time, as Pi's own /login asks: account or API key, then which
 * provider; anything more, Pi asks itself (see [SignInScreen]). [step] is kept by the caller, so cancelling a
 * sign-in comes back to the same list. [onClose]: Back on the first step (null: there is nowhere to go back to).
 * [more]: the caller's extra rows on the first step.
 */
@Composable
fun ConnectPicker(
    providers: List<ProviderInfo>, step: String, onStep: (String) -> Unit, onPick: (String, AuthMethod) -> Unit,
    onCustom: () -> Unit, onClose: (() -> Unit)? = null, more: @Composable () -> Unit = {},
) {
    val builtIn = providers.filter { !it.custom }
    fun offering(type: String) = builtIn.filter { p -> p.methods.any { it.type == type } }
    val back: (() -> Unit)? = when {
        step != CONNECT_START -> { { onStep(CONNECT_START) } }
        else -> onClose
    }
    BackHandler(enabled = back != null) { back?.invoke() }
    Column {
        when {
            step == "oauth" || step == "api_key" -> {
                val account = step == "oauth"
                StepTitle(stringResource(if (account) R.string.connect_account else R.string.connect_key), back)
                Text(
                    stringResource(if (account) R.string.connect_account_hint else R.string.connect_key_hint), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 12.dp),
                )
                ProviderList(offering(step), step) { p -> onPick(p.id, p.methods.first { it.type == step }) }
            }
            else -> {
                StepTitle(stringResource(R.string.connect_title), back)
                Group {
                    GroupRow(
                        title = stringResource(R.string.connect_account), description = offering("oauth").joinToString(", ") { it.name },
                        onClick = { onStep("oauth") }, trailing = { Chevron() },
                    )
                    GroupDivider()
                    val keyed = offering("api_key")
                    GroupRow(
                        title = stringResource(R.string.connect_key),
                        description = stringResource(R.string.connect_key_desc, keyed.take(3).joinToString(", ") { it.name }, (keyed.size - 3).coerceAtLeast(0)),
                        onClick = { onStep("api_key") }, trailing = { Chevron() },
                    )
                    GroupDivider()
                    GroupRow(
                        title = stringResource(R.string.connect_custom), description = stringResource(R.string.connect_custom_desc),
                        onClick = onCustom, trailing = { Chevron() },
                    )
                    more()
                }
            }
        }
    }
}

@Composable
private fun StepTitle(text: String, onBack: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) IconButton(onClick = onBack, modifier = Modifier.offset(x = (-12).dp)) {
            AppIcon(R.drawable.ic_arrow_back, stringResource(R.string.back), Modifier.size(24.dp))
        }
        Text(text, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
fun Chevron() = AppIcon(R.drawable.ic_chevron_right, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)

/** Providers, one line each: the name, and on the end whether it is connected this way, else the plan it uses. */
@Composable
private fun ProviderList(providers: List<ProviderInfo>, type: String, onPick: (ProviderInfo) -> Unit) {
    var query by rememberSaveable(type) { mutableStateOf("") }
    val long = providers.size > SEARCH_FROM
    val shown = if (long) providers.filter { query.isBlank() || query.trim().lowercase() in "${it.name} ${it.id}".lowercase() } else providers
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (long) OutlinedTextField(
            query, { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.connect_search)) },
        )
        if (shown.isEmpty()) Text(stringResource(R.string.connect_no_match), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(4.dp))
        else Group {
            shown.forEachIndexed { i, p ->
                if (i > 0) GroupDivider()
                val connected = p.credential == type
                val note = when {
                    connected -> R.string.connect_connected
                    type == "oauth" -> subscriptionName(p.id)
                    p.id == "opencode-go" -> R.string.connect_go_note // an API key, but a monthly plan
                    else -> null
                }
                Row(
                    Modifier.fillMaxWidth().clickable { onPick(p) }.heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(p.name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    note?.let {
                        Text(stringResource(it), style = MaterialTheme.typography.bodySmall,
                            color = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

/** The plan an account sign-in uses, where the provider's name doesn't say it. */
fun subscriptionName(provider: String): Int? = when (provider) {
    "openai", "openai-codex" -> R.string.auth_subscription
    "xai" -> R.string.auth_subscription_xai
    else -> null
}
