package com.lanqi.weiassist.agent

import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.lanqi.weiassist.core.SecureStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom

/**
 * The AI gateway: magpie (github.com/yetone/magpie), run in Termux. magpie's own installer puts its official Android
 * build in $PREFIX/bin, and `magpie update` updates it (the running one restarts into the new version), so the user
 * gets each release from magpie itself.
 *
 * It runs in a tmux session of its own ([start]), serving every network interface on [GatewayLink.PORT] (other
 * devices need a gateway key, made in its console) and its console only on loopback ([WEB_PORT]) behind [webKey].
 * It doesn't end with the app: it is a server for this phone and its network. Termux's wake lock keeps it running
 * with the screen off; with Termux:Boot it starts again after a reboot, else when the app next starts ([autoStart]).
 *
 * magpie keeps its settings, keys and sign-ins in Termux's home (~/.config/magpie), where everything in Termux can read
 * them, as with agy's and dsh's own. The scripts' state is in ~/.weiassist-magpie.
 */
class MagpieSetup(context: Context, private val termux: Termux, private val scope: CoroutineScope) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("magpie", Context.MODE_PRIVATE)

    data class Status(
        /** Why Termux can't run commands for this app, or null when it can (then the rest is known). */
        val termuxProblem: String? = null,
        /** The installed version, or null if magpie isn't installed (or doesn't run). */
        val version: String? = null,
        /** An installation or update runs now. */
        val installing: Boolean = false,
        /** The last one failed, with this exit code. */
        val failedCode: Int? = null,
        /** The installation's or update's output, the end of it. */
        val log: String = "",
        /** The app's magpie runs (its tmux session is there; whether it answers is [GatewayLink.serving]). */
        val running: Boolean = false,
        /** The end of what the running magpie printed. */
        val serveLog: String = "",
    )

    private val _launching = MutableStateFlow(false)
    /** [install] handed its script to Termux and it hasn't ended yet. */
    val launching: StateFlow<Boolean> = _launching.asStateFlow()

    private val _version = MutableStateFlow(prefs.getString(KEY_VERSION, null))
    /** The installed version as Termux last said; null: not installed, or not asked yet. */
    val version: StateFlow<String?> = _version.asStateFlow()

    private val _enabled = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, false))
    /** The user turned the gateway on: it is started again when it isn't running. */
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    /** The console's key: made once, kept in the Keystore-sealed store, so its link stays the same. */
    val webKey: String by lazy {
        val store = SecureStore(app, "magpie-web")
        store.read() ?: ByteArray(18).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }.also(store::write)
    }

    /** magpie's console (providers, sign-ins, routing, usage, gateway keys), on this phone only. */
    val consoleUrl: String get() = "http://127.0.0.1:$WEB_PORT/?k=$webKey"

    suspend fun status(): Status {
        termux.setupProblem()?.let { return Status(termuxProblem = it) }
        val script = """
            d="${'$'}{HOME}/.weiassist-magpie"
            if running install; then echo installing=1; else echo installing=0; fi
            echo "code=${'$'}(cat "${'$'}{d}/install.code" 2> /dev/null)"
            [ -x "$BIN" ] && echo "version=${'$'}("$BIN" --version 2> /dev/null < /dev/null | head -1)"
            TMUX_TMPDIR="${'$'}{d}/.tmux" tmux has-session -t magpie 2> /dev/null && echo running=1
            echo "$LOG_MARK"
            tail -c 8000 "${'$'}{d}/install.log" 2> /dev/null
            echo "$SERVE_MARK"
            tail -c 4000 "${'$'}{d}/magpie.log" 2> /dev/null
            exit 0
        """.trimIndent()
        val r = run(script, 20) ?: return Status(termuxProblem = Termux.NO_ANSWER)
        if (r.first != 0) return Status(termuxProblem = r.second.ifBlank { "Termux could not run the command." })
        // magpie prints its console link, which carries the key: the screen shows it without.
        return parse(r.second).let { it.copy(serveLog = it.serveLog.replace(webKey, "…")) }.also { s ->
            if (!s.installing && s.version != _version.value) {
                _version.value = s.version
                prefs.edit().putString(KEY_VERSION, s.version).apply()
            }
        }
    }

    /**
     * Install magpie with its own installer, or update the one there is (`magpie update`, which restarts the running
     * one into the new version), in the background: it goes on in Termux if the user leaves the app. [after] runs when
     * it has ended. Returns false if one was already running.
     */
    fun install(after: () -> Unit = {}): Boolean {
        if (!_launching.compareAndSet(false, true)) return false
        scope.launch(Dispatchers.IO) {
            val awake = app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "weiassist:magpie-setup")
            awake.acquire(INSTALL_SEC * 1000L)
            try {
                val script = """
                    d="${'$'}{HOME}/.weiassist-magpie"; mkdir -p "${'$'}{d}"
                    running install && exit 10
                    echo ${'$'}${'$'} > "${'$'}{d}/install.pid"; rm -f "${'$'}{d}/install.code"
                    {
                      (
                        set -eo pipefail
                        for t in curl tmux; do command -v "${'$'}{t}" > /dev/null || miss="${'$'}{miss} ${'$'}{t}"; done
                        [ -z "${'$'}{miss}" ] || { pkg update -y -o Dpkg::Options::=--force-confold; pkg install -y -o Dpkg::Options::=--force-confold ${'$'}{miss}; }
                        case "${'$'}(uname -m)" in aarch64 | arm64) ;; *) echo "magpie has no Android build for this phone's processor (${'$'}(uname -m))."; exit 20 ;; esac
                        if [ -x "$BIN" ]; then MAGPIE_ADDR="127.0.0.1:${GatewayLink.PORT}" "$BIN" update
                        else curl -fsSL --connect-timeout 30 "$INSTALLER" -o "${'$'}{d}/install.sh"; sh "${'$'}{d}/install.sh"; rm -f "${'$'}{d}/install.sh"; fi
                        "$BIN" --version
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

    /** Turn the gateway on or off, and remember it. Returns null, or why it could not. */
    suspend fun setEnabled(on: Boolean): String? {
        _enabled.value = on
        prefs.edit().putBoolean(KEY_ENABLED, on).apply()
        return if (on) start() else stop()
    }

    /** At the app's start: on again if the user left it on and it isn't running (a reboot without Termux:Boot). */
    suspend fun autoStart() {
        if (!_enabled.value || termux.setupProblem() != null) return
        // One that an earlier version of the app started has no task to hold it (see LAUNCH): it is started again, once.
        if (withContext(Dispatchers.IO) { GatewayLink.serving() } && (prefs.getBoolean(KEY_HELD, false) || !status().running)) return
        start()?.let { Log.w(TAG, "autostart: $it") }
    }

    /**
     * Start magpie in its tmux session; one running is replaced. Its launch script (with the console's key) is a file
     * in ~/.weiassist-magpie. It runs again if it stops (a crash, an update). [LAUNCH], a file there too, starts the
     * session and stays; the Termux:Boot script runs it as well.
     */
    private suspend fun start(): String? {
        termux.setupProblem()?.let { return it }
        // $1 = the console's key, $2 = LAUNCH.
        val script = Termux.PRELUDE + """
            d="${'$'}{HOME}/.weiassist-magpie"; mkdir -p "${'$'}{d}/.tmux"
            [ -x "$BIN" ] && command -v tmux > /dev/null || { echo "$NOT_SET_UP"; exit 3; }
            umask 077
            cat > "${'$'}{d}/run.sh" << EOF
            #!$PREFIX/bin/bash
            # Written by WeiAssist: magpie, the AI gateway, for this phone and its network. Started again if it stops.
            export MAGPIE_ADDR=0.0.0.0:${GatewayLink.PORT} MAGPIE_WEB_KEY='${'$'}{1}' DO_NOT_TRACK=1
            while :; do
              echo "--- \${'$'}(date '+%F %T') magpie serve"
              "$BIN" serve --web=127.0.0.1:$WEB_PORT < /dev/null
              echo "--- \${'$'}(date '+%F %T') magpie ended (\${'$'}?)"
              sleep 3
            done >> "${'$'}{d}/magpie.log" 2>&1
            EOF
            chmod 700 "${'$'}{d}/run.sh"
            # Keep the log small: it is only for the setup screen.
            [ -f "${'$'}{d}/magpie.log" ] && tail -c 200000 "${'$'}{d}/magpie.log" > "${'$'}{d}/magpie.log.1" && mv "${'$'}{d}/magpie.log.1" "${'$'}{d}/magpie.log"
            printf '%s\n' "${'$'}{2}" > "${'$'}{d}/launch.sh"; chmod 700 "${'$'}{d}/launch.sh"
            rm -f "${'$'}{d}/launched"
            # Termux:Boot (if installed) starts it after a reboot.
            b="${'$'}{HOME}/.termux/boot"; mkdir -p "${'$'}{b}"
            printf '%s\n' '#!$PREFIX/bin/sh' '# Written by WeiAssist: start the AI gateway (magpie) after a reboot.' 'exec "${'$'}{HOME}/.weiassist-magpie/launch.sh"' > "${'$'}{b}/weiassist-magpie"
            chmod 700 "${'$'}{b}/weiassist-magpie"
        """.trimIndent()
        val check = """
            d="${'$'}{HOME}/.weiassist-magpie"
            for i in ${'$'}(seq 80); do [ -f "${'$'}{d}/launched" ] && break; sleep 0.1; done
            sleep 2
            TMUX_TMPDIR="${'$'}{d}/.tmux" tmux has-session -t magpie 2> /dev/null || { echo "magpie stopped at once:"; tail -15 "${'$'}{d}/magpie.log"; exit 4; }
        """.trimIndent()
        fun failure(r: Pair<Int, String>) = r.second.ifBlank { "Termux could not start the gateway (exit code ${r.first})." }.trim()
        val written = run(script, 30, webKey, LAUNCH) ?: return Termux.NO_ANSWER
        if (written.first != 0) return failure(written)
        termux.begin(arrayOf("$FOLDER/launch.sh"), "gateway")
        val r = run(check, 30) ?: return Termux.NO_ANSWER
        if (r.first != 0) return failure(r)
        prefs.edit().putBoolean(KEY_HELD, true).apply()
        return null
    }

    private suspend fun stop(): String? {
        termux.setupProblem()?.let { return it }
        val script = Termux.PRELUDE + """
            d="${'$'}{HOME}/.weiassist-magpie"
            rm -f "${'$'}{HOME}/.termux/boot/weiassist-magpie"
            TMUX_TMPDIR="${'$'}{d}/.tmux" tmux kill-session -t magpie 2> /dev/null
            sync_lock > /dev/null 2>&1
            exit 0
        """.trimIndent()
        val r = run(script, 20) ?: return Termux.NO_ANSWER
        return if (r.first == 0) null else r.second.ifBlank { "Termux could not stop the gateway." }
    }

    /** Run [script] with [RUNNING] defined and $1… = [args]: exit code and output, or null if Termux didn't answer. */
    private suspend fun run(script: String, timeoutSec: Long, vararg args: String): Pair<Int, String>? {
        val r = termux.execute(arrayOf("-c", RUNNING + script, "bash", *args), timeoutSec) ?: return null
        if (r.getInt("err", Termux.RESULT_OK) != Termux.RESULT_OK) return 1 to r.getString("errmsg").orEmpty().ifBlank { "Termux could not run the command." }
        return r.getInt("exitCode", -1) to r.getString("stdout").orEmpty()
    }

    companion object {
        private const val TAG = "MagpieSetup"
        private const val INSTALLER = "https://usemagpie.ai/install.sh"
        private const val PREFIX = "/data/data/com.termux/files/usr"
        /** Where magpie's installer puts it in Termux. */
        private const val BIN = "$PREFIX/bin/magpie"
        const val WEB_PORT = 3430
        private const val LOG_MARK = "--- log ---"
        private const val SERVE_MARK = "--- serve ---"
        private const val INSTALL_SEC = 30 * 60L
        private const val KEY_VERSION = "version"
        private const val KEY_ENABLED = "enabled"
        /** The running gateway was started with [LAUNCH]. */
        private const val KEY_HELD = "held"
        private const val FOLDER = "/data/data/com.termux/files/home/.weiassist-magpie"
        const val NOT_SET_UP = "The AI gateway (magpie) is not installed yet: set it up in Settings → AI gateway."
        private val VERSION = Regex("""\d+\.\d+[0-9A-Za-z.+-]*""")

        /**
         * launch.sh: run.sh in the tmux session "magpie" (one there is replaced), under Termux's wake lock, so Android keeps
         * Termux, and with it magpie, running. It stays as long as magpie does, as the parent of its tmux: ColorOS ends
         * processes that have none (see [Termux.begin]).
         */
        internal val LAUNCH = """
            #!$PREFIX/bin/bash
            # Written by WeiAssist: the AI gateway (magpie), until it is turned off.
            d="${'$'}{HOME}/.weiassist-magpie"; mkdir -p "${'$'}{d}/.tmux"; export TMUX_TMPDIR="${'$'}{d}/.tmux"
            up() { tmux show-options -s exit-empty > /dev/null 2>&1; }
            tmux kill-server 2> /dev/null
            for i in ${'$'}(seq 30); do up || break; sleep 0.1; done
            tmux -D > /dev/null 2>&1 &
            for i in ${'$'}(seq 30); do up && break; sleep 0.1; done
            tmux new-session -d -s magpie "${'$'}{d}/run.sh" || { kill ${'$'}!; exit 1; }
            tmux set-option -s exit-empty on # the server, and with it this, ends with magpie's session
            # The mark Termux.PRELUDE's sync_lock goes by: it lets go of the lock once neither this nor a session's job runs.
            termux-wake-lock; mkdir -p "${'$'}{HOME}/sessions" && touch "${'$'}{HOME}/sessions/.wakelock"
            touch "${'$'}{d}/launched"
            wait
        """.trimIndent()

        /** `running <name>`: is the script whose pid is in ~/.weiassist-magpie/<name>.pid still there? (Its shell is a bash.) */
        private const val RUNNING = "running() { p=\"\$(cat \"\${HOME}/.weiassist-magpie/\${1}.pid\" 2> /dev/null)\"; " +
            "[ -n \"\${p}\" ] && tr '\\0' ' ' < \"/proc/\${p}/cmdline\" 2> /dev/null | grep -q weiassist-magpie; }\n"

        /** Read what the status script printed. Pure, for tests. */
        internal fun parse(out: String): Status {
            val head = out.substringBefore(LOG_MARK)
            val values = head.lines()
                .mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it) to l.substring(it + 1).trim() } }.toMap()
            val installing = values["installing"] == "1"
            val logs = out.substringAfter(LOG_MARK, "")
            return Status(
                version = values["version"]?.let { VERSION.find(it)?.value }, installing = installing,
                failedCode = if (installing) null else values["code"]?.toIntOrNull()?.takeIf { it != 0 },
                log = DshSetup.cleanLog(logs.substringBefore(SERVE_MARK)),
                running = values["running"] == "1",
                serveLog = DshSetup.cleanLog(logs.substringAfter(SERVE_MARK, "")),
            )
        }
    }
}
