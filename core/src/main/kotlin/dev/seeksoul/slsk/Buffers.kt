package dev.seeksoul.slsk

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CharsetDecoder
import java.nio.charset.CodingErrorAction
import java.util.zip.Deflater
import java.util.zip.Inflater

/** Little-endian Soulseek message payload writer. */
class MessageBuilder {
    private val out = ByteArrayOutputStream()

    fun u8(v: Int) = apply { out.write(v and 0xFF) }
    fun bool(v: Boolean) = u8(if (v) 1 else 0)
    fun u16(v: Int) = apply { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
    fun u32(v: Int) = u32(v.toLong() and 0xFFFFFFFFL)
    fun u32(v: Long) = apply { for (i in 0 until 4) out.write(((v ushr (8 * i)) and 0xFF).toInt()) }
    fun u64(v: Long) = apply { for (i in 0 until 8) out.write(((v ushr (8 * i)) and 0xFF).toInt()) }
    fun str(s: String) = apply {
        val b = s.toByteArray(Charsets.UTF_8)
        u32(b.size)
        out.write(b)
    }
    fun raw(b: ByteArray) = apply { out.write(b) }
    fun bytes(): ByteArray = out.toByteArray()

    companion object {
        /** Server / peer message: [u32 length][u32 code][payload]. */
        fun frame(code: Int, payload: ByteArray = ByteArray(0)): ByteArray =
            MessageBuilder().u32(payload.size + 4).u32(code).raw(payload).bytes()

        /** Peer init message: [u32 length][u8 code][payload]. */
        fun frameInit(code: Int, payload: ByteArray): ByteArray =
            MessageBuilder().u32(payload.size + 1).u8(code).raw(payload).bytes()
    }
}

/** Little-endian Soulseek message payload reader. */
class MessageReader(private val buf: ByteArray, private var pos: Int = 0) {
    val remaining: Int get() = buf.size - pos

    private fun need(n: Int) {
        if (remaining < n) throw ProtocolException("Truncated message: need $n, have $remaining")
    }

    fun u8(): Int { need(1); return buf[pos++].toInt() and 0xFF }
    fun bool(): Boolean = u8() != 0
    fun u16(): Int { need(2); val v = (buf[pos].toInt() and 0xFF) or ((buf[pos + 1].toInt() and 0xFF) shl 8); pos += 2; return v }
    fun u32(): Long {
        need(4)
        var v = 0L
        for (i in 0 until 4) v = v or ((buf[pos + i].toLong() and 0xFF) shl (8 * i))
        pos += 4
        return v
    }
    fun i32(): Int = u32().toInt()
    fun u64(): Long {
        need(8)
        var v = 0L
        for (i in 0 until 8) v = v or ((buf[pos + i].toLong() and 0xFF) shl (8 * i))
        pos += 8
        return v
    }
    fun str(): String {
        val len = u32()
        if (len > remaining) throw ProtocolException("String length $len exceeds payload")
        val s = decodeString(buf, pos, len.toInt())
        pos += len.toInt()
        return s
    }
    /** IPv4 address sent as a u32 whose numeric value is the big-endian address. */
    fun ip(): String {
        val v = u32()
        return "${(v shr 24) and 0xFF}.${(v shr 16) and 0xFF}.${(v shr 8) and 0xFF}.${v and 0xFF}"
    }
    fun rest(): ByteArray = buf.copyOfRange(pos, buf.size).also { pos = buf.size }

    /** The rest of the payload as a stream, without copying it. */
    fun restStream(): InputStream = ByteArrayInputStream(buf, pos, buf.size - pos).also { pos = buf.size }
}

class ProtocolException(message: String) : Exception(message)

private val utf8Decoder = ThreadLocal.withInitial<CharsetDecoder> {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
}

/** Soulseek clients send UTF-8 today; very old clients sent Latin-1. */
internal fun decodeString(buf: ByteArray, off: Int, len: Int): String {
    // Most names are plain ASCII, which reads the same in every encoding: no decoder needed.
    var i = off
    val end = off + len
    while (i < end && buf[i] >= 0) i++
    if (i == end) return String(buf, off, len, Charsets.ISO_8859_1)
    return try {
        utf8Decoder.get().decode(ByteBuffer.wrap(buf, off, len)).toString()
    } catch (_: CharacterCodingException) {
        String(buf, off, len, Charsets.ISO_8859_1)
    }
}

internal const val MAX_INFLATED_BYTES = 64 * 1024 * 1024

fun inflate(data: ByteArray, limit: Int = MAX_INFLATED_BYTES): ByteArray {
    val inflater = Inflater()
    try {
        inflater.setInput(data)
        // Sized for typical compression, but never from the (untrusted) input size alone.
        val out = ByteArrayOutputStream(minOf(data.size.toLong() * 4, 1L shl 20).toInt().coerceAtLeast(256))
        val chunk = ByteArray(64 * 1024)
        while (!inflater.finished()) {
            val n = try {
                inflater.inflate(chunk)
            } catch (e: java.util.zip.DataFormatException) {
                throw ProtocolException("Bad compressed payload: ${e.message}")
            }
            if (n == 0) {
                if (inflater.needsInput() || inflater.needsDictionary()) break
            }
            out.write(chunk, 0, n)
            if (out.size() > limit) throw ProtocolException("Inflated payload too large")
        }
        return out.toByteArray()
    } finally {
        inflater.end()
    }
}

fun deflate(data: ByteArray): ByteArray {
    val deflater = Deflater()
    try {
        deflater.setInput(data)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        while (!deflater.finished()) out.write(chunk, 0, deflater.deflate(chunk))
        return out.toByteArray()
    } finally {
        deflater.end()
    }
}

/** Throws once more than [limit] bytes were read, so a small compressed payload can't inflate without end. */
internal class LimitedInputStream(input: InputStream, private val limit: Long) : FilterInputStream(input) {
    private var count = 0L

    private fun counted(n: Int): Int {
        if (n > 0) {
            count += n
            if (count > limit) throw ProtocolException("Payload larger than $limit bytes")
        }
        return n
    }

    override fun read(): Int = super.read().also { if (it >= 0) counted(1) }
    override fun read(b: ByteArray, off: Int, len: Int): Int = counted(super.read(b, off, len))
    override fun skip(n: Long): Long = super.skip(n).also { counted(it.toInt()) }
}

internal fun InputStream.readFullyOrThrow(n: Int): ByteArray {
    val b = ByteArray(n)
    var off = 0
    while (off < n) {
        val r = read(b, off, n - off)
        if (r < 0) throw EOFException("Connection closed")
        off += r
    }
    return b
}

/**
 * Reads [n] bytes into a buffer that grows as data arrives (at most doubling), so a peer that
 * announces a huge message but sends little can't make us allocate it all up front.
 */
internal fun InputStream.readGrowing(n: Int, initial: Int = 256 * 1024): ByteArray {
    if (n <= initial) return readFullyOrThrow(n)
    var b = ByteArray(initial)
    var off = 0
    while (off < n) {
        if (off == b.size) b = b.copyOf(minOf(n.toLong(), b.size * 2L).toInt())
        val r = read(b, off, b.size - off)
        if (r < 0) throw EOFException("Connection closed")
        off += r
    }
    return b
}

internal fun InputStream.readU32(): Long = MessageReader(readFullyOrThrow(4)).u32()
