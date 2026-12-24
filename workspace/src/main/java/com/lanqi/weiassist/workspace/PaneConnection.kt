package com.lanqi.weiassist.workspace

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.nio.ByteBuffer

/**
 * Looks at one pane: its bytes come to [onData] and what the user types goes to it. When the connection is lost (the
 * phone froze the app, wei was updated) it connects again, and tmux draws the whole screen anew; the program in the
 * pane notices nothing. It ends when [scope] does, or when the pane is gone.
 *
 * [address] finds wei, starting it if need be; null when it can't, for now. [onData] is called off the main thread and
 * may block, which slows the program down instead of filling the memory.
 */
class PaneConnection(
    scope: CoroutineScope,
    private val pane: String,
    private val address: suspend () -> WeiAddress?,
    private val onData: (ByteArray) -> Unit,
) {
    enum class Status { Connecting, Connected, Gone }

    private val _status = MutableStateFlow(Status.Connecting)
    val status: StateFlow<Status> = _status.asStateFlow()

    private val size = MutableStateFlow<Pair<Int, Int>?>(null)
    /** Frames to send. Emptied at each new connection: keys typed at a dead one must not arrive minutes later. */
    private val out = Channel<ByteArray>(Channel.UNLIMITED)

    private val shown = MutableStateFlow(true)
    /**
     * Whether the user can see it. While they can't there is no connection: wei takes a connected pane as looked at, and
     * would not call what finished there news. tmux draws it all again afterwards.
     */
    fun show(on: Boolean) { shown.value = on }

    init {
        scope.launch(Dispatchers.IO) {
            size.filterNotNull().first() // the terminal is on screen
            var wait = FIRST_WAIT_MS
            while (true) {
                shown.first { it }
                val began = System.nanoTime()
                val again = try {
                    address()?.let { connect(it) } ?: true
                } catch (e: WeiException) {
                    // wei runs and knows no such pane.
                    false
                } catch (e: IOException) {
                    true
                }
                if (!again) break
                _status.value = Status.Connecting
                wait = if (System.nanoTime() - began > 10_000_000_000) FIRST_WAIT_MS else (wait * 2).coerceAtMost(LAST_WAIT_MS)
                delay(wait)
            }
            _status.value = Status.Gone
        }
    }

    fun write(data: ByteArray) {
        if (status.value == Status.Connected && data.isNotEmpty()) out.trySend(frame(DATA, data))
    }

    fun resize(columns: Int, rows: Int) {
        val new = columns to rows
        if (size.value == new) return
        size.value = new
        if (status.value == Status.Connected) out.trySend(resizeFrame(new))
    }

    /** Until the connection ends: false when the pane is gone. */
    private suspend fun connect(address: WeiAddress): Boolean = coroutineScope {
        val at = size.value!!
        val (s, input) = Wei.open(address, JSONObject().put("op", "attach").put("pane", pane).put("cols", at.first).put("rows", at.second))
        // Closing the socket is what ends a blocked read when this is cancelled.
        val closer = launch { try { shown.first { !it } } finally { s.close() } }
        try {
            Wei.answer(input)
            s.soTimeout = 0
            while (out.tryReceive().isSuccess) Unit
            onData(RESET)
            _status.value = Status.Connected
            size.value?.takeIf { it != at }?.let { out.trySend(resizeFrame(it)) }
            val writer = launch { send(s) }
            try {
                read(input)
            } finally {
                writer.cancel()
            }
        } catch (e: IOException) {
            ensureActive()
            throw e
        } finally {
            closer.cancel()
        }
    }

    private suspend fun send(s: Socket) {
        try {
            for (f in out) s.getOutputStream().write(f)
        } catch (_: IOException) {
            s.close() // the reader notices, and connects again
        }
    }

    private fun read(input: InputStream): Boolean {
        val d = DataInputStream(input)
        while (true) {
            val kind = d.readByte().toInt()
            val n = d.readInt()
            if (n < 0 || n > MAX_FRAME) throw IOException("not wei")
            val b = ByteArray(n).also(d::readFully)
            when (kind) {
                DATA -> if (n > 0) onData(b)
                END -> return false
            }
        }
    }

    internal companion object {
        const val DATA = 0
        const val RESIZE = 1
        const val END = 2
        private const val MAX_FRAME = 1 shl 20
        private const val FIRST_WAIT_MS = 200L
        private const val LAST_WAIT_MS = 5_000L
        /** RIS: a new tmux client draws on an empty terminal. */
        val RESET = byteArrayOf(0x1b, 'c'.code.toByte())

        fun frame(kind: Int, d: ByteArray): ByteArray = ByteBuffer.allocate(5 + d.size).put(kind.toByte()).putInt(d.size).put(d).array()
        fun resizeFrame(s: Pair<Int, Int>) = frame(RESIZE, ByteBuffer.allocate(4).putShort(s.first.toShort()).putShort(s.second.toShort()).array())
    }
}
