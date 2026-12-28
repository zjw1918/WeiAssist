package com.lanqi.weiassist.agent

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.lanqi.weiassist.core.SecureStore
import com.lanqi.weiassist.workspace.Pane
import com.lanqi.weiassist.workspace.PaneState
import com.lanqi.weiassist.workspace.Snapshot
import com.lanqi.weiassist.workspace.Wei
import com.lanqi.weiassist.workspace.WeiAddress
import com.lanqi.weiassist.workspace.WeiException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Agent workspaces (docs/AGENT_OS.md): terminals in Termux where coding agents run side by side. `wei`, which comes with
 * this app, keeps them on a tmux of its own; this class puts it there, starts it and follows its panes.
 *
 * Unlike sessions, panes don't end with the app, unless the user chose so ([endWithApp]). Off until the user turns it
 * on: then nothing of it runs or is installed.
 */
class Workspaces(context: Context, private val termux: Termux, private val scope: CoroutineScope) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("workspaces", Context.MODE_PRIVATE)
    private val store = SecureStore(app, "wei")

    sealed interface State {
        /** Not asked yet, or being started. */
        data object Starting : State
        /** Termux can't run it: [needsSetup] when its own setup is what is missing. */
        data class Problem(val text: String, val needsSetup: Boolean) : State
        data class On(val now: Snapshot) : State
    }

    private val _state = MutableStateFlow<State>(State.Starting)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _enabled = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, false))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _endWithApp = MutableStateFlow(prefs.getBoolean(KEY_END_WITH_APP, false))
    /** The user wants closing the app to end the panes too. */
    val endWithApp: StateFlow<Boolean> = _endWithApp.asStateFlow()

    private val _phone = MutableStateFlow(prefs.getBoolean(KEY_PHONE, false))
    /** The user lets the agents use the phone's apps. */
    val phone: StateFlow<Boolean> = _phone.asStateFlow()
    fun setPhone(on: Boolean) { prefs.edit().putBoolean(KEY_PHONE, on).apply(); _phone.value = on }

    private val _actFreely = MutableStateFlow(prefs.getBoolean(KEY_ACT_FREELY, false))
    /** They press Send, Delete and buttons an app hides without a question to the user; a payment is still asked about. */
    val actFreely: StateFlow<Boolean> = _actFreely
    fun setActFreely(on: Boolean) { prefs.edit().putBoolean(KEY_ACT_FREELY, on).apply(); _actFreely.value = on }

    private val guard = TermuxGuard(app, termux)
    /** An app is about to be opened on the phone's own screen (see [TermuxGuard.shield]). */
    suspend fun beforeOpen(pkg: String): String? = guard.shield(pkg)

    /** Does what they do themselves with the phone's tools; set by the owner. */
    var panePhone: PanePhone? = null

    /** wei's state for as long as it is connected; [Wei.watch] ends with an IOException. */
    private suspend fun watch(a: WeiAddress) = _phone.collectLatest { on ->
        try {
            coroutineScope {
                if (on) launch { panePhone?.let { p -> Wei.servePhone(a, PanePhone.tools()) { pane, name, args -> use(p, pane, name, args) } } }
                Wei.watch(a).collect { now ->
                    _state.value = State.On(now)
                    guard.hold(now.panes.any { it.runs })
                    withContext(Dispatchers.Main) { panePhone?.onPanes(now.panes) }
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { panePhone?.endAll() }
        }
    }

    private suspend fun use(p: PanePhone, pane: String, name: String, args: JSONObject): JSONObject {
        val from = (_state.value as? State.On)?.now?.pane(pane) ?: return PanePhone.text(PanePhone.GONE, isError = true)
        return try {
            p.call(from, name, args)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "$name for $pane failed", e)
            PanePhone.text(e.message ?: e.javaClass.simpleName, isError = true)
        }
    }

    private val version: String by lazy { app.assets.open("wei/version").bufferedReader().use { it.readText().trim() } }
    private val starting = Mutex()
    @Volatile private var known: WeiAddress? = null
    /** Counts [wake]s: whoever waits for wei tries again. */
    private val wakes = MutableStateFlow(0)

    init {
        scope.launch(Dispatchers.IO) { _enabled.collectLatest { on -> if (on) follow() } }
    }

    fun setEnabled(on: Boolean) {
        if (_enabled.value == on) return
        prefs.edit().putBoolean(KEY_ENABLED, on).apply()
        _enabled.value = on
        if (!on) scope.launch { stopAll() }
    }

    suspend fun setEndWithApp(on: Boolean) {
        prefs.edit().putBoolean(KEY_END_WITH_APP, on).apply()
        _endWithApp.value = on
        if (termux.setupProblem() != null) return
        // A file, so that Termux knows it too when the app is killed (Termux.watchForAppEnd).
        termux.execute(arrayOf("-c", if (on) "mkdir -p \"$DIR\" && touch \"$DIR/end-with-app\"" else "rm -f \"$DIR/end-with-app\""), 20)
        if (on) termux.watchForAppEnd()
    }

    /** The user looks at the workspaces: start wei if it isn't running. */
    fun wake() { wakes.value++ }

    /** Follows wei's panes for as long as the workspaces are on. It starts wei only when the user looks ([wake]). */
    private suspend fun follow() {
        known = known ?: saved()
        var seen = 0 // a wake that came before this counts
        while (true) {
            val wanted = wakes.value != seen
            seen = wakes.value
            val a = if (wanted) address() else known?.takeIf { current(it) }
            if (a != null) {
                try {
                    watch(a)
                } catch (e: WeiException) {
                    Log.w(TAG, "wei: ${e.message}")
                    known = null
                } catch (_: IOException) {
                }
            }
            // Lost while in use: it may only have been replaced, or have ended with its last pane's Termux.
            if (_state.value is State.On) {
                delay(1_000)
                known?.let { k -> try { watch(k) } catch (_: IOException) { } }
                val was = (_state.value as? State.On)?.now
                _state.value = State.Starting
                if (was != null && revive(was)) continue
                // Looks at it from before the loss don't count: Termux may have to come to the front, or the user ended it.
                seen = if (TermuxGuard.appVisible()) NEVER else wakes.value
            }
            guard.hold(false)
            wakes.first { it != seen }
        }
    }

    /** When the phone ended Termux and it was got back, lately. */
    private val revivals = ArrayDeque<Long>()

    /**
     * The phone ended Termux ([was]: how things stood): start it again, and the agents that were at work, which go on in their
     * conversations. Those that had finished wait for the user, as ever. Not without end: a phone that is too full stays so.
     */
    private suspend fun revive(was: Snapshot): Boolean {
        val atWork = atWork(was.panes)
        if (atWork.isEmpty() || !guard.endedByPhone()) return false
        val now = SystemClock.elapsedRealtime()
        while (revivals.isNotEmpty() && now - revivals.first() > REVIVALS_MS) revivals.removeFirst()
        if (revivals.size >= REVIVALS) { Log.w(TAG, "Termux was ended again: left to the user"); return false }
        revivals += now
        Log.i(TAG, "the phone ended Termux: starting it and ${atWork.size} agents again")
        if (address() == null) return false
        for (p in atWork) {
            // wei sees a moment after its start what is gone.
            for (i in 1..5) { if (again(p.id).isSuccess) break; delay(1_000) }
            request(JSONObject().put("op", "send").put("pane", p.id).put("text", REVIVED)).onFailure { Log.w(TAG, "${p.name} was not told: ${it.message}") }
        }
        return true
    }

    /** Where wei listens, installed and started first if need be; null (and [state] says why) when it can't be. */
    suspend fun address(): WeiAddress? = starting.withLock {
        withContext(Dispatchers.IO) {
            known?.let { if (current(it)) return@withContext it }
            start().also { known = it }
        }
    }

    /** Whether this app's own wei answers there. After an update an older one may, until [start] replaces it. */
    private suspend fun current(a: WeiAddress): Boolean =
        runCatching { Wei.call(a, JSONObject().put("op", "hello")) }.getOrNull()?.optString("version") == version

    private suspend fun start(): WeiAddress? {
        termux.setupProblem()?.let { return problem(it, needsSetup = true) }
        if (!guard.up()) return problem(Termux.NO_ANSWER, needsSetup = false)
        // Its own command, which stays: what wei starts belongs to it (wei/main.go, keep). Without wei there it does nothing.
        fun keep() = termux.begin(arrayOf("-c", KEEP, "bash", version), "workspaces")
        keep()
        var r = ask(START) ?: return problem(Termux.NO_ANSWER, needsSetup = false)
        if (r.first == NOT_THERE) {
            install()?.let { return problem(it, needsSetup = false) }
            keep()
            r = ask(START) ?: return problem(Termux.NO_ANSWER, needsSetup = false)
        }
        when (r.first) {
            0 -> Unit
            // Termux ran nothing: it doesn't take commands from other apps yet, or isn't unpacked. Its setup shows which.
            REFUSED -> return problem(r.second.trim(), needsSetup = true)
            NO_TOOLS -> return problem("tmux and curl are missing in Termux.", needsSetup = true)
            WRONG_PROCESSOR -> return problem("Agent workspaces need a 64-bit ARM phone.", needsSetup = false)
            else -> return problem(r.second.trim().ifEmpty { "exit code ${r.first}" }, needsSetup = false)
        }
        if (_endWithApp.value) termux.watchForAppEnd()
        val o = runCatching { JSONObject(r.second.lines().last { it.startsWith("{") }) }.getOrNull()
            ?: return problem(r.second.trim(), needsSetup = false)
        val a = WeiAddress(o.getInt("port"), o.getString("token"))
        store.write("${a.port} ${a.token}")
        return a
    }

    private fun saved(): WeiAddress? = store.read()?.split(' ')?.takeIf { it.size == 2 }?.let { (p, t) -> p.toIntOrNull()?.let { WeiAddress(it, t) } }

    private fun problem(text: String, needsSetup: Boolean): WeiAddress? {
        _state.value = State.Problem(text, needsSetup)
        return null
    }

    /** Put this app's wei into Termux (its curl fetches it from here, once). Null, or why it failed. */
    private suspend fun install(): String? {
        val file = File(app.cacheDir, "wei-$version")
        try {
            app.assets.open("wei/wei").use { i -> file.outputStream().use(i::copyTo) }
            val (r, ok) = LoopbackTransfer.send(file) { url -> termux.execute(arrayOf("-c", INSTALL, "bash", url, Termux.PRELUDE + "sync_lock"), 60) }
            if (ok && r?.getInt("exitCode", -1) == 0) return null
            r ?: return Termux.NO_ANSWER
            return (r.getString("errmsg").orEmpty() + r.getString("stderr").orEmpty()).trim().ifEmpty { "wei could not be copied into Termux." }
        } catch (e: IOException) {
            return e.message ?: "wei could not be copied into Termux."
        } finally {
            file.delete()
        }
    }

    private suspend fun ask(script: String): Pair<Int, String>? {
        val r = termux.execute(arrayOf("-c", script, "bash", version), 40) ?: return null
        if (r.getInt("err", Termux.RESULT_OK) != Termux.RESULT_OK) return REFUSED to r.getString("errmsg").orEmpty()
        return r.getInt("exitCode", -1) to (r.getString("stdout").orEmpty() + r.getString("stderr").orEmpty())
    }

    private suspend fun request(o: JSONObject): Result<JSONObject> = runCatching {
        val a = address() ?: throw IOException((state.value as? State.Problem)?.text ?: Termux.NO_ANSWER)
        Wei.call(a, o)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    /** The pane on screen: what happens there needs no notification. */
    @Volatile var viewing: String? = null

    /**
     * Open a pane running [type] (`claude`, `codex`, `agy`, `pi`, `shell`, `ubuntu`), in [workspace] or else in the one [dir]
     * belongs to; beside the panes of [tab], or in a tab of its own. Its id. An agent that isn't installed installs itself there.
     */
    suspend fun open(type: String, name: String = "", dir: String = "", workspace: String = "", tab: String = ""): Result<String> {
        val o = JSONObject().put("op", "new").put("type", type).put("name", name.trim()).put("dir", dir.trim()).put("workspace", workspace).put("tab", tab)
        return request(o).map { it.getString("pane") }
    }

    /** Start a pane that ended, where it was; an agent goes on with its conversation if it told wei how. */
    suspend fun again(pane: String): Result<Unit> = request(JSONObject().put("op", "again").put("pane", pane)).map { }

    /** Free a finished agent's memory now. Opening it, or a message, wakes it in the same conversation. */
    suspend fun sleep(pane: String): Result<Unit> = request(JSONObject().put("op", "sleep").put("pane", pane)).map { }

    /** Whether an agent's program stays when it has finished. */
    suspend fun keepAwake(pane: String, on: Boolean): Result<Unit> = request(JSONObject().put("op", "awake").put("pane", pane).put("on", on)).map { }

    /** Show a pane beside those of [tab], or in a tab of its own (empty). */
    suspend fun move(pane: String, tab: String): Result<Unit> = request(JSONObject().put("op", "move").put("pane", pane).put("tab", tab)).map { }

    suspend fun renameWorkspace(id: String, name: String): Result<Unit> = request(JSONObject().put("op", "workspace").put("workspace", id).put("name", name)).map { }

    /** End a workspace's panes and take it off the list; with [files], delete its folder too, for good. */
    suspend fun deleteWorkspace(id: String, files: Boolean): Result<Unit> =
        request(JSONObject().put("op", "workspace-close").put("workspace", id).put("files", files)).map { }

    suspend fun rename(pane: String, name: String): Result<Unit> = request(JSONObject().put("op", "rename").put("pane", pane).put("name", name)).map { }

    /** End a pane and what runs in it. */
    suspend fun close(pane: String): Result<Unit> = request(JSONObject().put("op", "close").put("pane", pane)).map { }

    /** End every pane, and wei. */
    suspend fun stopAll() {
        if (termux.setupProblem() != null) return
        termux.execute(arrayOf("-c", STOP), 30)
        _state.value = State.On(Snapshot(workspaces = (_state.value as? State.On)?.now?.workspaces.orEmpty()))
    }

    /** The user closed the app. */
    suspend fun onAppClosed() {
        if (_enabled.value && _endWithApp.value) stopAll()
    }

    internal companion object {
        private const val TAG = "Workspaces"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_PHONE = "phone"
        private const val KEY_ACT_FREELY = "act_freely"
        private const val KEY_END_WITH_APP = "end_with_app"
        private const val DIR = "\${HOME}/.weiassist-os"
        private const val NOT_THERE = 10
        private const val NO_TOOLS = 11
        private const val WRONG_PROCESSOR = 12
        private const val REFUSED = 1000 // no exit code of a program
        private const val NEVER = -1
        private const val REVIVALS = 3
        private const val REVIVALS_MS = 30 * 60_000L
        /** The agents that were in the middle of something, and can go on with it. Pure, for tests. */
        internal fun atWork(panes: List<Pane>) = panes.filter { it.isAgent && it.runs && it.resumes && it.state == PaneState.Working }

        /** What an agent is told that was started again. */
        internal const val REVIVED = "From WeiAssist, not the user: the phone ran short of memory and ended Termux while you were at work, " +
            "and you with it. You were started again in the same conversation. Whatever you did last may not have happened, and programs " +
            "you had running are gone. Look at how things stand now, on the phone's screen too if you were using it, and go on with your task."

        /** $1 = this app's version of wei. */
        private val START = """
            case "${'$'}(uname -m)" in aarch64 | arm64) ;; *) exit $WRONG_PROCESSOR ;; esac
            command -v tmux > /dev/null && command -v curl > /dev/null || exit $NO_TOOLS
            w="$DIR/bin/wei"
            [ -x "${'$'}{w}" ] && [ "${'$'}("${'$'}{w}" version)" = "${'$'}{1}" ] || exit $NOT_THERE
            exec "${'$'}{w}" start --kept
        """.trimIndent()

        /** $1 = this app's version of wei. */
        private val KEEP = """
            w="$DIR/bin/wei"
            [ -x "${'$'}{w}" ] && [ "${'$'}("${'$'}{w}" version)" = "${'$'}{1}" ] || exit 0
            command -v tmux > /dev/null || exit 0
            exec "${'$'}{w}" keep > /dev/null 2>&1
        """.trimIndent()

        /** $1 = where to fetch wei, $2 = the script that decides whether the phone may sleep (wei runs it). */
        private val INSTALL = """
            umask 077
            d="$DIR"; mkdir -p "${'$'}{d}/bin" || exit 1
            curl -sS -f --max-time 50 -o "${'$'}{d}/bin/wei.new" "${'$'}{1}" || exit 1
            chmod 700 "${'$'}{d}/bin/wei.new" && mv -f "${'$'}{d}/bin/wei.new" "${'$'}{d}/bin/wei" || exit 1
            printf '%s\n' "${'$'}{2}" > "${'$'}{d}/sync-lock"
        """.trimIndent()

        /** Also for Termux's own watcher, when the app was killed. */
        const val STOP = "[ -x \"$DIR/bin/wei\" ] && \"$DIR/bin/wei\" stop > /dev/null 2>&1"
        const val STOP_IF_WANTED = "[ -f \"$DIR/end-with-app\" ] && { $STOP; }"
    }
}
