package com.lanqi.weiassist.agy

import com.lanqi.weiassist.core.AgentCore
import com.lanqi.weiassist.core.CoreCapabilities
import com.lanqi.weiassist.core.CoreInfo
import com.lanqi.weiassist.core.SessionConfig
import com.lanqi.weiassist.core.ToolHost
import com.lanqi.weiassist.core.UserInput
import com.lanqi.weiassist.core.composePrompt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** A choice agy offers (a model, a thinking level): [value] is what it is asked for by. */
data class AgyOption(val value: String, val name: String)

/** The models of the signed-in account, and the thinking levels of [model]. */
data class AgyOptions(val models: List<AgyOption>, val model: String, val levels: List<AgyOption>, val level: String)

/** The user's model and thinking level for agy; null: agy's own default. */
data class AgyChoice(val model: String? = null, val level: String? = null)

/** agy has no account signed in. */
class AgySignedOutException(message: String) : IllegalStateException(message)

/**
 * Google's Antigravity CLI (agy) as an AI core, through its own ACP server (`agy acp`). agy runs in Termux ([launch]),
 * where its stdin and stdout are a connection to a loopback socket here; the first line must be [secret].
 *
 * - Each app session is an agy conversation working in the session's folder ([workspace]). agy keeps the conversation;
 *   the app saves only its id (the `transcript` event) and resumes it by that.
 * - agy keeps all its own tools. The app's tools it has none of its own for (the phone, sending files, the plan) come
 *   from an [McpServer] here; each of those calls asks `before_tool` first, then runs as `tool`.
 * - agy's own tools follow agy's own permissions: when it asks, `before_tool` is asked first (pause, Stop, the phone
 *   session's checks), then the user (`ask_user`). Its questions (ask_question) are `ask_user` too.
 * - The account, models and thinking levels are agy's: the app's providers play no part ([SessionConfig.model] is not
 *   used). The user's choice among agy's models is [choice]; what agy offers goes to [onOptions].
 */
