package dev.seeksoul.slsk.flac

import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/** The STREAMINFO block every FLAC file starts with. */
class FlacStreamInfo(
    val minBlockSize: Int,
    val maxBlockSize: Int,
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    /** 0 when the encoder didn't know it. */
    val totalSamples: Long,
    /** MD5 of the decoded audio; all zeros when the encoder didn't compute it. */
    val md5: ByteArray,
) {
    val hasMd5: Boolean get() = md5.any { it != 0.toByte() }
    val durationSeconds: Double get() = if (sampleRate > 0) totalSamples.toDouble() / sampleRate else 0.0
}

/**
 * One decoded frame: [samples] holds one array per channel, with [blockSize] valid samples each
 * (the arrays can be longer). The arrays are reused: they are only valid until the next
 * [FlacDecoder.readFrame].
 */
class FlacFrame(val firstSample: Long, val blockSize: Int, val samples: Array<IntArray>)

/** The data is not valid FLAC. [sample] is the position (in samples) where it went wrong, if known. */
class FlacFormatException(message: String, val sample: Long? = null) : IOException(message)

/** The file ends in the middle of the audio. */
class FlacTruncatedException(val sample: Long) : IOException("File ends early")

/**
 * A small, dependency-free FLAC decoder (fixed and LPC predictors, all stereo modes, up to
 * 24 bits per sample). It checks every frame's CRC-8 and CRC-16, so damaged data is reported
 * instead of being decoded into noise.
 */
class FlacDecoder(input: InputStream) {
    private val bits = BitReader(input)
    val info: FlacStreamInfo
    private var nextSample = 0L
    private var frameIndex = 0L
    /** Sample arrays reused from frame to frame (a 5-minute track has thousands of frames). */
    private var buffers: Array<IntArray> = emptyArray()

    init {
        var magic = String(ByteArray(4) { bits.readByteOrEof().toByte() }, Charsets.ISO_8859_1)
        if (magic.startsWith("ID3")) {
            // Some taggers put an ID3v2 tag in front of the FLAC stream. Skip it.
            val rest = IntArray(6) { bits.readByteOrEof() } // minor version (2nd byte), flags, 4-byte syncsafe size
            val size = (rest[2] shl 21) or (rest[3] shl 14) or (rest[4] shl 7) or rest[5]
            bits.skipBytes(size + (if (rest[1] and 0x10 != 0) 10L else 0L))
            magic = String(ByteArray(4) { bits.readByteOrEof().toByte() }, Charsets.ISO_8859_1)
        }
        if (magic != "fLaC") throw FlacFormatException("Not a FLAC file")
        var streamInfo: FlacStreamInfo? = null
        while (true) {
            val header = bits.readByteOrEof()
            val last = header and 0x80 != 0
            val type = header and 0x7F
            val length = bits.readBits(24)
            if (type == 0) {
                if (length < 34) throw FlacFormatException("Damaged STREAMINFO block")
                val minBlock = bits.readBits(16)
                val maxBlock = bits.readBits(16)
                bits.readBits(24); bits.readBits(24) // min/max frame size
                val rate = bits.readBits(20)
                val channels = bits.readBits(3) + 1
                val bps = bits.readBits(5) + 1
                val total = (bits.readBits(4).toLong() shl 32) or (bits.readBits(32).toLong() and 0xFFFFFFFFL)
                val md5 = ByteArray(16) { bits.readBits(8).toByte() }
                bits.skipBytes(length - 34L)
                streamInfo = FlacStreamInfo(minBlock, maxBlock, rate, channels, bps, total, md5)
            } else {
                bits.skipBytes(length.toLong())
            }
            if (last) break
        }
        info = streamInfo ?: throw FlacFormatException("Missing STREAMINFO block")
        if (info.bitsPerSample > 24) throw FlacFormatException("${info.bitsPerSample}-bit FLAC is not supported by the checker")
    }

