package com.lanqi.weiassist.ui

import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.lanqi.weiassist.R
import com.lanqi.weiassist.agent.AuthMethod
import com.lanqi.weiassist.agent.PendingPrompt
import com.lanqi.weiassist.agent.ProviderInfo
import com.lanqi.weiassist.agent.SignInState

/** Step 1: pick how to connect ([ConnectPicker], at [step]); the greeting only on its first step. */
@Composable
fun WelcomeScreen(
    providers: List<ProviderInfo>, piVersion: String?, error: String?, step: String, onStep: (String) -> Unit,
    onPick: (String, AuthMethod) -> Unit, onCustom: () -> Unit, onGateway: suspend () -> String?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (step == CONNECT_START) {
            Text(stringResource(R.string.welcome_title), style = MaterialTheme.typography.headlineMedium)
            Text(stringResource(R.string.welcome_body, piVersion.orEmpty()), style = MaterialTheme.typography.bodyLarge)
        }
        if (providers.isEmpty()) {
            CircularProgressIndicator()
            return@Column
        }
        error?.let { Text(stringResource(R.string.last_error, it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        ConnectPicker(providers, step, onStep, onPick, onCustom) {
            // Gateway installed and serving: use its providers instead of signing in here.
            if (rememberGatewayStatus() == GatewayStatus.Serving) {
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                var problem by androidx.compose.runtime.remember { mutableStateOf<String?>(null) }
                GroupDivider()
                GroupRow(title = stringResource(R.string.welcome_gateway), description = problem ?: stringResource(R.string.connect_gateway_desc),
                    onClick = { scope.launch { problem = onGateway() } }, trailing = { Chevron() })
            }
        }
    }
}

/**
 * What the app knows about a provider beyond Pi's name and auth methods: where its API keys are made
 * and how they start. Optional: a provider Pi offers that isn't listed still gets generic sign-in text.
 * OpenAI and DeepSeek keep their own wording (billing there trips people up).
 */
private data class ProviderGuide(
    val keysPage: String,
    val keyPrefix: String? = null,
    val keyTitle: Int? = null, val keySteps: List<Int>? = null,
)

private val GUIDES = mapOf(
    "openai" to ProviderGuide("https://platform.openai.com/api-keys", "sk-",
        R.string.key_title, listOf(R.string.key_step1, R.string.key_step2)),
    "deepseek" to ProviderGuide("https://platform.deepseek.com/api_keys", "sk-",
        R.string.key_title_deepseek, listOf(R.string.key_deepseek_step1, R.string.key_deepseek_step2)),
    // Zen: pay per use. Go: a monthly subscription; both use an API key made at opencode.ai.
    "opencode" to ProviderGuide("https://opencode.ai/auth"),
    "opencode-go" to ProviderGuide("https://opencode.ai/auth"),
    "anthropic" to ProviderGuide("https://console.anthropic.com/settings/keys", "sk-ant-"),
    "google" to ProviderGuide("https://aistudio.google.com/apikey", "AIza"),
    "openrouter" to ProviderGuide("https://openrouter.ai/settings/keys", "sk-or-"),
    "xai" to ProviderGuide("https://console.x.ai", "xai-"),
    "moonshotai" to ProviderGuide("https://platform.moonshot.ai/console/api-keys", "sk-"),
    "moonshotai-cn" to ProviderGuide("https://platform.moonshot.cn/console/api-keys", "sk-"),
    "mistral" to ProviderGuide("https://console.mistral.ai/api-keys"),
)

private fun siteOf(url: String) = runCatching { java.net.URI(url).host }.getOrNull() ?: url

/**
 * Step 2: whatever Pi's sign-in asks or says next, for any provider (its AuthPrompt and AuthEvent types). The app adds
 * only explanations: where API keys are made ([GUIDES]) and what happens in the browser.
 */
@Composable
fun SignInScreen(provider: ProviderInfo?, method: AuthMethod, s: SignInState, onOpen: () -> Unit, onAnswer: (String) -> Unit, onCancel: () -> Unit) {
    val uri = LocalUriHandler.current
    val prompt = s.prompt
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // What Pi explains along the way (e.g. Amazon Bedrock), with its links.
        s.info?.let { info ->
            Text(info.message, style = MaterialTheme.typography.bodyMedium)
            info.links.forEach { (label, url) -> TextButton(onClick = { uri.openUri(url) }) { Text(label) } }
        }
        when {
            prompt?.type == "secret" -> key(prompt.id) { ApiKeySignIn(provider, prompt, onAnswer) }
            prompt?.type == "select" -> SelectPrompt(provider, prompt, onAnswer)
            prompt?.type == "text" -> key(prompt.id) { TextPrompt(provider, prompt, onAnswer) }
            s.userCode != null -> DeviceCodeSignIn(provider, s.userCode!!, siteOf(s.authUrl.orEmpty()), s.progress, onOpen)
            method.type == "oauth" && s.authUrl != null -> BrowserSignIn(provider, s.progress, prompt, onOpen, onAnswer)
            else -> {
                SignInTitle(provider)
                Waiting(s.progress ?: stringResource(if (method.type == "oauth") R.string.preparing_page else R.string.signin_wait))
            }
        }
        TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
    }
}

@Composable
private fun SignInTitle(provider: ProviderInfo?) =
    Text(stringResource(R.string.device_title, provider?.name ?: "…"), style = MaterialTheme.typography.headlineSmall)

@Composable
private fun Waiting(text: String) = Row(verticalAlignment = Alignment.CenterVertically) {
    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
    Text("  $text")
}

/** One of Pi's choices: its own words, except the two ways to sign in, which the app explains. */
@Composable
private fun SelectPrompt(provider: ProviderInfo?, prompt: PendingPrompt, onAnswer: (String) -> Unit) {
    SignInTitle(provider)
    Text(prompt.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Group {
        prompt.options.forEachIndexed { i, o ->
            if (i > 0) GroupDivider()
            val known = when (o.id) {
                "browser" -> R.string.flow_browser to R.string.flow_browser_desc
                "device_code", "device-code" -> R.string.flow_code to R.string.flow_code_desc
                else -> null
            }
            GroupRow(
                title = known?.let { stringResource(it.first) } ?: o.label, description = known?.let { stringResource(it.second) } ?: o.description,
                onClick = { onAnswer(o.id) }, trailing = { Chevron() },
            )
        }
    }
}

/** A plain question (an account id, an address). May be left empty: Pi's optional ones say so. */
@Composable
private fun TextPrompt(provider: ProviderInfo?, prompt: PendingPrompt, onAnswer: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    SignInTitle(provider)
    Text(prompt.message, style = MaterialTheme.typography.bodyMedium)
    OutlinedTextField(
        text, { text = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        placeholder = prompt.placeholder?.let { { Text(it) } },
    )
    Button(onClick = { onAnswer(text.trim()) }) { Text(stringResource(R.string.signin_continue)) }
}

/** Pi opened the sign-in page; we wait for Chrome to come back to Pi's server on 127.0.0.1. */
@Composable
private fun BrowserSignIn(provider: ProviderInfo?, progress: String?, prompt: PendingPrompt?, onReopen: () -> Unit, onPaste: (String) -> Unit) {
    var showPaste by rememberSaveable { mutableStateOf(false) }
    var pasted by rememberSaveable { mutableStateOf("") }
    val chatgpt = provider?.id == "openai" || provider?.id == "openai-codex"
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (chatgpt) Text(stringResource(R.string.sub_title), style = MaterialTheme.typography.headlineSmall) else SignInTitle(provider)
        Steps(listOf(
            if (chatgpt) stringResource(R.string.sub_step1) else stringResource(R.string.sub_step1_generic, provider?.name ?: "…"),
            stringResource(when (provider?.id) { "openai-codex" -> R.string.sub_step2_codex; "openai" -> R.string.sub_step2; else -> R.string.sub_step2_generic }),
            stringResource(R.string.sub_step3),
        ))
        Waiting(progress ?: stringResource(R.string.waiting_chrome))
        OutlinedButton(onClick = onReopen) { Text(stringResource(R.string.reopen_page)) }
        // Pi races its callback server against this manual step; it only appears while Pi is asking.
        if (prompt?.type == "manual_code") {
            TextButton(onClick = { showPaste = !showPaste }) { Text(stringResource(if (showPaste) R.string.collapse else R.string.chrome_no_return)) }
            if (showPaste) {
                Text(stringResource(R.string.paste_hint, prompt.placeholder ?: "http://127.0.0.1:1455"),
                    style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(pasted, { pasted = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.callback_url)) })
                Button(onClick = { onPaste(pasted) }, enabled = pasted.isNotBlank()) { Text(stringResource(R.string.use_this_url)) }
            }
        }
    }
}

/**
 * Pi got a code from the provider and polls until the user approves it on the provider's page. The page is opened by
 * the user (the code is shown first, and copied on the way).
 */
@Composable
private fun DeviceCodeSignIn(provider: ProviderInfo?, userCode: String, site: String, progress: String?, onOpen: () -> Unit) {
    val ctx = LocalContext.current
    SignInTitle(provider)
    Steps(listOf(
        stringResource(R.string.device_step1, site),
        stringResource(when (provider?.id) { "openai-codex" -> R.string.device_step2_codex; "xai" -> R.string.device_step2; else -> R.string.device_step2_generic }),
        stringResource(R.string.device_step3),
    ))
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.device_code), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SelectionContainer {
                Text(userCode, style = MaterialTheme.typography.headlineMedium, fontFamily = FontFamily.Monospace)
            }
        }
    }
    Button(onClick = { copyText(ctx, userCode); onOpen() }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.device_open, site)) }
    Waiting(progress ?: stringResource(R.string.device_waiting, site))
}

