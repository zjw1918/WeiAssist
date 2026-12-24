package com.lanqi.weiassist.agent

import com.lanqi.weiassist.workspace.Pane
import com.lanqi.weiassist.workspace.PaneState
import com.lanqi.weiassist.workspace.Snapshot
import com.lanqi.weiassist.workspace.Workspace
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentsTextTest {
    private val names = mapOf(R.string.tg_agent_asks to "asks", R.string.tg_agent_working to "works", R.string.tg_agent_ended to "ended")
    private fun pane(name: String, ws: String, state: PaneState, type: String = "claude", msg: String = "", stopped: Boolean = false) =
        Pane(name, name, type, "/", workspace = ws, state = state, msg = msg, stopped = stopped)

    @Test fun whoNeedsTheUserComesFirstAndShellsAreLeftOut() {
        val now = Snapshot(
            workspaces = listOf(Workspace("w1", "demo", "/d"), Workspace("w2", "empty", "/e"), Workspace("w3", "old", "/o")),
            panes = listOf(
                pane("ann", "w1", PaneState.Working, msg = "Reading files"), pane("cody", "w1", PaneState.Blocked, msg = "Run date?"),
                pane("sh", "w2", PaneState.Unknown, type = "shell"), pane("pia", "w3", PaneState.Done, msg = "stale words", stopped = true),
            ),
        )
        assertEquals("demo\n❗ cody – asks: Run date?\n⏳ ann – works: Reading files\n\nold\n· pia – ended", agentsText(now) { names.getValue(it) })
    }

    @Test fun nothingOpen() {
        assertEquals("", agentsText(null) { "" })
        assertEquals("", agentsText(Snapshot(workspaces = listOf(Workspace("w", "w", "/")))) { "" })
    }
}
