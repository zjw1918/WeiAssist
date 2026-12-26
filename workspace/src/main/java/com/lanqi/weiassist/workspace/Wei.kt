package com.lanqi.weiassist.workspace

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** Where wei's server listens on this phone, and the token it wants. */
data class WeiAddress(val port: Int, val token: String)

/** wei answered, and said no. */
class WeiException(message: String) : IOException(message)

/** Requests to `wei serve` (wei/proto.go): a line of JSON each way, over loopback. */
object Wei {
    /** The revision of wei's API this app speaks. */
    const val REVISION = 5
    /** Whom agents ask for something in the phone's apps: [Message.to] of such a question. */
    const val PHONE = "phone"
    private const val CONNECT_MS = 2_000
    private const val ANSWER_MS = 20_000
    private const val MAX_LINE = 4 shl 20

    internal fun open(address: WeiAddress, request: JSONObject): Pair<Socket, BufferedInputStream> {
        val s = Socket()
        try {
            s.tcpNoDelay = true // keystrokes
            s.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), address.port), CONNECT_MS)
            s.soTimeout = ANSWER_MS
            s.getOutputStream().write((request.put("token", address.token).toString() + "\n").toByteArray())
            return s to BufferedInputStream(s.getInputStream(), 32 * 1024)
        } catch (e: Throwable) {
            s.close()
            throw e
        }
    }

    internal fun answer(input: InputStream): JSONObject {
        val line = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) throw IOException("wei closed the connection")
            if (b == '\n'.code) break
            line.write(b)
            if (line.size() > MAX_LINE) throw IOException("not wei")
        }
        val o = runCatching { JSONObject(line.toString("UTF-8")) }.getOrNull() ?: throw IOException("not wei")
        o.optString("error").takeIf { it.isNotEmpty() }?.let { throw WeiException(it) }
        return o
    }

    suspend fun call(address: WeiAddress, request: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val (s, input) = open(address, request)
        s.use { answer(input) }
    }

    /** Everything, now and after each change. [phone]: this app takes what agents ask the phone ([PHONE]) meanwhile. Fails with an [IOException] when the connection ends. */
    fun watch(address: WeiAddress, phone: Boolean = false): Flow<Snapshot> = callbackFlow {
        val (s, input) = open(address, JSONObject().put("op", "events").put("phone", phone))
        s.soTimeout = 0
        thread(name = "wei-events", isDaemon = true) {
            try {
                while (true) trySend(Snapshot.parse(answer(input)))
            } catch (e: Exception) {
                close(e as? IOException ?: IOException(e))
            }
        }
        awaitClose { s.close() }
    }.flowOn(Dispatchers.IO)

    /**
     * Do what agents ask of the phone's own [tools] (as MCP lists them), several at once, until cancelled. [call] returns
     * MCP's tools/call result, and is cancelled when the agent gives up. Fails with an [IOException] when the connection ends.
     */
    suspend fun servePhone(address: WeiAddress, tools: JSONArray, call: suspend (pane: String, name: String, args: JSONObject) -> JSONObject): Unit = coroutineScope {
        val (s, input) = withContext(Dispatchers.IO) { open(address, JSONObject().put("op", "phone-serve").put("tools", tools)) }
        s.soTimeout = 0
        val asked = Channel<JSONObject>(Channel.UNLIMITED)
        thread(name = "wei-phone", isDaemon = true) {
            try {
                while (true) asked.trySend(answer(input))
            } catch (e: Exception) {
                asked.close(e as? IOException ?: IOException(e))
            }
        }
        val running = ConcurrentHashMap<Int, Job>()
        try {
            for (m in asked) {
                val id = m.optInt("id")
                if (id == 0) continue // it has taken the tools
                if (m.optBoolean("cancel")) { running.remove(id)?.cancel(); continue }
                running[id] = launch(start = CoroutineStart.LAZY) {
                    val r = call(m.optString("pane"), m.optString("name"), m.optJSONObject("args") ?: JSONObject())
                    val line = (JSONObject().put("id", id).put("result", r).toString() + "\n").toByteArray()
                    // A connection that has just ended is the reader's to report.
                    withContext(Dispatchers.IO) { runCatching { synchronized(s) { s.getOutputStream().write(line) } } }
                    running.remove(id)
                }.also { it.start() }
            }
        } finally {
            s.close()
        }
    }
}
