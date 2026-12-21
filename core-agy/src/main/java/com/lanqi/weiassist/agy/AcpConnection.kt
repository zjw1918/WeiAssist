package com.lanqi.weiassist.agy

import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** A JSON-RPC error agy answered with. */
internal class AcpException(val code: Int, message: String) : Exception(message) {
    /** agy isn't signed in. */
    val signedOut get() = code == -32000
    /** agy doesn't know the session. */
    val noSession get() = code == -32002
}

/** ACP (JSON-RPC 2.0, a message per line) with agy over [socket], which is agy's stdin and stdout. */
internal class AcpConnection(
    private val socket: Socket,
    private val reader: BufferedReader,
    /** agy's request [id]: to be answered with [reply] (or [refuse]). On the reading thread: must not block. */
    private val onRequest: (id: Any, method: String, params: JSONObject) -> Unit,
    /** agy's notification. On the reading thread, in order. */
    private val onNotification: (method: String, params: JSONObject) -> Unit,
) {
    private val out = socket.getOutputStream()
    private val ids = AtomicInteger()
    private val waiting = ConcurrentHashMap<Int, (Result<JSONObject>) -> Unit>()
    @Volatile private var closed = false

    /** Read until the connection ends; whoever still waits for an answer fails. */
    fun run() {
        try {
            while (true) {
                val line = reader.readLine() ?: break
                // Anything that isn't a message (a stray log line) is not for us.
                val m = runCatching { JSONObject(line) }.getOrNull() ?: continue
                val method = m.optString("method")
                val id = m.opt("id")?.takeIf { it != JSONObject.NULL }
                when {
                    method.isNotEmpty() && id != null -> onRequest(id, method, m.optJSONObject("params") ?: JSONObject())
                    method.isNotEmpty() -> onNotification(method, m.optJSONObject("params") ?: JSONObject())
                    id != null -> waiting.remove(id.toString().toIntOrNull() ?: continue)?.invoke(
                        m.optJSONObject("error")?.let { e -> Result.failure(AcpException(e.optInt("code"), describe(e))) }
                            ?: Result.success(m.optJSONObject("result") ?: JSONObject()),
                    )
                }
            }
        } catch (_: IOException) {
        } finally {
            close()
        }
    }

    private fun describe(e: JSONObject): String {
        val details = (e.optJSONObject("data")?.optString("details") ?: e.opt("data") as? String).orEmpty()
        return listOf(e.optString("message", "error"), details).filter { it.isNotEmpty() }.distinct().joinToString(": ")
    }

    /** Send a request; [done] is called on the reading thread, in order with the notifications around the answer. */
    fun send(method: String, params: JSONObject, done: (Result<JSONObject>) -> Unit) {
        val id = ids.incrementAndGet()
        waiting[id] = done
        try {
            write(JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params))
        } catch (e: IOException) {
            waiting.remove(id)?.invoke(Result.failure(e))
        }
        // Closed between the two: run() may have emptied the list already.
        if (closed) waiting.remove(id)?.invoke(Result.failure(IOException(GONE)))
    }

    suspend fun call(method: String, params: JSONObject): JSONObject {
        val answer = CompletableDeferred<Result<JSONObject>>()
        send(method, params) { answer.complete(it) }
        return answer.await().getOrThrow()
    }

    fun notify(method: String, params: JSONObject) = runCatching { write(JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params)) }
    fun reply(id: Any, result: JSONObject) = runCatching { write(JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)) }
    fun refuse(id: Any, code: Int, message: String) = runCatching {
        write(JSONObject().put("jsonrpc", "2.0").put("id", id).put("error", JSONObject().put("code", code).put("message", message)))
    }

    private fun write(m: JSONObject) {
        val bytes = (m.toString() + "\n").toByteArray()
        synchronized(out) { out.write(bytes); out.flush() }
    }

    fun close() {
        closed = true
        runCatching { socket.close() }
        waiting.keys.toList().forEach { waiting.remove(it)?.invoke(Result.failure(IOException(GONE))) }
    }

    private companion object { const val GONE = "Antigravity stopped" }
}