    /** Returns the next frame, or null at the end of the stream. */
    fun readFrame(): FlacFrame? {
        val at = nextSample
        try {
            // Find the sync code. Valid files have nothing between frames; tolerate trailing padding/tags.
            val b0 = bits.readByteOrNull() ?: return null
            bits.startFrame(b0)
            val b1 = bits.readBits(8)
            if (b0 != 0xFF || (b1 and 0xFE) != 0xF8) {
                if (isTrailingJunk(b0, b1)) return null
                throw FlacFormatException("Lost frame sync", at)
            }
            val variableBlocks = b1 and 1 == 1
            val bsCode = bits.readBits(4)
            val srCode = bits.readBits(4)
            val chCode = bits.readBits(4)
            val ssCode = bits.readBits(3)
            if (bits.readBits(1) != 0) throw FlacFormatException("Damaged frame header", at)
            val number = readUtf8Long()
            val blockSize = when (bsCode) {
                0 -> throw FlacFormatException("Damaged frame header", at)
                1 -> 192
                in 2..5 -> 576 shl (bsCode - 2)
                6 -> bits.readBits(8) + 1
                7 -> bits.readBits(16) + 1
                else -> 256 shl (bsCode - 8)
            }
            when (srCode) {
                12 -> bits.readBits(8)
                13, 14 -> bits.readBits(16)
                15 -> throw FlacFormatException("Damaged frame header", at)
            }
            val bps = when (ssCode) {
                0 -> info.bitsPerSample
                1 -> 8; 2 -> 12; 4 -> 16; 5 -> 20; 6 -> 24
                else -> throw FlacFormatException("Unsupported sample size", at)
            }
            val crc8 = bits.crc8
            if (bits.readBits(8) != crc8) throw FlacFormatException("Frame header checksum mismatch", at)

            val channels = if (chCode < 8) chCode + 1 else if (chCode <= 10) 2 else throw FlacFormatException("Damaged frame header", at)
            if (channels != info.channels) throw FlacFormatException("Channel count changes mid-stream", at)
            if ((variableBlocks && number != at) || (!variableBlocks && number != frameIndex)) {
                throw FlacFormatException("Frames missing or out of order", at)
            }
            val first = at

            if (buffers.size != channels || buffers[0].size < blockSize) buffers = Array(channels) { IntArray(blockSize) }
            val out = buffers
            for (ch in 0 until channels) {
                val sideChannel = (chCode == 8 && ch == 1) || (chCode == 9 && ch == 0) || (chCode == 10 && ch == 1)
                readSubframe(out[ch], blockSize, if (sideChannel) bps + 1 else bps, at)
            }
            decorrelate(chCode, out, blockSize)

            bits.alignToByte()
            val crc16 = bits.crc16
            if (bits.readBits(16) != crc16) throw FlacFormatException("Frame checksum mismatch (damaged audio data)", at)
            nextSample = first + blockSize
            frameIndex++
            return FlacFrame(first, blockSize, out)
        } catch (_: EOFException) {
            throw FlacTruncatedException(at)
        }
    }

    /** ID3v1 / APE tags or zero padding after the last frame. */
    private fun isTrailingJunk(b0: Int, b1: Int): Boolean =
        (b0 == 'T'.code && b1 == 'A'.code) || (b0 == 'A'.code && b1 == 'P'.code) || (b0 == 0 && b1 == 0)

    private fun readUtf8Long(): Long {
        val x = bits.readBits(8)
        if (x and 0x80 == 0) return x.toLong()
        var n = 0
        var mask = 0x80
        while (x and mask != 0) { n++; mask = mask shr 1 }
        if (n == 1 || n > 7) throw FlacFormatException("Damaged frame number", nextSample)
        var v = (x and (0xFF shr (n + 1))).toLong()
        repeat(n - 1) {
            val c = bits.readBits(8)
            if (c and 0xC0 != 0x80) throw FlacFormatException("Damaged frame number", nextSample)
            v = (v shl 6) or (c and 0x3F).toLong()
        }
        return v
    }

