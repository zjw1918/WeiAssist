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
    private class Fake(var screen: String = "app: x", var labelAt: String = "") {
        val actions = mutableListOf<Pair<String, String>>()
        val asked = mutableListOf<PhoneTools.Confirmation>()
        var allow = true
        val tools = PhoneTools { _, action, args ->
            actions += action to args.toString()
            when (action) {
                "read_screen" -> screen
                "label_at" -> labelAt
                else -> "did $action"
            }
        }
        suspend fun check(tool: String, args: JSONObject = JSONObject()) = tools.check("s", tool, args) { asked += it; allow }
    }

    private fun args(vararg p: Pair<String, Any>) = JSONObject().apply { p.forEach { (k, v) -> put(k, v) } }

    @Test fun `an action returns its result, then the screen it left`() = runBlocking {
        val f = Fake(screen = "app: x\n[1] TextView \"hi\"")
        assertEquals("did tap${PhonePolicy.SCREEN_NOW}app: x\n[1] TextView \"hi\"", f.tools.call("s", "tap", args("id" to 1)))
        assertEquals(listOf("tap", "read_screen"), f.actions.map { it.first })
        assertEquals("""{"id":1}""", f.actions[0].second) // arguments reach the phone as given
    }

    @Test fun `read_screen and screenshot are one call, and wait waits, then reads the screen`() = runBlocking {
        val f = Fake()
        f.tools.call("s", "read_screen", JSONObject())
        f.tools.call("s", "screenshot", JSONObject())
        assertEquals(listOf("read_screen", "screenshot"), f.actions.map { it.first })
        assertTrue(f.tools.call("s", "wait", args("ms" to -5)).startsWith("waited${PhonePolicy.SCREEN_NOW}"))
        assertTrue(runCatching { f.tools.call("s", "uninstall", JSONObject()) }.isFailure)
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

    @Test fun `typing blind with submit asks first, with the text on the card`() = runBlocking {
        val f = Fake()
        f.check("type_text", args("text" to "hi", "submit" to true))
        assertEquals(PhoneTools.Confirmation("", blind = true, typed = listOf("field: hi")), f.asked.single())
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
