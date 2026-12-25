package com.lanqi.weiassist.phone

import kotlinx.coroutines.delay
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * The phone tools as every AI core sees them. A core only declares the tools to its model. Their behavior
 * and safety live here, per session and per task:
 * - [call]: one tool. An action returns its result and then the screen it leaves (one model call instead of
 *   two), and the screen read is remembered so a later tap can be judged by its button's label.
 * - [check]: before every tool call of a phone session. A tap on an irreversible button (Send, Pay, Delete…)
 *   needs the user's OK. So does a blind tap or Enter after text was typed into a field read_screen can't see
 *   (WeChat hides its screen). An action repeated over and over without effect is refused ([stuck]), and after
 *   [PhonePolicy.MAX_STEPS] actions nothing more is done: the model then reports how far it got.
 *
 * [run] does one raw action on the session's screen (the app's PhoneActions, with its screen and pause rules)
 * and returns its text.
 */
class PhoneTools(private val run: suspend (session: String, action: String, args: JSONObject) -> String) {
    /** What a confirmation card shows: the button's label (empty when the app hides it) and what was typed. */
    data class Confirmation(val label: String, val blind: Boolean, val typed: List<String>)

    /** One task's memory: the last screen read, what was typed, whether typing was blind, the actions taken. */
    private class Task {
        var screen: Map<Int, String> = emptyMap()
        val typed = mutableListOf<String>()
        var blindTyped = false
        var steps = 0
        /** The last screen as read, and as it was before the last action. */
        var text = ""
        var before = ""
        /** The last action, how often in a row it came with nothing to show for it, and how often it was then refused. */
        var last: Pair<String, JSONObject>? = null
        var repeats = 0
        var told = 0
        /** Why nothing more may be done in this task, and the calls refused since. */
        var over: String? = null
        var refused = 0
    }

    private val tasks = ConcurrentHashMap<String, Task>()

    private fun task(session: String) = tasks.getOrPut(session) { Task() }

    /** Session [session] starts a new task: step count, screen memory and typed fields start over. */
    fun taskStarted(session: String) { tasks[session] = Task() }

    /** The session is gone. */
    fun forget(session: String) { tasks.remove(session) }

    /** Run phone tool [tool] for [session]; returns what the model gets (a screenshot: base64 JPEG, or a message). */
    suspend fun call(session: String, tool: String, args: JSONObject): String = when (tool) {
        "read_screen" -> readScreen(session)
        "screenshot" -> run(session, "screenshot", JSONObject())
        "wait" -> {
            delay(args.optLong("ms").coerceIn(0, 5_000))
            withScreen(session, "waited")
        }
        in ACTIONS -> {
            if (tool == "type_text") noteTyped(task(session), args)
            withScreen(session, run(session, tool, args))
        }
        else -> throw IllegalArgumentException("no phone tool $tool")
    }

    /**
     * Before tool [tool] (its bare name, without native_: another name would pass unchecked) of a phone session: null to go on, or why it is blocked (the task then ends, unless it [mayReport]).
     * [confirm] asks the user and returns whether they allowed it.
     */
    suspend fun check(session: String, tool: String, args: JSONObject, confirm: suspend (Confirmation) -> Boolean): String? {
        val t = task(session)
        if (tool != "note") {
            if (t.over == null && ++t.steps > PhonePolicy.MAX_STEPS) t.over = PhonePolicy.STEP_LIMIT
            (if (t.over == null) stuck(t, tool, args) else null)?.let { return it }
            t.over?.let { t.refused++; return it }
        }
        var label = ""
        var blind = false
        var typed = t.typed.toList()
        when {
            tool == "tap" -> label = PhonePolicy.labelOf(args.id()?.let { t.screen[it] } ?: "")
            tool == "tap_at" || tool == "drag" && tapLike(args) -> {
                val (x, y) = if (tool == "drag") args.optInt("x1") to args.optInt("y1") else args.optInt("x") to args.optInt("y")
                label = run(session, "label_at", JSONObject().put("x", x).put("y", y))
                blind = t.blindTyped && label.isBlank()
            }
            tool == "press_key" && args.optString("key") == "enter" && t.blindTyped -> blind = true
            tool == "type_text" && args.optBoolean("submit") && (args.id() == null || t.blindTyped) -> {
                // Typing and pressing Enter in one call: the text isn't noted yet ([call] does that), so add it to the card.
                typed = typed + typedLine(t, args)
                blind = true
            }
            else -> return null
        }
        if (!blind && !PhonePolicy.risky(label)) return null
        // blindTyped stays set even when allowed: nothing can tell whether the tap hit Send (a moved button, a
        // miss), so every unreadable tap after blind typing asks until the task ends.
        return if (confirm(Confirmation(label, blind, typed))) null else PhonePolicy.DECLINED
    }

