package com.lanqi.weiassist.agent

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs the agent's bash commands in Termux (com.termux) with its RUN_COMMAND service, and gets the result
 * back through a PendingIntent. Termux is a separate app, so commands run as its user: they share its
 * packages and home, and cannot read this app's files. Each session works in ~/sessions/<id>.
 *
 * The user sets Termux up once: `allow-external-apps=true` in ~/.termux/termux.properties, and this app
 * holds the "Run commands in Termux environment" permission. [run] says what is missing otherwise.
 */
class Termux(context: Context) {
    private val app = context.applicationContext
    private val requests = AtomicInteger()
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<android.os.Bundle?>>()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val req = i.getIntExtra(EXTRA_REQUEST, -1)
            pending.remove(req)?.complete(i.getBundleExtra("result"))
        }
    }

    init {
        // Termux sends the PendingIntent as this app, so the receiver needs no export.
        ContextCompat.registerReceiver(app, receiver, IntentFilter(ACTION_RESULT), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /** Installs Termux itself. */
    val installer = TermuxApp(app)

    fun installed() = runCatching { app.packageManager.getPackageInfo(PACKAGE, 0) }.isSuccess

    /** Termux's Google Play build has no RUN_COMMAND service; the F-Droid and GitHub builds do. */
    fun runnable() = app.packageManager.resolveService(Intent(ACTION_RUN).setPackage(PACKAGE), 0) != null

    fun permitted() = ContextCompat.checkSelfPermission(app, PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** Sessions that have used bash: only they have a folder and jobs to clean up. */
    private val prefs = app.getSharedPreferences("termux", Context.MODE_PRIVATE)
    private fun used(session: String) = session in prefs.getStringSet("used", emptySet())!!

    private fun markUsed(session: String, on: Boolean) {
        val set = prefs.getStringSet("used", emptySet())!!.toMutableSet()
        if (if (on) set.add(session) else set.remove(session)) prefs.edit().putStringSet("used", set).apply()
    }

    /**
     * Start DeepSeek Harness (the dsh AI core) in Ubuntu in Termux (set up by [DshSetup]), in a tmux session of its own,
     * with [env] (the bridge's port and secret, model keys) passed as arguments, never spliced into the script.
     * A dsh already running is replaced. Returns why it couldn't start, or null.
     */
    suspend fun launchDsh(env: Map<String, String>): String? {
        setupProblem()?.let { return it }
        val script = HELD_TMUX + """
            d="${'$'}{HOME}/.weiassist-dsh"
            # dsh runs in Ubuntu (proot-distro, see dsh-host/termux/setup-proot.sh): there Node is linux-arm64, which dsh's
            # native modules support (Termux's own Node is "android"). Ubuntu sees this home as /root.
            [ -x "${'$'}{d}/linux/run/node_modules/.bin/dsh" ] && command -v proot-distro > /dev/null || { echo "${'$'}{0}"; exit 3; }
            export TMUX_TMPDIR="${'$'}{d}/.tmux"; mkdir -p "${'$'}{TMUX_TMPDIR}"
            # dsh's own bash and file tools run unconfined (danger-full-access; the user chose this): its sandbox backends
            # (bubblewrap, Landlock) can't work in proot on Android, and dsh refuses to run them otherwise. That is the
            # power the app's Termux bash has too; the app's before_tool still gates every call.
            # holdTmux ends an earlier dsh, which survives its tmux session (proot and node are reparented).
            held_tmux "${'$'}{1}"; shift
            # NODE_COMPILE_CACHE: Node keeps the modules it compiled there (the bridge saves them once dsh is up), so
            # later boots skip most of that work. Node checks each entry against its file and Node's version.
            tmux new-session -d -s dsh proot-distro login ubuntu --termux-home -- env DSH_HOME=/root/.weiassist-dsh/linux/home WEIASSIST_SESSIONS_DIR=/root/sessions DSH_PERMISSION_MODE=danger-full-access NODE_COMPILE_CACHE=/root/.weiassist-dsh/linux/compile-cache "${'$'}@" sh -c 'cd /root/.weiassist-dsh/linux/run && exec node ./node_modules/.bin/dsh --profile weiassist > /root/.weiassist-dsh/dsh.log 2>&1'
            tmux set-option -s exit-empty on 2> /dev/null # the server ends with dsh
            # A dsh that dies at once (a missing package, a native module): say why instead of letting the app wait.
            sleep 6
            tmux has-session -t dsh 2> /dev/null || { echo "DeepSeek Harness stopped at once:"; tail -15 "${'$'}{d}/dsh.log"; exit 4; }
        """.trimIndent()
        // $0 = what to say when dsh isn't set up, $1 = this launch; then the environment.
        val nonce = System.nanoTime().toString()
        val args = arrayOf("-c", script, DshSetup.NOT_SET_UP, nonce) + env.map { (k, v) -> "$k=$v" }
        // First: it keeps Termux in the foreground during the boot, and replaces a watcher left by an earlier app.
        watchForAppEnd()
        begin(arrayOf("-c", holdTmux(STOP_DSH), "bash", ".weiassist-dsh", nonce), "dsh")
        val r = execute(args, 30) ?: return NO_ANSWER
        if (r.getInt("err", RESULT_OK) != RESULT_OK) return "Termux could not start DeepSeek Harness: ${r.getString("errmsg").orEmpty()}"
        val code = r.getInt("exitCode", -1)
        if (code != 0) return r.getString("stdout").orEmpty().ifBlank { r.getString("stderr").orEmpty() }.ifBlank { "exit code $code" }
        dshStarted = true
        return null
    }

    /**
     * Start Antigravity (the agy AI core, installed by [AgySetup]) in a tmux session of its own: its stdin and stdout
     * are a connection to this app's loopback [port], opened with [secret] as the first line. One already running is
     * replaced. It ends when the connection does. Returns why it couldn't start, or null.
     */
    suspend fun launchAgy(port: Int, secret: String): String? {
        setupProblem()?.let { return it }
        val script = HELD_TMUX + """
            d="${'$'}{HOME}/.weiassist-agy"; mkdir -p "${'$'}{d}/.tmux"
            [ -x "${'$'}{HOME}/.local/bin/agy" ] && command -v tmux > /dev/null || { echo "${'$'}{1}"; exit 3; }
            export TMUX_TMPDIR="${'$'}{d}/.tmux"
            held_tmux "${'$'}{4}"
            # exec: agy keeps the shell's pid, which is how STOP_AGY finds it (and no other agy the user runs).
            # fd 4 stays on the terminal: with none left open on it, tmux takes the window for ended and hangs agy up.
            tmux new-session -d -s agy bash -c '
              exec 4>&1 2> "${'$'}{HOME}/.weiassist-agy/agy.log"
              echo ${'$'}${'$'} > "${'$'}{HOME}/.weiassist-agy/agy.pid"
              cd "${'$'}{HOME}" || exit 1
              exec 3<> "/dev/tcp/127.0.0.1/${'$'}{1}" || exit 1
              printf "%s\n" "${'$'}{2}" >&3
              export SHELL="${'$'}{PREFIX}/bin/bash"
              unset TMUX TMUX_PANE TMUX_TMPDIR
              exec "${'$'}{HOME}/.local/bin/agy" acp <&3 >&3 3>&-
            ' agy "${'$'}{2}" "${'$'}{3}"
            tmux set-option -s exit-empty on 2> /dev/null # the server ends with agy
            # One that dies at once (a build the phone can't run): say why instead of letting the app wait.
            sleep 2
            tmux has-session -t agy 2> /dev/null || { echo "Antigravity stopped at once:"; tail -15 "${'$'}{d}/agy.log"; exit 4; }
        """.trimIndent()
        watchForAppEnd()
        val nonce = System.nanoTime().toString()
        begin(arrayOf("-c", holdTmux(STOP_AGY), "bash", ".weiassist-agy", nonce), "agy")
        val r = execute(arrayOf("-c", script, "bash", AgySetup.NOT_SET_UP, port.toString(), secret, nonce), 30) ?: return NO_ANSWER
        if (r.getInt("err", RESULT_OK) != RESULT_OK) return "Termux could not start Antigravity: ${r.getString("errmsg").orEmpty()}"
        val code = r.getInt("exitCode", -1)
        if (code != 0) return r.getString("stdout").orEmpty().ifBlank { r.getString("stderr").orEmpty() }.ifBlank { "exit code $code" }
        agyStarted = true
        return null
    }

    /** Session [session]'s folder in Termux (made if needed), for a core that works there itself. */
    suspend fun sessionFolder(session: String): String {
        markUsed(session, true)
        return folder("sessions/${safe(session)}")
    }

    /** ~/[path] (made if needed), as an absolute path. [path] is the app's own, never the user's or a model's. */
    internal suspend fun folder(path: String): String {
        setupProblem()?.let { throw IllegalStateException(it) }
        val r = execute(arrayOf("-c", "mkdir -p \"\${HOME}/\${1}\"", "bash", path), 20) ?: throw IllegalStateException(NO_ANSWER)
        check(r.getInt("err", RESULT_OK) == RESULT_OK && r.getInt("exitCode", -1) == 0) {
            "Termux could not make the folder ~/$path: ${r.getString("errmsg").orEmpty()}${r.getString("stderr").orEmpty()}"
        }
        return "$HOME/$path"
    }

    /**
     * Run [command] with bash in session [session]'s folder, killed after [timeoutSec]. Returns what the model sees.
     * The session's tmux is its own (TMUX_TMPDIR in its folder), so its jobs can be found and stopped with it.
     */
    suspend fun run(session: String, call: String, command: String, timeoutSec: Int): String {
        setupProblem()?.let { return it }
        markUsed(session, true)
        watchForAppEnd()
        // $1 = the command, $2 = session folder, $3 = call id, $4 = timeout, $5 = TMUX_SHIM. The command is an argument,
        // never spliced into the script, so it needs no quoting. timeout runs in the background so the
        // pidfile holds its pid: Stop (tool_cancel) sends it TERM, and timeout passes that on to the whole job.
        val script = PRELUDE + """
            d="${'$'}{HOME}/sessions/${'$'}{2}"; mkdir -p "${'$'}{d}/.tmux" && cd "${'$'}{d}" || exit 97
            export TMUX_TMPDIR="${'$'}{d}/.tmux"
            # Everything the command starts carries the session's mark, also what it leaves running (cmd &, nohup):
            # the app finds those (sessionJobs) and ends them with the session (cleanUp, STOP_ALL).
            export WEIASSIST_SESSION="${'$'}{2}"
            # `tmux` is TMUX_SHIM, for what the command leaves running to have a parent.
            b="${'$'}{HOME}/sessions/.bin"; mkdir -p "${'$'}{b}" && [ "${'$'}(cat "${'$'}{b}/tmux" 2> /dev/null)" = "${'$'}{5}" ] ||
              { printf '%s\n' "${'$'}{5}" > "${'$'}{b}/tmux.${'$'}${'$'}" && chmod 700 "${'$'}{b}/tmux.${'$'}${'$'}" && mv -f "${'$'}{b}/tmux.${'$'}${'$'}" "${'$'}{b}/tmux"; }
            export PATH="${'$'}{b}:${'$'}{PATH}"
            p="${'$'}{d}/.bash-${'$'}{3}.pid"
            o="${'$'}{d}/.bash-${'$'}{3}.out"; e="${'$'}{d}/.bash-${'$'}{3}.err"
            timeout -k 5 "${'$'}{4}" bash -c "${'$'}{1}" < /dev/null > "${'$'}{o}" 2> "${'$'}{e}" & echo ${'$'}! > "${'$'}{p}"
            wait ${'$'}!; c=${'$'}?
            k="${'$'}{d}/.bash-${'$'}{3}.kept"
            [ -f "${'$'}{k}" ] && echo "${'$'}{c}" > "${'$'}{d}/.bash-${'$'}{3}.code"
            rm -f "${'$'}{p}"
            cat "${'$'}{o}"; cat "${'$'}{e}" >&2
            [ -f "${'$'}{k}" ] || rm -f "${'$'}{o}" "${'$'}{e}"
            sync_lock > /dev/null 2>&1
            exit ${'$'}{c}
        """.trimIndent()
        // The phone must not sleep mid-command (a build or test run with the screen off).
        val awake = app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "weiassist:bash")
        awake.acquire((timeoutSec + 30) * 1000L)
        val r = try {
            execute(arrayOf("-c", script, "bash", command, safe(session), safe(call), timeoutSec.toString(), TMUX_SHIM), timeoutSec + 30L)
        } finally {
            if (awake.isHeld) awake.release()
        } ?: return "No answer from Termux after ${timeoutSec + 30}s. Termux may be stopped by the system's battery saver: " +
            "open Termux once, and allow it to run in the background (autostart, no battery restrictions)."
        val err = r.getInt("err", RESULT_OK)
        if (err != RESULT_OK) return "Termux could not run the command: ${r.getString("errmsg").orEmpty()}\n$SETUP"
        return outcome(r.getInt("exitCode", -1), r.getString("stdout").orEmpty(), r.getString("stderr").orEmpty(), timeoutSec, length(r, "stdout_original_length"), length(r, "stderr_original_length"))
    }

    /** Where a command in the background is, when the core that waited for it is gone. */
    sealed interface Collected {
        data object Running : Collected
        data object Lost : Collected
        data class Done(val text: String) : Collected
    }

    /** See [Collected]. Null if Termux didn't answer. The files stay until [forget]: the result is safe until it was delivered. */
    suspend fun collect(session: String, call: String, timeoutSec: Int): Collected? {
        if (setupProblem() != null) return null
        val script = """
            x="${'$'}{HOME}/sessions/${'$'}{1}/.bash-${'$'}{2}"
            if [ ! -f "${'$'}{x}.code" ]; then
              [ -f "${'$'}{x}.pid" ] && kill -0 "${'$'}(cat "${'$'}{x}.pid")" 2> /dev/null && exit 10
              sleep 3
              [ -f "${'$'}{x}.code" ] || exit 11
            fi
            cat "${'$'}{x}.code"; cat "${'$'}{x}.out" 2> /dev/null; cat "${'$'}{x}.err" 2> /dev/null >&2
            exit 0
        """.trimIndent()
        val r = execute(arrayOf("-c", script, "bash", safe(session), safe(call)), PEEK_SEC) ?: return null
        if (r.getInt("err", RESULT_OK) != RESULT_OK) return null
        return when (r.getInt("exitCode", -1)) {
            10 -> Collected.Running
            11 -> Collected.Lost
            0 -> {
                val out = r.getString("stdout").orEmpty()
                val code = out.substringBefore('\n').trim().toIntOrNull() ?: return Collected.Lost
                Collected.Done(outcome(code, if ('\n' in out) out.substringAfter('\n') else "", r.getString("stderr").orEmpty(), timeoutSec, null, null))
            }
            else -> null
        }
    }

    /** A command in the background is over and its result delivered: remove what [run] kept of it. */
    suspend fun forget(session: String, call: String) {
        if (setupProblem() != null) return
        execute(arrayOf("-c", "rm -f \"\$HOME/sessions/$1/.bash-$2\".out \"\$HOME/sessions/$1/.bash-$2\".err \"\$HOME/sessions/$1/.bash-$2\".kept \"\$HOME/sessions/$1/.bash-$2\".code", "bash", safe(session), safe(call)), PEEK_SEC)
    }

    /**
     * What the model gets in place of the result of a [run] that goes on in the background: its output so far, and
     * how to look at it and stop it. Null if it has ended, or Termux didn't answer (the model then waits for the result).
     */
    suspend fun peek(session: String, call: String, timeoutSec: Int): String? {
        if (setupProblem() != null) return null
        val script = """
            d="${'$'}{HOME}/sessions/${'$'}{1}"; p="${'$'}{d}/.bash-${'$'}{2}.pid"
            [ -f "${'$'}{p}" ] || exit 3
            touch "${'$'}{d}/.bash-${'$'}{2}.kept"
            echo "${'$'}(cat "${'$'}{p}") ${'$'}(( ${'$'}(date +%s) - ${'$'}(stat -c %Y "${'$'}{p}") ))"
            tail -c $PEEK_BYTES "${'$'}{d}/.bash-${'$'}{2}.out" 2> /dev/null
            tail -c $PEEK_BYTES "${'$'}{d}/.bash-${'$'}{2}.err" 2> /dev/null >&2
            exit 0
        """.trimIndent()
        val r = execute(arrayOf("-c", script, "bash", safe(session), safe(call)), PEEK_SEC) ?: return null
        if (r.getInt("err", RESULT_OK) != RESULT_OK || r.getInt("exitCode", -1) != 0) return null
        return standIn(r.getString("stdout").orEmpty(), r.getString("stderr").orEmpty(), safe(session), safe(call), timeoutSec)
    }

    /** The end of what call [call] has printed so far, for the user to watch. Unlike [peek], it changes nothing. */
    suspend fun tail(session: String, call: String): String? {
        if (setupProblem() != null) return null
        val script = """
            d="${'$'}{HOME}/sessions/${'$'}{1}"
            tail -c $PEEK_BYTES "${'$'}{d}/.bash-${'$'}{2}.out" 2> /dev/null
            tail -c $PEEK_BYTES "${'$'}{d}/.bash-${'$'}{2}.err" 2> /dev/null
            exit 0
        """.trimIndent()
        val r = execute(arrayOf("-c", script, "bash", safe(session), safe(call)), PEEK_SEC) ?: return null
        return r.getString("stdout").takeIf { r.getInt("err", RESULT_OK) == RESULT_OK }
    }

    /** Stop a running [run] (the user pressed Stop). */
    suspend fun kill(session: String, call: String) {
        if (setupProblem() != null) return
        execute(arrayOf("-c", "rm -f \"\$HOME/sessions/$1/.bash-$2.kept\"; f=\"\$HOME/sessions/$1/.bash-$2.pid\"; [ -f \"\$f\" ] && kill -TERM \"\$(cat \"\$f\")\"", "bash", safe(session), safe(call)), 20)
    }

    /**
     * The session was stopped or [deleted]: end its tmux jobs and running commands. Its files in ~/sessions/<id> are
     * kept unless the user asked, when deleting, to remove them too ([files]): they may be a project the user works on
     * for months, so deleting a conversation must not wipe them by default.
     * Then Termux's wake lock is dropped if no session has jobs left.
     */
    suspend fun cleanUp(session: String, deleted: Boolean, files: Boolean = false) {
        // Deleting with its files: whatever ran there (the app's bash, dsh's own tools, the user by hand), the user chose.
        if (!(used(session) || deleted && files) || setupProblem() != null) return
        val id = safe(session)
        if (id.isEmpty()) return // "$HOME/sessions/" would be every session's folder
        // $1 = the session folder's name (only letters, digits, _ and -: it can't climb out of ~/sessions);
        // $2 = 1 to delete the folder after its jobs are ended.
        val script = PRELUDE + """
            [ -n "${'$'}{1}" ] || exit 0
            d="${'$'}{HOME}/sessions/${'$'}{1}"
            if [ -d "${'$'}{d}" ]; then
              TMUX_TMPDIR="${'$'}{d}/.tmux" tmux kill-server 2> /dev/null
              for p in /proc/[0-9]*; do tr '\0' '\n' < "${'$'}p/environ" 2> /dev/null | grep -qx "WEIASSIST_SESSION=${'$'}1" && kill -TERM "${'$'}{p#/proc/}" 2> /dev/null; done
              rm -f "${'$'}{d}"/.bash-*.kept
              for p in "${'$'}{d}"/.bash-*.pid; do [ -f "${'$'}{p}" ] && kill -TERM "${'$'}(cat "${'$'}{p}")" 2> /dev/null; done
              [ "${'$'}{2}" = 1 ] && rm -rf -- "${'$'}{d}"
            fi
            sync_lock > /dev/null 2>&1
            exit 0
        """.trimIndent()
        val wipe = deleted && files
        // A big folder (node_modules, a build) can take a while to remove.
        execute(arrayOf("-c", script, "bash", id, if (wipe) "1" else "0"), if (wipe) 180 else 30)
        if (deleted) markUsed(session, false)
    }

    /** The app was closed: end every session's tmux jobs and running commands. Their files stay. */
    suspend fun stopAllJobs() {
        if (prefs.getStringSet("used", emptySet()).isNullOrEmpty() || setupProblem() != null) return
        execute(arrayOf("-c", STOP_ALL), 30)
    }

    @Volatile private var dshStarted = false

    /** The app was closed but its process may live on, so the watcher won't fire: end dsh too. The next use boots it. */
    suspend fun stopDsh() {
        if (dshStarted && setupProblem() == null) execute(arrayOf("-c", STOP_DSH), 30)
        dshStarted = false
    }

    @Volatile private var agyStarted = false

    /** Likewise agy. */
    suspend fun stopAgy() {
        if (agyStarted && setupProblem() == null) execute(arrayOf("-c", STOP_AGY), 30)
        agyStarted = false
    }

    private val lifeline by lazy { AppLifeline(java.util.UUID.randomUUID().toString()) }
    private var watcherStartedAt = 0L

    /**
     * Have a watcher in Termux while this process lives: when the process ends, even by a force-stop (which is what
     * swiping the app away is on some phones), it ends dsh, agy and everything the sessions left running there (and the workspaces' panes, if the user wants that).
     *
     * Being a running task, it also keeps Termux's service in the foreground (its "1 task" notification), without a
     * wake lock. Otherwise Termux becomes a cached background app once a command ends, and some phones (HyperOS) then
     * give its processes almost no CPU: dsh took minutes to boot, or never connected.
     */
    @Synchronized internal fun watchForAppEnd() {
        val now = System.currentTimeMillis()
        if (lifeline.connected || now - watcherStartedAt < WATCHER_RETRY_MS) return
        watcherStartedAt = now
        val script = """
            # weiassist-watcher
            # An older watcher belongs to an app that's gone: it must not go on to end what this app starts.
            f="${'$'}{HOME}/.weiassist-watcher.pid"; p="${'$'}(cat "${'$'}{f}" 2> /dev/null)"
            [ -n "${'$'}{p}" ] && grep -q weiassist-watcher "/proc/${'$'}{p}/cmdline" 2> /dev/null && kill "${'$'}{p}" 2> /dev/null
            echo ${'$'}${'$'} > "${'$'}{f}"
            exec 3<> "/dev/tcp/127.0.0.1/${'$'}{1}" || exit 1
            printf '%s\n' "${'$'}{2}" >&3
            # Nothing arrives; the read ends when the connection does. Where HyperOS destroyed a frozen app's connection this
            # end is never told: the job then ends at the app's next start, by the sweep there.
            read -r -u 3 _
        """.trimIndent() + "\n" + STOP_DSH + "\n" + STOP_AGY + "\n" + Workspaces.STOP_IF_WANTED + "\n" + STOP_ALL
        begin(arrayOf("-c", script, "bash", lifeline.port.toString(), lifeline.token), "watcher")
    }

    /**
     * Start bash with [args] in Termux as a task that stays, with no result: Termux holds it, not this app. What must run on
     * and isn't to be ended by the phone belongs under one: ColorOS ends processes without a parent (reparented to init, as
     * all that detaches is) when an app is opened and memory is short.
     */
    internal fun begin(args: Array<String>, label: String) { start(command(args, label)) }

    /** Its service that takes commands. */
    internal fun service() = Intent(ACTION_RUN).setComponent(ComponentName(PACKAGE, "com.termux.app.RunCommandService"))

    /** Whether the phone lets this app hand it a command now, starting it if need be. */
    internal fun starts(): Boolean = start(command(arrayOf("-c", "exit 0"), "check")) == null

    /**
     * Copy [path] (relative to session [session]'s folder, or absolute) out of Termux into [dest], at most [maxBytes]:
     * Termux's curl uploads it to a one-shot endpoint in this app ([LoopbackTransfer]). Returns null when it
     * arrived, else what went wrong (for the model).
     */
    suspend fun pull(session: String, path: String, dest: java.io.File, maxBytes: Long): String? {
        setupProblem()?.let { return it }
        // $1 = session folder, $2 = path, $3 = most bytes, $4 = URL. Exit codes: 3 no file, 4 too large, 5 no curl.
        val script = """
            cd "${'$'}{HOME}/sessions/${'$'}{1}" 2> /dev/null || cd "${'$'}{HOME}"
            f="${'$'}{2/#\~/${'$'}HOME}"
            [ -f "${'$'}{f}" ] || exit 3
            [ "${'$'}(stat -c %s "${'$'}{f}")" -le "${'$'}{3}" ] || exit 4
            command -v curl > /dev/null || exit 5
            curl -sS -f --max-time 110 -H "Expect:" --data-binary @"${'$'}{f}" "${'$'}{4}"
        """.trimIndent()
        val (r, ok) = LoopbackTransfer.receive(dest, maxBytes) { url ->
            execute(arrayOf("-c", script, "bash", safe(session), path, maxBytes.toString(), url), 150)
        }
        if (ok) return null
        r ?: return "No answer from Termux."
        if (r.getInt("err", RESULT_OK) != RESULT_OK) return "Termux could not run the command: ${r.getString("errmsg").orEmpty()}"
        return when (r.getInt("exitCode", -1)) {
            3 -> "No such file in Termux: $path"
            4 -> "The file is larger than ${maxBytes / (1024 * 1024)} MB."
            5 -> "curl is missing in Termux: run `pkg install -y curl` with bash, then try again."
            else -> "The file could not be copied out of Termux. ${r.getString("stderr").orEmpty().take(300)}".trim()
        }
    }

    /**
     * Put [file] into session [session]'s folder as inbox/[name] (Termux's curl downloads it from a one-shot endpoint).
     * Returns the path in Termux (relative to the session's folder), or null if it failed.
     */
    suspend fun push(session: String, file: java.io.File, name: String): String? {
        if (setupProblem() != null) return null
        markUsed(session, true)
        val clean = name.replace('/', '_').replace('\\', '_').replace("\u0000", "").trim().trimStart('.').ifEmpty { "file" }.take(120)
        // $1 = session folder, $2 = file name (no slashes), $3 = URL. An existing file of that name gets a number.
        val script = """
            d="${'$'}{HOME}/sessions/${'$'}{1}/inbox"; mkdir -p "${'$'}{d}" && cd "${'$'}{d}" || exit 97
            n="${'$'}{2}"; i=1
            while [ -e "${'$'}{n}" ]; do n="${'$'}{i}-${'$'}{2}"; i=${'$'}((i+1)); done
            command -v curl > /dev/null || exit 5
            curl -sS -f --max-time 110 -o "${'$'}{n}" "${'$'}{3}" && echo "inbox/${'$'}{n}"
        """.trimIndent()
        val (r, ok) = LoopbackTransfer.send(file) { url -> execute(arrayOf("-c", script, "bash", safe(session), clean, url), 150) }
        if (!ok || r == null || r.getInt("exitCode", -1) != 0) return null
        return r.getString("stdout").orEmpty().trim().ifEmpty { null }
    }

    /**
     * Put [file] at [path] (relative to session [session]'s folder, ~/…, or absolute): its folders are made and an
     * existing file is replaced, as a whole (downloaded beside it, then moved). Null when done, else why not.
     */
    suspend fun pushTo(session: String, file: java.io.File, path: String): String? {
        setupProblem()?.let { return it }
        markUsed(session, true)
        // $1 = session folder, $2 = path, $3 = URL. Exit codes: 5 no curl, 6 a folder is in the way.
        val script = """
            d="${'$'}{HOME}/sessions/${'$'}{1}"; mkdir -p "${'$'}{d}" && cd "${'$'}{d}" || exit 97
            f="${'$'}{2/#\~/${'$'}HOME}"
            [ -d "${'$'}{f}" ] && exit 6
            mkdir -p "${'$'}(dirname "${'$'}{f}")" || exit 7
            command -v curl > /dev/null || exit 5
            t="${'$'}{f}.weiassist-writing"
            curl -sS -f --max-time 110 -o "${'$'}{t}" "${'$'}{3}" && mv -f "${'$'}{t}" "${'$'}{f}"
        """.trimIndent()
        val (r, ok) = LoopbackTransfer.send(file) { url -> execute(arrayOf("-c", script, "bash", safe(session), path, url), 150) }
        val code = r?.getInt("exitCode", -1) ?: return "No answer from Termux."
        if (ok && code == 0) return null
        if (r.getInt("err", RESULT_OK) != RESULT_OK) return "Termux could not run the command: ${r.getString("errmsg").orEmpty()}"
        return when (code) {
            5 -> "curl is missing in Termux: run `pkg install -y curl` with bash, then try again."
            6 -> "$path is a folder."
            7 -> "Could not make the folders for $path."
            else -> "The file could not be written in Termux. ${r.getString("stderr").orEmpty().take(300)}".trim()
        }
    }

    /**
     * Run a file tool's [script] with bash ($1… = [args], $SESSION = the session's folder name): exit code and output
     * (stdout, then stderr), or null if Termux didn't answer.
     */
    suspend fun fileScript(session: String, script: String, args: List<String>): Pair<Int, String>? {
        markUsed(session, true)
        val r = execute(arrayOf("-c", "SESSION=\"${'$'}{0}\"\n$script", safe(session)) + args.toTypedArray(), 60) ?: return null
        if (r.getInt("err", RESULT_OK) != RESULT_OK) return 2 to "Termux could not run the command: ${r.getString("errmsg").orEmpty()}"
        return r.getInt("exitCode", -1) to (r.getString("stdout").orEmpty() + r.getString("stderr").orEmpty())
    }

    /**
     * What session [session]'s work left running: its tmux jobs (its own tmux server, see [run]) and processes a
     * command started in the background (`cmd &`, nohup) that outlived it. Null if Termux didn't answer (then nothing
     * is known), empty when there are none.
     */
    suspend fun sessionJobs(session: String): List<SessionJob>? {
        if (setupProblem() != null || !used(session)) return emptyList()
        // Tab-separated: kind (tmux, process), name (or pid), start (epoch seconds), the command.
        val script = TMUX_SOCKET + """
            if [ -S "${'$'}s" ]; then
              tmux -S "${'$'}s" ls -F 'tmux	#{session_name}	#{session_created}	#{pane_start_command}' 2> /dev/null
            fi
            # Processes a command left behind (cmd &, nohup): marked as this session's (run exports the mark), orphaned (their
            # parent is 1), and not tmux's own server.
            for p in /proc/[0-9]*; do
              tr '\0' '\n' < "${'$'}p/environ" 2> /dev/null | grep -qx "WEIASSIST_SESSION=${'$'}1" || continue
              [ "${'$'}(sed 's/.*) //' "${'$'}p/stat" 2> /dev/null | cut -d' ' -f2)" = 1 ] || continue
              case "${'$'}(cat "${'$'}p/comm" 2> /dev/null)" in tmux*) continue ;; esac
              printf 'process\t%s\t%s\t%s\n' "${'$'}{p#/proc/}" "${'$'}(stat -c %Y "${'$'}p")" "${'$'}(tr '\0' ' ' < "${'$'}p/cmdline")"
            done
            exit 0
        """.trimIndent()
        val r = execute(arrayOf("-c", script, "bash", safe(session)), PEEK_SEC) ?: return null
        if (r.getInt("err", RESULT_OK) != RESULT_OK) return null
        return parseSessionJobs(session, r.getString("stdout").orEmpty())
    }

    /** The end of what [job] shows: a tmux job's pane, or the file a process writes to; null if none. */
    suspend fun jobOutput(job: SessionJob): String? {
        if (setupProblem() != null) return null
        val script = if (job.pid == null) TMUX_SOCKET + """
            # "=name:" is the session's (current) pane; the screen's blank lines below the output are dropped.
            tmux -S "${'$'}s" capture-pane -p -J -S -200 -t "=${'$'}2:" 2> /dev/null | awk 'NF { n = NR } { l[NR] = ${'$'}0 } END { for (i = 1; i <= n; i++) print l[i] }' | tail -c $PEEK_BYTES
        """.trimIndent() else """
            # Still this session's process (${'$'}2 = pid)? Then the end of the file its output goes to, if it is one.
            tr '\0' '\n' < "/proc/${'$'}2/environ" 2> /dev/null | grep -qx "WEIASSIST_SESSION=${'$'}1" || exit 0
            o=${'$'}(readlink "/proc/${'$'}2/fd/1" 2> /dev/null); e=${'$'}(readlink "/proc/${'$'}2/fd/2" 2> /dev/null)
            [ -f "${'$'}o" ] && tail -c $PEEK_BYTES "${'$'}o"
            [ -f "${'$'}e" ] && [ "${'$'}e" != "${'$'}o" ] && tail -c $PEEK_BYTES "${'$'}e"
            exit 0
        """.trimIndent()
        val r = execute(arrayOf("-c", script, "bash", safe(job.session), job.pid?.toString() ?: job.name), PEEK_SEC) ?: return null
        return r.getString("stdout")?.trimEnd()?.takeIf { r.getInt("err", RESULT_OK) == RESULT_OK }
    }

    /** End [job] (the user stopped it): a tmux job, or a process and what it started; the phone may sleep again. */
    suspend fun killJob(job: SessionJob) {
        if (setupProblem() != null) return
        val script = if (job.pid == null) PRELUDE + TMUX_SOCKET + """
            tmux -S "${'$'}s" kill-session -t "=${'$'}2" 2> /dev/null
            sync_lock > /dev/null 2>&1
            exit 0
        """.trimIndent() else """
            # Only if pid ${'$'}2 is still this session's (a pid can be reused): it and what it started.
            tr '\0' '\n' < "/proc/${'$'}2/environ" 2> /dev/null | grep -qx "WEIASSIST_SESSION=${'$'}1" || exit 0
            pkill -TERM -P "${'$'}2" 2> /dev/null; kill -TERM "${'$'}2" 2> /dev/null
            sleep 2; kill -0 "${'$'}2" 2> /dev/null && { pkill -KILL -P "${'$'}2" 2> /dev/null; kill -KILL "${'$'}2" 2> /dev/null; }
            exit 0
        """.trimIndent()
        execute(arrayOf("-c", script, "bash", safe(job.session), job.pid?.toString() ?: job.name), 20)
    }

    /** What [inspect] found. [problem]: Termux can't run this app's commands (then the rest is unknown). */
    data class Inspection(
        val problem: String? = null,
        val bash: String? = null,
        val curl: Boolean = false,
        val tmux: Boolean = false,
        /** The HTTP status a test request got, or null if it got none. */
        val network: Int? = null,
    ) {
        val tools get() = curl && tmux
        val ready get() = problem == null && tools && network != null
    }

    private val _lastInspection = kotlinx.coroutines.flow.MutableStateFlow<Inspection?>(null)
    /** What [inspect] last found (null before it ran), so Settings can tell whether Linux commands are set up. */
    val lastInspection: kotlinx.coroutines.flow.StateFlow<Inspection?> = _lastInspection

    /** For the setup screen: can commands run, are the basic tools there, and does Termux reach the internet? */
    suspend fun inspect(): Inspection = inspectNow().also { _lastInspection.value = it }

    private suspend fun inspectNow(): Inspection {
        setupProblem()?.let { return Inspection(problem = it) }
        val script = """
            echo "bash=${'$'}{BASH_VERSION%%(*}"
            for t in curl tmux; do command -v "${'$'}{t}" > /dev/null && echo "${'$'}{t}=1"; done
            command -v curl > /dev/null && curl -s -o /dev/null --max-time 8 -w "network=%{http_code}\n" https://wttr.in 2> /dev/null
            exit 0
        """.trimIndent()
        // Some phones (realme) freeze Termux in the middle of a command. Sending another wakes it up.
        val r = execute(arrayOf("-c", script), 12) ?: execute(arrayOf("-c", script), 30) ?: return Inspection(problem = NO_ANSWER)
        if (r.getInt("err", RESULT_OK) != RESULT_OK) return Inspection(problem = r.getString("errmsg").orEmpty().ifBlank { "Termux could not run the command." })
        return parseInspection(r.getString("stdout").orEmpty())
    }

    private val _installing = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** [installTools] is running. */
    val installing: kotlinx.coroutines.flow.StateFlow<Boolean> = _installing
    private val _installOutput = kotlinx.coroutines.flow.MutableStateFlow<Pair<Boolean, String>?>(null)
    /** How the last [installTools] went (it worked, its output), or null before one. */
    val installOutput: kotlinx.coroutines.flow.StateFlow<Pair<Boolean, String>?> = _installOutput
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    /** Where a running [installTools] is: its stage, its latest output line, and the end of its output. */
    data class InstallProgress(
        /** Since when it runs (System.currentTimeMillis). */
        val since: Long,
        val stage: InstallStage? = null,
        /** The mirror being tried, in [InstallStage.Mirror]. */
        val mirror: String? = null,
        /** The last line Termux printed (what apt is fetching, unpacking, setting up). */
        val line: String = "",
        val log: String = "",
    )

    /** [installTools]' stages, as its log names them ("== [id] …"). */
    enum class InstallStage(val id: String) { Update("update"), Upgrade("upgrade"), Install("install"), Mirror("mirror") }

    private val _installProgress = kotlinx.coroutines.flow.MutableStateFlow<InstallProgress?>(null)
    /** While [installTools] runs: how far it is (read from its log in Termux every few seconds); null otherwise. */
    val installProgress: kotlinx.coroutines.flow.StateFlow<InstallProgress?> = _installProgress

    /**
     * Install the basic tools (curl, tmux) after upgrading Termux's packages, in the background (it goes on when the
     * setup screen is left). Termux's pkg picks a random mirror and some are years behind ("unmet dependencies"):
     * then current mirrors are pinned and apt-get used, as in dsh-host/termux/setup-proot.sh.
     */
    fun installTools() {
        if (!_installing.compareAndSet(false, true)) return
        scope.launch {
            val awake = app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "weiassist:termux-tools")
            awake.acquire(INSTALL_SEC * 1000L)
            try {
                // Everything it prints also goes to $TOOLS_LOG, which [followInstall] reads while it runs: Termux returns
                // the output only at the end. "== [stage]" lines mark where it is.
                val script = """
                    exec > >(tee "${'$'}{HOME}/$TOOLS_LOG") 2>&1
                    export DEBIAN_FRONTEND=noninteractive
                    o=(-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold)
                    echo "== [update]"; pkg update -y "${'$'}{o[@]}" &&
                      echo "== [upgrade]" && pkg upgrade -y "${'$'}{o[@]}" &&
                      echo "== [install]" && pkg install -y "${'$'}{o[@]}" curl tmux && exit 0
                    for m in https://packages-cf.termux.dev/apt/termux-main https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main \
                        https://mirrors.ustc.edu.cn/termux/apt/termux-main https://mirrors.aliyun.com/termux/termux-main; do
                      echo "== [mirror] ${'$'}{m}"
                      echo "deb ${'$'}{m} stable main" > "${'$'}{PREFIX}/etc/apt/sources.list"
                      apt-get update "${'$'}{o[@]}" && apt-get -y "${'$'}{o[@]}" full-upgrade && apt-get -y "${'$'}{o[@]}" install curl tmux && exit 0
                    done
                    echo "No Termux mirror could install curl and tmux."
                    exit 3
                """.trimIndent()
                _installProgress.value = InstallProgress(since = System.currentTimeMillis())
                val follow = launch { followInstall() }
                val r = try { execute(arrayOf("-c", script), INSTALL_SEC) } finally { follow.cancel() }
                _installOutput.value = when {
                    r == null -> false to NO_ANSWER
                    r.getInt("err", RESULT_OK) != RESULT_OK -> false to r.getString("errmsg").orEmpty()
                    else -> (r.getInt("exitCode", -1) == 0) to (r.getString("stdout").orEmpty() + "\n" + r.getString("stderr").orEmpty()).trim()
                }
            } finally {
                if (awake.isHeld) awake.release()
                _installProgress.value = null
                _installing.value = false
            }
        }
    }

    /** Read the end of [installTools]' log every few seconds into [installProgress], until cancelled. */
    private suspend fun followInstall() {
        while (true) {
            kotlinx.coroutines.delay(2_000)
            val r = execute(arrayOf("-c", "tail -c 8000 \"${'$'}{HOME}/$TOOLS_LOG\" 2> /dev/null; exit 0"), 15) ?: continue
            if (r.getInt("err", RESULT_OK) != RESULT_OK) continue
            val last = _installProgress.value ?: return
            val now = parseInstallLog(r.getString("stdout").orEmpty(), last.since)
            // A long stage pushes its marker out of the log's end: it is still the stage seen last.
            _installProgress.value = if (now.stage == null) now.copy(stage = last.stage, mirror = last.mirror) else now
        }
    }

    /** Why bash can't run now (for the model and Settings), or null when it can. */
    fun setupProblem(): String? = when {
        !installed() -> "Termux is not installed, so bash is not available. Tell the user: install Termux (from F-Droid or GitHub), then\n$SETUP"
        !runnable() -> "The installed Termux (probably its Google Play build) cannot run commands for other apps. " +
            "Tell the user: install Termux from F-Droid or GitHub (uninstall the Google Play one first; its files are lost), then\n$SETUP"
        !permitted() -> "This app may not run commands in Termux yet. Tell the user:\n$SETUP"
        installer.refuses -> "Termux does not take commands from this app yet. Tell the user to finish Settings → Linux commands (Termux) → Set up Linux commands."
        else -> null
    }

    internal suspend fun execute(args: Array<String>, timeoutSec: Long): android.os.Bundle? {
        val req = requests.incrementAndGet()
        val done = CompletableDeferred<android.os.Bundle?>()
        pending[req] = done
        val result = PendingIntent.getBroadcast(
            app, req,
            Intent(ACTION_RESULT).setPackage(app.packageName).putExtra(EXTRA_REQUEST, req),
            // Mutable: Termux adds the result to it.
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0),
        )
        val intent = command(args, "agent").putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", result)
        return try {
            start(intent)?.let { e -> return android.os.Bundle().apply { putInt("err", 1); putString("errmsg", e) } }
            withTimeoutOrNull(timeoutSec * 1000) { done.await() }
        } finally {
            pending.remove(req)
        }
    }

    /** A RUN_COMMAND for bash with [args], in the background. */
    private fun command(args: Array<String>, label: String) = service()
        .putExtra("com.termux.RUN_COMMAND_PATH", "$PREFIX/bin/bash")
        .putExtra("com.termux.RUN_COMMAND_ARGUMENTS", args)
        .putExtra("com.termux.RUN_COMMAND_WORKDIR", HOME)
        .putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
        .putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", label)

    /** Hand [intent] to Termux; why it couldn't be, or null. */
    private fun start(intent: Intent): String? = try {
        // Termux's service goes foreground at once; the agent's own foreground service lets us start it.
        // Null without an exception: the phone's own rules don't allow it (ColorOS, after it has ended Termux).
        if ((if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)) == null) NO_ANSWER else null
    } catch (e: Exception) {
        Log.w(TAG, "RUN_COMMAND failed", e)
        e.message ?: e.javaClass.simpleName
    }

    companion object {
        private const val TAG = "Termux"
        const val PACKAGE = "com.termux"
        const val PERMISSION = "com.termux.permission.RUN_COMMAND"
        private const val ACTION_RUN = "com.termux.RUN_COMMAND"
        private const val ACTION_RESULT = "com.lanqi.weiassist.TERMUX_RESULT"
        private const val EXTRA_REQUEST = "request"
        private const val PREFIX = "/data/data/com.termux/files/usr"
        private const val HOME = "/data/data/com.termux/files/home"
        internal const val RESULT_OK = -1 // Activity.RESULT_OK: Termux's "no error"
        private const val INSTALL_SEC = 30 * 60L
        /** [installTools]' output, in Termux's home. */
        private const val TOOLS_LOG = ".weiassist-tools.log"
        const val NO_ANSWER = "No answer from Termux. Open Termux once, and allow it to run in the background."

        /** [inspect]'s output (key=value lines). Pure, for tests. */
        internal fun parseInspection(out: String): Inspection {
            val v = out.lines().mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it).trim() to l.substring(it + 1).trim() } }.toMap()
            return Inspection(
                bash = v["bash"], curl = v["curl"] == "1", tmux = v["tmux"] == "1",
                network = v["network"]?.toIntOrNull()?.takeIf { it > 0 },
            )
        }

        /** [installTools]' log as [InstallProgress]: its last stage marker and its last line of output. Pure, for tests. */
        internal fun parseInstallLog(out: String, since: Long): InstallProgress {
            val log = DshSetup.cleanLog(out)
            val lines = log.lines()
            val at = lines.indexOfLast { it.startsWith("== [") }
            val mark = lines.getOrNull(at)
            val id = mark?.substringAfter("== [")?.substringBefore(']')
            val stage = InstallStage.entries.firstOrNull { it.id == id }
            return InstallProgress(
                since = since, stage = stage,
                mirror = if (stage == InstallStage.Mirror) mark?.substringAfter("]")?.trim() else null,
                // Only output since the last stage began says what happens now.
                line = lines.drop(at + 1).lastOrNull { it.isNotBlank() }?.trim().orEmpty(),
                log = log,
            )
        }

        private const val KEEP = 12_000 // characters of each stream the model sees

        val SETUP = """
            1. In Termux run: mkdir -p ~/.termux && echo "allow-external-apps=true" >> ~/.termux/termux.properties && termux-reload-settings
            2. Settings → Apps → this app → Permissions → Additional permissions → "Run commands in Termux environment" → Allow.
            3. For long jobs: allow Termux to autostart and run without battery restrictions.
        """.trimIndent()

        /**
         * Shell function: hold Termux's wake lock while any session has tmux jobs (servers, long builds), so
         * they keep running with the screen off; drop it when none has. Run after each command and clean-up.
         */
        private const val WATCHER_RETRY_MS = 10_000L

        /**
         * Ends dsh, wherever it was started from. Its tmux session alone isn't enough: proot and node are reparented and
         * survive it, so end its node, whose command line is exactly this (proot exits with it).
         */
        private const val STOP_DSH = """for p in /proc/[0-9]*; do [ "${'$'}(tr '\0' ' ' < "${'$'}{p}/cmdline" 2> /dev/null)" = "node ./node_modules/.bin/dsh --profile weiassist " ] && kill "${'$'}{p#/proc/}" 2> /dev/null; done; TMUX_TMPDIR="${'$'}{HOME}/.weiassist-dsh/.tmux" tmux kill-session -t dsh 2> /dev/null"""

        /** Ends the agy this app started (its pid, if that still is an `agy acp`). */
        private const val STOP_AGY = """p="${'$'}(cat "${'$'}{HOME}/.weiassist-agy/agy.pid" 2> /dev/null)"; [ -n "${'$'}{p}" ] && tr '\0' ' ' < "/proc/${'$'}{p}/cmdline" 2> /dev/null | grep -q '/agy acp ' && kill "${'$'}{p}" 2> /dev/null; rm -f "${'$'}{HOME}/.weiassist-agy/agy.pid""""

        /**
         * The tmux server of the core in ~/$1, as the task itself (see [begin]): the core before it is ended with [stop], and
         * its server too. $2 = the launch it is for, which waits for it with held_tmux.
         */
        internal fun holdTmux(stop: String) = """
            d="${'$'}{HOME}/${'$'}{1}"; command -v tmux > /dev/null || exit 0
            mkdir -p "${'$'}{d}/.tmux"; export TMUX_TMPDIR="${'$'}{d}/.tmux"
            $stop
            tmux kill-server 2> /dev/null
            for i in ${'$'}(seq 20); do tmux show-options -s exit-empty > /dev/null 2>&1 || break; sleep 0.1; done
            echo "${'$'}{2} ${'$'}${'$'}" > "${'$'}{d}/tmux.pid"
            exec tmux -D > /dev/null 2>&1
        """.trimIndent()

        /**
         * `tmux` in the sessions' commands: when a new session needs a server, it has Termux start one as a task of its own
         * (see [begin]), with the command's environment, which the jobs in it inherit as from tmux's own. Then the real tmux.
         */
        internal val TMUX_SHIM = """
            #!/data/data/com.termux/files/usr/bin/bash
            # Written by WeiAssist: tmux, with a server that ColorOS doesn't end for having no parent.
            PATH="${'$'}{PATH#"${'$'}{HOME}/sessions/.bin:"}"
            if [ "${'$'}{1}" = --held ]; then # the task: $2 = the environment
              while IFS= read -r -d "" kv; do export "${'$'}{kv}" 2> /dev/null; done < "${'$'}{2}"; rm -f "${'$'}{2}"
              exec tmux -D > /dev/null 2>&1
            fi
            case "${'$'}{1}" in new | new-session) ;; *) exec tmux "${'$'}@" ;; esac
            [ -n "${'$'}{TMUX_TMPDIR}" ] && [ -z "${'$'}{TMUX}" ] && ! tmux show-options -s exit-empty > /dev/null 2>&1 || exec tmux "${'$'}@"
            e="${'$'}{TMUX_TMPDIR}/env.${'$'}${'$'}"; (umask 077; env -0 > "${'$'}{e}")
            am startservice --user 0 -n com.termux/.app.RunCommandService -a com.termux.RUN_COMMAND \
              --es com.termux.RUN_COMMAND_PATH "${'$'}{BASH}" --ez com.termux.RUN_COMMAND_BACKGROUND true --es com.termux.RUN_COMMAND_COMMAND_LABEL jobs \
              --esa com.termux.RUN_COMMAND_ARGUMENTS "${'$'}{HOME}/sessions/.bin/tmux,--held,${'$'}{e}" > /dev/null 2>&1
            for i in ${'$'}(seq 30); do tmux show-options -s exit-empty > /dev/null 2>&1 && break; sleep 0.1; done
            rm -f "${'$'}{e}" # read by now, or Termux did not answer
            tmux "${'$'}@"; c=${'$'}?
            tmux set-option -s exit-empty on 2> /dev/null # the server ends with its last job
            exit "${'$'}{c}"
        """.trimIndent()

        /** Shell function: wait until [holdTmux]'s server for launch $1 is up (d and TMUX_TMPDIR are set). After 3 s tmux starts one itself. */
        internal val HELD_TMUX = """
            held_tmux() {
              for i in ${'$'}(seq 30); do
                read -r n p 2> /dev/null < "${'$'}{d}/tmux.pid" && [ "${'$'}{n}" = "${'$'}{1}" ] && [ "${'$'}(tmux display-message -p '#{pid}' 2> /dev/null)" = "${'$'}{p}" ] && return
                sleep 0.1
              done
            }

        """.trimIndent() + "\n"

        /** Ends every session's tmux jobs and running commands. */
        private val STOP_ALL get() = PRELUDE + """
            for d in "${'$'}{HOME}"/sessions/*/; do
              TMUX_TMPDIR="${'$'}{d}.tmux" tmux kill-server 2> /dev/null
              rm -f "${'$'}{d}".bash-*.kept "${'$'}{d}".bash-*.code
              for p in "${'$'}{d}".bash-*.pid; do [ -f "${'$'}{p}" ] && kill -TERM "${'$'}(cat "${'$'}{p}")" 2> /dev/null; done
            done
            # What commands left running (cmd &, nohup), in any session.
            for p in /proc/[0-9]*; do tr '\0' '\n' < "${'$'}p/environ" 2> /dev/null | grep -q "^WEIASSIST_SESSION=" && kill -TERM "${'$'}{p#/proc/}" 2> /dev/null; done
            sync_lock > /dev/null 2>&1
            exit 0
        """.trimIndent()

        internal val PRELUDE = """
            sync_lock() {
              f="${'$'}{HOME}/sessions/.wakelock"; live=
              # The AI gateway (MagpieSetup) holds the lock too while it runs, and so do the workspaces' panes (Workspaces).
              for s in "${'$'}{HOME}"/sessions/*/.tmux/tmux-*/default "${'$'}{HOME}"/.weiassist-magpie/.tmux/tmux-*/default "${'$'}{HOME}"/.weiassist-os/tmux.sock; do
                [ -S "${'$'}{s}" ] && tmux -S "${'$'}{s}" has-session 2> /dev/null && { live=1; break; }
              done
              if [ -n "${'$'}{live}" ]; then termux-wake-lock; touch "${'$'}{f}"
              elif [ -f "${'$'}{f}" ]; then termux-wake-unlock; rm -f "${'$'}{f}"; fi
            }

        """.trimIndent() + "\n"

        /** Termux sends the original lengths as strings. */
        private fun length(r: android.os.Bundle, key: String) = r.get(key)?.toString()?.toIntOrNull()

        /** Ids go into a path: letters, digits, - and _ only. */
        private fun safe(s: String) = s.replace(Regex("[^A-Za-z0-9_-]"), "_")

        /** $1 = the session's folder name: its tmux server's socket as $s (TMUX_TMPDIR is the session's .tmux, see run). */
        private const val TMUX_SOCKET = "s=\"\$HOME/sessions/\$1/.tmux/tmux-\$(id -u)/default\"\n"

        /** The job list's lines (kind, name or pid, start in epoch seconds, command; tab-separated) as jobs. Pure, for tests. */
        internal fun parseSessionJobs(session: String, out: String): List<SessionJob> = out.lineSequence().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size < 2 || parts[1].isBlank()) return@mapNotNull null
            val started = parts.getOrNull(2)?.trim()?.toLongOrNull()?.times(1000) ?: 0L
            val command = parts.drop(3).joinToString("\t").trim().removeSurrounding("\"")
            when (parts[0]) {
                "tmux" -> SessionJob(session, parts[1], started, command)
                "process" -> parts[1].trim().toIntOrNull()?.let { SessionJob(session, it.toString(), started, command, pid = it) }
                else -> null
            }
        }.toList()

        /** What the model reads when a command has ended. Pure, for tests. */
        internal fun outcome(code: Int, out: String, err: String, timeoutSec: Int, outLength: Int?, errLength: Int?) = buildString {
            append(when (code) {
                124 -> "timed out after ${timeoutSec}s (killed)"
                143 -> "killed (stopped)"
                else -> "exit code $code"
            })
            if (out.isNotEmpty()) append("\n--- stdout ---\n").append(clip(out, outLength ?: out.length))
            if (err.isNotEmpty()) append("\n--- stderr ---\n").append(clip(err, errLength ?: err.length))
            if (out.isEmpty() && err.isEmpty()) append(" (no output)")
        }

        private const val PEEK_BYTES = 3000
        private const val PEEK_SEC = 20L

        /** [peek]'s text for the model, from what its script printed ("pid seconds", then the end of the output). Pure, for tests. */
        internal fun standIn(out: String, err: String, session: String, call: String, timeoutSec: Int): String? {
            val head = out.substringBefore('\n').trim().split(' ')
            val pid = head.getOrNull(0)?.toIntOrNull() ?: return null
            val age = head.getOrNull(1)?.toIntOrNull() ?: return null
            val output = if ('\n' in out) out.substringAfter('\n') else ""
            val log = "~/sessions/$session/.bash-$call"
            return buildString {
                append("Still running after ${age}s. The user asked for your attention, so it moved to the background and keeps going; it is killed at its ${timeoutSec}s timeout.\n")
                append("pid $pid. Full output so far: $log.out and $log.err (bash can read them).\n")
                append("To stop it: kill -TERM $pid. Its real result will reach you when it ends.\n")
                append("Programs often buffer output written to a file, so empty output doesn't mean it is stuck: check ps and the files it works on before killing it.")
                if (output.isNotEmpty()) append("\n--- end of stdout ---\n").append(output)
                if (err.isNotEmpty()) append("\n--- end of stderr ---\n").append(err)
                if (output.isEmpty() && err.isEmpty()) append("\n(no output yet)")
            }
        }

        /** Long output keeps its start and its end (errors and results are usually at the end). */
        internal fun clip(s: String, originalLength: Int): String {
            val cut = if (s.length <= KEEP) s
            else s.take(KEEP / 4) + "\n…[${s.length - KEEP} characters cut]…\n" + s.takeLast(KEEP * 3 / 4)
            return if (originalLength > s.length) "[Termux shortened this output from $originalLength characters]\n$cut" else cut
        }
    }
}