class AgyEngine(
    /** Start agy, connected to [port] with [secret] as its first line; an error to show, or null. */
    private val launch: suspend (port: Int, secret: String) -> String?,
    /** The folder session [it] works in, as an absolute path in Termux; made if needed. */
    private val workspace: suspend (String) -> String,
    private val choice: () -> AgyChoice = { AgyChoice() },
    private val onOptions: (AgyOptions) -> Unit = {},
    /** agy answered as signed in (true), or asked for a sign-in (false). */
    private val onSignedIn: (Boolean) -> Unit = {},
    private val signedOutMessage: String = "Antigravity is not signed in: sign in with Google in AI providers → Antigravity.",
    private val log: (String) -> Unit = {},
    private val connectTimeoutMs: Long = 30_000,
    /** How long one MCP call may take before it answers "still running": under agy's limit of 3 minutes. */
    private val appCallMs: Long = 160_000,
    /** A tool's picture in parts agy passes on to its model, or null to send it as it is. */
    private val picture: (base64: String) -> AgyPicture.Parts? = AgyPicture::split,
) : AgentCore {
    override val info = CoreInfo(ID, "Antigravity", CoreCapabilities(thinkingLevels = false, commands = true), shortName = "AGY")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Large: a fast answer is hundreds of small events, and one that doesn't fit is lost.
    private val _events = MutableSharedFlow<JSONObject>(extraBufferCapacity = 8192)
    override val events: SharedFlow<JSONObject> = _events

    @Volatile private var host: ToolHost? = null
    private val startLock = Mutex()
    private var server: ServerSocket? = null
    @Volatile private var connection: AcpConnection? = null
    @Volatile private var hello = JSONObject()
    @Volatile private var connected: CompletableDeferred<AcpConnection>? = null
    private val secret = McpServer.randomToken()

    private val sessions = ConcurrentHashMap<String, Live>()
    private val byConversation = ConcurrentHashMap<String, Live>()
    /** One setup at a time per session. */
    private val setups = ConcurrentHashMap<String, Mutex>()
    private val asks = AtomicInteger()
    private val mcp = McpServer(scope, ::runAppTool, { s, c -> cancelAppTool(s, c) }, log)

    /** One app session: its agy conversation and the run it is in. Its state is guarded by itself (synchronized). */
    private class Live(val id: String, val conversation: String, val shape: String, val conn: AcpConnection) {
        var model = ""
        var level = ""
        @Volatile var commands: List<JSONObject>? = null
        val commandsKnown = CompletableDeferred<Unit>()
        var contextWindow = 0
        /** The conversation's size, as agy last reported it. */
        var contextUsed = 0L

        /** Prompts agy hasn't answered yet: the session works while there are any. */
        var open = 0
        /** Messages sent into a running turn, not yet known to be taken. */
        val steered = ArrayDeque<String>()
        /** The user stopped it: what still comes of that run is not shown. */
        var stopped = false
        /** agy works by itself, after its turn ended (a background task woke it). */
        var woken = false
        var quiet: Job? = null

        val text = StringBuilder()
        var messageId = ""
        var thinking: StringBuilder? = null
        /** This turn's tokens so far, as agy counts them up. */
        var turnUsage = JSONObject()
        /** agy's calls now open, by id: its name for the tool and the arguments. */
        val calls = LinkedHashMap<String, Pair<String, JSONObject>>()
        /** Tools of the app whose call answered "still running": their steps stay open until the result comes. */
        val parked = ArrayDeque<String>()
        /** The app's tools running now (MCP call ids), and questions waiting for the user. */
        val appCalls: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val openAsks: MutableSet<String> = ConcurrentHashMap.newKeySet()

        val working get() = open > 0 || woken
    }

    override fun bind(host: ToolHost) { this.host = host }

    // ---- the process ------------------------------------------------------------------------------

    /** agy is running and connected (started if needed). Returns what it says about itself. */
    override suspend fun start(): JSONObject { connect(); return hello }

    // On IO, like everything here that talks to agy: the app calls from its main thread, where Android forbids it.
    private suspend fun connect(): AcpConnection = withContext(Dispatchers.IO) { startLock.withLock { connection ?: open() } }

    private suspend fun open(): AcpConnection {
        val srv = server ?: ServerSocket(0, 4, McpServer.LOOPBACK).also { server = it; accept(it) }
        val waiting = CompletableDeferred<AcpConnection>().also { connected = it }
        launch(srv.localPort, secret)?.let { throw IllegalStateException(it) }
        val c = withTimeout(connectTimeoutMs) { waiting.await() }
        hello = try { withTimeout(connectTimeoutMs) {
            c.call("initialize", JSONObject().put("protocolVersion", 1)
                .put("clientInfo", JSONObject().put("name", "weiassist").put("title", "WeiAssist").put("version", "1"))
                // Files and commands are agy's own business in Termux; questions come as forms.
                .put("clientCapabilities", JSONObject().put("fs", JSONObject().put("readTextFile", false).put("writeTextFile", false))
                    .put("terminal", false).put("elicitation", JSONObject().put("form", JSONObject()))))
        } } catch (e: Throwable) {
            c.close() // agy ends with it, instead of staying behind unused
            throw e
        }
        log("agy ${version()} connected")
        connection = c
        return c
    }

    private fun version() = hello.optJSONObject("agentInfo")?.optString("version").orEmpty()

    private fun accept(srv: ServerSocket) = scope.launch {
        while (!srv.isClosed) {
            val socket = runCatching { srv.accept() }.getOrNull() ?: break
            launch { serve(socket) }
        }
    }

    /** Only the agy the app has just started knows [secret]; any other connection is closed. */
    private fun serve(socket: Socket) {
        val reader = socket.getInputStream().bufferedReader()
        val first = runCatching { socket.soTimeout = 10_000; reader.readLine() }.getOrNull()
        val waiting = connected
        if (first != secret || waiting == null || waiting.isCompleted) {
            log("agy: refused a connection")
            runCatching { socket.close() }
            return
        }
        socket.soTimeout = 0
        lateinit var c: AcpConnection
        c = AcpConnection(socket, reader, { id, method, params -> onRequest(c, id, method, params) }, ::onNotification)
        if (!waiting.complete(c)) return c.close()
        c.run()
        val lost = connection === c
        if (lost) connection = null
        sessions.values.filter { it.conn === c }.forEach { s -> sessions.remove(s.id, s); byConversation.remove(s.conversation); s.quiet?.cancel() }
        log("agy disconnected")
        // Its conversations are closed with it; the app resumes each before its next task.
        if (lost) _events.tryEmit(JSONObject().put("type", "runtime_restarted"))
    }

    /** End agy now; the next use starts it again (after a sign-in or an update). */
    fun restart() { restartPending = false; connection?.close() }

    @Volatile private var restartPending = false

    /** End agy once none of its sessions works (now, if none does): it reads its settings when it starts. */
    fun restartWhenIdle() { restartPending = true; restartIfIdle() }

    private fun restartIfIdle() {
        if (restartPending && sessions.values.none { it.working }) restart()
    }

    // ---- sessions ---------------------------------------------------------------------------------

    override suspend fun configure(session: String, config: SessionConfig) = withContext(Dispatchers.IO) {
        setups.getOrPut(session) { Mutex() }.withLock { setUp(session, config) }
    }

    private suspend fun setUp(session: String, config: SessionConfig) {
        val conn = connect()
        val tools = config.tools.filter { it.name !in AgyTools.REPLACED }
        val prompt = composePrompt(config.prompt, tools.map { it.name })
        val shape = JSONArray(tools.map { it.name + "\n" + it.description + "\n" + it.parameters }).put(prompt).toString()
        val old = sessions[session]
        if (old != null && old.conn === conn && old.shape == shape) {
            applyChoice(old)
            emitConfigured(old)
            return
        }
        // Other tools or another prompt: agy takes them when a conversation is opened, so it is closed and resumed.
        if (old != null) { drop(old); runCatching { conn.call("session/close", JSONObject().put("sessionId", old.conversation)) } }
        val saved = old?.conversation ?: config.history?.let { h -> (0 until h.length()).mapNotNull { h.optJSONObject(it)?.optString(MARK)?.ifEmpty { null } }.lastOrNull() }
        val params = JSONObject().put("cwd", workspace(session)).put("mcpServers", JSONArray().put(mcp.offer(session, tools + AgyTools.WAIT)))
            .put("_meta", JSONObject().put("antigravity", JSONObject().put("systemPrompt", JSONObject().put("append", prompt))))
        var lost = ""
        val opened = signedIn {
            if (saved == null) conn.call("session/new", params)
            else try {
                conn.call("session/resume", JSONObject(params.toString()).put("sessionId", saved)).put("sessionId", saved)
            } catch (e: AcpException) {
                // Its files in Termux are gone (agy's data cleared): the chat goes on as a new conversation.
                if (!e.noSession) throw e
                lost = "agy no longer has this conversation ($saved); it starts a new one"
                log(lost)
                conn.call("session/new", params)
            }
        }
        val s = Live(session, opened.getString("sessionId"), shape, conn)
        sessions[session] = s
        byConversation[s.conversation] = s
        // Updates that came before this line (the commands, usually) wait in [early].
        early.remove(s.conversation)?.forEach { onUpdate(s, it) }
        readOptions(s, opened.optJSONArray("configOptions"))
        applyChoice(s)
        emit(s, "transcript") { put("messages", JSONArray().put(JSONObject().put(MARK, s.conversation))) }
        emitConfigured(s, lost)
    }

    private suspend fun <T> signedIn(f: suspend () -> T): T = try {
        f().also { onSignedIn(true) }
    } catch (e: AcpException) {
        if (!e.signedOut) throw e
        onSignedIn(false)
        throw AgySignedOutException(signedOutMessage)
    }

    private fun drop(s: Live) {
        sessions.remove(s.id, s)
        byConversation.remove(s.conversation)
        s.quiet?.cancel()
    }

    private fun emitConfigured(s: Live, resumeError: String = "") = emit(s, "configured") {
        put("model", s.model).put("thinkingLevel", s.level).put("auth", "agy")
        s.commands?.let { put("commands", JSONArray(it)) }
        if (s.contextWindow > 0) put("contextWindow", s.contextWindow)
        if (s.contextUsed > 0) put("contextTokens", s.contextUsed)
        if (resumeError.isNotEmpty()) put("resumeError", resumeError)
    }

    /** The user's model and thinking level on [s], where they differ from what it has and agy offers them. */
    private suspend fun applyChoice(s: Live) {
        val want = choice()
        suspend fun set(id: String, value: String) = try {
            readOptions(s, s.conn.call("session/set_config_option",
                JSONObject().put("sessionId", s.conversation).put("configId", id).put("value", value)).optJSONArray("configOptions"))
        } catch (e: AcpException) {
            // No longer offered (another account, a retired model): agy's own stays in use.
            log("agy refused $id $value: ${e.message}")
        }
        if (want.model != null && want.model != s.model) set("model", want.model)
        if (want.level != null && want.level != s.level) set("thought_level", want.level)
    }

    private fun readOptions(s: Live?, a: JSONArray?): AgyOptions? {
        val o = parseOptions(a) ?: return null
        if (s != null) { s.model = o.model; s.level = o.level }
        onOptions(o)
        return o
    }

    /**
     * What the signed-in account offers, with the thinking levels of [model] (its default model if null): asked in a
     * conversation that is closed again unused. Throws [AgySignedOutException] when nobody is signed in.
     */
    suspend fun options(model: String? = null): AgyOptions = withContext(Dispatchers.IO) { ask(model) }

    private suspend fun ask(model: String?): AgyOptions {
        val conn = connect()
        val opened = signedIn { conn.call("session/new", JSONObject().put("cwd", workspace(SCRATCH)).put("mcpServers", JSONArray())) }
        val id = opened.getString("sessionId")
        try {
            val first = checkNotNull(parseOptions(opened.optJSONArray("configOptions"))) { "Antigravity listed no models." }
            val o = if (model == null || model == first.model || first.models.none { it.value == model }) first
            else parseOptions(conn.call("session/set_config_option",
                JSONObject().put("sessionId", id).put("configId", "model").put("value", model)).optJSONArray("configOptions")) ?: first
            onOptions(o)
            return o
        } finally {
            runCatching { conn.call("session/close", JSONObject().put("sessionId", id)) }
            early.remove(id)
        }
    }

    // ---- the user's messages ----------------------------------------------------------------------

    override suspend fun prompt(session: String, input: UserInput) = withContext(Dispatchers.IO) {
        val s = need(session)
        // The user may have picked another model since the conversation was set up.
        applyChoice(s)
        // As the other cores say it: phone actions tell by it that this run hasn't left the app yet (PhoneActions.runStarted).
        emit(s, "agent_start")
        send(s, input, steer = false)
    }

    override suspend fun steer(session: String, input: UserInput) {
        val s = sessions[session]
        // The turn has just ended: the app sends it as a new message.
        if (s == null || synchronized(s) { !s.working }) emitFor(session, "steer_late") { put("text", input.text) }
        else send(s, input, steer = true)
    }

    /** agy takes a command as a message that starts with it, and answers as in any turn. */
    override suspend fun command(session: String, text: String) {
        val s = need(session)
        val name = text.removePrefix("/").substringBefore(' ').substringBefore('\n')
        // agy lists its commands just after a conversation is opened.
        if (s.commands == null) withTimeoutOrNull(COMMANDS_WAIT_MS) { s.commandsKnown.await() }
        if (s.commands?.none { it.optString("name") == name } == true) {
            emit(s, "command_result") { put("name", name).put("kind", "unknown").put("text", "") }
            return
        }
        emit(s, "command_result") { put("name", name).put("kind", "success").put("text", "") }
        emit(s, "agent_start")
        send(s, UserInput(text), steer = false)
    }

    private fun need(session: String) = sessions[session] ?: throw IllegalStateException("Antigravity has no session $session")

    private suspend fun send(s: Live, input: UserInput, steer: Boolean) = withContext(Dispatchers.IO) {
        val blocks = JSONArray()
        if (input.text.isNotBlank()) blocks.put(JSONObject().put("type", "text").put("text", input.text))
        input.content?.let { c -> for (i in 0 until c.length()) blocks.put(c.get(i)) } // text and image blocks: ACP's are the same
        if (blocks.length() == 0) blocks.put(JSONObject().put("type", "text").put("text", "(empty message)"))
        synchronized(s) {
            s.open++
            s.stopped = false
            s.woken = false
            s.quiet?.cancel()
            s.turnUsage = JSONObject()
            if (steer) s.steered += input.text
        }
        s.conn.send("session/prompt", JSONObject().put("sessionId", s.conversation).put("prompt", blocks)) { onTurnEnd(s, it) }
    }

    /**
     * agy answered a prompt. A message sent into a running turn makes agy answer the turn's own prompt at once and go on
     * under the new one: the session is done when the last is answered.
     */
    private fun onTurnEnd(s: Live, r: Result<JSONObject>) = synchronized(s) {
        s.open = (s.open - 1).coerceAtLeast(0)
        s.steered.removeFirstOrNull()?.let { text -> emit(s, "message_end") { put("role", "user").put("text", text) } }
        if (s.open > 0) return
        flush(s, null)
        closeCalls(s)
        val failure = r.exceptionOrNull()
        when {
            // The connection is gone: runtime_restarted says so for every session.
            failure != null && failure !is AcpException -> Unit
            // The app has ended the run itself; an "idle" now could end the user's next one.
            s.stopped -> Unit
            failure is AcpException -> {
                if (failure.signedOut) onSignedIn(false)
                emit(s, "error") { put("message", if (failure.signedOut) signedOutMessage else failure.message) }
            }
            else -> {
                STOP_REASONS[r.getOrNull()?.optString("stopReason")]?.let { why -> emit(s, "error") { put("message", why) } }
                emit(s, "turn_end")
                emit(s, "idle")
            }
        }
        // Not on agy's own thread, which closing the connection ends.
        if (restartPending) scope.launch { restartIfIdle() }
    }

    override suspend fun abort(session: String) {
        val s = sessions[session] ?: return
        synchronized(s) { s.stopped = true; s.woken = false; s.quiet?.cancel(); s.steered.clear() }
        withContext(Dispatchers.IO) { s.conn.notify("session/cancel", JSONObject().put("sessionId", s.conversation)) }
        s.appCalls.toList().forEach { cancelAppTool(session, it) }
        appRuns.keys.removeIf { it.startsWith("$session/") }
        s.openAsks.toList().forEach { ask -> runCatching { host?.call("ask_user_cancel", JSONObject().put("session", session).put("ask", ask)) } }
    }

    override suspend fun dispose(session: String) {
        mcp.withdraw(session)
        setups.remove(session)
        appRuns.keys.removeIf { it.startsWith("$session/") }
        val s = sessions[session] ?: return
        drop(s)
        scope.launch { runCatching { s.conn.call("session/close", JSONObject().put("sessionId", s.conversation)) } }
    }

    // ---- what agy does ----------------------------------------------------------------------------

    /** Updates of a conversation agy has opened but [configure] hasn't recorded yet. */
    private val early = ConcurrentHashMap<String, MutableList<JSONObject>>()

    private fun onNotification(method: String, params: JSONObject) {
        if (method != "session/update") return
        val update = params.optJSONObject("update") ?: return
        val id = params.optString("sessionId")
        val s = byConversation[id]
        if (s == null) {
            early.getOrPut(id) { java.util.Collections.synchronizedList(mutableListOf()) }.let { if (it.size < 50) it += update }
            return
        }
        runCatching { onUpdate(s, update) }.onFailure { log("agy update ${update.optString("sessionUpdate")}: $it") }
    }

    private fun onUpdate(s: Live, u: JSONObject): Unit = synchronized(s) {
        when (val type = u.optString("sessionUpdate")) {
            "available_commands_update" -> {
                val a = u.optJSONArray("availableCommands") ?: JSONArray()
                s.commands = (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { c ->
                    JSONObject().put("name", c.optString("name")).put("description", c.optString("description")).put("hint", c.optJSONObject("input")?.optString("hint").orEmpty())
                }
                s.commandsKnown.complete(Unit)
                emitConfigured(s)
            }
            "config_option_update" -> readOptions(s, u.optJSONArray("configOptions"))
            "usage_update" -> onUsage(s, u)
            "agent_message_chunk", "agent_thought_chunk", "tool_call", "tool_call_update", "plan" -> {
                // After Stop only the open calls' ends matter (their steps close).
                if (s.stopped) { if (type == "tool_call_update") onCall(s, u); return }
                wake(s)
                when (type) {
                    "agent_message_chunk" -> onText(s, u)
                    "agent_thought_chunk" -> onThought(s, u)
                    "plan" -> onPlan(s, u)
                    else -> onCall(s, u)
                }
            }
        }
    }

    /**
     * Work outside any prompt: a background task woke agy after its turn. ACP says nothing when that ends, so it counts
     * as over once agy has been quiet for a while with no call or question open.
     */
    private fun wake(s: Live) {
        if (s.open > 0) return
        if (!s.woken) { s.woken = true; s.turnUsage = JSONObject(); emit(s, "agent_start") }
        s.quiet?.cancel()
        s.quiet = scope.launch {
            while (true) {
                delay(QUIET_MS)
                synchronized(s) {
                    if (!s.woken || s.open > 0) return@launch
                    if (s.calls.isEmpty() && s.openAsks.isEmpty() && s.appCalls.isEmpty()) {
                        s.woken = false
                        flush(s, null)
                        emit(s, "idle")
                        if (restartPending) scope.launch { restartIfIdle() }
                        return@launch
                    }
                }
            }
        }
    }

    private fun onText(s: Live, u: JSONObject) {
        val delta = u.optJSONObject("content")?.optString("text").orEmpty()
        if (delta.isEmpty()) return
        endThinking(s)
        val id = u.optString("messageId")
        if (id != s.messageId && s.text.isNotBlank()) flush(s, null)
        s.messageId = id
        s.text.append(delta)
        emit(s, "text_delta") { put("delta", delta) }
    }

    private fun onThought(s: Live, u: JSONObject) {
        val delta = u.optJSONObject("content")?.optString("text").orEmpty()
        if (delta.isEmpty()) return
        val t = s.thinking ?: StringBuilder().also { s.thinking = it; emit(s, "thinking_start") }
        t.append(delta)
        emit(s, "thinking_delta") { put("delta", delta) }
    }

    private fun endThinking(s: Live) {
        val t = s.thinking ?: return
        s.thinking = null
        emit(s, "thinking_end") { put("text", t.toString()) }
    }

    /** The message written so far is whole: show it as one, with the model call's [usage] if it is known. */
    private fun flush(s: Live, usage: JSONObject?) {
        endThinking(s)
        val text = s.text.toString()
        s.text.setLength(0)
        if (text.isBlank() && usage == null) return
        emit(s, "assistant_end") {
            put("text", text.trim()).put("stopReason", "stop").put("provider", "antigravity").put("model", s.model)
            if (usage != null) put("usage", usage)
        }
    }

    /** Comes after each model call: the turn's tokens so far (this call's are what was added), and the context window. */
    private fun onUsage(s: Live, u: JSONObject) {
        val size = u.optInt("size")
        val changed = size > 0 && size != s.contextWindow
        if (changed) s.contextWindow = size
        val before = s.contextUsed
        val used = u.optLong("used")
        if (used > 0) s.contextUsed = used
        val total = u.optJSONObject("_meta")?.optJSONObject("antigravity")?.optJSONObject("turnUsage")
        if (total == null) {
            // No model call: a conversation opened or resumed, or made smaller (/compact).
            if (used in 1 until before) emit(s, "compacted") { put("contextTokens", used) } else emitConfigured(s)
            return
        }
        if (changed) emitConfigured(s)
        val earlier = s.turnUsage.takeIf { it.optLong("totalTokens") <= total.optLong("totalTokens") } ?: JSONObject()
        s.turnUsage = total
        if (s.stopped) return
        fun added(key: String) = (total.optLong(key) - earlier.optLong(key)).coerceAtLeast(0)
        flush(s, JSONObject().put("input", added("inputTokens")).put("output", added("outputTokens")).put("cacheRead", added("cachedReadTokens"))
            .put("cacheWrite", added("cachedWriteTokens")).put("reasoning", added("thoughtTokens")).put("totalTokens", added("totalTokens")))
    }

    private fun onCall(s: Live, u: JSONObject) {
        val id = u.optString("toolCallId")
        val known = s.calls[id]
        val name = u.optString("name").ifEmpty { known?.first ?: u.optString("title").ifEmpty { "tool" } }
        val args = u.optJSONObject("rawInput") ?: u.optJSONObject("args") ?: known?.second ?: JSONObject()
        val (tool, shownArgs) = AgyTools.shown(name, args)
        // Waiting on for an earlier call isn't a step of its own: that call's step is still open.
        val waits = tool == AgyTools.WAIT.name
        if (known == null) {
            // An update of a call that is over (or from before a Stop).
            if (u.optString("sessionUpdate") != "tool_call") return
            flush(s, null)
            if (!waits) emit(s, "tool_start") { put("tool", tool).put("args", shownArgs) }
        }
        s.calls[id] = name to args
        val status = u.optString("status")
        if (status != "completed" && status != "failed") return
        s.calls.remove(id)
        val output = AgyTools.output(name, u)
        if (AgyTools.isApp(name) && AgyTools.isStillRunning(output)) { if (!waits) s.parked += tool; return }
        val ended = if (waits) s.parked.removeFirstOrNull() ?: return else tool
        emit(s, "tool_end") { put("tool", ended).put("isError", status == "failed").put("output", output) }
    }

    /** The turn is over: calls agy never closed end with it. */
    private fun closeCalls(s: Live) {
        val open = s.calls.values.map { (name, args) -> AgyTools.shown(name, args).first }.filter { it != AgyTools.WAIT.name } + s.parked
        open.forEach { tool -> emit(s, "tool_end") { put("tool", tool).put("isError", true).put("output", "") } }
        s.calls.clear()
        s.parked.clear()
    }

    /** agy's plan (ACP): shown like the app's own todo_write, whose call it would otherwise be. */
    private fun onPlan(s: Live, u: JSONObject) {
        val entries = u.optJSONArray("entries") ?: return
        val todos = JSONArray((0 until entries.length()).mapNotNull { entries.optJSONObject(it) }
            .map { JSONObject().put("content", it.optString("content")).put("status", it.optString("status")) })
        emit(s, "tool_start") { put("tool", "todo_write").put("args", JSONObject().put("todos", todos)) }
        emit(s, "tool_end") { put("tool", "todo_write").put("isError", false).put("output", "") }
    }

    // ---- what agy asks ----------------------------------------------------------------------------

    private fun onRequest(c: AcpConnection, id: Any, method: String, params: JSONObject) {
        val s = byConversation[params.optString("sessionId")]
        when {
            method == "session/request_permission" -> scope.launch {
                val outcome = runCatching { if (s == null) null else permission(s, params) }
                    .onFailure { log("permission: $it") }.getOrNull()
                c.reply(id, JSONObject().put("outcome",
                    if (outcome == null) JSONObject().put("outcome", "cancelled") else JSONObject().put("outcome", "selected").put("optionId", outcome)))
            }
            method == "elicitation/create" && s != null && params.optString("mode", "form") == "form" -> scope.launch {
                val schema = params.optJSONObject("requestedSchema") ?: JSONObject()
                val answers = runCatching { askUser(s, AgyForm.questions(schema, params.optString("message"))) }
                    .onFailure { log("question: $it") }.getOrNull()
                c.reply(id, if (answers == null) JSONObject().put("action", "cancel")
                else JSONObject().put("action", "accept").put("content", AgyForm.content(schema, answers)))
            }
            else -> c.refuse(id, -32601, "$method is not supported")
        }
    }

    /** May agy do what it asks? The id of the option chosen, or null when the question was withdrawn (Stop). */
    private suspend fun permission(s: Live, params: JSONObject): String? {
        val call = params.optJSONObject("toolCall") ?: JSONObject()
        val callId = call.optString("toolCallId")
        val known = synchronized(s) { s.calls[callId] }
        val name = known?.first ?: call.optString("name")
        val args = call.optJSONObject("rawInput") ?: known?.second ?: JSONObject()
        val a = params.optJSONArray("options") ?: JSONArray()
        val options = (0 until a.length()).map { a.getJSONObject(it) }
        fun of(vararg kinds: String) = kinds.firstNotNullOfOrNull { k -> options.firstOrNull { it.optString("kind") == k } }
        val allow = of("allow_once")
        val reject = of("reject_once", "reject_always")
        // The app's own tools are checked where they run (runAppTool), each call.
        if (AgyTools.isApp(name) && allow != null) return allow.optString("optionId")
        val (tool, shownArgs) = AgyTools.shown(name, args)
        val verdict = before(s.id, callId, tool, shownArgs)
        if (verdict != null) {
            if (verdict.optBoolean("terminate", true)) end(s)
            return reject?.optString("optionId")
        }
        val question = JSONObject().put("id", "permission").put("question", call.optString("title").ifEmpty { tool }.lineSequence().first().take(200))
            .put("detail", AgyTools.detail(name, args, call.optJSONArray("content")))
            .put("options", JSONArray(options.map { JSONObject().put("label", it.optString("name")) }))
            .put("intent", JSONObject().put("kind", "approval").put("approve", allow?.optString("name").orEmpty())
                .put("reject", reject?.optString("name").orEmpty()).put("always", of("allow_always")?.optString("name").orEmpty()))
        val answer = askUser(s, JSONArray().put(question))?.optJSONObject(0) ?: return null
        val label = answer.optJSONArray("selected")?.optString(0).orEmpty()
        // Skipped, or words instead of a choice: not an OK.
        return (options.firstOrNull { label.isNotEmpty() && it.optString("name") == label } ?: reject)?.optString("optionId")
    }

    /** The user's answers to [questions], or null when they were withdrawn. */
    private suspend fun askUser(s: Live, questions: JSONArray): JSONArray? {
        val h = host ?: return null
        val ask = "agy-${asks.incrementAndGet()}"
        s.openAsks += ask
        try {
            val r = h.call("ask_user", JSONObject().put("session", s.id).put("ask", ask).put("questions", questions)) as? JSONObject
            return r?.optJSONArray("answers")
        } finally {
            s.openAsks -= ask
        }
    }

    private suspend fun before(session: String, call: String, tool: String, args: JSONObject): JSONObject? =
        (host ?: throw IllegalStateException("no tool host")).call("before_tool",
            JSONObject().put("session", session).put("call", call).put("tool", tool).put("args", args)) as? JSONObject

    /** The app ended the run (a declined tap, too many steps): agy stops, and the session goes idle as after any turn. */
    private fun end(s: Live) { s.conn.notify("session/cancel", JSONObject().put("sessionId", s.conversation)) }

    /** The app's tools at work, by "<session>/<call>", until their result was handed to agy. */
    private val appRuns = ConcurrentHashMap<String, Deferred<JSONObject>>()

    /**
     * A call of one of the app's tools, from [McpServer]. agy gives an MCP call three minutes and takes no other limit
     * over ACP, but the user may need longer to allow a tap. So a call that isn't done in time goes on, and the model
     * is told to wait for it with [AgyTools.WAIT].
     */
    private suspend fun runAppTool(session: String, call: String, name: String, args: JSONObject): JSONObject {
        val id = if (name == AgyTools.WAIT.name) args.optString("id") else call
        val run = if (id == call) scope.async { appTool(session, call, name, args) }.also { appRuns["$session/$call"] = it }
        else appRuns["$session/$id"] ?: return toolText("No call $id is running.", isError = true)
        val result = withTimeoutOrNull(appCallMs) { run.await() } ?: return toolText(AgyTools.stillRunning(id))
        appRuns.remove("$session/$id")
        return result
    }

    /** One of the app's tools: the checks, then the tool. */
    private suspend fun appTool(session: String, call: String, name: String, args: JSONObject): JSONObject = try {
        checkedTool(session, call, name, args)
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        toolText(e.message ?: e.javaClass.simpleName, isError = true)
    }

    private suspend fun checkedTool(session: String, call: String, name: String, args: JSONObject): JSONObject {
        val s = sessions[session] ?: return toolText("This session is not open.", isError = true)
        // Over before this call reached the app: nothing may run any more.
        if (synchronized(s) { s.stopped }) return toolText("Stopped by the user.", isError = true)
        s.appCalls += call
        try {
            before(session, call, name, args)?.let { verdict ->
                if (verdict.optBoolean("terminate", true)) end(s)
                return toolText(verdict.optString("reason", "Blocked by the app."), isError = true)
            }
            val r = host!!.call("tool", JSONObject().put("session", session).put("call", call).put("name", name).put("args", args)) as? JSONObject
                ?: return toolText("No result.", isError = true)
            val image = r.optJSONObject("image") ?: return toolText(r.optString("text"), r.optBoolean("isError"))
            // (Off the caller's thread: a dozen small encodings.)
            val split = withContext(Dispatchers.Default) { runCatching { picture(image.optString("data")) }.onFailure { log("picture: $it") }.getOrNull() }
            val text = r.optString("text") + (split?.let { "\n${it.note}" } ?: "")
            return toolText(text, r.optBoolean("isError")).also { out ->
                for (data in split?.parts ?: listOf(image.optString("data"))) {
                    out.getJSONArray("content").put(JSONObject().put("type", "image").put("data", data).put("mimeType", split?.type ?: image.optString("mimeType")))
                }
            }
        } finally {
            s.appCalls -= call
        }
    }

    private suspend fun cancelAppTool(session: String, call: String) {
        if (sessions[session]?.appCalls?.contains(call) != true) return
        runCatching { host?.call("tool_cancel", JSONObject().put("session", session).put("call", call)) }
    }

    private fun toolText(text: String, isError: Boolean = false) =
        JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text))).put("isError", isError)

    // ---- helpers ----------------------------------------------------------------------------------

    private inline fun emit(s: Live, type: String, fill: JSONObject.() -> Unit = {}) = emitFor(s.id, type, fill)

    private inline fun emitFor(session: String, type: String, fill: JSONObject.() -> Unit = {}) {
        if (!_events.tryEmit(JSONObject().put("type", type).put("session", session).apply(fill))) log("agy: event $type for $session lost")
    }

    override fun debugCrash() = restart()

    /** Ends agy too: its input closes with the connection. */
    override fun destroy() {
        connection?.close()
        runCatching { server?.close() }
        mcp.stop()
        scope.cancel()
    }

    companion object {
        const val ID = "agy"
        /** The saved transcript is `[{"agy": "<conversation id>"}]`: agy has the conversation itself. */
        private const val MARK = "agy"
        /** The folder [options] opens its throwaway conversation in. */
        const val SCRATCH = "agy"
        private const val QUIET_MS = 6_000L
        private const val COMMANDS_WAIT_MS = 3_000L
        /** Ends of a turn that aren't the model being done. */
        private val STOP_REASONS = mapOf(
            "max_tokens" to "The answer reached the model's length limit.",
            "max_turn_requests" to "Antigravity reached its limit of steps for one turn. Send a message to go on.",
            "refusal" to "The model declined to go on with this.",
        )

        internal fun parseOptions(a: JSONArray?): AgyOptions? {
            val byId = (0 until (a?.length() ?: return null)).mapNotNull { a.optJSONObject(it) }.associateBy { it.optString("id") }
            fun list(o: JSONObject?) = o?.optJSONArray("options").let { l ->
                (0 until (l?.length() ?: 0)).mapNotNull { l!!.optJSONObject(it) }.map { AgyOption(it.optString("value"), it.optString("name")) }
            }
            val model = byId["model"] ?: return null
            val level = byId["thought_level"]
            return AgyOptions(list(model), model.optString("currentValue"), list(level), level?.optString("currentValue").orEmpty())
        }
    }
}