    /** Whether a call blocked with [blocked] leaves the task running: to try another way, or to say how far it got. */
    fun mayReport(session: String, blocked: String): Boolean = when (blocked) {
        PhonePolicy.STUCK -> true
        PhonePolicy.STEP_LIMIT, PhonePolicy.STUCK_END -> task(session).refused <= PhonePolicy.LIMIT_REMINDERS
        else -> false
    }

    /**
     * [PhonePolicy.STUCK] when this action was just done again and again to no effect, or null. Looking and waiting in
     * between change nothing: only another action, or another screen, starts the count over. Where the screen doesn't tell,
     * only taps and keys count: going on swiping or dragging is how one scrolls or steers.
     */
    private fun stuck(t: Task, tool: String, args: JSONObject): String? {
        if (tool !in ACTIONS) return null
        // By pixels: at something read_screen doesn't list, so its text needn't show what came of it. A game or a canvas often
        // is one or two elements, always the same.
        val readable = t.screen.size >= READABLE && PLACES.none(args::has)
        val again = t.last?.let { (name, a) -> name == tool && sameArgs(a, args) } == true && if (readable) t.text == t.before else tool !in MOVES
        if (again) t.repeats++ else { t.repeats = 1; t.told = 0 }
        t.last = tool to args
        t.before = t.text
        if (t.repeats <= if (readable) PhonePolicy.STUCK_AFTER else PhonePolicy.STUCK_AFTER_BLIND) return null
        if (++t.told <= PhonePolicy.STUCK_REMINDERS) return PhonePolicy.STUCK
        t.over = PhonePolicy.STUCK_END
        return null
    }

    /** The same place within a finger's width, and everything else equal. */
    private fun sameArgs(a: JSONObject, b: JSONObject): Boolean = (a.keys().asSequence() + b.keys().asSequence()).toSet().all { k ->
        if (k in PLACES && a.has(k) && b.has(k)) kotlin.math.abs(a.optInt(k) - b.optInt(k)) <= TAP_SLOP else a.opt(k)?.toString() == b.opt(k)?.toString()
    }

    private suspend fun readScreen(session: String): String =
        run(session, "read_screen", JSONObject()).also { task(session).apply { screen = PhonePolicy.parseScreen(it); text = it } }

    private suspend fun withScreen(session: String, result: String) = "$result${PhonePolicy.SCREEN_NOW}${readScreen(session)}"

    private fun noteTyped(t: Task, args: JSONObject) {
        t.typed += typedLine(t, args)
        if (args.id() == null) t.blindTyped = true
    }

    private fun typedLine(t: Task, args: JSONObject): String {
        val id = args.id()
        return "${if (id == null) "field" else PhonePolicy.fieldName(t.screen[id])}: ${args.optString("text")}"
    }

    /**
     * A drag that ends where it began (within a finger's width) clicks what is there, as a tap does. A longer one
     * moves things (a joystick, a slider) and clicks nothing.
     */
    private fun tapLike(a: JSONObject): Boolean =
        kotlin.math.hypot((a.optInt("x2") - a.optInt("x1")).toDouble(), (a.optInt("y2") - a.optInt("y1")).toDouble()) <= TAP_SLOP

    /** An element id from the latest screen, if the call names one. */
    private fun JSONObject.id(): Int? = if (has("id") && !isNull("id")) optInt("id") else null

    private companion object {
        /** Tools that act on the screen: done through [run], then the screen they leave is read. */
        val ACTIONS = setOf("open_app", "tap", "tap_at", "drag", "long_press", "swipe", "type_text", "scroll", "press_key")
        /** Fewer elements than this say nothing about what an app shows. */
        const val READABLE = 3
        /** Those that move something: repeated on purpose. */
        val MOVES = setOf("drag", "swipe", "scroll")
        /** Arguments that are pixels on the screen. */
        val PLACES = setOf("x", "y", "x1", "y1", "x2", "y2")
        /** Pixels a drag may move and still count as a tap, and two taps be apart and still count as one place. */
        const val TAP_SLOP = 30.0
    }
}