    private fun readSubframe(out: IntArray, blockSize: Int, bpsIn: Int, at: Long) {
        if (bits.readBits(1) != 0) throw FlacFormatException("Damaged subframe", at)
        val type = bits.readBits(6)
        var wasted = 0
        if (bits.readBits(1) == 1) {
            wasted = 1
            while (bits.readBits(1) == 0) wasted++
        }
        val bps = bpsIn - wasted
        if (bps <= 0) throw FlacFormatException("Damaged subframe", at)
        when {
            type == 0 -> out.fill(bits.readSigned(bps), 0, blockSize)
            type == 1 -> for (i in 0 until blockSize) out[i] = bits.readSigned(bps)
            type in 8..12 -> {
                val order = type - 8
                if (order > blockSize) throw FlacFormatException("Damaged subframe", at)
                for (i in 0 until order) out[i] = bits.readSigned(bps)
                readResidual(out, blockSize, order, at)
                restoreFixed(out, blockSize, order)
            }
            type >= 32 -> {
                val order = type - 31
                if (order > blockSize) throw FlacFormatException("Damaged subframe", at)
                for (i in 0 until order) out[i] = bits.readSigned(bps)
                val precision = bits.readBits(4) + 1
                if (precision == 16) throw FlacFormatException("Damaged subframe", at)
                val shift = bits.readSigned(5)
                if (shift < 0) throw FlacFormatException("Unsupported LPC shift", at)
                val coefs = IntArray(order) { bits.readSigned(precision) }
                readResidual(out, blockSize, order, at)
                restoreLpc(out, blockSize, coefs, shift)
            }
            else -> throw FlacFormatException("Damaged subframe", at)
        }
        if (wasted > 0) for (i in 0 until blockSize) out[i] = out[i] shl wasted
    }

    private fun readResidual(out: IntArray, blockSize: Int, order: Int, at: Long) {
        val method = bits.readBits(2)
        if (method > 1) throw FlacFormatException("Damaged residual", at)
        val paramBits = if (method == 0) 4 else 5
        val escape = (1 shl paramBits) - 1
        val partitionOrder = bits.readBits(4)
        val partitions = 1 shl partitionOrder
        val perPartition = blockSize shr partitionOrder
        if (perPartition shl partitionOrder != blockSize || perPartition < order) throw FlacFormatException("Damaged residual", at)
        var i = order
        for (p in 0 until partitions) {
            val count = if (p == 0) perPartition - order else perPartition
            val param = bits.readBits(paramBits)
            if (param == escape) {
                val n = bits.readBits(5)
                for (j in 0 until count) out[i++] = if (n == 0) 0 else bits.readSigned(n)
            } else {
                for (j in 0 until count) out[i++] = bits.readRice(param)
            }
        }
    }

    private fun restoreFixed(s: IntArray, n: Int, order: Int) {
        when (order) {
            1 -> for (i in 1 until n) s[i] += s[i - 1]
            2 -> for (i in 2 until n) s[i] += 2 * s[i - 1] - s[i - 2]
            3 -> for (i in 3 until n) s[i] += 3 * s[i - 1] - 3 * s[i - 2] + s[i - 3]
            4 -> for (i in 4 until n) s[i] += 4 * s[i - 1] - 6 * s[i - 2] + 4 * s[i - 3] - s[i - 4]
        }
    }

    private fun restoreLpc(s: IntArray, n: Int, coefs: IntArray, shift: Int) {
        val order = coefs.size
        for (i in order until n) {
            var sum = 0L
            for (j in 0 until order) sum += coefs[j].toLong() * s[i - 1 - j]
            s[i] += (sum shr shift).toInt()
        }
    }

    private fun decorrelate(chCode: Int, ch: Array<IntArray>, n: Int) {
        when (chCode) {
            8 -> for (i in 0 until n) ch[1][i] = ch[0][i] - ch[1][i] // left/side
            9 -> for (i in 0 until n) ch[0][i] += ch[1][i] // side/right
            10 -> for (i in 0 until n) { // mid/side
                val side = ch[1][i]
                val mid = (ch[0][i] shl 1) or (side and 1)
                ch[0][i] = (mid + side) shr 1
                ch[1][i] = (mid - side) shr 1
            }
        }
    }
}