/** Pi asks for a "secret" (an API key); the user pastes it. */
@Composable
private fun ApiKeySignIn(provider: ProviderInfo?, prompt: PendingPrompt, onSubmit: (String) -> Unit) {
    var key by rememberSaveable { mutableStateOf("") }
    val uri = LocalUriHandler.current
    val name = provider?.name ?: "…"
    val g = GUIDES[provider?.id]
    val prefix = g?.keyPrefix
    val wrongPrefix = prefix != null && key.isNotBlank() && !key.trim().startsWith(prefix)
    Text(g?.keyTitle?.let { stringResource(it) } ?: stringResource(R.string.key_title_generic, name), style = MaterialTheme.typography.headlineSmall)
    Steps(
        (g?.keySteps?.map { stringResource(it) } ?: listOf(
            stringResource(R.string.key_generic_step1, g?.let { siteOf(it.keysPage) } ?: name),
            stringResource(R.string.key_generic_step2),
        )) + stringResource(R.string.key_step3),
    )
    g?.let { OutlinedButton(onClick = { uri.openUri(it.keysPage) }) { Text(stringResource(R.string.open_keys_page)) } }
    OutlinedTextField(
        key, { key = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
        label = { Text(prompt.message) }, placeholder = { Text((prefix ?: "") + "…") }, modifier = Modifier.fillMaxWidth(),
        isError = wrongPrefix,
        supportingText = if (wrongPrefix) { { Text(stringResource(R.string.key_prefix_hint, name, prefix!!)) } } else null,
    )
    Button(onClick = { onSubmit(key.trim()) }, enabled = key.isNotBlank() && !wrongPrefix) { Text(stringResource(R.string.connect)) }
}

@Composable
private fun Steps(lines: List<String>) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            lines.forEachIndexed { i, s -> Text("${i + 1}. $s", style = MaterialTheme.typography.bodyMedium) }
        }
    }
    Spacer(Modifier.height(0.dp))
}
