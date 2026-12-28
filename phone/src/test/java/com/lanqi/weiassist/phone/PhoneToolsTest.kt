package com.lanqi.weiassist.phone

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneToolsTest {
    private val sendScreen = "app: com.google.android.gm\n[1] EditText \"Subject\" hint=\"Subject\" editable\n[2] ImageButton (Send) clickable\n[3] TextView \"Inbox\""

    /** A fake phone: answers read_screen with [screen], label_at with [labelAt], and records every action. */
    private class Fake(var screen: String = "app: x\n[1] View\n[2] View\n[3] View", var labelAt: String = "") {
        val actions = mutableListOf<Pair<String, String>>()
        val asked = mutableListOf<PhoneTools.Confirmation>()
        var allow = true
        var shot = "error: no picture"
        /** What is at some points (by x), and what some actions answer. */
        val labels = mutableMapOf<Int, String>()
        val says = mutableMapOf("tap_at" to "tapped", "drag" to "dragged")
        /** The screen each action leaves, by how often one was done. */
        var leaves: (action: String, args: JSONObject) -> String? = { _, _ -> null }
        var free: (app: String, label: String) -> Boolean = { _, _ -> false }
        val tools = PhoneTools(free = { _, app, label -> free(app, label) }) { _, action, args ->
            actions += action to args.toString()
            leaves(action, args)?.let { screen = it }
            when (action) {
                "read_screen" -> screen
                "label_at" -> labels[args.getInt("x")] ?: labelAt
                "screenshot" -> shot
                "front" -> screen.substringAfter("app: ").takeWhile { !it.isWhitespace() }
                in says -> says.getValue(action)
                else -> "did $action"
            }
        }
        suspend fun check(tool: String, args: JSONObject = JSONObject()) = tools.check("s", tool, args) { asked += it; allow }
    }

    private fun args(vararg p: Pair<String, Any>) = JSONObject().apply { p.forEach { (k, v) -> put(k, v) } }

    @Test fun `a drag rests on its target, unless told not to`() = kotlinx.coroutines.runBlocking {
        assertEquals(PhoneActions.DRAG_HOLD_MS, PhoneActions.dragHold(args("x1" to 1)))
        assertEquals(0L, PhoneActions.dragHold(args("hold_ms" to 0)))
        val f = Fake()
        f.tools.call("s", "steps", turn(args("x" to 1, "y" to 2, "to_x" to 100, "to_y" to 200), args("x" to 1, "y" to 2, "to_x" to 100, "to_y" to 200, "hold_ms" to 0)))
        assertEquals("only what the model said is passed on", listOf(false, true), f.actions.filter { it.first == "drag" }.map { "hold_ms" in it.second })
    }

    @Test fun `an action returns its result, then the screen it left`() = runBlocking {
        val screen = "app: x\n[1] TextView \"hi\"\n[2] Button \"a\"\n[3] Button \"b\""
        val f = Fake(screen = screen)
        assertEquals("did tap${PhonePolicy.SCREEN_NOW}$screen", f.tools.call("s", "tap", args("id" to 1)))
        assertEquals(listOf("tap", "read_screen"), f.actions.map { it.first })
        assertEquals("""{"id":1}""", f.actions[0].second) // arguments reach the phone as given
    }

    @Test fun `a press that looks shows what was there while the finger was down`() = runBlocking {
        val shot = Shot("/9j/AAAA", 2400, 1080, 1600, 720)
        val order = mutableListOf<String>()
        val a = args("x" to 5, "y" to 6, "look" to true)
        val said = PhoneActions.pressLooking(a) { press ->
            if (press) { order += "down"; kotlinx.coroutines.delay(a.getLong("hold_ms")); order += "up"; "long-pressed at 5,6" } else { order += "picture"; shot.pack() }
        }
        assertEquals(listOf("down", "picture", "up"), order)
        // The model gets that picture, not one of the screen after it.
        val f = Fake(screen = "app: game  screen: 2400x1080\n").apply { says["long_press"] = said; this.shot = Shot("/9j/BBBB", 2400, 1080, 1600, 720).pack() }
        val (text, picture) = Shot.split(f.tools.call("s", "long_press", a))
        assertEquals("long-pressed at 5,6; the picture is from just before the finger lifted${PhonePolicy.SCREEN_NOW}app: game  screen: 2400x1080", text)
        assertEquals(shot, picture)
        assertTrue("no picture of it: error" in PhoneActions.pressLooking(a) { if (it) "long-pressed" else "error: protected" })
    }

    @Test fun `read_screen and screenshot are one call, and wait waits, then reads the screen`() = runBlocking {
        val f = Fake()
        f.tools.call("s", "read_screen", JSONObject())
        f.tools.call("s", "screenshot", JSONObject())
        assertEquals(listOf("read_screen", "screenshot"), f.actions.map { it.first })
        assertTrue(f.tools.call("s", "wait", args("ms" to -5)).startsWith("waited${PhonePolicy.SCREEN_NOW}"))
        assertTrue(runCatching { f.tools.call("s", "uninstall", JSONObject()) }.isFailure)
    }

    @Test fun `where the screen can't be read, an action returns its picture too`() = runBlocking {
        val shot = Shot("/9j/AAAA", 2400, 1080, 1600, 720)
        val f = Fake(screen = "app: game  screen: 2400x1080\n").apply { this.shot = shot.pack() }
        val (text, picture) = Shot.split(f.tools.call("s", "tap_at", args("x" to 1, "y" to 2)))
        assertEquals("tapped${PhonePolicy.SCREEN_NOW}app: game  screen: 2400x1080", text)
        assertEquals(shot, picture)
        assertEquals("read again after the picture: they are of the same moment", listOf("tap_at", "read_screen", "screenshot", "read_screen"), f.actions.map { it.first })
        assertEquals("""{"settled":true}""", f.actions[2].second)
        // Without one (a protected window) the text is all there is; and the assistant's own screen is never pictured.
        f.shot = "error: protected"
        assertEquals("tapped${PhonePolicy.SCREEN_NOW}app: game  screen: 2400x1080\n", f.tools.call("s", "tap_at", args("x" to 1, "y" to 2)))
        val own = Fake(screen = "The assistant app itself is in front").apply { this.shot = shot.pack() }
        own.tools.call("s", "wait", args("ms" to 0))
        assertEquals(listOf("read_screen"), own.actions.map { it.first })
    }

    @Test fun `what can be read once a game is at rest is what the model gets`() = runBlocking {
        val f = Fake(screen = "app: game  screen: 2400x1080\n").apply { shot = Shot("/9j/AAAA", 2400, 1080, 1600, 720).pack() }
        f.leaves = { action, _ -> if (action == "screenshot") "app: game  screen: 2400x1080\n[1] Button \"Buy\" clickable" else null }
        assertTrue("[1] Button \"Buy\"" in f.tools.call("s", "tap_at", args("x" to 1, "y" to 2)))
        f.tools.check("s", "tap", args("id" to 1)) { f.asked += it; true }
        assertEquals("Buy", f.asked.single().label)
    }

    @Test fun `a field without a name is found by the label before it`() = runBlocking {
        val f = form().apply { screen = "app: x\n[1] View \"Name\"  @5,10\n[2] EditText clickable editable @5,20\n[3] View \"City\"  @5,30\n[4] EditText \"Bonn\" clickable editable @5,40\n[5] View \"Total\"  @5,50\n[6] Button \"Pay\" clickable @5,60" }
        f.tools.call("s", "steps", turn(args("into" to "Name", "type" to "Ann"), args("into" to "city", "type" to "Rome")))
        assertEquals(listOf(2, 4), f.did("type_text").map { it.getInt("id") })
        f.tools.call("s", "steps", turn(args("tap" to "Name")))
        assertEquals("only for typing", listOf(1), f.did("tap").map { it.getInt("id") })
    }

    @Test fun `only typing that more typing follows is not waited out`() = runBlocking {
        val f = form()
        f.tools.call("s", "read_screen", JSONObject())
        f.tools.call("s", "steps", turn(args("id" to 1, "type" to "Ann"), args("id" to 2, "type" to "Rome"), args("tap" to "next")))
        assertEquals(listOf(true, false), f.did("type_text").map { it.optBoolean("brief") })
        val g = form()
        g.tools.call("s", "read_screen", JSONObject())
        g.tools.call("s", "steps", turn(args("id" to 1, "type" to "Ann", "submit" to true), args("id" to 2, "type" to "Rome")))
        assertEquals(listOf(false, false), g.did("type_text").map { it.optBoolean("brief") })
    }

    @Test fun `a web page that draws itself is pictured, however much the browser around it says`() = runBlocking {
        val shot = Shot("/9j/AAAA", 1080, 2400, 720, 1600)
        val bar = "app: chrome  screen: 1080x2400\n[1] Home\n[2] Address\n[3] Tabs\n[4] More\n"
        val f = Fake(screen = bar).apply { this.shot = shot.pack() }
        assertEquals(null, Shot.split(f.tools.call("s", "tap_at", args("x" to 1, "y" to 2))).second)
        f.screen = bar + PhonePolicy.DRAWN_PAGE + "\n"
        assertEquals(shot, Shot.split(f.tools.call("s", "tap_at", args("x" to 1, "y" to 2))).second)
    }

    @Test fun `waiting for a place to change is the phone's to do`() = runBlocking {
        val f = Fake().apply { says["watch"] = "5,6 changed after 12 s" }
        assertTrue(f.tools.call("s", "wait", args("ms" to 60000, "x" to 5, "y" to 6)).startsWith("5,6 changed after 12 s"))
        assertEquals(listOf("watch", "read_screen"), f.actions.map { it.first })
    }

    private fun turn(vararg s: JSONObject) = JSONObject().put("steps", org.json.JSONArray(s.toList()))

    @Test fun `a whole turn is one call, each move after the last has settled`() = runBlocking {
        val f = Fake()
        val said = f.tools.call("s", "steps", turn(args("x" to 1, "y" to 2, "to_x" to 100, "to_y" to 200), args("x" to 7, "y" to 8)))
        assertTrue(said, said.startsWith("1. dragged\n2. tapped${PhonePolicy.SCREEN_NOW}"))
        assertEquals(listOf("drag", "settle", "label_at", "tap_at", "read_screen"), f.actions.map { it.first })
        assertEquals(JSONObject("""{"x1":1,"y1":2,"x2":100,"y2":200}""").toString(), JSONObject(f.actions[0].second).toString())
    }

    @Test fun `a step can wait for the animation it starts`() = runBlocking {
        val f = Fake().apply { says["pause"] = "waited 1500 ms" }
        val said = f.tools.call("s", "steps", turn(args("x" to 1, "y" to 2, "to_x" to 100, "to_y" to 200, "wait_ms" to 1500), args("wait_ms" to 1500), args("x" to 7, "y" to 8)))
        assertTrue(said, said.startsWith("1. dragged; waited 1500 ms\n2. waited 1500 ms\n3. tapped${PhonePolicy.SCREEN_NOW}"))
        assertEquals("a wait needs no screen at rest before it, nor after", listOf("drag", "pause", "pause", "label_at", "tap_at", "read_screen"), f.actions.map { it.first })
        assertEquals("""{"ms":1500}""", f.actions[1].second)
    }

    @Test fun `after a last step with a wait, the picture is taken at once`() = runBlocking {
        fun game() = Fake(screen = "app: game  screen: 2400x1080\n").apply { shot = Shot("/9j/AAAA", 2400, 1080, 1600, 720).pack(); says["pause"] = "waited 900 ms" }
        fun Fake.picture() = actions.single { it.first == "screenshot" }.second
        val waited = game().also { it.tools.call("s", "steps", turn(args("x" to 1, "y" to 2, "wait_ms" to 900))) }
        assertEquals("""{"settled":false}""", waited.picture())
        val not = game().also { it.tools.call("s", "steps", turn(args("x" to 1, "y" to 2, "wait_ms" to 900), args("x" to 7, "y" to 8))) }
        assertEquals("""{"settled":true}""", not.picture())
    }

    @Test fun `stopped while it waits, a batch ends, and says what was done`() = runBlocking {
        val f = Fake().apply { says["pause"] = "stopped by the user" }
        val said = f.tools.call("s", "steps", turn(args("x" to 1, "y" to 2, "wait_ms" to 900), args("x" to 7, "y" to 8)))
        assertTrue(said, said.startsWith("1. tapped\nthe wait after step 1 of 2 was cut short: stopped by the user"))
        assertEquals(1, f.actions.count { it.first == "tap_at" })
        assertTrue("step 1 of 2 not done: stopped" in f.tools.call("s", "steps", turn(args("wait_ms" to 900), args("x" to 7, "y" to 8))))
        // What isn't done isn't waited for.
        f.labels[7] = "立即购买"
        val before = f.actions.count { it.first == "pause" }
        f.tools.call("s", "steps", turn(args("x" to 7, "y" to 8, "wait_ms" to 900)))
        assertEquals(before, f.actions.count { it.first == "pause" })
    }

    @Test fun `a turn stops at a button the user is asked about, wherever it comes up`() = runBlocking {
        val f = Fake().apply { labels[7] = "立即购买" }
        val said = f.tools.call("s", "steps", turn(args("x" to 1, "y" to 2), args("x" to 7, "y" to 8), args("x" to 9, "y" to 9)))
        assertTrue(said, said.startsWith("1. tapped\nstep 2 of 3 not done: ${PhonePolicy.ASK_ALONE}"))
        assertEquals(1, f.actions.count { it.first == "tap_at" })
        // A drag that ends where it began is a tap as well.
        assertTrue("not done" in f.tools.call("s", "steps", turn(args("x" to 7, "y" to 8, "to_x" to 9, "to_y" to 8))))
        // After typing where nothing can be read, any tap may be Send.
        val blind = Fake()
        blind.tools.call("s", "type_text", args("text" to "在吗"))
        assertTrue("step 1 of 1 not done" in blind.tools.call("s", "steps", turn(args("x" to 1, "y" to 2))))
        assertTrue(blind.actions.none { it.first == "tap_at" })
    }

    @Test fun `a turn ends with a move that fails, a bad step, or too many`() = runBlocking {
        val f = Fake().apply { says["drag"] = "stopped by the user" }
        assertTrue(f.tools.call("s", "steps", turn(args("x" to 1, "y" to 2, "to_x" to 100, "to_y" to 2), args("x" to 1, "y" to 2))).startsWith("step 1 of 2 not done: stopped by the user"))
        assertTrue(f.actions.none { it.first == "tap_at" })
        assertTrue("step 1 of 1 not done" in f.tools.call("s", "steps", turn(args("x" to 1, "y" to 2, "to_x" to 3))))
        assertTrue(f.tools.call("s", "steps", JSONObject()).startsWith("Give steps"))
        val many = Array(PhonePolicy.MAX_BATCH + 2) { args("x" to 1, "y" to 2) }
        assertTrue("The other 2 were not done" in f.tools.call("s", "steps", turn(*many)))
        assertEquals(PhonePolicy.MAX_BATCH, f.actions.count { it.first == "tap_at" })
    }

    private val page1 = "app: c\n[1] EditText (Name) editable focused @5,10\n[2] EditText (City) editable @5,20\n[3] Button \"Next\" clickable @5,30\n"
    private val page2 = "app: c\n[1] TextView \"Step 2\" @5,5\n[2] EditText (Hotel) editable @5,10\n[3] Button \"Next\" clickable @5,30\n[4] Button \"Delete\" clickable @5,40\n"

    private fun form() = Fake(page1).apply {
        says += mapOf("type_text" to "typed into it", "tap" to "tapped it", "press_key" to "pressed it", "swipe" to "swiped it", "long_press" to "long-pressed it")
        leaves = { a, _ -> if (a == "tap") page2 else null }
    }
    private fun Fake.did(action: String) = actions.filter { it.first == action }.map { JSONObject(it.second) }

    @Test fun `a form over two pages is one call, by ids and by words`() = runBlocking {
        val f = form()
        f.tools.call("s", "read_screen", JSONObject())
        val said = f.tools.call("s", "steps", turn(args("id" to 1, "type" to "Ann"), args("id" to 2, "type" to "Rome"), args("tap" to "next"),
            args("expect" to "step 2"), args("into" to "Hotel", "type" to "Sol"), args("key" to "back"), args("swipe" to "up")))
        assertTrue(said, said.startsWith("1. typed into it\n2. typed into it\n3. tapped it\n4. \"step 2\" is there\n5. typed into it\n6. pressed it\n7. swiped it${PhonePolicy.SCREEN_NOW}"))
        assertEquals(listOf(1, 2, 2), f.did("type_text").map { it.getInt("id") })
        assertEquals(listOf("Ann", "Rome", "Sol"), f.did("type_text").map { it.getString("text") })
        assertTrue("where elements can be read, nothing waits for the picture", f.did("settle").isEmpty())
    }

    @Test fun `an id nobody has read is not tapped`() = runBlocking {
        val f = form()
        assertTrue("there was no element [3]" in f.tools.call("s", "steps", turn(args("id" to 3))))
        assertTrue(f.did("tap").isEmpty())
    }

    @Test fun `an id is the element it was, wherever it is listed now`() = runBlocking {
        val f = form()
        f.tools.call("s", "read_screen", JSONObject())
        // A banner comes up on top, and what was typed is now the first field's text.
        f.leaves = { a, _ -> if (a == "type_text") "app: c\n[1] TextView \"Saved\" @5,1\n[2] EditText \"Ann\" (Name) editable @5,10\n[3] EditText (City) editable focused @5,20\n[4] Button \"Next\" clickable @5,30\n" else null }
        f.tools.call("s", "steps", turn(args("id" to 1, "type" to "Ann"), args("id" to 2, "type" to "Rome"), args("id" to 1, "type" to "Bea")))
        assertEquals(listOf(1, 3, 2), f.did("type_text").map { it.getInt("id") })
    }

    @Test fun `of several alike, an id is the same one as before`() = runBlocking {
        val rows = "app: c\n[1] TextView \"Cart\" @1,1\n[2] Button \"+\" clickable @9,10\n[3] Button \"+\" clickable @9,20\n"
        val f = form().apply { screen = rows; leaves = { a, _ -> if (a == "tap") rows.replace("@9,10", "@9,12").replace("@9,20", "@9,22") else null } }
        f.tools.call("s", "read_screen", JSONObject())
        f.tools.call("s", "steps", turn(args("id" to 2), args("id" to 3)))
        assertEquals(listOf(2, 3), f.did("tap").map { it.getInt("id") })
        // By words alone it can't be told which one is meant.
        assertTrue("there are 2 of \"+\" now" in f.tools.call("s", "steps", turn(args("tap" to "+"))))
    }

    @Test fun `a batch stops where the screen isn't as thought, and at what the user is asked about`() = runBlocking {
        val f = form()
        f.tools.call("s", "read_screen", JSONObject())
        assertTrue("step 2 of 3 not done: \"Pay by card\" is not on the screen now" in f.tools.call("s", "steps", turn(args("tap" to "Next"), args("tap" to "Pay by card"), args("key" to "back"))))
        assertTrue(f.did("press_key").isEmpty())
        // By words, by id (the last screen has it), and Enter after typing where nothing can be read.
        assertTrue(PhonePolicy.ASK_ALONE in f.tools.call("s", "steps", turn(args("tap" to "Delete"))))
        assertTrue(PhonePolicy.ASK_ALONE in f.tools.call("s", "steps", turn(args("id" to 4))))
        assertTrue(PhonePolicy.ASK_ALONE in f.tools.call("s", "steps", turn(args("type" to "hi", "submit" to true))))
        assertTrue(PhonePolicy.ASK_ALONE in f.tools.call("s", "steps", turn(args("type" to "hi"), args("key" to "enter"))))
        assertEquals(1, f.did("tap").size)
        // Two things in one step, and an answer that says it didn't work.
        assertTrue("make them steps of their own" in f.tools.call("s", "steps", turn(args("key" to "back", "swipe" to "up"))))
        f.says["type_text"] = "typed into it; could not press enter"
        assertTrue("step 1 of 2 not done" in f.tools.call("s", "steps", turn(args("into" to "Hotel", "type" to "x", "submit" to true), args("key" to "back"))))
    }

    @Test fun `stopped while a batch looks for its element, it ends there`() = runBlocking {
        val f = form().apply { leaves = { a, _ -> if (a == "tap") "stopped by the user" else null } }
        f.tools.call("s", "read_screen", JSONObject())
        assertTrue("step 2 of 2 not done: stopped by the user" in f.tools.call("s", "steps", turn(args("id" to 3), args("tap" to "Next"))))
        assertEquals(1, f.did("tap").size)
    }

    @Test fun `a long press and a finger of a gesture are judged as a tap is`() = runBlocking {
        val f = Fake(sendScreen, labelAt = "删除").apply { allow = false }
        f.tools.call("s", "read_screen", JSONObject())
        assertEquals(PhonePolicy.DECLINED, f.check("long_press", args("id" to 2)))
        assertEquals(PhonePolicy.DECLINED, f.check("long_press", args("x" to 5, "y" to 5)))
        fun finger(vararg p: Pair<Int, Int>) = JSONObject().put("points", org.json.JSONArray(p.map { (x, y) -> args("x" to x, "y" to y) }))
        fun gesture(vararg f: JSONObject) = JSONObject().put("fingers", org.json.JSONArray(f.toList()))
        assertEquals(PhonePolicy.DECLINED, f.check("gesture", gesture(finger(100 to 100, 400 to 100), finger(900 to 900))))
        assertEquals("删除", f.asked.last().label)
        assertNull("a zoom presses nothing", f.check("gesture", gesture(finger(100 to 100, 400 to 100), finger(90 to 90, 10 to 10))))
    }

    @Test fun `one element's whole text leaves the ids as they are, and a close-up says which part`() = runBlocking {
        val f = Fake().apply { says["read_text"] = "all of it" }
        assertEquals("all of it", f.tools.call("s", "read_screen", args("id" to 2)))
        assertEquals(listOf("read_text"), f.actions.map { it.first })
        f.tools.call("s", "screenshot", args("x1" to 1, "y1" to 2, "x2" to 3, "y2" to 4))
        assertEquals(4, f.did("screenshot").single().length())
    }

    @Test fun `only links that show something are opened`() {
        listOf("https://a.b/c?d=e&f='g'", "geo:0,0?q=Lisbon", "tel:123", "HTTP://127.0.0.1:80").forEach { assertNull(it, PhonePolicy.openable(it)) }
        listOf("", "example.com", "file:///data/x", "content://x", "intent:#Intent;end", "javascript:alert(1)", "alipays://pay", "https://a b", "https://a\nb").forEach { assertTrue(it, PhonePolicy.openable(it) != null) }
    }

    @Test fun `each move of a turn counts towards the limit`() = runBlocking {
        val f = Fake()
        repeat(PhonePolicy.MAX_STEPS / 10) { i -> assertNull(f.check("steps", turn(*Array(10) { args("x" to i * 100, "y" to 2) }))) }
        assertEquals(PhonePolicy.STEP_LIMIT, f.check("steps", turn(args("x" to 1, "y" to 2))))
    }

    @Test fun `a tap on Send asks the user, with the button's label`() = runBlocking {
        val f = Fake(screen = sendScreen)
        f.tools.call("s", "read_screen", JSONObject())
        assertNull(f.check("tap", args("id" to 2)))
        assertEquals(listOf(PhoneTools.Confirmation("Send", blind = false, typed = emptyList())), f.asked)
    }

    @Test fun `declining blocks the tap`() = runBlocking {
        val f = Fake(screen = sendScreen).apply { allow = false }
        f.tools.call("s", "read_screen", JSONObject())
        assertEquals(PhonePolicy.DECLINED, f.check("tap", args("id" to 2)))
    }

    @Test fun `ordinary taps and other tools don't ask`() = runBlocking {
        val f = Fake(screen = sendScreen)
        f.tools.call("s", "read_screen", JSONObject())
        assertNull(f.check("tap", args("id" to 3)))
        assertNull(f.check("tap", args("id" to 99))) // not on the screen read
        assertNull(f.check("swipe", args("direction" to "up")))
        assertNull(f.check("press_key", args("key" to "enter"))) // nothing typed blind
        assertTrue(f.asked.isEmpty())
    }

    @Test fun `a coordinate tap on a buy button asks, by the label under the point`() = runBlocking {
        val f = Fake(labelAt = "立即购买").apply { allow = false }
        assertEquals(PhonePolicy.DECLINED, f.check("tap_at", args("x" to 900, "y" to 2200)))
        assertEquals("立即购买", f.asked.single().label)
        assertEquals("""{"x":900,"y":2200}""", f.actions.single { it.first == "label_at" }.second)
    }

    @Test fun `a drag that ends where it began is a tap there, and a real drag (a joystick) asks nothing`() = runBlocking {
        val f = Fake(labelAt = "立即购买").apply { allow = false }
        assertEquals(PhonePolicy.DECLINED, f.check("drag", args("x1" to 900, "y1" to 2200, "x2" to 910, "y2" to 2210, "hold_ms" to 800)))
        assertEquals("""{"x":900,"y":2200}""", f.actions.single { it.first == "label_at" }.second)
        assertNull(f.check("drag", args("x1" to 300, "y1" to 1800, "x2" to 450, "y2" to 1800, "hold_ms" to 2000)))
        assertEquals(1, f.asked.size)
    }

    @Test fun `the card shows what was typed, by field name`() = runBlocking {
        val f = Fake(screen = sendScreen)
        f.tools.call("s", "read_screen", JSONObject())
        f.tools.call("s", "type_text", args("id" to 1, "text" to "Hello"))
        f.check("tap", args("id" to 2))
        assertEquals(listOf("Subject: Hello"), f.asked.single().typed)
    }

    @Test fun `after blind typing, an unreadable tap or Enter asks, every time`() = runBlocking {
        val f = Fake(labelAt = "")
        f.tools.call("s", "type_text", args("text" to "在吗")) // no id: the app hides its fields (WeChat)
        assertNull(f.check("tap_at", args("x" to 1, "y" to 2)))
        assertNull(f.check("tap_at", args("x" to 1, "y" to 2))) // still asks after being allowed
        assertNull(f.check("press_key", args("key" to "enter")))
        assertEquals(3, f.asked.size)
        assertTrue(f.asked.all { it.blind && it.typed == listOf("field: 在吗") })
        // A readable, harmless label is no reason to ask.
        f.labelAt = "Back"
        assertNull(f.check("tap_at", args("x" to 1, "y" to 2)))
        assertEquals(3, f.asked.size)
    }

    @Test fun `in an app where the user said always, hidden spots aren't asked about, but a Send button is`() = runBlocking {
        val f = Fake(screen = "app: game\n").apply { free = { app, label -> label.isEmpty() && app == "game" } }
        f.tools.call("s", "type_text", args("text" to "法术"))
        assertNull(f.check("tap_at", args("x" to 1, "y" to 2)))
        assertNull(f.check("press_key", args("key" to "enter")))
        assertNull(f.check("type_text", args("text" to "法术", "submit" to true)))
        assertTrue("not done" !in f.tools.call("s", "steps", turn(args("x" to 1, "y" to 2))))
        assertTrue(f.asked.isEmpty())
        f.labelAt = "Send"
        f.check("tap_at", args("x" to 1, "y" to 2))
        assertEquals("Send", f.asked.single().label)
        // Another app in front asks as before.
        f.labelAt = ""; f.screen = "app: chat\n"
        f.check("tap_at", args("x" to 1, "y" to 2))
        assertEquals("chat", f.asked.last().app)
        assertTrue("not done" in f.tools.call("s", "steps", turn(args("x" to 1, "y" to 2))))
    }

    @Test fun `a button the user freed is pressed without a question, in a batch too, any other still asks`() = runBlocking {
        val f = Fake(labelAt = "Send").apply { free = { _, label -> label != "Pay" } }
        assertNull(f.check("tap_at", args("x" to 1, "y" to 2)))
        assertTrue("not done" !in f.tools.call("s", "steps", turn(args("x" to 1, "y" to 2))))
        assertTrue(f.asked.isEmpty())
        f.labelAt = "Pay"
        f.check("tap_at", args("x" to 1, "y" to 2))
        assertEquals("Pay", f.asked.single().label)
        assertTrue("not done" in f.tools.call("s", "steps", turn(args("x" to 1, "y" to 2))))
    }

    @Test fun `typing blind with submit asks first, with the text on the card`() = runBlocking {
        val f = Fake()
        f.check("type_text", args("text" to "hi", "submit" to true))
        assertEquals(PhoneTools.Confirmation("", blind = true, typed = listOf("field: hi"), app = "x"), f.asked.single())
        // Into a known field, with nothing typed blind before: no question.
        assertNull(Fake().let { g -> g.check("type_text", args("id" to 3, "text" to "example.com", "submit" to true)).also { assertTrue(g.asked.isEmpty()) } })
    }

    @Test fun `a runaway task stops at the step limit, notes don't count, and a new task starts over`() = runBlocking {
        val f = Fake()
        repeat(PhonePolicy.MAX_STEPS) { assertNull(f.check("swipe")) }
        assertNull(f.check("note"))
        // It may say how far it got; one that goes on calling tools instead is ended.
        repeat(PhonePolicy.LIMIT_REMINDERS) {
            assertEquals(PhonePolicy.STEP_LIMIT, f.check("swipe"))
            assertTrue(f.tools.mayReport("s", PhonePolicy.STEP_LIMIT))
        }
        assertEquals(PhonePolicy.STEP_LIMIT, f.check("swipe"))
        assertFalse(f.tools.mayReport("s", PhonePolicy.STEP_LIMIT))
        f.tools.taskStarted("s")
        assertNull(f.check("swipe"))
    }

    /** As a model does it: ask, then act. */
    private suspend fun Fake.act(tool: String, args: JSONObject = JSONObject()): String? = check(tool, args).also { if (it == null) tools.call("s", tool, args) }

    @Test fun `a tap that changes nothing is refused after a while, another action starts over, and going on ends the task`() = runBlocking {
        val f = Fake(screen = "app: x\n[1] Button \"Next\"\n[2] TextView \"a\"\n[3] TextView \"b\"")
        f.tools.call("s", "read_screen", JSONObject())
        repeat(PhonePolicy.STUCK_AFTER) { assertNull(f.act("tap", args("id" to 1))) }
        // Looking and waiting in between don't hide it.
        assertNull(f.act("wait", args("ms" to 0)))
        assertNull(f.act("screenshot"))
        assertEquals(PhonePolicy.STUCK, f.act("tap", args("id" to 1)))
        assertTrue(f.tools.mayReport("s", PhonePolicy.STUCK))
        assertNull(f.act("press_key", args("key" to "back")))
        repeat(PhonePolicy.STUCK_AFTER) { assertNull(f.act("tap", args("id" to 1))) }
        repeat(PhonePolicy.STUCK_REMINDERS) { assertEquals(PhonePolicy.STUCK, f.act("tap", args("id" to 1))) }
        // Over now, for every action; it may report, and is ended if it doesn't.
        assertEquals(PhonePolicy.STUCK_END, f.act("tap", args("id" to 1)))
        repeat(PhonePolicy.LIMIT_REMINDERS - 1) { assertEquals(PhonePolicy.STUCK_END, f.act("open_app", args("name" to "x"))) }
        assertTrue(f.tools.mayReport("s", PhonePolicy.STUCK_END))
        assertEquals(PhonePolicy.STUCK_END, f.act("open_app", args("name" to "x")))
        assertFalse(f.tools.mayReport("s", PhonePolicy.STUCK_END))
        f.tools.taskStarted("s")
        assertNull(f.act("tap", args("id" to 1)))
    }

    @Test fun `the same action goes on as long as the screen changes`() = runBlocking {
        val f = Fake()
        repeat(PhonePolicy.STUCK_AFTER * 5) { i ->
            f.screen = "app: x\n[1] TextView \"$i\"\n[2] Button \"+\"\n[3] Button \"-\""
            assertNull(f.act("tap", args("id" to 2)))
        }
    }

    @Test fun `a canvas in a readable page is judged as a hidden screen`() = runBlocking {
        val f = Fake(screen = "app: browser\n[1] Button \"Tabs\"\n[2] EditText \"game.com\"\n[3] View (Game)")
        f.tools.call("s", "read_screen", JSONObject())
        repeat(PhonePolicy.STUCK_AFTER_BLIND) { assertNull(f.act("tap_at", args("x" to 500, "y" to 900))) }
        assertEquals(PhonePolicy.STUCK, f.act("tap_at", args("x" to 500, "y" to 900)))
    }

    @Test fun `where the screen is hidden, only taps on one place count, and for longer`() = runBlocking {
        val f = Fake(screen = "app: game\n[1] View (Game view)")
        repeat(PhonePolicy.STUCK_AFTER_BLIND) { i -> assertNull(f.act("tap_at", args("x" to 500 + i % 20, "y" to 900))) }
        assertEquals(PhonePolicy.STUCK, f.act("tap_at", args("x" to 505, "y" to 900)))
        // Elsewhere is something else.
        assertNull(f.act("tap_at", args("x" to 700, "y" to 900)))
        // Scrolling a feed or holding a course is no loop.
        repeat(PhonePolicy.STUCK_AFTER_BLIND * 3) { assertNull(f.act("swipe", args("direction" to "up"))) }
        repeat(PhonePolicy.STUCK_AFTER_BLIND * 3) { assertNull(f.act("drag", args("x1" to 1, "y1" to 1, "x2" to 900, "y2" to 1))) }
    }

    @Test fun `a no of the user's ends the task at once`() = runBlocking {
        val f = Fake(screen = sendScreen).apply { allow = false }
        f.tools.call("s", "read_screen", JSONObject())
        val no = f.check("tap", args("id" to 2))
        assertEquals(PhonePolicy.DECLINED, no)
        assertFalse(f.tools.mayReport("s", no!!))
    }

    @Test fun `sessions don't share screens, typing or steps`() = runBlocking {
        val f = Fake(screen = sendScreen)
        f.tools.call("other", "read_screen", JSONObject())
        f.tools.call("other", "type_text", args("text" to "x"))
        assertNull(f.check("tap", args("id" to 2))) // "s" never read this screen
        assertTrue(f.asked.isEmpty())
    }

    @Test fun `labels, field names and risky words`() {
        assertEquals("Send", PhonePolicy.labelOf("ImageButton (Send) clickable"))
        assertEquals("Buy now", PhonePolicy.labelOf("Button \"Buy now\" (ignored)"))
        assertEquals("Subject", PhonePolicy.fieldName("EditText \"\" hint=\"Subject\""))
        assertEquals("compose", PhonePolicy.fieldName("EditText id=compose"))
        assertEquals("field", PhonePolicy.fieldName(null))
        listOf("Send", "send now", "Pay", "立即购买", "提交订单", " Delete").forEach { assertTrue(it, PhonePolicy.risky(it)) }
        listOf("", "Sender", "Inbox", "Send me the report about last quarter's numbers").forEach { assertFalse(it, PhonePolicy.risky(it)) }
        assertEquals(mapOf(2 to "ImageButton (Send) clickable", 1 to "EditText \"Subject\" hint=\"Subject\" editable", 3 to "TextView \"Inbox\""), PhonePolicy.parseScreen(sendScreen))
    }
}
