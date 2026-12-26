package com.lanqi.weiassist.agent

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.lanqi.weiassist.phone.AgentAccessibilityService
import kotlinx.coroutines.delay

/**
 * Keeps Termux, and the agents in it, from being ended by the phone, and gets it back when it was.
 *
 * ColorOS and realme UI end apps when memory is short (a big game is enough), foreground services too, by a score: those at
 * or below a limit go, which rises to 79 of 110 as memory shrinks. Measured on a Realme, 2026-12-26: the two apps used last
 * have 84, others among the recent apps 56, the rest 8 or less. Neither being bound to this app nor being locked among the
 * recent apps saves Termux; being the app used just before the one in front does ([shield]). This app was spared with 56.
 */
class TermuxGuard(context: Context, private val termux: Termux) {
    private val app = context.applicationContext
    private val scores = TermuxApp.hasBackgroundSwitch(Build.MANUFACTURER)
    private var held = false
    @Volatile private var endedAt = 0L

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder?) = Unit
        /** Its process is gone. The user leaving it by its own Exit doesn't come here. */
        override fun onServiceDisconnected(name: ComponentName) {
            Log.w(TAG, "Termux was ended")
            endedAt = SystemClock.elapsedRealtime()
        }
    }

    /** Agents run there now ([on]), or none does: only then it is guarded. Bound to it, this app learns of its end. */
    @Synchronized
    fun hold(on: Boolean) {
        if (on == held || on && termux.setupProblem() != null) return
        try {
            if (!on) app.unbindService(connection)
            else if (!app.bindService(termux.service(), connection, Context.BIND_AUTO_CREATE)) {
                app.unbindService(connection) // Android keeps the attempt otherwise
                return
            }
            held = on
        } catch (e: Exception) {
            Log.w(TAG, "hold($on) failed", e)
            held = false
        }
    }

    /** The phone ended it just now, not the user (who can force it to stop). */
    fun endedByPhone(): Boolean = endedAt != 0L && SystemClock.elapsedRealtime() - endedAt < JUST_NOW_MS && runCatching {
        app.packageManager.getApplicationInfo(Termux.PACKAGE, 0).flags and ApplicationInfo.FLAG_STOPPED == 0
    }.getOrDefault(false)

    /** App [next] is about to be opened on the phone's own screen: show Termux for an instant, so that it is the one used before. Returns it when shown. */
    suspend fun shield(next: String): String? {
        val svc = AgentAccessibilityService.instance ?: return null
        if (!scores || !held || next == Termux.PACKAGE || svc.front() == next || !show(Termux.PACKAGE)) return null
        if (comesToFront(SHOWN_MS)) delay(SEEN_MS)
        return Termux.PACKAGE
    }

    /**
     * Whether Termux takes commands now. A phone that ended it may refuse to let this app start it again (ColorOS does,
     * unless the user allowed its "auto launch"), but not to open it as the user would: then that, and back to the app in front.
     */
    suspend fun up(): Boolean {
        if (termux.starts()) return true
        // This app first: as it opens, the window in front is still the last app's.
        val before = if (appVisible()) app.packageName else AgentAccessibilityService.instance?.front()?.toString()
        Log.i(TAG, "opening Termux, which can't be started otherwise (in front: $before)")
        if (!show(Termux.PACKAGE)) return false
        comesToFront(OPENS_MS)
        var ok = false
        for (i in 1..20) { if (termux.starts()) { ok = true; break }; delay(300) }
        if (before != Termux.PACKAGE) show(before?.takeIf { app.packageManager.getLaunchIntentForPackage(it) != null } ?: app.packageName)
        return ok
    }

    private suspend fun comesToFront(maxMs: Long): Boolean {
        val end = SystemClock.elapsedRealtime() + maxMs
        while (SystemClock.elapsedRealtime() < end) {
            if (AgentAccessibilityService.instance?.front() == Termux.PACKAGE) return true
            delay(50)
        }
        return false
    }

    private fun show(pkg: String): Boolean {
        val intent = app.packageManager.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION) ?: return false
        // The accessibility service may do so from the background.
        return runCatching { (AgentAccessibilityService.instance ?: app).startActivity(intent) }.onFailure { Log.w(TAG, "could not open $pkg: $it") }.isSuccess
    }

    internal companion object {
        fun appVisible() = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

        private const val TAG = "TermuxGuard"
        private const val JUST_NOW_MS = 20_000L
        private const val SHOWN_MS = 1_500L
        private const val SEEN_MS = 300L
        private const val OPENS_MS = 4_000L
    }
}
