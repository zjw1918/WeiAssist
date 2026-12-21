package com.lanqi.weiassist.agent

import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.lanqi.weiassist.agy.AgyChoice
import com.lanqi.weiassist.agy.AgyOption
import com.lanqi.weiassist.agy.AgyOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Sets Google's Antigravity CLI (agy) up in Termux: installs it with Google's own installer (a native Android build for
 * arm64 phones) into ~/.local/bin, updates it, and signs the user in to Google. agy keeps the sign-in itself; the app
 * never sees the account's tokens. Also the user's choice among the models agy offers, which are the account's own (made in
 * AI providers), and agy's own tool permission ([toolPermission], in agy's settings file).
 *
 * The scripts' state is in ~/.weiassist-agy (a log each, and the pid of the one running), so [status] tells where they
 * stand also after the app was closed meanwhile.
 */
class AgySetup(context: Context, private val termux: Termux, private val scope: CoroutineScope) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("agy", Context.MODE_PRIVATE)

    data class Status(
        /** Why Termux can't run commands for this app, or null when it can (then the rest is known). */
        val termuxProblem: String? = null,
        /** The installed version, or null if agy isn't installed (or doesn't run). */
        val version: String? = null,
        /** An installation or update runs now. */
        val installing: Boolean = false,
        /** The last one failed, with this exit code. */
        val failedCode: Int? = null,
        /** The end of its output. */
        val log: String = "",
    )

    sealed interface Readiness {
        data object Ready : Readiness
        data object NotInstalled : Readiness
        data object Installing : Readiness
        data object SignedOut : Readiness
        data class Termux(val problem: String) : Readiness
    }

    /** Where the sign-in stands: agy asks for it with a link, and waits for what the page shows then. */
    sealed interface SignIn {
        data object Idle : SignIn
        data object Starting : SignIn
        /** The user signs in at [url], and brings back the code (or the address of the page they end on). */
        data class Waiting(val url: String, val checking: Boolean = false) : SignIn
        data class Failed(val message: String) : SignIn
    }

    private val _launching = MutableStateFlow(false)
    /** [install] handed its script to Termux and it hasn't ended yet. */
    val launching: StateFlow<Boolean> = _launching.asStateFlow()

    private val _signIn = MutableStateFlow<SignIn>(SignIn.Idle)
    val signIn: StateFlow<SignIn> = _signIn.asStateFlow()

    private val _signedIn = MutableStateFlow(if (prefs.contains(KEY_SIGNED_IN)) prefs.getBoolean(KEY_SIGNED_IN, false) else null)
    /** Whether agy has an account, as it last said; null: not asked yet. */
    val signedIn: StateFlow<Boolean?> = _signedIn.asStateFlow()

    private val _options = MutableStateFlow(prefs.getString(KEY_OPTIONS, null)?.let(::optionsFrom))
    /** The models and thinking levels agy last offered. */
    val options: StateFlow<AgyOptions?> = _options.asStateFlow()

    private val _choice = MutableStateFlow(AgyChoice(prefs.getString(KEY_MODEL, null), prefs.getString(KEY_LEVEL, null)))
    /** The user's model and thinking level; null parts: agy's own default. */
    val choice: StateFlow<AgyChoice> = _choice.asStateFlow()

    private val _toolPermission = MutableStateFlow(prefs.getString(KEY_TOOL_PERMISSION, null))
    /** agy's tool permission ([TOOL_PERMISSIONS]) as its settings file last said; null: not read yet. */
    val toolPermission: StateFlow<String?> = _toolPermission.asStateFlow()

    /** agy told whether it has an account. */
    fun onSignedIn(yes: Boolean) {
        if (_signedIn.value == yes) return
        _signedIn.value = yes
        prefs.edit().putBoolean(KEY_SIGNED_IN, yes).apply()
    }

    fun onOptions(o: AgyOptions) {
        if (_options.value == o) return
        _options.value = o
        prefs.edit().putString(KEY_OPTIONS, optionsJson(o)).apply()
    }

    fun choose(c: AgyChoice) {
        _choice.value = c
        prefs.edit().putString(KEY_MODEL, c.model).putString(KEY_LEVEL, c.level).apply()
    }

    suspend fun readiness(): Readiness {
        termux.setupProblem()?.let { return Readiness.Termux(it) }
        val s = status()
        return when {
            s.termuxProblem != null -> Readiness.Termux(s.termuxProblem)
            s.installing || launching.value -> Readiness.Installing
            s.version == null -> Readiness.NotInstalled
            // Not asked yet counts as signed in: agy may have been set up by hand, and it says so itself if not.
            signedIn.value == false -> Readiness.SignedOut
            else -> Readiness.Ready
        }
    }

    /** Why agy can't run now, or null when it can. For logs and the model; Settings shows its own words. */
    suspend fun problem(): String? = when (val r = readiness()) {
        Readiness.Ready -> null
        is Readiness.Termux -> r.problem
        Readiness.NotInstalled -> NOT_SET_UP
        Readiness.Installing -> "Antigravity is being installed in Termux. Wait for it to finish (Settings → AI engine → Set up Antigravity)."
        Readiness.SignedOut -> "Antigravity is not signed in: sign in with Google in AI providers → Antigravity."
    }

    suspend fun status(): Status {
        termux.setupProblem()?.let { return Status(termuxProblem = it) }
        val script = """
            d="${'$'}{HOME}/.weiassist-agy"
            if running install; then echo installing=1; else echo installing=0; fi
            echo "code=${'$'}(cat "${'$'}{d}/install.code" 2> /dev/null)"
            [ -x "${'$'}{HOME}/.local/bin/agy" ] && echo "version=${'$'}("${'$'}{HOME}/.local/bin/agy" --version 2> /dev/null < /dev/null | head -1)"
            echo "$LOG_MARK"
            tail -c 8000 "${'$'}{d}/install.log" 2> /dev/null
            exit 0
        """.trimIndent()
        val r = run(script, 20) ?: return Status(termuxProblem = Termux.NO_ANSWER)
        if (r.first != 0) return Status(termuxProblem = r.second.ifBlank { "Termux could not run the command." })
        return parse(r.second)
    }

    /**
     * Install agy with Google's installer, or update the one there is, in the background: it goes on in Termux if the
     * user leaves the app. [after] runs when it has ended. Returns false if one was already running.
     */
    fun install(after: () -> Unit = {}): Boolean {
        if (!_launching.compareAndSet(false, true)) return false
        scope.launch(Dispatchers.IO) {
            val awake = app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "weiassist:agy-setup")
            awake.acquire(INSTALL_SEC * 1000L)
            try {
                val script = """
                    d="${'$'}{HOME}/.weiassist-agy"; mkdir -p "${'$'}{d}"
                    running install && exit 10
                    echo ${'$'}${'$'} > "${'$'}{d}/install.pid"; rm -f "${'$'}{d}/install.code"
                    {
                      (
                        set -eo pipefail
                        for t in curl tmux tar; do command -v "${'$'}{t}" > /dev/null || miss="${'$'}{miss} ${'$'}{t}"; done
                        [ -z "${'$'}{miss}" ] || { pkg update -y -o Dpkg::Options::=--force-confold; pkg install -y -o Dpkg::Options::=--force-confold ${'$'}{miss}; }
                        case "${'$'}(uname -m)" in aarch64 | arm64) ;; *) echo "Antigravity has no Android build for this phone's processor (${'$'}(uname -m))."; exit 20 ;; esac
                        if [ -x "${'$'}{HOME}/.local/bin/agy" ]; then "${'$'}{HOME}/.local/bin/agy" update
                        else curl -fsSL --connect-timeout 30 "$INSTALLER" -o "${'$'}{d}/install.sh"; bash "${'$'}{d}/install.sh"; rm -f "${'$'}{d}/install.sh"; fi
                        "${'$'}{HOME}/.local/bin/agy" --version
                      )
                      echo ${'$'}? > "${'$'}{d}/install.code"
                    } < /dev/null > "${'$'}{d}/install.log" 2>&1
                    rm -f "${'$'}{d}/install.pid"
                    exit "${'$'}(cat "${'$'}{d}/install.code")"
                """.trimIndent()
                val r = run(script, INSTALL_SEC)
                Log.i(TAG, "install ended: ${r?.first}")
            } finally {
                if (awake.isHeld) awake.release()
                _launching.value = false
                after()
            }
        }
        return true
    }

    /**
     * Start agy's sign-in in Termux. It prints a link and waits for the code the sign-in page ends with; its input is a
     * named pipe, so [finishSignIn] can answer it later. Returns the link, or null ([signIn] says why).
     */
    suspend fun startSignIn(): String? {
        _signIn.value = SignIn.Starting
        val script = """
            d="${'$'}{HOME}/.weiassist-agy"; mkdir -p "${'$'}{d}" && cd "${'$'}{d}" || exit 1
            if running login; then
              kill "${'$'}(cat login.pid)" 2> /dev/null
              for i in ${'$'}(seq 20); do [ -f login.pid ] || break; sleep 0.25; done
            fi
            rm -f login.in login.log login.code; mkfifo -m 600 login.in || exit 1
            # Open both ways: agy's input doesn't end between the app's writes.
            ( exec 4<> login.in; echo ${'$'}BASHPID > login.pid
              timeout $SIGN_IN_SEC "${'$'}{HOME}/.local/bin/agy" acp --login <&4 > login.log 2>&1 &
              c=${'$'}!; trap "kill ${'$'}{c}" TERM; wait "${'$'}{c}"
              echo ${'$'}? > login.code; rm -f login.in login.pid ) > /dev/null 2>&1 < /dev/null &
            for i in ${'$'}(seq 60); do
              [ -f login.code ] && break
              grep -q 'https://' login.log 2> /dev/null && { sleep 0.3; break; }
              sleep 0.5
            done
            cat login.log
            exit 0
        """.trimIndent()
        val r = run(script, 45)
        val url = r?.second?.let { LINK.find(it)?.value }
        _signIn.value = when {
            url != null -> SignIn.Waiting(url)
            r == null -> SignIn.Failed(Termux.NO_ANSWER)
            else -> SignIn.Failed(r.second.ifBlank { "Antigravity gave no sign-in link." }.trim().takeLast(600))
        }
        return url
    }

    /** The user brought back [code] (or the address of the page they ended on). Returns whether agy took it. */
    suspend fun finishSignIn(code: String): Boolean {
        val waiting = _signIn.value as? SignIn.Waiting ?: return false
        _signIn.value = waiting.copy(checking = true)
        // $1 = the code, passed as an argument.
        val script = """
            cd "${'$'}{HOME}/.weiassist-agy" || exit 1
            running login && [ -p login.in ] || { echo "The sign-in ran out of time. Start it again."; exit 5; }
            printf '%s\n' "${'$'}{1}" > login.in
            for i in ${'$'}(seq 80); do [ -f login.code ] && break; sleep 0.5; done
            c="${'$'}(cat login.code 2> /dev/null)"
            [ "${'$'}{c}" = 0 ] && exit 0
            sed '1,/press Enter/d' login.log | grep . | tail -5
            [ -n "${'$'}{c}" ] || kill "${'$'}(cat login.pid)" 2> /dev/null
            exit 6
        """.trimIndent()
        val r = run(script, 60, code.trim())
        val ok = r?.first == 0
        _signIn.value = if (ok) SignIn.Idle else SignIn.Failed(r?.second?.trim()?.takeLast(600)?.ifBlank { null } ?: if (r == null) Termux.NO_ANSWER else "Antigravity did not accept the code.")
        if (ok) onSignedIn(true)
        return ok
    }

    /** The user gave the sign-in up. */
    suspend fun cancelSignIn() {
        _signIn.value = SignIn.Idle
        run("cd \"${'$'}{HOME}/.weiassist-agy\" && running login && kill \"${'$'}(cat login.pid)\"; exit 0", 20)
    }

    /** Read agy's tool permission from its settings file; null if Termux didn't answer or the file can't be read. */
    suspend fun readToolPermission(): String? {
        val text = readSettings() ?: return null
        val v = toolPermissionOf(text) ?: return null
        _toolPermission.value = v
        prefs.edit().putString(KEY_TOOL_PERMISSION, v).apply()
        return v
    }

    /**
     * Set agy's tool permission to [value], keeping the rest of its settings file. A running agy reads it when it next
     * starts. Returns null, or why it could not.
     */
    suspend fun setToolPermission(value: String): String? {
        require(value in TOOL_PERMISSIONS) { value }
        val text = readSettings() ?: return Termux.NO_ANSWER
        val changed = withToolPermission(text, value) ?: return "agy's settings file is not valid JSON: $SETTINGS"
        // $1 = the new file. Written beside it and moved, so agy never reads half of it.
        val script = """
            f="$SETTINGS_SH"; mkdir -p "${'$'}{f%/*}" || exit 1
            printf '%s\n' "${'$'}{1}" > "${'$'}{f}.weiassist" && mv "${'$'}{f}.weiassist" "${'$'}{f}"
        """.trimIndent()
        val r = run(script, 20, changed) ?: return Termux.NO_ANSWER
        if (r.first != 0) return r.second.ifBlank { "Termux could not write agy's settings." }
        _toolPermission.value = value
        prefs.edit().putString(KEY_TOOL_PERMISSION, value).apply()
        return null
    }

    /** agy's settings file as it is ("" if there is none yet), or null if Termux didn't answer. */
    private suspend fun readSettings(): String? {
        val r = run("f=\"$SETTINGS_SH\"; [ -f \"${'$'}{f}\" ] || exit 0; cat \"${'$'}{f}\"", 20) ?: return null
        return if (r.first == 0) r.second else null
    }

    /** Run [script] with [RUNNING] defined and $1… = [args]: exit code and output, or null if Termux didn't answer. */
    private suspend fun run(script: String, timeoutSec: Long, vararg args: String): Pair<Int, String>? {
        val r = termux.execute(arrayOf("-c", RUNNING + script, "bash", *args), timeoutSec) ?: return null
        if (r.getInt("err", Termux.RESULT_OK) != Termux.RESULT_OK) return 1 to r.getString("errmsg").orEmpty().ifBlank { "Termux could not run the command." }
        return r.getInt("exitCode", -1) to r.getString("stdout").orEmpty()
    }

    companion object {
        private const val TAG = "AgySetup"
        private const val INSTALLER = "https://antigravity.google/cli/install.sh"
        private const val LOG_MARK = "--- log ---"
        private const val INSTALL_SEC = 60 * 60L
        private const val SIGN_IN_SEC = 900
        private const val KEY_SIGNED_IN = "signedIn"
        private const val KEY_OPTIONS = "options"
        private const val KEY_MODEL = "model"
        private const val KEY_LEVEL = "level"
        private const val KEY_TOOL_PERMISSION = "toolPermission"
        private const val SETTINGS = "~/.gemini/antigravity-cli/settings.json"
        private const val SETTINGS_SH = "\${HOME}/.gemini/antigravity-cli/settings.json"

        /** agy's tool permissions (its "Tool Execution Policy"), its default first. */
        val TOOL_PERMISSIONS = listOf("request-review", "always-proceed", "strict", "proceed-in-sandbox")
        const val DEFAULT_TOOL_PERMISSION = "request-review"

        /** The tool permission agy's settings file [json] gives (no file, or none set: agy's default); null if not JSON. Pure. */
        internal fun toolPermissionOf(json: String): String? {
            if (json.isBlank()) return DEFAULT_TOOL_PERMISSION
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            return o.optString("toolPermission").ifEmpty { DEFAULT_TOOL_PERMISSION }
        }

        /** agy's settings file [json] ("" for none) with its tool permission set to [value]; null if not JSON. Pure. */
        internal fun withToolPermission(json: String, value: String): String? {
            val o = if (json.isBlank()) JSONObject() else runCatching { JSONObject(json) }.getOrNull() ?: return null
            return o.put("toolPermission", value).toString(2)
        }
        const val NOT_SET_UP = "Antigravity is not installed yet: set it up in Settings → AI engine → Set up Antigravity."
        private val LINK = Regex("""https://accounts\.google\.com/\S+""")
        private val VERSION = Regex("""\d+\.\d+[0-9A-Za-z.+-]*""")

        /** `running <name>`: is the script whose pid is in ~/.weiassist-agy/<name>.pid still there? (Its shell is a bash.) */
        private const val RUNNING = "running() { p=\"\$(cat \"\${HOME}/.weiassist-agy/\${1}.pid\" 2> /dev/null)\"; " +
            "[ -n \"\${p}\" ] && tr '\\0' ' ' < \"/proc/\${p}/cmdline\" 2> /dev/null | grep -q weiassist-agy; }\n"

        /** Read what the status script printed. Pure, for tests. */
        internal fun parse(out: String): Status {
            val values = out.substringBefore(LOG_MARK).lines()
                .mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it) to l.substring(it + 1).trim() } }.toMap()
            val installing = values["installing"] == "1"
            return Status(
                version = values["version"]?.let { VERSION.find(it)?.value }, installing = installing,
                failedCode = if (installing) null else values["code"]?.toIntOrNull()?.takeIf { it != 0 },
                log = DshSetup.cleanLog(out.substringAfter(LOG_MARK, "")),
            )
        }

        internal fun optionsJson(o: AgyOptions): String {
            fun list(l: List<AgyOption>) = JSONArray(l.map { JSONObject().put("value", it.value).put("name", it.name) })
            return JSONObject().put("models", list(o.models)).put("model", o.model).put("levels", list(o.levels)).put("level", o.level).toString()
        }

        internal fun optionsFrom(json: String): AgyOptions? = runCatching {
            val o = JSONObject(json)
            fun list(key: String) = o.getJSONArray(key).let { a -> (0 until a.length()).map { i -> a.getJSONObject(i).let { AgyOption(it.getString("value"), it.getString("name")) } } }
            AgyOptions(list("models"), o.getString("model"), list("levels"), o.getString("level"))
        }.getOrNull()
    }
}
