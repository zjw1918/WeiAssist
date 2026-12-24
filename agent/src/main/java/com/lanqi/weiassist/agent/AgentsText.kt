package com.lanqi.weiassist.agent

import com.lanqi.weiassist.workspace.Pane
import com.lanqi.weiassist.workspace.PaneState
import com.lanqi.weiassist.workspace.Snapshot

/** The agents by project, those that need the user first, as plain text for a chat; empty when there are none. */
internal fun agentsText(now: Snapshot?, text: (Int) -> String): String = now?.workspaces.orEmpty().mapNotNull { w ->
    val agents = now!!.panes.filter { it.workspace == w.id && it.isAgent }.sortedBy { it.need }
    if (agents.isEmpty()) null else agents.joinToString("\n", "${w.name}\n") { p ->
        val words = p.msg.takeIf { it.isNotBlank() && !p.stopped && !p.exited }?.let { ": ${it.take(120)}" }.orEmpty()
        "${mark(p)} ${p.name} – ${text(doing(p))}$words"
    }
}.joinToString("\n\n")

private fun mark(p: Pane) = when (p.need) { Pane.Need.You -> "❗"; Pane.Need.Failed -> "⚠️"; Pane.Need.Done -> "✅"; Pane.Need.Working -> "⏳"; Pane.Need.Nothing -> "·" }

private fun doing(p: Pane) = when {
    p.stopped || p.exited -> R.string.tg_agent_ended
    p.state == PaneState.Blocked -> R.string.tg_agent_asks
    p.state == PaneState.Working -> R.string.tg_agent_working
    p.state == PaneState.Done -> R.string.tg_agent_done
    p.state == PaneState.Error -> R.string.tg_agent_failed
    else -> R.string.tg_agent_idle
}
