package com.lanqi.weiassist.agy

import com.lanqi.weiassist.core.ToolSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The app's tools for agy, as an MCP server (Streamable HTTP, answers as plain JSON) on 127.0.0.1: one endpoint per
 * session, `/mcp/<session>`, each with a token of its own that only that session's agy conversation is given. A request
 * without it is refused, so nothing else on the phone can call the tools, and one session can't call as another.
 */
internal class McpServer(
    private val scope: CoroutineScope,
    /** Run [name] for [session]: MCP's tools/call result. [call] is this call's own id. */
    private val call: suspend (session: String, call: String, name: String, args: JSONObject) -> JSONObject,
    /** agy gave up on call [call] (its turn was stopped). */
    private val cancelled: suspend (session: String, call: String) -> Unit,
    private val log: (String) -> Unit = {},
) {
    private class Endpoint(val token: String, @Volatile var tools: List<ToolSpec>)

    private val endpoints = ConcurrentHashMap<String, Endpoint>()
    @Volatile private var server: ServerSocket? = null
    private val calls = AtomicInteger()
    /** Calls being answered: "<session>/<agy's request id>" to the call's own id. */
    private val open = ConcurrentHashMap<String, String>()

    /** Serve [tools] to [session]. Returns the server entry for agy's session/new (its URL and token). */
    fun offer(session: String, tools: List<ToolSpec>): JSONObject {
        val e = endpoints.getOrPut(session) { Endpoint(randomToken(), tools) }.also { it.tools = tools }
        return JSONObject().put("type", "http").put("name", AgyTools.SERVER).put("url", "http://127.0.0.1:${start()}/mcp/$session")
            .put("headers", JSONArray().put(JSONObject().put("name", "Authorization").put("value", "Bearer ${e.token}")))
    }

    fun withdraw(session: String) { endpoints.remove(session) }

    @Synchronized private fun start(): Int {
        val srv = server ?: ServerSocket(0, 16, LOOPBACK).also { s ->
            server = s
            thread(isDaemon = true, name = "agy-mcp") {
                while (!s.isClosed) {
                    val socket = runCatching { s.accept() }.getOrNull() ?: break
                    thread(isDaemon = true, name = "agy-mcp-request") { serve(socket) }
                }
            }
        }
        return srv.localPort
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
        endpoints.clear()
    }

    private class Request(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 30_000
            val r = readRequest(BufferedInputStream(socket.getInputStream())) ?: return socket.close()
            socket.soTimeout = 0
            val session = r.path.substringBefore('?').removePrefix("/mcp/")
            val e = endpoints[session]
            val given = r.headers["authorization"].orEmpty().removePrefix("Bearer ")
            if (e == null || !MessageDigest.isEqual(given.toByteArray(), e.token.toByteArray())) return respond(socket, 403, null)
            // No stream of the server's own (GET) and no MCP session to end (DELETE): the spec's answer is 405.
            if (r.method != "POST") return respond(socket, 405, null)
            val m = JSONObject(String(r.body, Charsets.UTF_8))
            // Answered in a coroutine: a tool may wait minutes for the user.
            scope.launch {
                val answer = runCatching { handle(session, e, m) }.getOrElse { err ->
                    log("mcp: ${err.javaClass.simpleName}: ${err.message}")
                    error(m.opt("id"), -32603, err.message ?: "failed")
                }
                runCatching { respond(socket, if (answer == null) 202 else 200, answer) }.onFailure { log("mcp: answer not delivered: ${it.message}") }
            }
        } catch (e: Exception) {
            log("mcp: ${e.javaClass.simpleName}: ${e.message}")
            runCatching { respond(socket, 400, null) }
        }
    }

    /** One JSON-RPC message; null for a notification (nothing to answer). */
    private suspend fun handle(session: String, e: Endpoint, m: JSONObject): JSONObject? {
        val id = m.opt("id")?.takeIf { it != JSONObject.NULL }
        val params = m.optJSONObject("params") ?: JSONObject()
        if (id == null) {
            if (m.optString("method") == "notifications/cancelled") params.opt("requestId")?.let { open["$session/$it"] }?.let { cancelled(session, it) }
            return null
        }
        return when (m.optString("method")) {
            "initialize" -> result(id, JSONObject().put("protocolVersion", params.optString("protocolVersion", "2025-06-18"))
                .put("capabilities", JSONObject().put("tools", JSONObject())).put("serverInfo", JSONObject().put("name", AgyTools.SERVER).put("version", "1")))
            "ping" -> result(id, JSONObject())
            "tools/list" -> result(id, JSONObject().put("tools", JSONArray(e.tools.map { t ->
                JSONObject().put("name", t.name).put("title", t.label).put("description", t.description).put("inputSchema", JSONObject(t.parameters))
                    // In the model's own tool list at once, not behind agy's lazy call_mcp_tool.
                    .put("_meta", JSONObject().put("antigravity/alwaysLoad", true))
            })))
            "tools/call" -> {
                val name = params.optString("name")
                if (e.tools.none { it.name == name }) error(id, -32602, "no tool $name")
                else {
                    // An id of our own: agy's count starts over with each of its connections.
                    val own = "mcp-${calls.incrementAndGet()}"
                    open["$session/$id"] = own
                    try {
                        result(id, call(session, own, name, params.optJSONObject("arguments") ?: JSONObject()))
                    } finally {
                        open.remove("$session/$id", own)
                    }
                }
            }
            else -> error(id, -32601, "no method ${m.optString("method")}")
        }
    }

    private fun result(id: Any, r: JSONObject) = JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", r)
    private fun error(id: Any?, code: Int, message: String) =
        JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL).put("error", JSONObject().put("code", code).put("message", message))

    private fun respond(socket: Socket, code: Int, json: JSONObject?) = socket.use {
        val body = json?.toString()?.toByteArray() ?: ByteArray(0)
        val out: OutputStream = it.getOutputStream()
        val type = if (json != null) "Content-Type: application/json\r\n" else ""
        out.write("HTTP/1.1 $code ${REASONS[code]}\r\n${type}Content-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun readRequest(input: InputStream): Request? {
        val start = (readLine(input) ?: return null).split(' ')
        if (start.size < 3) return null
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        val body = if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) readChunked(input)
        else readExactly(input, headers["content-length"]?.toIntOrNull() ?: 0)
        return Request(start[0], start[1], headers, body)
    }

    private fun readLine(input: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0) return if (b.size() == 0) null else b.toString("ISO-8859-1")
            if (c == '\n'.code) return b.toString("ISO-8859-1").trimEnd('\r')
            b.write(c)
            check(b.size() <= 64 * 1024) { "header line too long" }
        }
    }

    private fun readExactly(input: InputStream, n: Int): ByteArray {
        require(n in 0..MAX_BODY) { "body too large" }
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw java.io.EOFException("body ended early")
            off += r
        }
        return buf
    }

    private fun readChunked(input: InputStream): ByteArray {
        val all = ByteArrayOutputStream()
        while (true) {
            val size = (readLine(input) ?: throw java.io.EOFException()).substringBefore(';').trim().toInt(16)
            if (size == 0) { while (readLine(input)?.isNotEmpty() == true) Unit; return all.toByteArray() }
            require(size >= 0 && all.size() + size <= MAX_BODY) { "body too large" }
            all.write(readExactly(input, size))
            readLine(input) // the chunk's CRLF
        }
    }

    companion object {
        /** 127.0.0.1 itself: Android's getLoopbackAddress() is ::1. */
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        private const val MAX_BODY = 8 * 1024 * 1024
        private val REASONS = mapOf(200 to "OK", 202 to "Accepted", 400 to "Bad Request", 403 to "Forbidden", 405 to "Method Not Allowed")
        fun randomToken(): String = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    }
}
