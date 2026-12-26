package com.lanqi.weiassist.agent

import com.lanqi.weiassist.core.ToolResult
import com.lanqi.weiassist.workspace.Pane
import com.lanqi.weiassist.workspace.PaneState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanePhoneTest {
    private val log = mutableListOf<String>()
    private var screens = true
    private var picture: String? = null
    private var refuse: String? = null
    private var before: suspend () -> Unit = {}

    private val app = object : PanePhone.App {
        override fun begin(pane: String, fresh: Boolean) = screens.also { if (it) log += if (fresh) "begin" else "go on" }
        override fun end(pane: String, stopped: Boolean) { log += if (stopped) "stopped" else "end" }
        override fun forget(pane: String) { log += "forget" }
        override suspend fun run(pane: Pane, name: String, args: JSONObject): ToolResult {
            before()
            refuse?.let { return ToolResult(it, isError = true) }
            log += name
            return ToolResult("did $name", image = picture)
        }
        override suspend fun picture(type: String, data: String, mime: String) =
            if (type == "agy") listOf(PanePhone.image("1", mime), PanePhone.image("2", mime)) to "in parts" else listOf(PanePhone.image(data, mime)) to ""
    }

    private fun phone(idleMs: Long = 60_000) = PanePhone(app, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, idleMs)
    private fun pane(state: PaneState = PaneState.Working, type: String = "claude") = Pane("p1", "ann", type, "/x", state = state)
    private fun PanePhone.tap(type: String = "claude") = runBlocking { call(pane(type = type), "native_tap", JSONObject().put("id", 1)) }
    private fun said(r: JSONObject) = r.getJSONArray("content").getJSONObject(0).getString("text")
    private fun taken() = log.toList().also { log.clear() }

    @Test fun aTurnIsOneUse() {
        val p = phone()
        assertEquals("did native_tap", said(p.tap()))
        assertEquals(mapOf("p1" to PanePhone.Use("ann")), p.using.value)
        p.onPanes(listOf(pane()))
        p.tap()
        assertEquals(listOf("begin", "native_tap", "native_tap"), taken())
        p.onPanes(listOf(pane(PaneState.Done)))
        p.onPanes(listOf(pane(PaneState.Done)))
        assertTrue(p.using.value.isEmpty())
        p.tap()
        assertEquals(listOf("end", "begin", "native_tap"), taken())
        p.onPanes(emptyList())
        assertEquals(listOf("end", "forget"), taken())
    }

    @Test fun aRefusedCallIsNotDone() {
        refuse = "The user declined this action."
        val r = phone().tap()
        assertTrue(r.getBoolean("isError"))
        assertEquals("The user declined this action.", said(r))
        refuse = null
        assertTrue(phone().run { runBlocking { call(pane(), "native_read", JSONObject()) } }.getBoolean("isError")) // files are not the phone's
        assertEquals(listOf("begin"), taken())
    }

    @Test fun aStopHoldsUntilTheAgentsTurnIsOver() {
        val p = phone()
        p.tap(); log.clear()
        p.stop("p1")
        repeat(2) { assertEquals(PanePhone.STOPPED, said(p.tap())) }
        p.onPanes(listOf(pane()))
        assertEquals(PanePhone.STOPPED, said(p.tap()))
        assertEquals(listOf("stopped"), taken())
        p.onPanes(listOf(pane(PaneState.Idle)))
        assertEquals("did native_tap", said(p.tap()))
    }

    @Test fun aCallStoppedInTheMiddleSaysSo() {
        val p = phone()
        before = { p.stopAll() }
        assertEquals(PanePhone.STOPPED, said(p.tap()))
    }

    @Test fun aHeldAgentWaitsAndAStopLetsItGo() = runBlocking {
        val p = phone()
        p.tap(); log.clear()
        p.pause("p1", true)
        assertTrue(p.isPaused("p1"))
        val first = async(Dispatchers.Unconfined) { p.call(pane(), "native_swipe", JSONObject()) }
        assertEquals(emptyList<String>(), taken())
        p.pause("p1", false)
        assertEquals("did native_swipe", said(first.await()))
        p.pause("p1", true)
        val second = async(Dispatchers.Unconfined) { p.call(pane(), "native_swipe", JSONObject()) }
        p.stop("p1")
        assertEquals(PanePhone.STOPPED, said(second.await()))
        assertFalse(p.gate("p1"))
    }

    @Test fun withoutAScreenItIsToldAndNothingStarts() {
        screens = false
        val p = phone()
        assertEquals(PanePhone.NO_SCREEN, said(p.tap()))
        assertTrue(p.using.value.isEmpty())
    }

    @Test fun callsWaitForEachOtherAndHoldTheUse() = runBlocking {
        val p = phone()
        val user = CompletableDeferred<Unit>()
        before = { user.await() } // the user is asked
        val first = async(Dispatchers.Unconfined) { p.call(pane(), "native_tap", JSONObject()) }
        val second = async(Dispatchers.Unconfined) { p.call(pane(), "native_swipe", JSONObject()) }
        p.onPanes(listOf(pane(PaneState.Idle)))
        assertEquals(listOf("begin"), log)
        user.complete(Unit)
        first.await(); second.await()
        assertEquals(1, log.count { it == "native_swipe" })
    }

    @Test fun anAgentThatTurnsToOtherWorkGivesTheScreenUp() = runBlocking {
        val p = phone(idleMs = 30)
        p.tap()
        p.pause("p1", true)
        delay(100)
        assertFalse("end" in log)
        p.pause("p1", false)
        delay(150)
        assertEquals("end", log.last())
        log.clear()
        p.tap()
        assertEquals("go on", log.first()) // the same turn: what was typed before still counts
    }

    @Test fun picturesComeInTheFormTheAgentTakesAndWithHowToPlay() {
        picture = "abc"
        val p = phone()
        val r = p.tap("agy").getJSONArray("content")
        assertEquals(3, r.length())
        assertTrue(r.getJSONObject(0).getString("text").let { "in parts" in it && "native_steps" in it })
        val again = p.tap().getJSONArray("content")
        assertEquals("abc", again.getJSONObject(1).getString("data"))
        assertEquals("did native_tap", again.getJSONObject(0).getString("text"))
    }

    @Test fun theToolsAreThePhonesOwn() {
        val names = PanePhone.TOOLS.map { it.name }
        assertTrue(names.containsAll(listOf("native_open_app", "native_steps", "native_tap")))
        assertFalse(names.any { it in listOf("native_note", "bash", "native_read", "native_ask_user_question") })
        assertTrue(PanePhone.tools().toString().length < 40_000) // wei reads them as one line of at most 64 KiB
    }
}
