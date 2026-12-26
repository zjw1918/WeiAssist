package com.lanqi.weiassist.agent

import com.lanqi.weiassist.core.ToolHost
import com.lanqi.weiassist.core.UserInput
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
    private val ofPane = HashMap<String, String>()
    private val busy = HashSet<String>()
    private val stopped = HashSet<String>()
    private var paused = false
    private var screens = true
    private var picture: String? = null
    private var refuse: String? = null
    private var before: suspend () -> Unit = {}

    private val app = object : PanePhone.App {
        override fun session(pane: String) = ofPane[pane]
        override fun pane(session: String) = ofPane.entries.firstOrNull { it.value == session }?.key
        override fun create(pane: Pane) = "s-${pane.name}".also { ofPane[pane.id] = it; log += "new $it" }
        override suspend fun begin(session: String, fresh: Boolean): Boolean {
            if (!screens) return false
            log += if (fresh) "begin" else "go on"
            if (fresh) stopped -= session
            busy += session
            return true
        }
        override fun busy(session: String) = session in busy
        override fun paused(session: String) = paused
        override fun stoppedByUser(session: String) = session in stopped
        override fun event(session: String, m: JSONObject) {
            log += listOf(m.getString("type"), m.optString("tool"), m.optString("output"), m.optString("text")).filter { it.isNotEmpty() }.joinToString(" ")
            if (m.getString("type") == "idle") busy -= session
        }
        override suspend fun tell(pane: String, text: String) { log += "tell $pane: $text" }
        override suspend fun picture(type: String, data: String, mime: String) =
            if (type == "agy") listOf(PanePhone.image("1", mime), PanePhone.image("2", mime)) to "in parts" else listOf(PanePhone.image(data, mime)) to ""
    }
    private val host = ToolHost().apply {
        register("before_tool") { before(); refuse?.let { JSONObject().put("block", true).put("reason", it) } }
        register("tool") { m -> JSONObject().put("text", "did ${m.getString("name")}").apply { picture?.let { put("image", JSONObject().put("data", it).put("mimeType", "image/jpeg")) } } }
    }

    private fun phone(idleMs: Long = 60_000) = PanePhone("agent", app, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined, { "told $it" }, idleMs).also { it.bind(host) }
    private fun pane(state: PaneState = PaneState.Working, type: String = "claude") = Pane("p1", "ann", type, "/x", state = state)
    private fun PanePhone.tap(type: String = "claude") = runBlocking { call(pane(type = type), "native_tap", JSONObject().put("id", 1)) }
    private fun said(r: JSONObject) = r.getJSONArray("content").getJSONObject(0).getString("text")
    private fun taken() = log.toList().also { log.clear() }

    @Test fun aTurnIsOneRunOfOneSession() {
        val p = phone()
        assertEquals("did native_tap", said(p.tap()))
        p.onPanes(listOf(pane()))
        p.tap()
        val step = listOf("tool_start native_tap", "tool_end native_tap did native_tap")
        assertEquals(listOf("new s-ann", "begin") + step + step, taken())
        p.onPanes(listOf(pane(PaneState.Done)))
        p.onPanes(listOf(pane(PaneState.Done)))
        p.tap()
        assertEquals(listOf("idle", "begin") + step, taken())
    }

    @Test fun aRefusedCallIsNotDone() {
        refuse = "The user declined this action."
        val r = phone().tap()
        assertTrue(r.getBoolean("isError"))
        assertEquals("The user declined this action.", said(r))
        assertTrue(phone().run { runBlocking { call(pane(), "native_read", JSONObject()) } }.getBoolean("isError")) // files are not the phone's
        assertFalse(log.any { "did" in it })
    }

    @Test fun aStopHoldsUntilTheAgentsTurnIsOver() {
        val p = phone()
        p.tap()
        stopped += "s-ann"; busy -= "s-ann"; log.clear()
        repeat(2) { assertEquals(PanePhone.STOPPED, said(p.tap())) }
        p.onPanes(listOf(pane()))
        assertEquals(PanePhone.STOPPED, said(p.tap()))
        assertEquals(emptyList<String>(), taken())
        p.onPanes(listOf(pane(PaneState.Idle)))
        assertEquals("did native_tap", said(p.tap()))
    }

    @Test fun deletingItsSessionStopsItToo() {
        val p = phone()
        p.tap()
        ofPane.clear(); busy.clear(); log.clear()
        assertEquals(PanePhone.STOPPED, said(p.tap()))
        assertEquals(emptyList<String>(), taken())
    }

    @Test fun aCallStoppedInTheMiddleSaysSo() {
        val p = phone()
        before = { stopped += "s-ann"; busy -= "s-ann"; refuse = "Stopped by the user." }
        assertEquals(PanePhone.STOPPED, said(p.tap()))
    }

    @Test fun withoutAScreenItIsToldAndNothingStarts() {
        screens = false
        assertEquals(PanePhone.NO_SCREEN, said(phone().tap()))
        assertEquals(listOf("new s-ann"), taken())
    }

    @Test fun callsWaitForEachOtherAndHoldTheRun() = runBlocking {
        val p = phone()
        val user = CompletableDeferred<Unit>()
        before = { user.await() } // the user is asked
        val first = async(Dispatchers.Unconfined) { p.call(pane(), "native_tap", JSONObject()) }
        val second = async(Dispatchers.Unconfined) { p.call(pane(), "native_swipe", JSONObject()) }
        p.onPanes(listOf(pane(PaneState.Idle)))
        assertEquals(listOf("new s-ann", "begin", "tool_start native_tap"), log)
        user.complete(Unit)
        first.await(); second.await()
        assertEquals(1, log.count { it == "tool_start native_swipe" })
    }

    @Test fun anAgentThatTurnsToOtherWorkGivesTheScreenUp() = runBlocking {
        val p = phone(idleMs = 30)
        p.tap()
        paused = true
        delay(100)
        assertFalse("idle" in log)
        paused = false
        delay(150)
        assertEquals("idle", log.last())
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

    @Test fun whatTheUserWritesGoesToTheAgent() = runBlocking {
        val p = phone()
        p.tap(); log.clear()
        p.steer("s-ann", UserInput("faster"))
        p.prompt("s-ann", UserInput("play again"))
        assertEquals(listOf("tell p1: faster", "message_end faster", "tell p1: play again", "assistant_end told p1", "idle"), log)
        assertEquals(PanePhone.GONE, runCatching { p.prompt("other", UserInput("x")) }.exceptionOrNull()?.message)
    }

    @Test fun theToolsAreThePhonesOwn() {
        val names = PanePhone.TOOLS.map { it.name }
        assertTrue(names.containsAll(listOf("native_open_app", "native_steps", "native_tap")))
        assertFalse(names.any { it in listOf("native_note", "bash", "native_read", "native_ask_user_question") })
        assertTrue(PanePhone.tools().toString().length < 40_000) // wei reads them as one line of at most 64 KiB
    }
}
