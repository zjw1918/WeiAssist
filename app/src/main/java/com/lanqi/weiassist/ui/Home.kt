package com.lanqi.weiassist.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lanqi.weiassist.AppViewModel
import com.lanqi.weiassist.R
import com.lanqi.weiassist.agent.AgentState

enum class Tab(@StringRes val label: Int, @DrawableRes val icon: Int) {
    Sessions(R.string.tab_sessions, R.drawable.ic_forum),
    /** Only when the user turned agent workspaces on. */
    Workspaces(R.string.tab_workspaces, R.drawable.ic_terminal),
    Providers(R.string.tab_providers, R.drawable.ic_sparkle),
    Settings(R.string.tab_settings, R.drawable.ic_settings),
}

/**
 * The signed-in app: its tabs (Sessions, AI providers, Settings, and Workspaces when turned on) on a bottom bar. An open session
 * takes the whole screen, as a chat does; Back returns to the list. The tab is the caller's, so it
 * survives a sign-in started from the AI providers tab (which replaces this screen meanwhile).
 */
@Composable
fun HomeScreen(vm: AppViewModel, s: AgentState, tab: Tab, onTab: (Tab) -> Unit) {
    // Kept here so the list keeps its place while a session is open.
    val sessionList = rememberLazyListState()
    val openId by vm.openId.collectAsStateWithLifecycle()
    if (openId != null) {
        val session by vm.session.collectAsStateWithLifecycle()
        SessionScreen(vm, session)
        return
    }
    val openPane by vm.openPane.collectAsStateWithLifecycle()
    val workspacesOn by vm.workspacesOn.collectAsStateWithLifecycle()
    openPane?.takeIf { workspacesOn }?.let { PaneScreen(vm, it); return }
    BackHandler(enabled = tab != Tab.Sessions) { onTab(Tab.Sessions) }
    val sessions by vm.sessions.collectAsStateWithLifecycle()
    val workspaces by vm.workspaceState.collectAsStateWithLifecycle()
    val waiting = (workspaces as? com.lanqi.weiassist.agent.Workspaces.State.On)?.now?.panes.orEmpty().count { it.need == com.lanqi.weiassist.workspace.Pane.Need.You }
    val running = sessions.count { it.status.active && !it.supervisor }
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        bottomBar = {
            TabBar {
                Tab.entries.filter { it != Tab.Workspaces || workspacesOn }.forEach { t ->
                    TabItem(t, selected = tab == t, count = when (t) { Tab.Sessions -> running; Tab.Workspaces -> waiting; else -> 0 }) { onTab(t) }
                }
            }
        },
    ) { inner ->
        // The bar's height is consumed, so the tabs' keyboard padding (imePadding) doesn't count it twice.
        Box(Modifier.fillMaxSize().padding(inner).consumeWindowInsets(inner)) {
            when (tab) {
                Tab.Sessions -> SessionsTab(vm, sessionList)
                Tab.Workspaces -> if (workspacesOn) WorkspacesTab(vm) else SessionsTab(vm, sessionList)
                Tab.Providers -> ProvidersTab(vm, s)
                Tab.Settings -> SettingsTab(vm, s) { onTab(Tab.Workspaces) }
            }
        }
    }
}

/** The bottom bar, as Material's but 64dp high and not 80: the lists get the room. It grows with the user's font size. */
@Composable
private fun TabBar(items: @Composable RowScope.() -> Unit) = Surface(color = NavigationBarDefaults.containerColor) {
    Row(Modifier.fillMaxWidth().windowInsetsPadding(NavigationBarDefaults.windowInsets).heightIn(min = 64.dp).selectableGroup(), content = items)
}

/** [count] is on its icon, unless 0. */
@Composable
private fun RowScope.TabItem(t: Tab, selected: Boolean, count: Int, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val touches = remember { MutableInteractionSource() }
    val pill by animateColorAsState(if (selected) c.secondaryContainer else c.secondaryContainer.copy(alpha = 0f), label = "tab")
    Column(
        // All of its share of the bar can be tapped; only the pill shows it.
        Modifier.weight(1f).selectable(selected, touches, indication = null, role = Role.Tab, onClick = onClick).padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Box(Modifier.size(width = 56.dp, height = 28.dp).clip(CircleShape).background(pill).indication(touches, ripple()))
            BadgedBox(badge = { if (count > 0) Badge { Text("$count") } }) {
                AppIcon(t.icon, null, Modifier.size(22.dp), tint = if (selected) c.onSecondaryContainer else c.onSurfaceVariant)
            }
        }
        Text(
            stringResource(t.label), style = MaterialTheme.typography.labelMedium, color = if (selected) c.onSurface else c.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}
