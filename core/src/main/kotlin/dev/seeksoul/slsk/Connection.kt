package dev.seeksoul.slsk

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/** A framed TCP connection (server or peer). Writes are thread-safe; reads must come from one coroutine. */
class Connection(val socket: Socket) : Closeable {
    val input: InputStream = BufferedInputStream(socket.getInputStream(), 64 * 1024)
    private val output = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)
    private val writeLock = Any()

    @Volatile var closed = false
        private set

    val isOpen: Boolean get() = !closed && !socket.isClosed

    fun send(bytes: ByteArray) {
        synchronized(writeLock) {
            output.write(bytes)
            output.flush()
        }
    }

    /** Reads [u32 length][u32 code][payload]. */
    fun readMessage(maxLen: Int = MAX_MESSAGE): Pair<Int, MessageReader> {
        val len = input.readU32()
        if (len < 4 || len > maxLen) throw ProtocolException("Bad message length $len")
        val body = input.readFullyOrThrow(len.toInt())
        val r = MessageReader(body)
        return r.i32() to r
    }

    /** Reads [u32 length][u8 code][payload]. */
    fun readInitMessage(): Pair<Int, MessageReader> {
        val len = input.readU32()
        if (len < 1 || len > 4096) throw ProtocolException("Bad init message length $len")
        val r = MessageReader(input.readFullyOrThrow(len.toInt()))
        return r.u8() to r
    }

    override fun close() {
        closed = true
        runCatching { socket.close() }
    }

    companion object {
        const val MAX_MESSAGE = 128 * 1024 * 1024

        fun open(host: String, port: Int, timeoutMs: Int): Connection {
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.keepAlive = true
                s.connect(InetSocketAddress(host, port), timeoutMs)
            } catch (e: Exception) {
                runCatching { s.close() }
                throw e
            }
            return Connection(s)
        }
    }
}
