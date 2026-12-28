package com.lanqi.weiassist.phone

import kotlinx.coroutines.async
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Runs one raw phone action (for [PhoneTools], which every AI core's phone tools go through) against the accessibility service. */
class PhoneActions(private val context: Context) {
    /** Bumped by [cancelWaits] (the user pressed Stop) so a paused action gives up. */
    private val generation = java.util.concurrent.atomic.AtomicInteger()

    fun cancelWaits() { generation.incrementAndGet() }

    /** Called with the package of an app before it is opened on the phone's own screen; returns the one it showed meanwhile, if any. */
    var beforeOpen: suspend (pkg: String) -> String? = { null }

    /**
     * Per session: the app in front of the phone's own screen after its last action in the current run (none
     * yet: the run hasn't acted). Tells "the user came back to 小维助手 to look" (wait for them) from "the task
     * never left 小维助手" (nothing to wait for: it has to open an app first).
     */
    private val lastFront = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Per session: how the screen looked in the last picture its model got, which "watch" compares with. */
    private val lastShown = java.util.concurrent.ConcurrentHashMap<String, Look>()
    /** The screen of each task as it was at rest last, before what was done since. */
    private val lastRest = java.util.concurrent.ConcurrentHashMap<String, Look>()

    /** Per session on the phone's own screen: what its model last got to see, and when (uptime). */
    private class Seen(val at: Long, val screen: String)
    private val seen = java.util.concurrent.ConcurrentHashMap<String, Seen>()

    /** A session's new run begins: what its earlier runs left in front says nothing about this one. */
    fun runStarted(session: String) { seen.remove(session); lastFront.remove(session); lastShown.remove(session); lastRest.remove(session) }

    /**
     * [paused]: the session was paused while this action waited (the user looking at the app); the
     * action then gives way, and Pi's gate holds the session before its next one.
     */
    suspend fun run(m: JSONObject, target: Target = Target.Main, paused: () -> Boolean = { false }): String {
        val action = m.getString("action")
        android.util.Log.d(TAG, "$action start (display ${target.displayId})")
        if (target is Target.Main) (awaitPanel(m.optString("session"), paused) ?: awaitUser(m.optString("session"), action, paused))?.let {
            android.util.Log.d(TAG, "$action not begun: ${it.take(60)}")
            return it
        }
        val start = android.os.SystemClock.uptimeMillis()
        return runAction(m, target, paused).let {
            val cut = target is Target.Main && "failed" in it.lineSequence().first() && (AgentAccessibilityService.instance?.touchedAt ?: 0L) >= start
            if (cut) "$it: ${UserTouch.CUT}" else it
        }.also {
            if (target is Target.Main && !(m.optJSONObject("args")?.optBoolean("again") ?: false)) {
                val session = m.optString("session")
                if (action == "read_screen") seen[session] = Seen(start, it)
                else if (action == "screenshot") seen.computeIfPresent(session) { _, s -> Seen(start, s.screen) }
            }
            android.util.Log.d(TAG, "$action → ${it.lineSequence().firstOrNull()?.take(60)}")
            if (target is Target.Main) {
                val session = m.optString("session")
                AgentAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()
                    ?.let { pkg -> lastFront[session] = pkg } ?: lastFront.remove(session)
                if (AgentAccessibilityService.instance?.panelInFront() != true) panelKnown -= session
                else if (action in OPENS_PANEL) panelKnown += session
            }
        }
    }

    /** Sessions that opened the notification shade themselves, or have waited long enough for the user to close it. */
    private val panelKnown = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * The user pulled the notification shade down, maybe to press this task's Stop: the task must not swipe it away under
     * their finger. Waits until it is closed, at most [PANEL_MS]; returns why the action is not to be done, if so.
     */
    private suspend fun awaitPanel(session: String, paused: () -> Boolean): String? {
        val svc = AgentAccessibilityService.instance ?: return null
        if (!svc.panelInFront()) { panelKnown -= session; return null }
        if (session in panelKnown) return null
        val gen = generation.get()
        val start = android.os.SystemClock.elapsedRealtime()
        while (svc.panelInFront()) {
            if (generation.get() != gen) return "stopped by the user"
            if (paused()) return "paused by the user before this action; do it again when you continue"
            if (android.os.SystemClock.elapsedRealtime() - start >= PANEL_MS) { panelKnown += session; break }
            kotlinx.coroutines.delay(200)
        }
        android.util.Log.d(TAG, "waited ${android.os.SystemClock.elapsedRealtime() - start} ms for the user to close the shade")
        return null
    }

    /** The user's touches go first: waits until they are done; returns why the action is not to be done, if so. See [UserTouch]. */
    private suspend fun awaitUser(session: String, action: String, paused: () -> Boolean): String? {
        if (action in LOOKING) return null
        val svc = AgentAccessibilityService.instance ?: return null
        svc.watchTouches()
        val gen = generation.get()
        UserTouch.await(android.os.SystemClock::uptimeMillis, { kotlinx.coroutines.delay(it) }, svc::touchedAt, svc::changedAt) {
            if (generation.get() != gen) "stopped by the user" else if (paused()) "paused by the user before this action; do it again when you continue" else null
        }?.let { return it }
        // To open an app, it doesn't matter what is there now.
        val known = seen[session]
        if (action == "open_app" || known == null || svc.touchedAt < known.at || svc.ownAppInFront()) return null
        // Where the screen can't be read, a touch has to do.
        return if (svc.readScreen() == known.screen && !svc.drawsItself(0)) null else UserTouch.CHANGED
    }

    private suspend fun runAction(m: JSONObject, target: Target, paused: () -> Boolean): String {
        // Right after an update or reboot the system reconnects the service a moment later: wait briefly.
        var svc = AgentAccessibilityService.instance
        var waited = 0
        while (svc == null && waited < 3_000) { kotlinx.coroutines.delay(100); waited += 100; svc = AgentAccessibilityService.instance }
        if (svc == null) return "Accessibility is off: ask the user to turn on this assistant in Settings → Accessibility."
        // The user opened 小维助手 to look at progress: pause instead of taking the screen back.
        // (open_app is exempt: it is how a task leaves 小维助手 in the first place.)
        val gen = generation.get()
        // (A session on a virtual display has a screen of its own: the user looking at the app is no reason to wait.)
        val waitStart = android.os.SystemClock.elapsedRealtime()
        var waitedForUser = false
        while (target is Target.Main && m.getString("action") !in setOf("open_app", "label_at", "front") && svc.ownAppInFront()) {
            // The task itself hasn't left 小维助手 yet (it just started, or open_app failed): waiting would never end.
            val before = lastFront[m.optString("session")]
            if (before == null || before == context.packageName) return NOT_LEFT_YET
            if (!waitedForUser) { waitedForUser = true; android.util.Log.d("PhoneActions", "${m.getString("action")} waits: the app itself is in front") }
            if (generation.get() != gen) return "stopped by the user"
            if (paused()) return "paused by the user before this action; do it again when you continue"
            kotlinx.coroutines.delay(300)
        }
        if (waitedForUser) android.util.Log.d("PhoneActions", "${m.getString("action")} waited ${android.os.SystemClock.elapsedRealtime() - waitStart} ms for the user to leave the app")
        val a = m.optJSONObject("args") ?: JSONObject()
        val action = m.getString("action")
        val session = m.optString("session")
        suspend fun look(): Look? = when (target) {
            Target.Main -> if (svc.ownAppInFront()) null else svc.look()
            is Target.Virtual -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { lookVirtual(target) }
        }
        if (action == "watch") return watch(session, a, ::look) {
            if (generation.get() != gen) "stopped by the user" else if (paused()) "paused by the user" else null
        }
        // Paused meanwhile, the next action is what is held.
        if (action == "pause") {
            val ms = a.optLong("ms").coerceIn(0, PhonePolicy.MAX_PAUSE_MS)
            val end = android.os.SystemClock.elapsedRealtime() + ms
            while (true) {
                if (generation.get() != gen) return "stopped by the user"
                val left = end - android.os.SystemClock.elapsedRealtime()
                if (left <= 0) return "waited $ms ms"
                kotlinx.coroutines.delay(minOf(200, left))
            }
        }
        // open_app may wait for a slow app to start (see openOnDisplay), then for its screen to settle.
        return kotlinx.coroutines.withTimeoutOrNull(if (action == "open_app") 30_000 else 15_000) {
            if (action == "settle" || action == "screenshot" && a.optBoolean("settled")) {
                val shot = when (target) {
                    Target.Main -> if (svc.ownAppInFront()) null else rested(session, svc::picture)?.let { (picture, look) -> if (action == "settle") null else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { svc.shotOf(picture, look) } }
                    is Target.Virtual -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        rested(session) { shotVirtual(target, null).getOrNull()?.let { s -> s.look?.let { s to it } } }?.first
                    }
                }
                if (action == "settle") return@withTimeoutOrNull "settled"
                if (shot != null) { shot.look?.let { lastShown[session] = it }; return@withTimeoutOrNull shot.pack() }
                // No picture to be had (a protected window): what the app reports is all there is to go by.
                svc.awaitIdle((target as? Target.Virtual)?.displayId ?: 0)
            }
            if (action == "long_press" && a.optBoolean("look")) return@withTimeoutOrNull pressLooking(a) { act ->
                when (target) {
                    Target.Main -> if (act) act(svc, action, a) else svc.shot().fold(Shot::pack) { it.message.orEmpty() }
                    is Target.Virtual -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        if (act) actVirtual(svc, target, action, a) else shotVirtual(target, null).fold(Shot::pack) { it.message.orEmpty() }
                    }
                }
            }
            if (action == "screenshot") when (target) {
                Target.Main -> svc.shot(Shot.Area.of(a))
                is Target.Virtual -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { shotVirtual(target, Shot.Area.of(a)) }
            }.fold({ shot -> shot.look?.let { lastShown[session] = it; lastRest[session] = it }; shot.pack() }, { it.message.orEmpty() })
            else when (target) {
                Target.Main -> act(svc, action, a)
                is Target.Virtual -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { actVirtual(svc, target, action, a) }
            }
        } ?: "$action timed out"
    }

    /** The picture of [session]'s screen at rest, see [Look.rested]. */
    private suspend fun <P> rested(session: String, take: suspend () -> Pair<P, Look>?): Pair<P, Look>? =
        Look.rested(lastRest[session], android.os.SystemClock::elapsedRealtime, { kotlinx.coroutines.delay(it) }, take)?.also { lastRest[session] = it.second }

    /**
     * Wait until the place x, y looks different than in the last picture the model got, at most ms. Compared with that
     * picture, not with now: what changed while the model was thinking counts too, and isn't waited for in vain.
     */
    private suspend fun watch(session: String, a: JSONObject, look: suspend () -> Look?, interrupted: () -> String?): String {
        val (x, y) = a.getInt("x") to a.getInt("y")
        val ms = a.optLong("ms").coerceIn(0, MAX_WATCH_MS)
        val start = android.os.SystemClock.elapsedRealtime()
        val place = Look.Place(lastShown[session], x, y)
        while (true) {
            interrupted()?.let { return it }
            val now = look()
            val waited = android.os.SystemClock.elapsedRealtime() - start
            if (now != null && place.changed(now)) return "$x,$y changed after ${waited / 1000} s"
            if (waited >= ms) return "no change at $x,$y in ${waited / 1000} s"
            kotlinx.coroutines.delay(minOf(if (place.unsure) 400 else 700, ms - waited).coerceAtLeast(1))
        }
    }

    private fun lookVirtual(t: Target.Virtual): Look? {
        // Twice the cells: small to encode, and still an average for each.
        val bytes = t.io.screenshot(Look.size(t.width, t.height).first * 2, 80)
        return decoded(bytes)?.let { AgentAccessibilityService.lookOf(it, t.width, t.height) }
    }

    private fun shotVirtual(t: Target.Virtual, area: Shot.Area?): Result<Shot> {
        if (area != null) return decoded(t.io.screenshot(t.width, 90))?.let { Result.success(AgentAccessibilityService.closeUp(it, area)) }
            ?: Result.failure(IllegalStateException("error: no picture of this screen yet; try again"))
        val (w, h) = Shot.forModel(t.width, t.height)
        // The helper scales by width: the width that fits the model's size gives that size.
        val bytes = t.io.screenshot(w, 70)
        if (bytes.isEmpty()) return Result.failure(IllegalStateException("error: no picture of this screen yet; try again"))
        val look = decoded(bytes)?.let { AgentAccessibilityService.lookOf(it, t.width, t.height) }
        return Result.success(Shot(android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP), t.width, t.height, w, h, look))
    }

    private fun decoded(jpeg: ByteArray) = if (jpeg.isEmpty()) null else android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)

    /** The same actions on a session's own virtual display: reading and node actions through accessibility, input through the shell helper. */
    private suspend fun actVirtual(svc: AgentAccessibilityService, t: Target.Virtual, action: String, a: JSONObject): String {
        val d = t.displayId
        // After an action that may open a window, bring back any task the session's apps opened on the
        // phone's own screen (see reclaim), then wait for this display to settle.
        val since = android.os.SystemClock.uptimeMillis()
        suspend fun String.settled(maxMs: Long = 3_000) = also { settle(svc, d, action, a, since, maxMs) }.let { r ->
            if (action in LAUNCHING && t.apps.isNotEmpty()) reclaim(t)?.let { "$r\n$it" } ?: r else r
        }
        return when (action) {
            "read_screen" -> svc.readScreen(d, t.width, t.height)
            "tap" -> svc.tap(a.getInt("id"), d) { x, y -> t.io.tap(x, y, 60) }.settled()
            "tap_at" -> tapVirtual(t, a.getInt("x"), a.getInt("y"), a.times()).settled()
            "gesture" -> Finger.parse(a).fold({ if (t.io.gesture(it)) gestured(it) else "gesture failed" }, { it.message.orEmpty() }).settled()
            "read_text" -> svc.textOf(a.getInt("id"), d)
            "drag" -> drag(a) { x1, y1, x2, y2, move, hold ->
                if (t.io.drag(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), move, hold)) dragged(x1, y1, x2, y2, hold) else "drag failed"
            }.settled()
            "long_press" -> (if (a.has("id")) svc.centerOf(a.getInt("id"), d) else a.getInt("x").toFloat() to a.getInt("y").toFloat()).let { (x, y) ->
                if (t.io.tap(x, y, a.pressMs())) "long-pressed " + (if (a.has("id")) "[${a.getInt("id")}]" else "at ${a.getInt("x")},${a.getInt("y")}") else "long press failed"
            }.settled()
            "type_text" -> if (!a.has("id")) typeVirtual(svc, t, a.getString("text"), a.optBoolean("submit")).settled()
            else svc.typeText(a.getInt("id"), a.getString("text"), d).let { typed ->
                if (!a.optBoolean("submit") || !typed.startsWith("typed")) typed else "$typed; ${enterVirtual(svc, t, a.getInt("id"))}"
            }.settled()
            "scroll" -> svc.scroll(a.optInt("id", -1), a.getString("direction") == "forward", d).settled()
            "swipe" -> swipeVirtual(t, a.getString("direction"), a.optDouble("fraction", 0.6).toFloat()).settled()
            "press_key" -> when (a.getString("key")) {
                "back" -> (if (t.io.key(android.view.KeyEvent.KEYCODE_BACK)) "pressed back" else "could not press back").settled()
                "enter" -> enterVirtual(svc, t, null).settled()
                else -> "This task runs on a screen of its own, without a home screen, recent apps or notifications: use native_open_app to switch apps."
            }
            "open_app" -> openOnDisplay(svc, t, a.optString("app"), a.optString("url")).settled(maxMs = 5_000)
            "label_at" -> svc.labelAt(a.getInt("x"), a.getInt("y"), d)
            "front" -> svc.frontApp(d)
            else -> "unknown action"
        }
    }

    /**
     * Open an app on the session's own display. One app has one process, and single-task apps one window:
     * launching one that is elsewhere moves it here. So: never take an app another running task is using,
     * nor a single-task app the user has open in front of them; and check that it really came here.
     */
    private suspend fun openOnDisplay(svc: AgentAccessibilityService, t: Target.Virtual, app: String, url: String): String {
        val (label, component) = (if (url.isEmpty()) resolveApp(app) else resolveLink(url, app)).getOrElse { return it.message.orEmpty() }
        val pkg = component.substringBefore('/')
        val before = t.io.tasks()
        if (before != null) {
            t.guard(pkg, before)?.let { return it }
            if (before.resumed[0] == pkg && singleTask(component)) {
                return "$label is open on the user's own screen right now, and it can only have one window: opening it here would take it " +
                    "away from them. Tell the user, and ask them to switch away from $label (or to let you wait)."
            }
        }
        // The user's own tasks on the phone's screen, as they are now: never moved, unless our launch brings
        // one of them to the front of the user's screen (a single-task app reuses its task): see reclaim.
        before?.tasks?.filter { it.display == 0 }?.forEach { t.usersTasks += it.id }
        val hiddenBefore = before?.tasks?.filter { it.display == 0 && it.pkg == pkg && !it.visible }?.map { it.id }?.toSet().orEmpty()
        if (pkg !in t.apps && t.io.isRunning(pkg)) t.wereRunning += pkg
        t.apps += pkg
        val out = if (url.isEmpty()) t.io.startActivity(component) else t.io.openLink(component, url)
        if ("Error" in out) return "could not open $label: ${out.lineSequence().lastOrNull { it.isNotBlank() }.orEmpty()}"
        // Wait until the app is on this display and shows a window we can read: a cold start can take many
        // seconds, and before that the model would find an empty screen. Meanwhile, on an untrusted display
        // (Android 12), an app's splash may open its main page as a new task on the phone's screen: bring it here.
        val start = android.os.SystemClock.uptimeMillis()
        var after: DisplayTasks? = null
        var shown = false
        var i = 0
        while (true) {
            kotlinx.coroutines.delay(400)
            reclaim(t, surfaced = hiddenBefore)
            after = t.io.tasks()
            val here = after == null || t.displayId in after.displaysOf(pkg)
            shown = pkg in svc.appWindowPackages(t.displayId)
            val waited = android.os.SystemClock.uptimeMillis() - start
            // (At least ~1.2 s on the untrusted fallback, where the splash's new task shows up a moment later.)
            if (here && shown && (i >= 2 || trusted(t.displayId))) break
            if (!here && waited >= OPEN_ELSEWHERE_MS) break // it went to another screen (single-task, in use there)
            if (waited >= OPEN_WAIT_MS) break
            i++
        }
        val ms = android.os.SystemClock.uptimeMillis() - start
        android.util.Log.i(TAG, "open_app $pkg on display ${t.displayId}: shown=$shown after ${ms} ms")
        if (after != null && t.displayId !in after.displaysOf(pkg)) {
            return "$label opened, but on another screen (it can have only one window, which is in use there). Use another app or wait."
        }
        if (!shown) return "opened $label ($pkg), but it is still starting (nothing to read after ${ms / 1000} s); wait a few seconds, then call native_read_screen"
        return "opened $label ($pkg)"
    }

    /**
     * Tasks the session's apps opened on the phone's own screen by themselves (launched by the app, not by
     * the user's launcher, and not there before the session), and background tasks our launch brought to the
     * front of the user's screen ([surfaced]), are moved to the session's display.
     * Returns a note for the model when it moved something.
     */
    private fun reclaim(t: Target.Virtual, surfaced: Set<Int> = emptySet()): String? {
        val tasks = t.io.tasks() ?: return null
        val escaped = tasks.tasks.filter { task ->
            task.display == 0 && task.pkg in t.apps && (
                // already this session's (Android may move a task back when the app re-launches its activity)
                task.id in t.ownTasks ||
                // opened by the app itself after the session started
                (task.id !in t.usersTasks && (task.launchedFrom == task.pkg || task.launchedFrom == "com.android.shell")) ||
                    // or a background task of the user's that our launch just brought to the front of their screen
                    (task.id in surfaced && task.visible)
                )
        }
        if (escaped.isEmpty()) return null
        val moved = escaped.filter { t.io.moveTask(it.id) }
        moved.forEach { t.ownTasks += it.id }
        android.util.Log.i(TAG, "brought back to display ${t.displayId}: ${escaped.joinToString { "${it.pkg} #${it.id}" }} (moved ${moved.size})")
        return if (moved.isNotEmpty()) "(the app opened a new window; it was brought to this task's screen)" else null
    }

    /** Whether [displayId] is trusted (Display.FLAG_TRUSTED, hidden): there, apps' own launches stay on it. */
    private fun trusted(displayId: Int): Boolean =
        (context.getSystemService(android.hardware.display.DisplayManager::class.java)?.getDisplay(displayId)?.flags ?: 0) and FLAG_TRUSTED != 0

    private fun singleTask(component: String): Boolean = runCatching {
        val info = context.packageManager.getActivityInfo(android.content.ComponentName.unflattenFromString(component)!!, 0)
        info.launchMode == android.content.pm.ActivityInfo.LAUNCH_SINGLE_TASK || info.launchMode == android.content.pm.ActivityInfo.LAUNCH_SINGLE_INSTANCE ||
            info.launchMode == 4 // LAUNCH_SINGLE_INSTANCE_PER_TASK (Android 12)
    }.getOrDefault(false)

    private fun swipeVirtual(t: Target.Virtual, direction: String, fraction: Float): String {
        val w = t.width.toFloat(); val h = t.height.toFloat(); val f = fraction.coerceIn(0.2f, 0.8f)
        val (x1, y1, x2, y2) = when (direction) {
            "up" -> listOf(w / 2, h * (0.5f + f / 2), w / 2, h * (0.5f - f / 2))
            "down" -> listOf(w / 2, h * (0.5f - f / 2), w / 2, h * (0.5f + f / 2))
            "left" -> listOf(w * (0.5f + f / 2), h / 2, w * (0.5f - f / 2), h / 2)
            "right" -> listOf(w * (0.5f - f / 2), h / 2, w * (0.5f + f / 2), h / 2)
            else -> return "direction must be up, down, left or right"
        }
        return if (t.io.swipe(x1, y1, x2, y2, 350)) "swiped $direction" else "swipe failed"
    }

    private suspend fun act(svc: AgentAccessibilityService, action: String, a: JSONObject): String {
        val since = android.os.SystemClock.uptimeMillis()
        // Every action returns only once the screen has settled, so that the next read sees the result.
        suspend fun String.settled() = also { settle(svc, 0, action, a, since) }
        return when (action) {
            "read_screen" -> svc.readScreen()
            "tap" -> svc.tap(a.getInt("id")).settled()
            "tap_at" -> svc.tapAt(a.getInt("x"), a.getInt("y"), a.times()).settled()
            "gesture" -> Finger.parse(a).fold({ svc.gesture(it) }, { it.message.orEmpty() }).settled()
            "read_text" -> svc.textOf(a.getInt("id"))
            "drag" -> drag(a) { x1, y1, x2, y2, move, hold -> svc.drag(x1, y1, x2, y2, move, hold) }.settled()
            "long_press" -> (if (a.has("id")) svc.longPress(a.getInt("id"), a.pressMs()) else svc.longPressAt(a.getInt("x"), a.getInt("y"), a.pressMs())).settled()
            "type_text" -> if (!a.has("id")) svc.typeIntoFocused(a.getString("text"), a.optBoolean("submit")).settled() else svc.typeText(a.getInt("id"), a.getString("text")).let { typed ->
                if (!a.optBoolean("submit") || !typed.startsWith("typed")) typed
                else "$typed; " + if (svc.imeEnter(a.getInt("id"))) "pressed enter" else NO_ENTER
            }.settled()
            "scroll" -> svc.scroll(a.optInt("id", -1), a.getString("direction") == "forward").settled()
            "swipe" -> svc.swipe(a.getString("direction"), a.optDouble("fraction", 0.6).toFloat()).settled()
            "press_key" -> (if (a.getString("key") == "enter") (if (svc.imeEnter(null)) "pressed enter" else NO_ENTER) else svc.pressKey(a.getString("key"))).settled()
            "open_app" -> openApp(svc, a)
            "label_at" -> svc.labelAt(a.getInt("x"), a.getInt("y"))
            "front" -> svc.frontApp()
            else -> "unknown action"
        }
    }

    /**
     * Enter on a session's own display: the field's own submit action (Enter / Go / Search), else an Enter key
     * on the display, which reaches the field the app has focused (the field the model tapped before typing).
     */
    private fun enterVirtual(svc: AgentAccessibilityService, t: Target.Virtual, id: Int?): String = when {
        svc.imeEnter(id, t.displayId) -> "pressed enter"
        t.io.key(android.view.KeyEvent.KEYCODE_ENTER) -> "pressed enter"
        else -> NO_ENTER
    }

    /**
     * Type without an element, for apps that hide their text fields (WeChat): paste [text] into the field the app
     * has focused on the session's display (the one the model tapped), through the clipboard and a Paste key.
     * It inserts at the cursor; nothing can confirm it landed, so the model checks with a screenshot.
     */
    private suspend fun typeVirtual(svc: AgentAccessibilityService, t: Target.Virtual, text: String, submit: Boolean): String {
        if (!debugNoClipboard && svc.withClipboard(text) { t.io.key(android.view.KeyEvent.KEYCODE_PASTE) }) {
            val typed = "pasted the text into the focused field (if this app hides its screen, check with a screenshot; " +
                "if it isn't there, native_tap_at the field first and try again)"
            return if (submit) "$typed; ${enterVirtual(svc, t, null)}" else typed
        }
        // No clipboard (some phones block it): type through the keyboard instead.
        return typeByKeyboard(svc, t, text, submit)
    }

    /**
     * Type into the focused field of the session's app through the keyboard's connection, for phones without a
     * usable clipboard. The keyboard serves only the focused window of the top display, which a session display
     * never becomes, so the app's task moves to the session's typing display (same size, so it isn't restarted;
     * see DisplayHost.typingDisplay) just while the text goes in, then back. Meanwhile the user's own screen
     * loses focus (their keyboard closes); if they take it back, the text isn't typed (onlyIn).
     */
    private suspend fun typeByKeyboard(svc: AgentAccessibilityService, t: Target.Virtual, text: String, submit: Boolean): String = typingLock.withLock {
        val tasks = t.io.tasks() ?: return "could not type: can't see which app is on this screen"
        val task = tasks.tasks.firstOrNull { it.display == t.displayId } ?: return "nothing on this screen to type into"
        val pkg = tasks.resumed[t.displayId] ?: task.pkg
        val typing = t.io.typingDisplay()
        if (typing <= 0) return "could not type: no clipboard on this phone, and typing here needs Android 14"
        if (!t.io.moveTaskTo(task.id, typing)) return "could not type: the app could not be moved to the typing screen"
        val start = android.os.SystemClock.uptimeMillis()
        try {
            // The app's window takes the focus there and its focused field connects to the keyboard.
            while (svc.inputPackage() != pkg && android.os.SystemClock.uptimeMillis() - start < KEYBOARD_WAIT_MS) kotlinx.coroutines.delay(50)
            val r = svc.typeIntoFocused(text, submit, onlyIn = pkg)
            android.util.Log.i(TAG, "typed by keyboard on display $typing for ${t.displayId} after ${android.os.SystemClock.uptimeMillis() - start} ms: $r")
            return if (r.startsWith("typed")) "$r (check with a screenshot; if it isn't there, native_tap_at the field first and try again)" else r
        } finally {
            if (!t.io.moveTaskTo(task.id, t.displayId)) android.util.Log.w(TAG, "task ${task.id} not moved back to display ${t.displayId}")
        }
    }

    /** Wait until [display] shows what [action], begun at [since], came to. */
    private suspend fun settle(svc: AgentAccessibilityService, display: Int, action: String, a: JSONObject, since: Long, maxMs: Long = 3_000) {
        // Another field is typed into next: it is found by what it is, wherever the keyboard has moved it.
        if (a.optBoolean("brief")) return svc.awaitIdle(display, since, firstMs = 120, quietMs = 100, maxMs = 1_000)
        // A game reports nothing: its picture is taken once that is at rest (see rested), and there is nothing else to wait for.
        if (action in BY_PLACE && svc.drawsItself(display)) return
        // A page takes a while until it begins to change.
        svc.awaitIdle(display, since, firstMs = if (a.optString("url").isEmpty()) 350 else 800, maxMs = maxMs)
        if (display != 0) svc.awaitWindow(display)
        svc.awaitContent(display, byPlace = action in BY_PLACE)
    }

    private suspend fun tapVirtual(t: Target.Virtual, x: Int, y: Int, times: Int): String {
        repeat(times) { i ->
            if (i > 0) kotlinx.coroutines.delay(AgentAccessibilityService.TAP_GAP_MS)
            if (!t.io.tap(x.toFloat(), y.toFloat(), AgentAccessibilityService.TAP_MS)) return "tap failed"
        }
        return tapped(x, y, times)
    }

    /** What opens [url] here: [app] if one is named, else the phone's own choice for such links. */
    private fun resolveLink(url: String, app: String): Result<Pair<String, String>> {
        PhonePolicy.openable(url)?.let { return Result.failure(IllegalArgumentException(it)) }
        val pm = context.packageManager
        val pkg = if (app.isEmpty()) null else resolveApp(app).getOrElse { return Result.failure(it) }.second.substringBefore('/')
        val view = view(url, pkg)
        val hits = pm.queryIntentActivities(view, PackageManager.MATCH_DEFAULT_ONLY).filter { it.activityInfo.packageName != context.packageName }
        // Without a default app for it Android would show its own list to choose from: take the first.
        val chosen = pm.resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.let { a -> hits.firstOrNull { it.activityInfo.packageName == a.packageName } }
            ?: hits.firstOrNull() ?: return Result.failure(IllegalArgumentException("No app here opens this link${if (pkg != null) " in $app" else ""}."))
        val a = chosen.activityInfo
        return Result.success(chosen.loadLabel(pm).toString() to android.content.ComponentName(a.packageName, a.name).flattenToShortString())
    }

    private fun view(url: String, pkg: String?) = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(pkg)
        // A browser shows the links of one app in one tab, instead of a new one for each.
        .putExtra(android.provider.Browser.EXTRA_APPLICATION_ID, context.packageName)

    /** An installed app by name or package: its label and launcher component ("package/.Activity"). */
    private fun resolveApp(app: String): Result<Pair<String, String>> {
        if (app.isBlank()) return Result.failure(IllegalArgumentException("Give app (its name) or url (a link to open)."))
        val pm = context.packageManager
        val launchers = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.MATCH_ALL,
        )
        val q = app.trim().lowercase()
        val hit = launchers.firstOrNull { it.activityInfo.packageName.lowercase() == q }
            ?: launchers.firstOrNull { it.loadLabel(pm).toString().lowercase() == q }
            ?: launchers.firstOrNull { it.loadLabel(pm).toString().lowercase().contains(q) }
            // The model often uses the English name ("Settings") on a phone in another language (设置).
            ?: launchers.firstOrNull { englishLabel(it)?.lowercase() == q }
            ?: launchers.firstOrNull { englishLabel(it)?.lowercase()?.contains(q) == true }
            ?: return Result.failure(IllegalArgumentException(
                "No installed app matches \"$app\". Use the app's name as this phone shows it (its language may differ), or its package name.",
            ))
        val component = pm.getLaunchIntentForPackage(hit.activityInfo.packageName)?.component
            ?: return Result.failure(IllegalArgumentException("\"$app\" can't be launched."))
        return Result.success(hit.loadLabel(pm).toString() to component.flattenToShortString())
    }

    private val englishLabels = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** An app's launcher label in English (empty if it has none), cached: loading another app's resources is slow. */
    private fun englishLabel(ri: android.content.pm.ResolveInfo): String? {
        val ai = ri.activityInfo
        val key = "${ai.packageName}/${ai.name}"
        return englishLabels.getOrPut(key) {
            runCatching {
                val id = if (ai.labelRes != 0) ai.labelRes else ai.applicationInfo.labelRes
                if (id == 0) return@runCatching ""
                val pkgContext = context.createPackageContext(ai.packageName, 0)
                val conf = android.content.res.Configuration(pkgContext.resources.configuration).apply { setLocale(java.util.Locale.ENGLISH) }
                pkgContext.createConfigurationContext(conf).resources.getString(id)
            }.getOrDefault("")
        }.ifEmpty { null }
    }

    private suspend fun openApp(svc: AgentAccessibilityService, a: JSONObject): String {
        val (app, url) = a.optString("app") to a.optString("url")
        suspend fun open(pkg: String, intent: Intent) {
            val before = svc.front()?.toString()
            val shown = beforeOpen(pkg)
            val since = android.os.SystemClock.uptimeMillis()
            svc.openApp(intent)
            // The screen is to be the app's, not that of what was in front until it came.
            (setOfNotNull(before, shown) - pkg).let { if (it.isNotEmpty()) svc.awaitLeft(it) }
            settle(svc, 0, "open_app", a, since, maxMs = 5_000)
        }
        if (url.isNotEmpty()) {
            val (label, component) = resolveLink(url, app).getOrElse { return it.message.orEmpty() }
            open(component.substringBefore('/'), view(url, null).setComponent(android.content.ComponentName.unflattenFromString(component)))
            return "opened the link in $label (${component.substringBefore('/')})"
        }
        val (label, component) = resolveApp(app).getOrElse { return it.message.orEmpty() }
        val pkg = component.substringBefore('/')
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return "\"$app\" can't be launched."
        open(pkg, intent)
        return "opened $label ($pkg)"
    }

    fun isEnabled() = AgentAccessibilityService.instance != null

    companion object {
        /** Debug builds: act as if the clipboard were blocked (as on some phones), so typing goes by keyboard. */
        @Volatile var debugNoClipboard = false
        /** One keyboard: one session types at a time. */
        private val typingLock = kotlinx.coroutines.sync.Mutex()
        private const val KEYBOARD_WAIT_MS = 2_000L
        private const val TAG = "PhoneActions"
        private const val NOT_LEFT_YET = "小维助手 (this assistant) is in front of the screen: this task hasn't opened an app yet. " +
            "Open the app you need with native_open_app first."
        private const val NO_ENTER = "could not press enter: no text field has focus. Tap the field first, or tap the app's own Go / Search button or a suggestion"
        /** Actions after which an app may have opened a new window. */
        private val LAUNCHING = setOf("tap", "tap_at", "drag", "gesture", "long_press", "type_text", "press_key", "open_app")

        /** Actions on a place on the screen, not on an element of it. */
        private val BY_PLACE = setOf("tap_at", "drag", "gesture")
        /** What only looks, or waits: that disturbs nobody. */
        private val LOOKING = setOf("read_screen", "read_text", "label_at", "front", "screenshot", "settle", "watch", "pause")
        /** Actions that can open the notification shade. */
        private val OPENS_PANEL = setOf("swipe", "drag", "gesture", "press_key")
        /** How long a task waits for the user to close the shade. */
        private const val PANEL_MS = 20_000L

        /** The longest "watch". */
        const val MAX_WATCH_MS = 60_000L

        /** The longest move or hold of one drag (the shell helper allows as much). */
        const val MAX_DRAG_MS = 10_000L

        /**
         * How long a drag rests on its target unless told otherwise. A busy game looks at the finger only once a frame: lifted
         * the moment it arrives, it was never there (Hearthstone, with little memory left: attacks reported as done that never
         * happened).
         */
        const val DRAG_HOLD_MS = 200L

        /** A look at what a held finger shows: how long it stays down at least, and how long before its end the picture is asked for. */
        private const val PEEK_MS = 1_500L
        private const val PEEK_TAKES_MS = 700L

        /**
         * A press with the picture of what it shows while the finger is down: a game's card explains itself only as long, and
         * the picture after the press came too late. [run] does the press (true) or takes the picture (false).
         */
        internal suspend fun pressLooking(a: JSONObject, run: suspend (press: Boolean) -> String): String = kotlinx.coroutines.coroutineScope {
            val ms = maxOf(a.pressMs(), PEEK_MS)
            a.put("hold_ms", ms)
            val shot = async { kotlinx.coroutines.delay(ms - PEEK_TAKES_MS); run(false) }
            val said = run(true)
            val seen = shot.await()
            if (Shot.parse(seen) != null) "$said; the picture is from just before the finger lifted\n$seen" else "$said; no picture of it: $seen"
        }

        /** drag's arguments, clamped, to [f]. */
        private inline fun drag(a: JSONObject, f: (Int, Int, Int, Int, Long, Long) -> String): String = f(
            a.getInt("x1"), a.getInt("y1"), a.getInt("x2"), a.getInt("y2"),
            a.optLong("duration_ms", 300).coerceIn(50, MAX_DRAG_MS), dragHold(a),
        )

        internal fun dragHold(a: JSONObject) = a.optLong("hold_ms", DRAG_HOLD_MS).coerceIn(0, MAX_DRAG_MS)

        private fun JSONObject.times() = optInt("times", 1).coerceIn(1, PhonePolicy.MAX_TAPS)
        private fun JSONObject.pressMs() = optLong("hold_ms", 700).coerceIn(500, MAX_DRAG_MS)

        fun tapped(x: Int, y: Int, times: Int) = "tapped at $x,$y" + if (times > 1) ", $times times" else ""
        fun gestured(fingers: List<Finger>) = "gesture done with ${fingers.size} finger${if (fingers.size == 1) "" else "s"}"

        fun dragged(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long) =
            "dragged from $x1,$y1 to $x2,$y2" + if (holdMs > 0) " and held $holdMs ms" else ""
        /** How long open_app waits for a starting app to show a window, and for it to arrive on the display at all. */
        private const val OPEN_WAIT_MS = 15_000L
        private const val OPEN_ELSEWHERE_MS = 3_000L
        private const val FLAG_TRUSTED = 1 shl 7
    }
}
