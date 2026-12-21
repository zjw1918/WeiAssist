package com.lanqi.weiassist.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.lanqi.weiassist.AppViewModel
import com.lanqi.weiassist.R
import com.lanqi.weiassist.agent.GatewayLink
import com.lanqi.weiassist.agent.ProviderSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * The AI gateway in Settings: magpie, run in Termux ([MagpieSetup]: providers, subscriptions, routing and format
 * translation for this phone and its network). A row saying whether it is set up and on; its setup screen does the rest.
 */
@Composable
fun GatewaySection(vm: AppViewModel, openSetup: () -> Unit) {
    val gw = rememberGatewayStatus(vm)
    Group {
        GroupRow(
            title = stringResource(R.string.gateway_row), icon = R.drawable.ic_sparkle,
            description = stringResource(
                when (gw) {
                    GatewayStatus.Checking -> R.string.gateway_checking
                    GatewayStatus.NotInstalled -> R.string.gateway_not_installed
                    GatewayStatus.Off -> R.string.gateway_off
                    GatewayStatus.Serving -> R.string.gateway_running
                },
            ),
            onClick = openSetup,
            trailing = { AppIcon(R.drawable.ic_chevron_right, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) },
        )
    }
    Text(
        stringResource(R.string.gateway_why), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp),
    )
}

enum class GatewayStatus {
    Checking, NotInstalled, Off, Serving;

    companion object {
        /** Whether a gateway answers on loopback, where it needs no key; else whether magpie is installed in Termux, as last seen. */
        fun check(installed: Boolean): GatewayStatus = when {
            GatewayLink.serving() -> Serving
            installed -> Off
            else -> NotInstalled
        }
    }
}

/** This phone's IPv4 address on a local network, preferring Wi-Fi; null if it has none. */
internal fun lanAddress(): String? = runCatching {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
}.getOrNull()

/** Whether a gateway answers on this phone, checked every few seconds while the screen is in front. */
@Composable
fun rememberGatewayServing(): Boolean {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var serving by remember { mutableStateOf(false) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                serving = withContext(Dispatchers.IO) { GatewayLink.serving() }
                delay(3_000)
            }
        }
    }
    return serving
}

/** The gateway's status, checked every few seconds while the screen is in front (it may stop or start meanwhile). */
@Composable
fun rememberGatewayStatus(vm: AppViewModel): GatewayStatus {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val setup = vm.magpieSetup
    val version = setup?.version?.collectAsStateWithLifecycle()?.value
    var gw by remember { mutableStateOf(GatewayStatus.Checking) }
    // Installed as Termux last said: asked once here when the app doesn't know yet (its setup screen asks each time).
    LaunchedEffect(setup) { if (setup != null && setup.version.value == null) runCatching { setup.status() } }
    LaunchedEffect(lifecycle, version) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                gw = withContext(Dispatchers.IO) { GatewayStatus.check(version != null) }
                delay(3_000)
            }
        }
    }
    return gw
}

/**
 * Where the assistant's AI providers come from (top of the Providers tab): WeiAssist's own, or the AI gateway, which
 * then carries every engine's requests, or Antigravity ([agy]: its readiness, null if this build has no agy), which
 * brings its own Google account and models and so is also the engine new sessions use ([agyOn]). Only the user
 * switches; the gateway must be set up (Settings) and serving models to be chosen (a tap turns it on), and Antigravity
 * installed (Settings).
 */
@Composable
fun ProviderSourcePicker(
    vm: com.lanqi.weiassist.AppViewModel, source: ProviderSource,
    agyOn: Boolean = false, agy: com.lanqi.weiassist.agent.AgySetup.Readiness? = null, hasAgy: Boolean = false,
) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val gw = rememberGatewayStatus(vm)
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val check: @Composable (Boolean) -> Unit = { on ->
        if (on) androidx.compose.foundation.layout.Box(
            Modifier.size(28.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center,
        ) {
            AppIcon(R.drawable.ic_check_circle, stringResource(R.string.provider_in_use), Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
        }
    }
    Group {
        GroupRow(
            title = stringResource(R.string.source_weiassist), icon = R.drawable.ic_sparkle,
            description = stringResource(R.string.source_weiassist_desc),
            onClick = if (source == ProviderSource.WeiAssist && !agyOn || busy) null else { {
                error = null
                scope.launch { if (vm.selectSource(ProviderSource.WeiAssist) == null) vm.useAgy(false) }
            } },
            trailing = { check(source == ProviderSource.WeiAssist && !agyOn) },
        )
        GroupDivider()
        val on = source == ProviderSource.Gateway && !agyOn
        GroupRow(
            title = stringResource(R.string.source_gateway), icon = R.drawable.ic_sparkle,
            description = error ?: stringResource(
                when {
                    gw == GatewayStatus.NotInstalled -> R.string.source_gateway_get
                    gw == GatewayStatus.Off -> if (on) R.string.source_gateway_stopped else R.string.source_gateway_off
                    else -> R.string.source_gateway_desc
                },
            ),
            descriptionColor = if (error != null || on && gw == GatewayStatus.Off) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            onClick = {
                when {
                    busy || gw == GatewayStatus.NotInstalled || gw == GatewayStatus.Checking -> Unit
                    // The gateway is still the source of WeiAssist's providers: only Antigravity steps back.
                    agyOn && source == ProviderSource.Gateway && gw == GatewayStatus.Serving -> vm.useAgy(false)
                    on && gw == GatewayStatus.Serving -> vm.openGatewayConsole()
                    else -> {
                        busy = true
                        error = null
                        scope.launch {
                            // Off: turn it on, and wait for it to answer (magpie takes a few seconds), then choose it.
                            if (gw == GatewayStatus.Off) {
                                error = vm.setGatewayOn(true)
                                if (error == null) for (i in 1..20) { if (withContext(Dispatchers.IO) { GatewayLink.serving() }) break; delay(1_000) }
                            }
                            if (error == null && !on) {
                                error = runCatching { vm.selectSource(ProviderSource.Gateway) }.getOrElse { it.message ?: it.javaClass.simpleName }
                                if (error == null) vm.useAgy(false)
                            }
                            busy = false
                        }
                    }
                }
            },
            trailing = {
                if (busy) androidx.compose.material3.CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else check(on)
            },
        )
        if (hasAgy) {
            GroupDivider()
            // Installed (signed in or not: the sign-in is below once it is chosen) to be chosen.
            val usable = agy == com.lanqi.weiassist.agent.AgySetup.Readiness.Ready || agy == com.lanqi.weiassist.agent.AgySetup.Readiness.SignedOut
            GroupRow(
                title = stringResource(R.string.source_agy), icon = R.drawable.ic_sparkle,
                description = agySourceDescription(agy),
                descriptionColor = if (agy is com.lanqi.weiassist.agent.AgySetup.Readiness.Termux) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                onClick = if (agyOn || !usable || busy) null else { { error = null; vm.useAgy(true) } },
                trailing = { check(agyOn) },
            )
        }
    }
    // In use: its models as it serves them now (sign-ins added or removed in its console), each time this tab opens.
    val refresh = source == ProviderSource.Gateway && gw == GatewayStatus.Serving
    LaunchedEffect(refresh) { if (refresh) runCatching { vm.refreshGateway() } }
}