/** MSB-first bit reader that keeps the CRC-8 and CRC-16 of the current frame's bytes. */
private class BitReader(private val input: InputStream) {
    // Its own buffer: a FLAC file is read one byte at a time, and InputStream.read() per byte
    // (a locked call on BufferedInputStream) cost more than the decoding.
    private val buf = ByteArray(64 * 1024)
    private var pos = 0
    private var lim = 0
    private var cur = 0L
    private var count = 0 // bits available in cur
    var crc8 = 0; private set
    var crc16 = 0; private set

    /** Starts CRCs for a new frame whose first byte [first] was already read with [readByteOrNull]. */
    fun startFrame(first: Int) {
        crc8 = CRC8[first]
        crc16 = ((0 shl 8) xor CRC16[(0 ushr 8) xor first]) and 0xFFFF
    }

    /** The next byte, or -1 at the end of the stream. */
    private fun next(): Int {
        while (pos == lim) {
            val n = input.read(buf, 0, buf.size)
            if (n < 0) return -1
            pos = 0
            lim = n
        }
        return buf[pos++].toInt() and 0xFF
    }

    private fun fetch(): Int {
        val b = next()
        if (b < 0) throw EOFException()
        crc8 = CRC8[crc8 xor b]
        crc16 = ((crc16 shl 8) xor CRC16[(crc16 ushr 8) xor b]) and 0xFFFF
        return b
    }

    /** Reads a whole byte at a byte boundary without touching the CRCs; null at end of stream. */
    fun readByteOrNull(): Int? {
        check(count == 0)
        val b = next()
        return if (b < 0) null else b
    }

    fun readByteOrEof(): Int = readByteOrNull() ?: throw EOFException()

    fun skipBytes(n: Long) {
        var left = n
        while (left > 0) {
            if (pos < lim) { // bytes already buffered come first
                val k = minOf(left, (lim - pos).toLong()).toInt()
                pos += k
                left -= k
                continue
            }
            val s = input.skip(left)
            if (s > 0) { left -= s; continue }
            if (next() < 0) throw EOFException() // skip() made no progress: read instead
            left--
        }
    }

    fun readBits(n: Int): Int {
        if (n == 0) return 0
        while (count < n) { cur = (cur shl 8) or fetch().toLong(); count += 8 }
        count -= n
        return ((cur ushr count) and ((1L shl n) - 1)).toInt().also { cur = cur and ((1L shl count) - 1) }
    }

    fun readSigned(n: Int): Int {
        val v = readBits(n)
        return (v shl (32 - n)) shr (32 - n)
    }

    fun readRice(k: Int): Int {
        var q = 0
        while (true) {
            if (count == 0) { cur = fetch().toLong(); count = 8 }
            // Count leading zeros in the remaining bits of the current byte.
            val bitsLeft = (cur and ((1L shl count) - 1)).toInt()
            if (bitsLeft == 0) { q += count; count = 0; cur = 0; continue }
            val lz = count - (32 - Integer.numberOfLeadingZeros(bitsLeft))
            q += lz
            count -= lz + 1 // skip the zeros and the terminating 1
            cur = cur and ((1L shl count) - 1)
            break
        }
        val u = (q.toLong() shl k) or (if (k > 0) readBits(k).toLong() and 0xFFFFFFFFL else 0L)
        return ((u ushr 1) xor -(u and 1)).toInt()
    }

    fun alignToByte() {
        count -= count % 8
        cur = cur and ((1L shl count) - 1)
    }

    companion object {
        val CRC8 = IntArray(256) { i ->
            var c = i
            repeat(8) { c = if (c and 0x80 != 0) ((c shl 1) xor 0x07) and 0xFF else (c shl 1) and 0xFF }
            c
        }
        val CRC16 = IntArray(256) { i ->
            var c = i shl 8
            repeat(8) { c = if (c and 0x8000 != 0) ((c shl 1) xor 0x8005) and 0xFFFF else (c shl 1) and 0xFFFF }
            c
        }
    }
}
