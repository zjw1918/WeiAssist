package com.lanqi.weiassist.workspace

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class WeiTest {
    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val address = WeiAddress(server.localPort, "secret")

    @After fun close() { scope.cancel(); server.close() }

    private class Peer(val s: Socket) {
        val input = DataInputStream(s.getInputStream())
        val request = JSONObject(buildString { while (true) { val c = input.read(); if (c < 0 || c == '\n'.code) break; append(c.toChar()) } })
        fun line(t: String) = s.getOutputStream().write((t + "\n").toByteArray())
        fun frame(kind: Int, d: ByteArray) = s.getOutputStream().write(PaneConnection.frame(kind, d))
        fun next(): Pair<Int, ByteArray> { val k = input.readByte().toInt(); return k to ByteArray(input.readInt()).also(input::readFully) }
    }

    private fun accept(): Peer { server.soTimeout = 5000; return Peer(server.accept().also { it.soTimeout = 5000 }) }

    private class Seen {
        val q = LinkedBlockingQueue<String>()
        fun next(): String = q.poll(5, TimeUnit.SECONDS) ?: "nothing"
    }

    @Test fun readsPanesAndWhatTheyNeed() {
        val panes = Snapshot.parse(JSONObject("""{"panes":[
            {"id":"p1","name":"a","type":"agy","dir":"/x","state":"blocked","kind":"permission","msg":"rm","seen":true},
            {"id":"p2","state":"done","seen":false},{"id":"p3","state":"done","seen":true},
            {"id":"p4","exited":true,"code":3,"seen":true},{"id":"p5","state":"flying"},{"id":"p6","state":"working"}]}""")).panes
        assertEquals(
            listOf(Pane.Need.You, Pane.Need.Done, Pane.Need.Nothing, Pane.Need.Failed, Pane.Need.Nothing, Pane.Need.Working),
            panes.map { it.need },
        )
        assertEquals(PaneState.Unknown, panes[4].state)
        assertEquals("permission", panes[0].kind)
    }

    @Test fun readsWorkspacesTabsMessagesAndAgents() {
        val now = Snapshot.parse(JSONObject("""{"workspaces":[{"id":"w1","name":"Game","dir":"/g"}],"agents":{"claude":true,"pi":false},
            "panes":[{"id":"a","workspace":"w1","tab":"t1","type":"claude"},{"id":"b","workspace":"w1","tab":"t2","type":"shell"},
                {"id":"c","workspace":"w1","tab":"t1","parent":"a","queued":2,"typing":true},{"id":"d","workspace":"w2","tab":"t1","stopped":true,"state":"blocked"}],
            "messages":[{"id":1,"kind":"ask","from":"a","to":"c","state":"answered","answer":"yes"},{"id":2,"kind":"send","to":"a","state":"queued"}]}"""))
        assertEquals(listOf(listOf("a", "c"), listOf("b")), now.tabs("w1").map { t -> t.map { it.id } })
        assertEquals(listOf(true, false), now.panes.take(2).map { it.isAgent })
        assertEquals(Pane.Need.Nothing, now.pane("d")!!.need)
        assertEquals(1, now.lastMessage("c")!!.id)
        assertEquals(Message.State.Answered, now.messages[0].state)
        assertEquals(mapOf("claude" to true, "pi" to false), now.agents)
        assertEquals(Snapshot(), Snapshot.parse(JSONObject("{}"))) // all is empty at first
    }

    @Test fun knowsWhichFoldersCanBeDeleted() {
        val all = Snapshot.parse(JSONObject("""{"workspaces":[{"id":"a","dir":"/h/a"},{"id":"b","keeps":"shared"},{"id":"c","keeps":"place"},
            {"id":"d","keeps":"gone"},{"id":"e","keeps":"a later reason"}]}""")).workspaces
        assertEquals(
            listOf(Workspace.Files.Deletable, Workspace.Files.Shared, Workspace.Files.Elsewhere, Workspace.Files.Gone, Workspace.Files.Elsewhere),
            all.map { it.files },
        )
    }

    @Test fun anAsleepAgentKeepsItsNews() {
        val (a, b) = Snapshot.parse(JSONObject("""{"panes":[{"id":"a","type":"pi","state":"done","seen":false,"asleep":true},
            {"id":"b","type":"pi","seen":true,"waking":true,"keepAwake":true}]}""")).panes
        assertEquals(true, a.asleep)
        assertEquals(Pane.Need.Done, a.need) // finished, and the user hasn't seen it
        assertEquals(listOf(false, true, true), listOf(b.asleep, b.waking, b.keepAwake))
        assertEquals(Pane.Need.Nothing, b.need)
    }

    @Test fun newsIsToldOnceAndTakenBack() {
        val news = PaneNews()
        fun pane(s: PaneState, since: Long, seen: Boolean = false) = listOf(Pane("p", "p", "claude", "/", state = s, since = since, seen = seen))
        fun kinds(l: List<Pane>) = news.next(l).map { it::class.simpleName }
        assertEquals(emptyList<String>(), kinds(pane(PaneState.Blocked, 1))) // already so when the app came
        assertEquals(listOf("Over"), kinds(pane(PaneState.Working, 2)))
        assertEquals(listOf("Told"), kinds(pane(PaneState.Blocked, 3)))
        assertEquals(emptyList<String>(), kinds(pane(PaneState.Blocked, 3)))
        assertEquals(listOf("Told"), kinds(pane(PaneState.Done, 4)))
        assertEquals(listOf("Over"), kinds(pane(PaneState.Done, 4, seen = true)))
        assertEquals(listOf("Told"), kinds(pane(PaneState.Blocked, 5)))
        assertEquals(listOf("Over"), kinds(emptyList()))
    }

    @Test fun aRequestCarriesTheTokenAndARefusalIsSaid() = runBlocking {
        val seen = Seen()
        kotlin.concurrent.thread { accept().run { seen.q.add(request.toString()); line("""{"error":"there is no such pane"}"""); s.close() } }
        try {
            Wei.call(address, JSONObject().put("op", "close").put("pane", "p1"))
            fail()
        } catch (e: WeiException) {
            assertEquals("there is no such pane", e.message)
        }
        assertEquals("secret", JSONObject(seen.next()).getString("token"))
    }

    @Test fun typesResizesAndComesBackAfterALostConnection() = runBlocking {
        val seen = Seen()
        val c = PaneConnection(scope, "p1", { address }) { seen.q.add(String(it)) }
        c.resize(40, 20)
        val one = accept()
        assertEquals("attach p1 40 20", one.request.run { "${getString("op")} ${getString("pane")} ${getInt("cols")} ${getInt("rows")}" })
        one.line("""{"pane":"p1"}""")
        assertEquals("\u001bc", seen.next())
        one.frame(PaneConnection.DATA, "hé".toByteArray())
        assertEquals("hé", seen.next())
        withTimeout(5000) { c.status.first { it == PaneConnection.Status.Connected } }
        c.write("ls\r".toByteArray())
        assertEquals("ls\r", one.next().let { (k, d) -> assertEquals(PaneConnection.DATA, k); String(d) })
        c.resize(300, 5)
        one.next().let { (k, d) -> assertEquals(PaneConnection.RESIZE, k); assertEquals(listOf(1, 44, 0, 5), d.map { it.toInt() and 255 }) }
        one.s.close()
        withTimeout(5000) { c.status.first { it == PaneConnection.Status.Connecting } }
        c.write("lost".toByteArray())
        val two = accept()
        assertEquals(300, two.request.getInt("cols"))
        two.line("{}")
        assertEquals("\u001bc", seen.next())
        withTimeout(5000) { c.status.first { it == PaneConnection.Status.Connected } }
        c.write("new".toByteArray())
        assertEquals("new", String(two.next().second)) // and not what was typed at the dead one
        two.frame(PaneConnection.END, ByteArray(0))
        withTimeout(5000) { c.status.first { it == PaneConnection.Status.Gone } }
        Unit
    }

    @Test fun aPaneThatIsGoneIsNotTriedAgain() = runBlocking {
        val c = PaneConnection(scope, "p1", { address }) {}
        c.resize(40, 20)
        accept().run { line("""{"error":"there is no such pane"}"""); s.close() }
        withTimeout(5000) { c.status.first { it == PaneConnection.Status.Gone } }
        Unit
    }

    @Test fun leavingEndsTheConnection() = runBlocking {
        val seen = Seen()
        val mine = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        PaneConnection(mine, "p1", { address }) { seen.q.add(String(it)) }.resize(40, 20)
        val one = accept()
        one.line("{}")
        seen.next()
        mine.cancel()
        assertEquals(-1, one.input.read())
    }

    @Test fun outOfSightThereIsNoConnection() = runBlocking {
        val c = PaneConnection(scope, "p1", { address }) { }
        c.resize(40, 20)
        val one = accept(); one.line("""{"pane":"p1"}""")
        withTimeout(5000) { c.status.first { it == PaneConnection.Status.Connected } }
        c.show(false)
        assertEquals(-1, one.input.read())
        server.soTimeout = 700
        assertTrue("it connected again", runCatching { server.accept() }.isFailure)
        c.show(true)
        accept().line("""{"pane":"p1"}""")
        withTimeout(5000) { c.status.first { it == PaneConnection.Status.Connected } }
        Unit
    }

    @Test fun theListFollowsChangesUntilTheConnectionEnds() = runBlocking {
        val seen = Seen()
        kotlin.concurrent.thread {
            accept().run { line("""{"panes":[]}"""); line("""{"panes":[{"id":"p1"}]}"""); Thread.sleep(200); s.close() }
        }
        val error = runCatching { withTimeout(5000) { Wei.watch(address).collect { seen.q.add("${it.panes.size}") } } }.exceptionOrNull()
        assertTrue("$error", error is java.io.IOException)
        assertEquals(listOf("0", "1"), listOf(seen.next(), seen.next()))
    }

    @Test fun doesWhatAgentsAskOfThePhone() = runBlocking {
        val seen = Seen()
        val lines = LinkedBlockingQueue<String>()
        kotlin.concurrent.thread {
            accept().run {
                seen.q.add("${request.getString("op")} ${request.getJSONArray("tools").length()} ${request.getString("token")}")
                line("""{"panes":null}""")
                line("""{"id":1,"pane":"p1","name":"slow","args":{}}""")
                line("""{"id":2,"pane":"p2","name":"tap","args":{"id":7}}""")
                val r = s.getInputStream().bufferedReader()
                lines.add(r.readLine())
                line("""{"id":1,"cancel":true}""")
                line("""{"id":3,"pane":"p1","name":"tap"}""")
                lines.add(r.readLine())
                s.close()
            }
        }
        val error = runCatching {
            withTimeout(5000) {
                Wei.servePhone(address, org.json.JSONArray("""[{"name":"tap"}]""")) { pane, name, args ->
                    if (name == "slow") try { kotlinx.coroutines.awaitCancellation() } finally { seen.q.add("given up") }
                    JSONObject().put("said", "$pane ${args.optInt("id")}")
                }
            }
        }.exceptionOrNull()
        assertTrue("$error", error is java.io.IOException)
        assertEquals(listOf("phone-serve 1 secret", "given up"), listOf(seen.next(), seen.next()))
        val answers = lines.map { JSONObject(it) }
        assertEquals(listOf(2 to "p2 7", 3 to "p1 0"), answers.map { it.getInt("id") to it.getJSONObject("result").getString("said") })
    }
}
