package dev.seeksoul.slsk

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/** A framed TCP connection (server or peer). Writes are thread-safe; reads must come from one coroutine. */
class Connection(val socket: Socket) : Closeable {
    val input: InputStream = BufferedInputStream(socket.getInputStream(), 64 * 1024)
    private val output = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)
    private val writeLock = Any()

    @Volatile var closed = false
        private set

    /** When a message was last sent or received (System.nanoTime()). */
    @Volatile var lastUsedNanos: Long = System.nanoTime()
        private set

    val isOpen: Boolean get() = !closed && !socket.isClosed

    /** Milliseconds since a message was last sent or received. */
    val idleMs: Long get() = (System.nanoTime() - lastUsedNanos) / 1_000_000

    fun send(bytes: ByteArray) {
        synchronized(writeLock) {
            output.write(bytes)
            output.flush()
        }
        lastUsedNanos = System.nanoTime()
    }

    /** Reads [u32 length][u32 code][payload]. */
    fun readMessage(maxLen: Int = MAX_MESSAGE): Pair<Int, MessageReader> = readMessage { maxLen }

    /**
     * Reads [u32 length][u32 code][payload]. [maxLen] gives the longest message allowed for a code,
     * so only the few messages that can be large (share lists) may be. The payload buffer grows as
     * bytes arrive: a length header alone can't make us allocate the whole length.
     */
    fun readMessage(maxLen: (code: Int) -> Int): Pair<Int, MessageReader> = readBody(input.readU32(), maxLen)

    /**
     * Like [readMessage], but returns null when the socket's read timeout passes before a new
     * message starts. Nothing has been read then, so the connection can still be used.
     */
    fun readMessageOrIdle(maxLen: (code: Int) -> Int): Pair<Int, MessageReader>? {
        val first = try {
            input.read()
        } catch (_: SocketTimeoutException) {
            return null
        }
        if (first < 0) throw EOFException("Connection closed")
        val rest = input.readFullyOrThrow(3)
        val len = first.toLong() or ((rest[0].toLong() and 0xFF) shl 8) or
            ((rest[1].toLong() and 0xFF) shl 16) or ((rest[2].toLong() and 0xFF) shl 24)
        return readBody(len, maxLen)
    }

    private fun readBody(len: Long, maxLen: (Int) -> Int): Pair<Int, MessageReader> {
        if (len < 4 || len > MAX_MESSAGE) throw ProtocolException("Bad message length $len")
        val code = input.readU32().toInt()
        if (len > maxLen(code)) throw ProtocolException("Message $code too long: $len bytes")
        val payload = input.readGrowing((len - 4).toInt())
        lastUsedNanos = System.nanoTime()
        return code to MessageReader(payload)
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
