package com.lanqi.weiassist.agent

import com.lanqi.weiassist.core.ToolNames
import com.lanqi.weiassist.core.ToolResult
import com.lanqi.weiassist.core.ToolSpec
import com.lanqi.weiassist.workspace.Pane
import com.lanqi.weiassist.workspace.PaneState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.CoroutineContext

/**
 * The phone's tools for the agents in the workspaces (docs/AGENT_OS.md): Claude Code, Codex… operate the phone themselves,
 * with no model of WeiAssist's in between. Their calls come over wei ([call]). There is no session and no chat for it: the
 * agent's terminal tells what it does, and has Pause and Stop.
 *
 * A pane's id stands where a session's id does for the parts both use: the screens, the checks before Send, Pay or Delete,
 * the actions. A use lasts from an agent's first call until its turn is over. State is changed on [main] only.
 */
class PanePhone(
    private val app: App,
    private val scope: CoroutineScope,
    private val main: CoroutineContext,
    private val idleMs: Long = IDLE_MS,
) {
    /** What it needs of the app; called on [main]. */
    interface App {
        /** Give [pane] a screen, or keep the one it has; [fresh] when it is a new turn of the agent's. False when none is free. */
        fun begin(pane: String, fresh: Boolean): Boolean
        /** [pane] no longer uses the phone; [stopped] by the user. */
        fun end(pane: String, stopped: Boolean)
        /** [pane] is gone: nothing of it is kept. */
        fun forget(pane: String)
        /** Check call [name] of [pane]'s agent, asking the user if need be, and do it. */
        suspend fun run(pane: Pane, name: String, args: JSONObject): ToolResult
        /** The picture (base64 JPEG) of a tool's result, as MCP content for an agent of kind [type], and a note on it. */
        suspend fun picture(type: String, data: String, mime: String): Pair<List<JSONObject>, String>
    }

    /** An agent uses the phone now. */
    data class Use(val name: String, val paused: Boolean = false)

    private val _using = MutableStateFlow<Map<String, Use>>(emptyMap())
    /** Who uses the phone now, by pane. */
    val using: StateFlow<Map<String, Use>> = _using.asStateFlow()

    private class Agent {
        /** One call at a time: there is one screen. */
        val lock = Mutex()
        var calls = 0
        /** Its turn has ended since its last use began: the next call is new work, which the user may have asked for. */
        var rested = true
        /** The user stopped it: that holds until the agent's turn is over, it can't just go on with its next call. */
        var stopped = false
        /** It has been told in this use how to play games. */
        var guided = false
        var timer: Job? = null
    }

    private val agents = HashMap<String, Agent>()

    /** Run tool [name] for the agent in [pane]: MCP's tools/call result. */
    suspend fun call(pane: Pane, name: String, args: JSONObject): JSONObject = withContext(main) {
        val a = agents.getOrPut(pane.id) { Agent() }
        a.calls++
        a.timer?.cancel()
        try {
            a.lock.withLock { checked(pane, a, name, args) }
        } finally {
            a.calls--
            // An agent can turn to other work for hours in the same turn: it must not keep the screen from others meanwhile.
            a.timer = scope.launch(main) {
                do delay(idleMs) while (_using.value[pane.id]?.paused == true) // held by the user, not idle
                if (a.calls == 0) end(pane.id)
            }
        }
    }

    private suspend fun checked(pane: Pane, a: Agent, name: String, args: JSONObject): JSONObject {
        if (TOOLS.none { it.name == name }) return text("There is no tool $name.", isError = true)
        if (a.stopped && !a.rested) return text(STOPPED, isError = true)
        if (a.rested || pane.id !in _using.value) {
            if (!app.begin(pane.id, fresh = a.rested)) return text(NO_SCREEN, isError = true)
            _using.update { it + (pane.id to Use(pane.name)) }
            a.rested = false; a.stopped = false; a.guided = false
        }
        if (!gate(pane.id)) return text(STOPPED, isError = true)
        val r = app.run(pane, name, args)
        if (a.stopped) return text(STOPPED, isError = true)
        val image = r.image ?: return text(r.text, r.isError)
        val (parts, note) = app.picture(pane.type, image, r.imageType)
        // How to play, once it matters: a screen that could only be given as a picture. A coding agent rarely needs it.
        val guide = if (a.guided || ToolNames.bare(name) == "screenshot") "" else "\n\n${Prompts.text("games")}".also { a.guided = true }
        val said = r.text + (if (note.isEmpty()) "" else "\n$note") + guide
        return text(said, r.isError).also { o -> parts.forEach(o.getJSONArray("content")::put) }
    }

    /** Before each action: waits while the user holds [pane]'s agent. False when it doesn't use the phone (any more). */
    suspend fun gate(pane: String): Boolean = _using.first { it[pane]?.paused != true }.containsKey(pane)

    fun isPaused(pane: String) = _using.value[pane]?.paused == true

    /** Hold [pane]'s agent before its next action (what it is doing now finishes), or let it go on. */
    fun pause(pane: String, on: Boolean) = _using.update { all -> all[pane]?.let { all + (pane to it.copy(paused = on)) } ?: all }

    /** The user takes the phone from [pane]'s agent, until its next turn. */
    fun stop(pane: String) {
        if (pane !in _using.value) return
        agents[pane]?.stopped = true
        _using.update { it - pane }
        app.end(pane, stopped = true)
    }

    fun stopAll() = _using.value.keys.forEach(::stop)

    /** wei's panes, after each change. An agent whose turn is over is done with the phone too. */
    fun onPanes(panes: List<Pane>) {
        val now = panes.associateBy { it.id }
        agents.toList().forEach { (id, a) ->
            val p = now[id]
            if (p != null && !p.exited && !p.stopped && !p.asleep && (p.state == PaneState.Working || p.state == PaneState.Blocked)) return@forEach
            a.rested = true
            // One that doesn't say what it is doing: only time tells.
            if (p?.state != PaneState.Unknown && (a.calls == 0 || p == null)) end(id)
            if (p == null) { a.timer?.cancel(); agents.remove(id); app.forget(id) }
        }
    }

    /** wei can't be reached any more, or the user no longer lets agents use the phone. */
    fun endAll() = _using.value.keys.forEach(::end)

    private fun end(pane: String) {
        if (pane !in _using.value) return
        _using.update { it - pane }
        app.end(pane, stopped = false)
    }

    companion object {
        /** Without a call for this long an agent gives its screen up. Its apps stay a while longer (see DisplayScreenPool). */
        const val IDLE_MS = 5 * 60_000L
        const val GONE = "This agent has ended."
        const val STOPPED = "The user stopped this. Don't use the phone again until they ask you to: tell them what you did so far."
        const val NO_SCREEN = "Other tasks are using the phone's screen now. Try again in a minute, or tell the user."

        /** What an agent gets. Not native_note: its own conversation keeps what it saw. */
        val TOOLS: List<ToolSpec> by lazy { ToolCatalog.entries.filter { it.set == ToolCatalog.PHONE && it.spec.name != "native_note" }.map { it.spec } }

        /** [TOOLS] as MCP lists them. */
        fun tools() = JSONArray(TOOLS.map { t ->
            JSONObject().put("name", t.name).put("title", t.label).put("description", t.description).put("inputSchema", JSONObject(t.parameters))
                // Antigravity: in the model's own list, not behind its call_mcp_tool. The others decide for themselves.
                .put("_meta", JSONObject().put("antigravity/alwaysLoad", true))
        })

        fun text(text: String, isError: Boolean = false): JSONObject =
            JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text))).put("isError", isError)

        fun image(data: String, mime: String): JSONObject = JSONObject().put("type", "image").put("data", data).put("mimeType", mime)
    }
}
