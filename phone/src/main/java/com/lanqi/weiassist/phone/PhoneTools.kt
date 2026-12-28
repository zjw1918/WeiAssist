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
 *   (WeChat hides its screen), unless the user has settled that nobody asks ([free]). An action repeated over and over without effect is refused ([stuck]), and after
 *   [PhonePolicy.MAX_STEPS] actions nothing more is done: the model then reports how far it got.
 *
 * [run] does one raw action on the session's screen (the app's PhoneActions, with its screen and pause rules)
 * and returns its text. Where the screen can't be read (a game, WeChat, a web page that draws itself), an action also returns its picture, packed
 * after the text ([Shot.split] takes them apart): the model would ask for it next, and each question costs it seconds.
 */
class PhoneTools(
    /** Whether the user has settled that [session] may press a button like [label] without a question; [label] is empty for a spot that [app] (its package) hides. */
    private val free: (session: String, app: String, label: String) -> Boolean = { _, _, _ -> false },
    private val run: suspend (session: String, action: String, args: JSONObject) -> String,
) {
    /** What a confirmation card shows: the button's label (empty when the app hides it), what was typed, and for a [blind] one the [app] it is in. */
    data class Confirmation(val label: String, val blind: Boolean, val typed: List<String>, val app: String = "")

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
        // One element's whole text: the ids stay as they are.
        "read_screen" -> args.id()?.let { run(session, "read_text", JSONObject().put("id", it)) } ?: readScreen(session)
        "screenshot" -> run(session, "screenshot", args)
        "wait" -> {
            if (args.has("x") && args.has("y")) withScreen(session, run(session, "watch", args))
            else { delay(args.optLong("ms").coerceIn(0, PhonePolicy.MAX_PAUSE_MS)); withScreen(session, "waited") }
        }
        // The last step's own wait gave the screen its time: a game that never rests would only use up the player's turn.
        "steps" -> steps(session, args).let { withScreen(session, it, settled = !waitedOut(args)) }
        in ACTIONS -> {
            if (tool == "type_text") noteTyped(task(session), args)
            withScreen(session, run(session, tool, args))
        }
        else -> throw IllegalArgumentException("no phone tool $tool")
    }

    /**
     * Several steps in one call: a game's turn, a form, a search. Each is judged when its time comes, as the screen may be
     * another by then: at one that the user would be asked about, whose element isn't there, or that doesn't go through, it
     * stops and says so.
     */
    private suspend fun steps(session: String, args: JSONObject): String {
        val all = moves(args)
        if (all.isEmpty()) return "Give steps: a list, such as {id: 4, type: \"Ann\"}, {tap: \"Next\"}, {x: 500, y: 900}, {key: \"back\"}."
        val t = task(session)
        val screen = Elements(session, t.screen)
        val done = mutableListOf<String>()
        for ((i, step) in all.take(PhonePolicy.MAX_BATCH).withIndex()) {
            // What is done by place, or where nothing can be read, is for the screen the last step leaves once at rest. (After
            // the last, the picture waits for that itself.) An element is found when it is there.
            // A wait is itself what gives the screen its time, before it and after.
            val waits = step.has("wait_ms")
            val onlyWaits = waits && step.length() == 1
            if (i > 0 && !onlyWaits && !all[i - 1].has("wait_ms") && (step.has("x") || t.screen.size < READABLE)) run(session, "settle", JSONObject())
            val next = all.getOrNull(i + 1).takeIf { i + 1 < PhonePolicy.MAX_BATCH }
            try {
                if (!onlyWaits) done += "${i + 1}. ${step(session, t, screen, step, brief = step.fills() && next?.fills() == true)}"
                if (waits) {
                    val said = act(session, "pause", JSONObject().put("ms", step.optLong("wait_ms")))
                    if (onlyWaits) done += "${i + 1}. $said" else done[done.lastIndex] += "; $said"
                }
            } catch (e: NotDone) {
                val why = e.message?.removePrefix("Not done: ")
                // Done, but not waited out: the model must not do it again.
                val which = if (done.size > i) "the wait after step ${i + 1} of ${all.size} was cut short" else "step ${i + 1} of ${all.size} not done"
                return (done + "$which: $why").joinToString("\n")
            }
            screen.old = true
        }
        if (all.size > PhonePolicy.MAX_BATCH) done += "The other ${all.size - PhonePolicy.MAX_BATCH} were not done: at most ${PhonePolicy.MAX_BATCH} in one call."
        return done.joinToString("\n")
    }

    /** Whether the batch ends with a wait. (One that stopped early does too: what it left is best seen at once.) */
    private fun waitedOut(args: JSONObject) = moves(args).take(PhonePolicy.MAX_BATCH).lastOrNull()?.has("wait_ms") == true

    /** Why a step wasn't done, and the ones after it won't be. */
    private class NotDone(why: String) : Exception(why)

    /** One action of a batch, which ends here if it wasn't done. */
    private suspend fun act(session: String, action: String, a: JSONObject): String =
        run(session, action, a).also { if (DONE.none(it::startsWith) || "could not" in it) throw NotDone(it) }

    private suspend fun step(session: String, t: Task, screen: Elements, s: JSONObject, brief: Boolean): String {
        suspend fun act(action: String, a: JSONObject) = act(session, action, a)
        suspend fun judge(label: String, blind: Boolean) {
            if (PhonePolicy.risky(label) && !free(session, "", label) || blind && !free(session, front(session), "")) throw NotDone(PhonePolicy.ASK_ALONE)
        }
        val what = VERBS.filter(s::has)
        if (what.size > 1) throw NotDone("it is ${what.joinToString(" and ")} at once; make them steps of their own")
        val hold = s.optLong("hold_ms", 0)
        when (what.firstOrNull()) {
            "expect" -> { screen.await(s.optString("expect")); return "\"${s.optString("expect")}\" is there" }
            "swipe" -> return act("swipe", JSONObject().put("direction", s.optString("swipe")))
            "key" -> {
                judge("", s.optString("key") == "enter" && t.blindTyped)
                return act("press_key", JSONObject().put("key", s.optString("key")))
            }
            "type" -> {
                if (s.has("x")) throw NotDone("tap the place in a step of its own, then type")
                val id = if (s.has("into") || s.id() != null) screen.find(s, "into") else null
                val a = JSONObject().put("text", s.optString("type")).apply { if (id != null) put("id", id); if (s.optBoolean("submit")) put("submit", true) }
                judge("", s.optBoolean("submit") && (id == null || t.blindTyped))
                noteTyped(t, a)
                return act("type_text", if (brief) a.put("brief", true) else a)
            }
        }
        if (s.has("tap") || s.id() != null) {
            val id = screen.find(s, "tap")
            judge(PhonePolicy.labelOf(t.screen[id].orEmpty()), false)
            return if (hold > 0) act("long_press", JSONObject().put("id", id).put("hold_ms", hold)) else act("tap", JSONObject().put("id", id))
        }
        if (!s.has("x") || !s.has("y") || s.has("to_x") != s.has("to_y")) throw NotDone("it needs id, tap, x and y, type, key, swipe, expect or wait_ms; a drag needs x, y, to_x and to_y")
        val (x, y) = s.optInt("x") to s.optInt("y")
        // Held without moving, a finger is a drag that ends where it began.
        val drag = if (!s.has("to_x") && hold <= 0) null
        else JSONObject().put("x1", x).put("y1", y).put("x2", s.optInt("to_x", x)).put("y2", s.optInt("to_y", y)).apply { if (s.has("hold_ms")) put("hold_ms", hold) }
        if (drag == null || tapLike(drag)) run(session, "label_at", JSONObject().put("x", x).put("y", y)).let { judge(it, t.blindTyped && it.isBlank()) }
        return if (drag != null) act("drag", drag) else act("tap_at", JSONObject().put("x", x).put("y", y))
    }

    /** A step that only types into an element: the next such one doesn't need the screen at rest. */
    private fun JSONObject.fills() = has("type") && (has("into") || id() != null) && !has("x") && !optBoolean("submit")

    /** The elements of the screen as a batch goes on. [given]: those the model knows, by the ids it uses. */
    private inner class Elements(val session: String, val given: Map<Int, String>) {
        /** Something was done, or the screen was read again: the ids are new, and what they named may be elsewhere. */
        var old = false

        private suspend fun read(): String {
            old = true
            return readScreen(session, again = true).also { if (!it.startsWith("app:")) throw NotDone(it.lineSequence().first()) }
        }

        /** The element [s] means now, by its id or by the words under [key]; it may take a moment to come. */
        suspend fun find(s: JSONObject, key: String): Int {
            val id = s.id()
            if (id != null && !old && id in given) return id
            // (Unknown, it can't be judged either.)
            val line = id?.let { given[it] ?: throw NotDone("there was no element [$it] on the screen you got") }
            val words = s.optString(key).trim()
            if (line == null && words.isEmpty()) throw NotDone("$key is empty")
            var found = emptyList<Int>()
            repeat(TRIES) { n ->
                if (n > 0) delay(TRY_MS)
                read()
                val now = task(session).screen
                found = if (line != null) same(line, id, now) else named(words, now, field = key == "into")
                if (found.size == 1) return found[0]
            }
            val name = if (line != null) "[$id] ${line.replace(Regex(" @.*"), "")}" else "\"$words\""
            throw NotDone(if (found.isEmpty()) "$name is not on the screen now" else "there are ${found.size} of $name now; use an id of the screen below, or x and y")
        }

        /** By what doesn't change about it; of several alike, the one that is as many-eth as it was. */
        private fun same(line: String, id: Int, now: Map<Int, String>): List<Int> {
            val key = PhonePolicy.sameness(line)
            val alike = now.filterValues { PhonePolicy.sameness(it) == key }.keys.sorted()
            val before = given.filterValues { PhonePolicy.sameness(it) == key }.keys.sorted()
            if (alike.size > 1 && alike.size == before.size) return listOf(alike[before.indexOf(id)])
            // Its words are others since something was typed into it: then it is what is in its place.
            return alike.ifEmpty { now.filterValues { PhonePolicy.positionOf(it) == PhonePolicy.positionOf(line) && it.substringBefore(' ') == line.substringBefore(' ') }.keys.toList() }
        }

        private fun named(words: String, now: Map<Int, String>, field: Boolean): List<Int> {
            val hits = now.filterValues { l -> PhonePolicy.wordsOf(l).any { it.equals(words, ignoreCase = true) } }
            // Many web forms have a field without a name, right after the text that names it.
            if (field && hits.values.none { " editable" in it }) hits.keys.filter { " editable" in now[it + 1].orEmpty() }.let { if (it.isNotEmpty()) return it.map { n -> n + 1 } }
            // A label beside its field, or inside its button, says the same: the one that can be used is meant.
            val usable = hits.filterValues { if (field) " editable" in it else " clickable" in it }.ifEmpty { hits }
            return usable.entries.distinctBy { PhonePolicy.positionOf(it.value) }.map { it.key }
        }

        /** Wait until [words] are somewhere on the screen. */
        suspend fun await(words: String) {
            repeat(EXPECT_TRIES) { n -> if (n > 0) delay(TRY_MS); if (read().contains(words, ignoreCase = true)) return }
            throw NotDone("\"$words\" did not appear")
        }
    }

    private fun moves(args: JSONObject): List<JSONObject> =
        args.optJSONArray("steps")?.let { a -> (0 until a.length()).mapNotNull(a::optJSONObject) }.orEmpty()

    /**
     * Before tool [tool] (its bare name, without native_: another name would pass unchecked) of a phone session: null to go on, or why it is blocked (the task then ends, unless it [mayReport]).
     * [confirm] asks the user and returns whether they allowed it.
     */
    suspend fun check(session: String, tool: String, args: JSONObject, confirm: suspend (Confirmation) -> Boolean): String? {
        val t = task(session)
        if (tool != "note") {
            if (t.over == null) t.steps += if (tool == "steps") moves(args).size.coerceIn(1, PhonePolicy.MAX_BATCH) else 1
            if (t.over == null && t.steps > PhonePolicy.MAX_STEPS) t.over = PhonePolicy.STEP_LIMIT
            (if (t.over == null) stuck(t, tool, args) else null)?.let { return it }
            t.over?.let { t.refused++; return it }
        }
        var label = ""
        var blind = false
        var typed = t.typed.toList()
        when {
            // (Held long, a button that knows no long press is pressed all the same.)
            tool == "tap" || tool == "long_press" && args.id() != null -> label = PhonePolicy.labelOf(args.id()?.let { t.screen[it] } ?: "")
            tool in PLACED -> {
                val labels = pressed(tool, args).map { (x, y) -> run(session, "label_at", JSONObject().put("x", x).put("y", y)) }
                val risky = labels.filter(PhonePolicy::risky)
                label = risky.firstOrNull { !free(session, "", it) } ?: risky.firstOrNull().orEmpty()
                blind = label.isEmpty() && t.blindTyped && labels.any(String::isBlank)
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
        val app = if (blind) front(session) else ""
        if (free(session, app, if (blind) "" else label)) return null
        // blindTyped stays set even when allowed: nothing can tell whether the tap hit Send (a moved button, a
        // miss), so every unreadable tap after blind typing asks until the task ends.
        return if (confirm(Confirmation(label, blind, typed, app))) null else PhonePolicy.DECLINED
    }

    /** The package of the app now in front, or something no app is called when that can't be read. */
    private suspend fun front(session: String): String = run(session, "front", JSONObject())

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
        val readable = t.screen.size >= READABLE && tool != "steps" && tool != "gesture" && PLACES.none(args::has)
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

    /** [again]: only for a batch to go on by; the model doesn't get to see it. */
    private suspend fun readScreen(session: String, again: Boolean = false): String =
        run(session, "read_screen", JSONObject().apply { if (again) put("again", true) }).also { task(session).apply { screen = PhonePolicy.parseScreen(it); text = it } }

    private suspend fun withScreen(session: String, result: String, settled: Boolean = true): String {
        val screen = readScreen(session)
        // It brought its own picture, of a moment that is over: one of the screen now would only hide it.
        Shot.split(result).let { (said, shot) -> if (shot != null) return "$said${PhonePolicy.SCREEN_NOW}${screen.trimEnd()}\n${shot.pack()}" }
        val seen = "$result${PhonePolicy.SCREEN_NOW}$screen"
        // Only an app's screen: not the assistant's own, or one that can't be had now.
        if (!screen.startsWith("app:") || task(session).screen.size >= READABLE && PhonePolicy.DRAWN_PAGE !in screen) return seen
        val shot = run(session, "screenshot", JSONObject().put("settled", settled))
        // Text and picture are of the same moment: something to read may have come while the screen came to rest.
        val now = readScreen(session).let { if (it.startsWith("app:")) "$result${PhonePolicy.SCREEN_NOW}$it" else seen }
        return if (Shot.parse(shot) != null) "${now.trimEnd()}\n$shot" else now
    }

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

    /** The points of the screen that call [tool] presses, as a tap does. */
    private fun pressed(tool: String, a: JSONObject): List<Pair<Int, Int>> = when (tool) {
        "drag" -> if (tapLike(a)) listOf(a.optInt("x1") to a.optInt("y1")) else emptyList()
        "gesture" -> Finger.parse(a).getOrNull().orEmpty().filter { it.taps(TAP_SLOP) }.map { it.points[0].let { (x, y) -> x.toInt() to y.toInt() } }
        else -> listOf(a.optInt("x") to a.optInt("y"))
    }

    /** An element id from the latest screen, if the call names one. */
    private fun JSONObject.id(): Int? = if (has("id") && !isNull("id")) optInt("id") else null

    private companion object {
        /** Tools that act on the screen: done through [run], then the screen they leave is read. */
        val ACTIONS = setOf("open_app", "tap", "tap_at", "drag", "gesture", "long_press", "swipe", "type_text", "scroll", "press_key", "steps")
        /** Those that go to a place on the screen, not to an element. */
        val PLACED = setOf("tap_at", "drag", "gesture", "long_press")
        /** What a step may do besides pressing something. */
        val VERBS = listOf("type", "key", "swipe", "expect")
        /** How the phone's answer to an action begins when it was done. */
        val DONE = listOf("tapped", "dragged", "long-pressed", "typed", "pasted", "pressed", "swiped", "waited")
        /** How often, and how long apart, a step looks for its element, or for the words it expects. */
        const val TRIES = 8
        const val EXPECT_TRIES = 25
        const val TRY_MS = 300L
        const val READABLE = PhonePolicy.READABLE
        /** Those that move something: repeated on purpose. */
        val MOVES = setOf("drag", "gesture", "swipe", "scroll")
        /** Arguments that are pixels on the screen. */
        val PLACES = setOf("x", "y", "x1", "y1", "x2", "y2")
        /** Pixels a drag may move and still count as a tap, and two taps be apart and still count as one place. */
        const val TAP_SLOP = 30.0
    }
}
