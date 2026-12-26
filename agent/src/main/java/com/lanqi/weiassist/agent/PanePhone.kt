package com.lanqi.weiassist.agent

import com.lanqi.weiassist.core.AgentCore
import com.lanqi.weiassist.core.CoreCapabilities
import com.lanqi.weiassist.core.CoreInfo
import com.lanqi.weiassist.core.SessionConfig
import com.lanqi.weiassist.core.ToolHost
import com.lanqi.weiassist.core.ToolNames
import com.lanqi.weiassist.core.ToolSpec
import com.lanqi.weiassist.core.UserInput
import com.lanqi.weiassist.workspace.Pane
import com.lanqi.weiassist.workspace.PaneState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.CoroutineContext

/**
 * The phone's tools for the agents in the workspaces (docs/AGENT_OS.md): Claude Code, Codex… operate the phone themselves,
 * with no model of WeiAssist's in between. Their calls come over wei ([call]).
 *
 * To the rest of the app an agent that uses the phone is a phone session like any other, and this is the core that runs it: so
 * its steps are shown, it has a screen of its own, Pause and Stop work, and each call passes the same checks and the question
 * before Send, Pay or Delete. A run lasts from an agent's first call until its turn is over.
 *
 * State is touched on [main] only.
 */
class PanePhone(
    name: String,
    private val app: App,
    private val scope: CoroutineScope,
    private val main: CoroutineContext,
    /** What the user reads when they wrote to an agent in its phone session. */
    private val told: (agent: String) -> String,
    private val idleMs: Long = IDLE_MS,
) : AgentCore {
    /** What it needs of the app; called on [main]. */
    interface App {
        /** The session of pane [pane], if there still is one. */
        fun session(pane: String): String?
        fun pane(session: String): String?
        fun create(pane: Pane): String
        /** Start a run in [session], [fresh] when it is a new turn of the agent's; false when no screen is free. */
        suspend fun begin(session: String, fresh: Boolean): Boolean
        fun busy(session: String): Boolean
        fun paused(session: String): Boolean
        fun stoppedByUser(session: String): Boolean
        fun event(session: String, m: JSONObject)
        /** Give the agent in [pane] the user's message; fails with why it can't be. */
        suspend fun tell(pane: String, text: String)
        /** The picture (base64 JPEG) of a tool's result, as MCP content for an agent of kind [type], and a note on it. */
        suspend fun picture(type: String, data: String, mime: String): Pair<List<JSONObject>, String>
    }

    override val info = CoreInfo(ID, name, CoreCapabilities(streaming = false, thinkingLevels = false, images = false))
    /** Unused: what happens in a run is told to [App.event] at once, so that a call finds it done. */
    override val events: SharedFlow<JSONObject> = MutableSharedFlow()
    private var host: ToolHost? = null
    override fun bind(host: ToolHost) { this.host = host }

    private class Agent {
        /** One call at a time: there is one screen. */
        val lock = Mutex()
        var calls = 0
        /** Its turn has ended since its last run began: the next call is new work, which the user may have asked for. */
        var rested = true
        /** It has been told in this run how to play games. */
        var guided = false
        /** It has had a session: if that is gone, the user deleted it. */
        var known = false
        var timer: Job? = null
    }

    private val agents = HashMap<String, Agent>()
    private var count = 0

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
                do delay(idleMs) while (app.session(pane.id)?.let(app::paused) == true) // held by the user, not idle
                if (a.calls == 0) end(pane.id)
            }
        }
    }

    private suspend fun checked(pane: Pane, a: Agent, name: String, args: JSONObject): JSONObject {
        if (TOOLS.none { it.name == name }) return text("There is no tool $name.", isError = true)
        val old = app.session(pane.id)
        // Stop, or deleting the session, holds until the agent's turn is over: it can't just go on with its next call.
        if (!a.rested && (if (old == null) a.known else app.stoppedByUser(old))) return text(STOPPED, isError = true)
        val s = old ?: app.create(pane)
        a.known = true
        if (!app.busy(s) || a.rested) {
            if (!app.begin(s, fresh = a.rested)) return text(NO_SCREEN, isError = true)
            a.rested = false
            a.guided = false
        }
        val call = "pane-${++count}"
        val request = JSONObject().put("session", s).put("call", call)
        app.event(s, event("tool_start", s).put("tool", name).put("args", args))
        var r: JSONObject? = null
        try {
            val no = host!!.call("before_tool", JSONObject(request.toString()).put("tool", name).put("args", args)) as? JSONObject
            r = if (no != null) JSONObject().put("text", no.optString("reason", "Blocked by the app.")).put("isError", true)
            else host!!.call("tool", request.put("name", name).put("args", args)) as? JSONObject
            if (app.stoppedByUser(s)) r = JSONObject().put("text", STOPPED).put("isError", true)
        } finally {
            val output = r?.optString("text") ?: ""
            app.event(s, event("tool_end", s).put("tool", name).put("isError", r?.optBoolean("isError") ?: true).put("output", output))
        }
        val result = r ?: return text("No result.", isError = true)
        val image = result.optJSONObject("image") ?: return text(result.optString("text"), result.optBoolean("isError"))
        val (parts, note) = app.picture(pane.type, image.optString("data"), image.optString("mimeType"))
        // How to play, once it matters: a screen that could only be given as a picture. A coding agent rarely needs it.
        val guide = if (a.guided || ToolNames.bare(name) == "screenshot") "" else "\n\n${Prompts.text("games")}".also { a.guided = true }
        val said = result.optString("text") + (if (note.isEmpty()) "" else "\n$note") + guide
        return text(said, result.optBoolean("isError")).also { o -> parts.forEach(o.getJSONArray("content")::put) }
    }

    /** wei's panes, after each change. An agent whose turn is over is done with the phone too. */
    fun onPanes(panes: List<Pane>) {
        val now = panes.associateBy { it.id }
        agents.toList().forEach { (id, a) ->
            val p = now[id]
            if (p != null && !p.exited && !p.stopped && !p.asleep && (p.state == PaneState.Working || p.state == PaneState.Blocked)) return@forEach
            a.rested = true
            // One that doesn't say what it is doing: only time tells.
            if (p?.state != PaneState.Unknown && a.calls == 0) end(id)
            if (p == null) { a.timer?.cancel(); agents.remove(id) }
        }
    }

    /** wei can't be reached any more, or the user no longer lets agents use the phone. */
    fun endAll() = agents.keys.toList().forEach(::end)

    private fun end(pane: String) {
        val s = app.session(pane) ?: return
        if (app.busy(s)) app.event(s, event("idle", s))
    }

    private fun event(type: String, session: String) = JSONObject().put("type", type).put("session", session)

    // ---- as the core of these sessions: there is no model here, so what the user writes goes to the agent itself ----

    override suspend fun start(): JSONObject = JSONObject()
    override suspend fun configure(session: String, config: SessionConfig) = Unit

    override suspend fun prompt(session: String, input: UserInput) = withContext(main) {
        val name = pass(session, input)
        app.event(session, event("assistant_end", session).put("text", told(name)))
        app.event(session, event("idle", session))
    }

    override suspend fun steer(session: String, input: UserInput) = withContext(main) {
        pass(session, input)
        app.event(session, event("message_end", session).put("role", "user").put("text", input.text))
    }

    private suspend fun pass(session: String, input: UserInput): String {
        val pane = app.pane(session) ?: throw IllegalStateException(GONE)
        app.tell(pane, input.text)
        return pane
    }

    override suspend fun abort(session: String) = Unit // each call asks whether it was stopped
    override suspend fun dispose(session: String) = Unit
    override fun destroy() = Unit

    companion object {
        const val ID = "pane"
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
