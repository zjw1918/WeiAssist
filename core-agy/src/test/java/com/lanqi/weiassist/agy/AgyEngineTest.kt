package com.lanqi.weiassist.agy

import com.lanqi.weiassist.core.ModelSelection
import com.lanqi.weiassist.core.SessionConfig
import com.lanqi.weiassist.core.SessionKind
import com.lanqi.weiassist.core.ToolHost
import com.lanqi.weiassist.core.ToolSpec
import com.lanqi.weiassist.core.UserInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class AgyEngineTest {
    /** A stand-in for `agy acp`: answers the set-up requests by itself, as 1.6.1 does, and records every message. */
    private class FakeAgy(port: Int, secret: String, val signedOut: Boolean = false, val known: Set<String> = emptySet()) {
        val socket = Socket(McpServer.LOOPBACK, port)
        private val out = socket.getOutputStream().writer()
        val received = LinkedBlockingQueue<JSONObject>()
        private var sessions = 0
        var model = "neon"
        var level = "high"

        init {
            out.write("$secret\n"); out.flush()
            thread(isDaemon = true) {
                val r = socket.getInputStream().bufferedReader()
                while (true) { val m = JSONObject(runCatching { r.readLine() }.getOrNull() ?: break); received.add(m); auto(m) }
            }
        }

        fun options(): JSONArray = JSONArray("""[
            {"id":"mode","currentValue":"default","options":[{"value":"default","name":"Default"}]},
            {"id":"model","currentValue":"$model","options":[{"value":"neon","name":"Neon"},{"value":"carbon","name":"Carbon"}]},
            {"id":"thought_level","currentValue":"$level","options":[{"value":"low","name":"Low"},{"value":"high","name":"High"}]}]""")

        private fun auto(m: JSONObject) {
            val p = m.optJSONObject("params") ?: return
            when (m.optString("method")) {
                "initialize" -> answer(m, JSONObject().put("protocolVersion", 1).put("agentInfo", JSONObject().put("version", "1.6.1")))
                "session/new" ->
                    if (signedOut) send(JSONObject().put("jsonrpc", "2.0").put("id", m.get("id")).put("error", JSONObject().put("code", -32000).put("message", "Authentication required")))
                    else {
                        val id = "c${++sessions}"
                        // Before the answer, as agy may: the engine doesn't know the conversation yet.
                        update(id, """{"sessionUpdate":"available_commands_update","availableCommands":[{"name":"compact","description":"Make it smaller"}]}""")
                        answer(m, JSONObject().put("sessionId", id).put("configOptions", options()))
                    }
                "session/resume" -> if (p.getString("sessionId") in known) answer(m, JSONObject().put("configOptions", options()))
                    else send(JSONObject().put("jsonrpc", "2.0").put("id", m.get("id")).put("error", JSONObject().put("code", -32002).put("message", "not found")))
                "session/set_config_option" -> {
                    if (p.getString("configId") == "model") model = p.getString("value") else level = p.getString("value")
                    answer(m, JSONObject().put("configOptions", options()))
                }
                "session/close" -> answer(m, JSONObject())
            }
        }

        fun send(m: JSONObject) = synchronized(this) { out.write("$m\n"); out.flush() }
        fun answer(m: JSONObject, result: JSONObject) = send(JSONObject().put("jsonrpc", "2.0").put("id", m.get("id")).put("result", result))
        fun update(session: String, update: String) = send(JSONObject().put("jsonrpc", "2.0").put("method", "session/update")
            .put("params", JSONObject().put("sessionId", session).put("update", JSONObject(update))))
        fun ask(id: String, method: String, params: String) = send(JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", JSONObject(params)))

        /** The next message called [method] (or the answer to [ask] [id]). */
        fun next(method: String? = null, id: String? = null): JSONObject {
            while (true) {
                val m = checkNotNull(received.poll(5, TimeUnit.SECONDS)) { "no $method$id received" }
                if (method != null && m.optString("method") == method || id != null && m.optString("method").isEmpty() && m.opt("id") == id) return m
            }
        }
        fun end(prompt: JSONObject, reason: String = "end_turn") = answer(prompt, JSONObject().put("stopReason", reason))
    }

    private lateinit var agy: FakeAgy
    private var choice = AgyChoice()
    private val signedIn = mutableListOf<Boolean>()
    private var make: (Int, String) -> FakeAgy = { port, secret -> FakeAgy(port, secret) }
    private var launches = 0
    private var launchedOn: Thread? = null
    private var appCallMs = 5_000L
    private var picture: (String) -> AgyPicture.Parts? = { null }
    private val events = LinkedBlockingQueue<JSONObject>()
    private var collecting: Job? = null
    private val host = ToolHost()
    private val engine by lazy {
        AgyEngine(
            launch = { port, secret -> launches++; launchedOn = Thread.currentThread(); agy = make(port, secret); null }, workspace = { "/home/sessions/$it" },
            choice = { choice }, onSignedIn = { signedIn += it }, connectTimeoutMs = 5_000, appCallMs = appCallMs, picture = { picture(it) },
        ).also { e ->
            e.bind(host)
            collecting = CoroutineScope(Dispatchers.Unconfined).launch { e.events.collect { events.add(it) } }
        }
    }

    @After fun tearDown() { collecting?.cancel(); engine.destroy() }

    private val tap = ToolSpec("native_tap", "Tap", "Tap the element.", """{"type":"object","properties":{"id":{"type":"integer"}}}""")
    private val bash = ToolSpec("bash", "Bash", "Run.", """{"type":"object"}""")
    private fun config(history: JSONArray? = null, tools: List<ToolSpec> = listOf(tap, bash)) =
        SessionConfig(ModelSelection("openai", "gpt", "low"), SessionKind.Phone, tools, history = history)

    private fun event(type: String): JSONObject {
        while (true) { val m = checkNotNull(events.poll(5, TimeUnit.SECONDS)) { "no $type" }; if (m.getString("type") == type) return m }
    }
    private fun noEvent(type: String) { Thread.sleep(150); assertFalse("unexpected $type", events.any { it.getString("type") == type }) }

    /** Set session s1 up and give it a task: the prompt agy got. */
    private fun running(): JSONObject = runBlocking {
        engine.configure("s1", config())
        engine.prompt("s1", UserInput("go"))
        agy.next("session/prompt")
    }

    /** What agy's MCP client does: POST [body] to the server entry in session/new. */
    private fun mcp(server: JSONObject, body: JSONObject, token: String? = null): Pair<Int, JSONObject?> {
        val c = URI(server.getString("url")).toURL().openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.readTimeout = 10_000
        c.setRequestProperty("Authorization", token ?: server.getJSONArray("headers").getJSONObject(0).getString("value"))
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        val text = if (c.responseCode == 200) c.inputStream.use { it.readBytes().decodeToString() } else null
        return c.responseCode to text?.let(::JSONObject)
    }
    private fun call(id: Int, tool: String, args: JSONObject = JSONObject()) = JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", "tools/call")
        .put("params", JSONObject().put("name", tool).put("arguments", args))
    private fun text(r: JSONObject?) = r!!.getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text")

    @Test fun `opens a conversation in the session's folder, with the app's tools agy has none of its own for`() = runBlocking {
        engine.configure("s1", config())
        val p = agy.next("session/new").getJSONObject("params")
        assertEquals("/home/sessions/s1", p.getString("cwd"))
        assertTrue(p.getJSONObject("_meta").getJSONObject("antigravity").getJSONObject("systemPrompt").has("append"))
        val server = p.getJSONArray("mcpServers").getJSONObject(0)
        val list = mcp(server, JSONObject("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")).second!!.getJSONObject("result").getJSONArray("tools")
        assertEquals(listOf("native_tap", "native_wait_result"), (0 until list.length()).map { list.getJSONObject(it).getString("name") })
        assertTrue(list.getJSONObject(0).getJSONObject("_meta").getBoolean("antigravity/alwaysLoad"))
        assertEquals("c1", event("transcript").getJSONArray("messages").getJSONObject(0).getString("agy"))
        // The commands agy listed before the engine knew the conversation.
        assertEquals("compact", event("configured").getJSONArray("commands").getJSONObject(0).getString("name"))
        assertEquals(listOf(true), signedIn)
    }

    @Test fun `the tools need the session's own token`() = runBlocking {
        engine.configure("s1", config())
        val a = agy.next("session/new").getJSONObject("params").getJSONArray("mcpServers").getJSONObject(0)
        engine.configure("s2", config())
        val b = agy.next("session/new").getJSONObject("params").getJSONArray("mcpServers").getJSONObject(0)
        assertEquals(403, mcp(a, call(1, "native_tap"), "Bearer guess").first)
        assertEquals(403, mcp(a, call(1, "native_tap"), b.getJSONArray("headers").getJSONObject(0).getString("value")).first)
    }

    @Test fun `signed out is said as that`() = runBlocking {
        make = { port, secret -> FakeAgy(port, secret, signedOut = true) }
        assertTrue(runCatching { engine.configure("s1", config()) }.exceptionOrNull() is AgySignedOutException)
        assertEquals(listOf(false), signedIn)
    }

    @Test fun `a saved conversation is resumed, and one agy lost starts anew`() = runBlocking {
        make = { port, secret -> FakeAgy(port, secret, known = setOf("old")) }
        engine.configure("s1", config(JSONArray("""[{"agy":"old"}]""")))
        assertEquals("old", agy.next("session/resume").getJSONObject("params").getString("sessionId"))
        assertEquals("old", event("transcript").getJSONArray("messages").getJSONObject(0).getString("agy"))
        engine.configure("s2", config(JSONArray("""[{"agy":"gone"}]""")))
        agy.next("session/new")
        assertEquals("c1", event("transcript").getJSONArray("messages").getJSONObject(0).getString("agy"))
    }

    @Test fun `the user's model is set, also when picked after the set-up`() = runBlocking {
        engine.configure("s1", config())
        choice = AgyChoice("carbon", "low")
        engine.prompt("s1", UserInput("go"))
        assertEquals("carbon", agy.next("session/set_config_option").getJSONObject("params").getString("value"))
        assertEquals("low", agy.next("session/set_config_option").getJSONObject("params").getString("value"))
        agy.next("session/prompt")
        Unit
    }

    @Test fun `a turn's text, command and tokens come out as the app's events`() {
        val prompt = running()
        agy.update("c1", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Let me look."},"messageId":"step-1"}""")
        agy.update("c1", """{"sessionUpdate":"usage_update","used":110,"size":1000,"_meta":{"antigravity":{"turnUsage":{"inputTokens":100,"outputTokens":10,"totalTokens":110}}}}""")
        agy.update("c1", """{"sessionUpdate":"tool_call","toolCallId":"t1","name":"run_command","status":"pending","rawInput":{"CommandLine":"false","toolSummary":"x"}}""")
        agy.update("c1", """{"sessionUpdate":"tool_call_update","toolCallId":"t1","name":"run_command","status":"failed","rawOutput":{"exit_code":2},
            "content":[{"type":"content","content":{"type":"text","text":"Command exited with code 2.\n\nCommand output:\noops\n"}}]}""")
        agy.update("c1", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"It failed."},"messageId":"step-2"}""")
        agy.update("c1", """{"sessionUpdate":"usage_update","used":250,"size":1000,"_meta":{"antigravity":{"turnUsage":{"inputTokens":230,"outputTokens":20,"totalTokens":250}}}}""")
        agy.end(prompt)
        event("assistant_end").let { assertEquals("Let me look.", it.getString("text")); assertEquals(100, it.getJSONObject("usage").getInt("input")) }
        event("tool_start").let { assertEquals("bash", it.getString("tool")); assertEquals("false", it.getJSONObject("args").getString("command")) }
        event("tool_end").let { assertTrue(it.getBoolean("isError")); assertEquals("oops\n[exit code: 2]", it.getString("output")) }
        // Only what the second model call added.
        event("assistant_end").let { assertEquals("It failed.", it.getString("text")); assertEquals(130, it.getJSONObject("usage").getInt("input")) }
        event("idle")
    }

    @Test fun `every message of the user begins a run, a second one too`() = runBlocking {
        for (i in 1..2) {
            val prompt = if (i == 1) running() else { engine.prompt("s1", UserInput("again")); agy.next("session/prompt") }
            event("agent_start")
            agy.end(prompt)
            event("idle")
        }
    }

    @Test fun `a message into a running turn - agy answers the first prompt at once, and the session stays busy`() = runBlocking {
        val first = running()
        engine.steer("s1", UserInput("shorter"))
        val second = agy.next("session/prompt")
        agy.end(first)
        assertEquals("shorter", event("message_end").getString("text"))
        noEvent("idle")
        agy.end(second)
        event("idle")
        engine.steer("s1", UserInput("too late"))
        assertEquals("too late", event("steer_late").getString("text"))
    }

    @Test fun `Stop cancels, and the cancelled turn's end doesn't end the next one`() = runBlocking {
        val first = running()
        engine.abort("s1")
        agy.next("session/cancel")
        engine.prompt("s1", UserInput("again"))
        val second = agy.next("session/prompt")
        agy.end(first, "cancelled")
        noEvent("idle")
        agy.end(second)
        event("idle")
        Unit
    }

    @Test fun `an app tool runs only after before_tool, with its image`() {
        val asked = mutableListOf<String>()
        host.register("before_tool") { m -> asked += "before ${m.getString("tool")} ${m.getString("call")}"; null }
        host.register("tool") { m -> asked += "tool ${m.getString("name")} ${m.getString("call")}"; JSONObject("""{"text":"tapped","image":{"data":"AA==","mimeType":"image/jpeg"}}""") }
        runBlocking { engine.configure("s1", config()) }
        val server = agy.next("session/new").getJSONObject("params").getJSONArray("mcpServers").getJSONObject(0)
        val (_, r) = mcp(server, call(7, "native_tap", JSONObject().put("id", 3)))
        assertEquals("tapped", text(r))
        assertEquals("image/jpeg", r!!.getJSONObject("result").getJSONArray("content").getJSONObject(1).getString("mimeType"))
        assertEquals(listOf("before native_tap mcp-1", "tool native_tap mcp-1"), asked)
    }

    @Test fun `a big picture goes to agy in parts, which its model sees at once`() {
        picture = { AgyPicture.Parts(listOf("P1==", "P2=="), "image/webp", AgyPicture.note(1600, 720)).takeIf { _ -> it == "BIG=" } }
        host.register("before_tool") { null }
        host.register("tool") { JSONObject("""{"text":"tapped","image":{"data":"BIG=","mimeType":"image/jpeg"}}""") }
        runBlocking { engine.configure("s1", config()) }
        val server = agy.next("session/new").getJSONObject("params").getJSONArray("mcpServers").getJSONObject(0)
        val content = mcp(server, call(7, "native_tap", JSONObject().put("id", 3))).second!!.getJSONObject("result").getJSONArray("content")
        assertEquals(3, content.length())
        assertTrue(content.getJSONObject(0).getString("text").startsWith("tapped\n(The picture comes in 4 parts: 2 columns, 2 rows; left to right, then down. Each part shows 800x360 px of the 1600x720."))
        assertEquals(listOf("P1==", "P2=="), (1..2).map { content.getJSONObject(it).getString("data") })
        assertEquals("image/webp", content.getJSONObject(2).getString("mimeType"))
    }

    @Test fun `a blocked app tool doesn't run, and ends the turn`() {
        host.register("before_tool") { JSONObject("""{"block":true,"reason":"The user declined.","terminate":true}""") }
        host.register("tool") { error("must not run") }
        runBlocking { engine.configure("s1", config()); engine.prompt("s1", UserInput("go")) }
        val server = agy.next("session/new").getJSONObject("params").getJSONArray("mcpServers").getJSONObject(0)
        val (_, r) = mcp(server, call(1, "native_tap"))
        assertEquals("The user declined.", text(r))
        assertTrue(r!!.getJSONObject("result").getBoolean("isError"))
        agy.next("session/cancel")
    }

    @Test fun `a call longer than agy allows is waited for, as one step`() {
        appCallMs = 300
        val go = kotlinx.coroutines.CompletableDeferred<Unit>()
        var runs = 0
        host.register("before_tool") { null }
        host.register("tool") { runs++; go.await(); JSONObject().put("text", "tapped") }
        runBlocking { engine.configure("s1", config()); engine.prompt("s1", UserInput("go")) }
        val server = agy.next("session/new").getJSONObject("params").getJSONArray("mcpServers").getJSONObject(0)
        fun step(id: String, tool: String, output: String?) = agy.update("c1", JSONObject().put("sessionUpdate", if (output == null) "tool_call" else "tool_call_update")
            .put("toolCallId", id).put("name", "mcp_weiassist_5ea73620_$tool").put("status", if (output == null) "pending" else "completed").put("rawInput", JSONObject())
            .put("content", JSONArray().put(JSONObject().put("type", "content").put("content", JSONObject().put("type", "text").put("text", output.orEmpty())))).toString())
        step("t1", "native_tap", null)
        val early = text(mcp(server, call(1, "native_tap")).second)
        assertTrue(early, AgyTools.isStillRunning(early))
        step("t1", "native_tap", early)
        step("t2", "native_wait_result", null)
        go.complete(Unit)
        assertEquals("tapped", text(mcp(server, call(2, "native_wait_result", JSONObject().put("id", "mcp-1"))).second))
        step("t2", "native_wait_result", "tapped")
        assertEquals(1, runs)
        assertEquals("native_tap", event("tool_start").getString("tool"))
        event("tool_end").let { assertEquals("native_tap", it.getString("tool")); assertEquals("tapped", it.getString("output")) }
        assertFalse(events.any { it.getString("type") == "tool_start" })
        assertEquals("No call mcp-1 is running.", text(mcp(server, call(3, "native_wait_result", JSONObject().put("id", "mcp-1"))).second))
    }

    private val permission = """{"sessionId":"c1","toolCall":{"toolCallId":"t1","name":"run_command","title":"Run rm x","rawInput":{"CommandLine":"rm x"}},
        "options":[{"optionId":"a","name":"Allow","kind":"allow_once"},{"optionId":"w","name":"Always allow","kind":"allow_always"},{"optionId":"r","name":"Deny","kind":"reject_once"}]}"""
    private fun chosen(id: String) = agy.next(id = id).getJSONObject("result").getJSONObject("outcome")

    @Test fun `agy's own commands ask the user, and anything but a yes is a no`() {
        running()
        var selected = JSONArray().put("Allow")
        var question = JSONObject()
        var stopped = false
        host.register("before_tool") { null }
        host.register("ask_user") { m -> if (stopped) return@register JSONObject().put("reason", "stopped"); question = m.getJSONArray("questions").getJSONObject(0); JSONObject().put("answers", JSONArray().put(JSONObject().put("id", "permission").put("selected", selected).put("custom", "hm"))) }
        agy.ask("p1", "session/request_permission", permission)
        assertEquals("a", chosen("p1").getString("optionId"))
        assertTrue("rm x" in question.getString("detail"))
        assertEquals("Allow", question.getJSONObject("intent").getString("approve"))
        selected = JSONArray()
        agy.ask("p2", "session/request_permission", permission)
        assertEquals("r", chosen("p2").getString("optionId"))
        // Withdrawn (Stop): cancelled.
        stopped = true
        agy.ask("p3", "session/request_permission", permission)
        assertEquals("cancelled", chosen("p3").getString("outcome"))
    }

    @Test fun `the app's checks come before the user's, and its own tools aren't asked about twice`() {
        running()
        host.register("ask_user") { error("must not ask") }
        host.register("before_tool") { JSONObject("""{"block":true,"reason":"no","terminate":false}""") }
        agy.ask("p1", "session/request_permission", permission)
        assertEquals("r", chosen("p1").getString("optionId"))
        agy.ask("p2", "session/request_permission", permission.replace("run_command", "mcp_weiassist_native_tap"))
        assertEquals("a", chosen("p2").getString("optionId"))
    }

    @Test fun `a question form becomes the app's question, and its answers the form's values`() {
        running()
        var asked = JSONArray()
        host.register("ask_user") { m -> asked = m.getJSONArray("questions"); JSONObject("""{"answers":[{"id":"q1","selected":[],"custom":"Cocoa"},{"id":"q2","selected":["Apple","Plum"]}]}""") }
        agy.ask("e1", "elicitation/create", """{"sessionId":"c1","mode":"form","message":"The agent has 2 questions.","requestedSchema":{"type":"object","properties":{
            "q1":{"type":"string","title":"Tea or Coffee?","oneOf":[{"const":"1","title":"Tea"},{"const":"2","title":"Coffee"}]},"q1_other":{"type":"string","title":"Other"},
            "q2":{"type":"array","title":"Which fruits?","items":{"anyOf":[{"const":"1","title":"Apple"},{"const":"2","title":"Pear"},{"const":"3","title":"Plum"}]}},"q2_other":{"type":"string"}}}}""")
        val r = agy.next(id = "e1").getJSONObject("result")
        assertEquals(2, asked.length())
        assertTrue(asked.getJSONObject(1).getBoolean("multiSelect"))
        assertEquals("accept", r.getString("action"))
        val c = r.getJSONObject("content")
        assertFalse(c.has("q1"))
        assertEquals("Cocoa", c.getString("q1_other"))
        assertEquals("""["1","3"]""", c.getJSONArray("q2").toString())
    }

    @Test fun `a size without a model call is a compaction only when it shrank`() {
        running()
        agy.update("c1", """{"sessionUpdate":"usage_update","used":900,"size":1000}""")
        var c = event("configured")
        while (!c.has("contextTokens")) c = event("configured")
        assertEquals(900, c.getInt("contextTokens"))
        noEvent("compacted")
        agy.update("c1", """{"sessionUpdate":"usage_update","used":100,"size":1000}""")
        assertEquals(100, event("compacted").getInt("contextTokens"))
    }

    @Test fun `a command agy has is a turn, and one it doesn't have is unknown`() = runBlocking {
        engine.configure("s1", config())
        engine.command("s1", "/nope x")
        assertEquals("unknown", event("command_result").getString("kind"))
        engine.command("s1", "/compact")
        assertEquals("success", event("command_result").getString("kind"))
        event("agent_start")
        assertEquals("/compact", agy.next("session/prompt").getJSONObject("params").getJSONArray("prompt").getJSONObject(0).getString("text"))
    }

    @Test fun `losing agy is a runtime restart, and the next use starts it again`() = runBlocking {
        running()
        agy.socket.close()
        event("runtime_restarted")
        noEvent("error")
        engine.configure("s1", config(JSONArray("""[{"agy":"c1"}]""")))
        assertEquals("c1", agy.next("session/resume").getJSONObject("params").getString("sessionId"))
        assertEquals(2, launches)
    }

    @Test fun `a connection without the secret is refused, and abort and dispose start nothing`() = runBlocking {
        engine.abort("s1"); engine.dispose("s1")
        assertEquals(0, launches)
        make = { port, secret ->
            val intruder = Socket(McpServer.LOOPBACK, port)
            intruder.getOutputStream().apply { write("guess\n".toByteArray()); flush() }
            assertEquals(-1, intruder.getInputStream().read())
            FakeAgy(port, secret)
        }
        assertEquals("1.6.1", engine.start().getJSONObject("agentInfo").getString("version"))
    }

    @Test fun `nothing talks to agy on the caller's thread (the app's main one, where Android forbids it)`() {
        val caller = Thread.currentThread()
        runBlocking { engine.start() }
        assertFalse(launchedOn === caller)
    }

    @Test fun `several sessions start one agy`() = runBlocking {
        (1..4).map { i -> async(Dispatchers.IO) { engine.configure("s$i", config()) } }.forEach { it.await() }
        assertEquals(1, launches)
        assertNull(events.firstOrNull { it.getString("type") == "error" })
    }

    @Test fun `a permission's detail can't break out of its code block`() {
        val d = AgyTools.detail("run_command", JSONObject().put("CommandLine", "echo ```\nrm -rf x"), null)
        assertTrue(d.startsWith("````\n") && d.endsWith("\n````"))
    }
}
