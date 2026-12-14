package dev.seeksoul.slsk

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.InputStream
import java.util.zip.InflaterInputStream

/** A user's shared folders, as returned by a "browse user" request. Paths use backslashes. */
class ShareIndex(val username: String, val folders: Map<String, List<SearchFile>>) {
    /** Parent path → child folder paths, including folders that only exist as parents. "" is the root. */
    val children: Map<String, List<String>>

    init {
        val map = HashMap<String, MutableSet<String>>()
        for (dir in folders.keys) {
            var child = dir
            while (child.isNotEmpty()) {
                val parent = parentOf(child)
                val set = map.getOrPut(parent) { HashSet() }
                if (!set.add(child)) break // rest of the chain already added
                child = parent
            }
        }
        children = map.mapValues { (_, v) -> v.sortedWith(String.CASE_INSENSITIVE_ORDER) }
    }

    val totalFiles: Int get() = folders.values.sumOf { it.size }

    fun filesIn(path: String): List<SearchFile> = folders[path].orEmpty()
    fun subfolders(path: String): List<String> = children[path].orEmpty()
    fun exists(path: String) = path.isEmpty() || folders.containsKey(path) || children.containsKey(path)

    /** Folders next to [path] in the same parent ("related" folders). */
    fun siblings(path: String): List<String> = subfolders(parentOf(path)).filter { it != path }

    companion object {
        fun parentOf(path: String): String = path.substringBeforeLast('\\', "")
        fun nameOf(path: String): String = path.substringAfterLast('\\').ifEmpty { path }
    }
}

/**
 * Streaming little-endian reader, so large payloads don't need to be inflated in one piece. It
 * reads fields straight out of its own buffer: nothing is allocated per number.
 */
internal class StreamReader(private val input: InputStream) {
    private var buf = ByteArray(64 * 1024)
    private var pos = 0
    private var lim = 0

    /** Makes [n] bytes available at [pos]. */
    private fun ensure(n: Int) {
        if (lim - pos >= n) return
        if (pos > 0) {
            System.arraycopy(buf, pos, buf, 0, lim - pos)
            lim -= pos
            pos = 0
        }
        if (n > buf.size) buf = buf.copyOf(maxOf(n, buf.size * 2))
        while (lim < n) {
            val r = input.read(buf, lim, buf.size - lim)
            if (r < 0) throw EOFException()
            lim += r
        }
    }

    fun u8(): Int { ensure(1); return buf[pos++].toInt() and 0xFF }

    fun u32(): Long {
        ensure(4)
        val p = pos
        pos += 4
        return (buf[p].toLong() and 0xFF) or ((buf[p + 1].toLong() and 0xFF) shl 8) or
            ((buf[p + 2].toLong() and 0xFF) shl 16) or ((buf[p + 3].toLong() and 0xFF) shl 24)
    }

    fun u64(): Long {
        ensure(8)
        var v = 0L
        for (i in 0 until 8) v = v or ((buf[pos + i].toLong() and 0xFF) shl (8 * i))
        pos += 8
        return v
    }

    fun bool(): Boolean = u8() != 0

    fun str(): String {
        val len = u32()
        if (len > MAX_STRING) throw ProtocolException("String too long: $len")
        val n = len.toInt()
        ensure(n)
        return decodeString(buf, pos, n).also { pos += n }
    }

    /** True when at least [n] more bytes can be read. */
    fun hasBytes(n: Int): Boolean = try {
        ensure(n); true
    } catch (_: EOFException) {
        false
    }

    fun atEnd(): Boolean {
        if (pos < lim) return false
        pos = 0
        lim = 0
        while (true) {
            val r = input.read(buf, 0, buf.size)
            if (r < 0) return true
            if (r > 0) { lim = r; return false }
        }
    }

    /** One file entry of a search result, share list or folder listing. Bare names get [dir] in front. */
    fun fileEntry(isPrivate: Boolean, dir: String? = null): SearchFile {
        u8() // code, always 1
        val name = str()
        val size = u64()
        val ext = str()
        val attrs = u32()
        if (attrs > MAX_ATTRIBUTES) throw ProtocolException("Too many attributes: $attrs")
        var bitrate: Int? = null
        var duration: Int? = null
        var vbr: Boolean? = null
        var sampleRate: Int? = null
        var bitDepth: Int? = null
        for (a in 0 until attrs) {
            val code = u32().toInt()
            val value = u32().toInt()
            when (code) {
                FileAttr.BITRATE -> bitrate = value.takeIf { it > 0 }
                FileAttr.DURATION -> duration = value.takeIf { it > 0 }
                FileAttr.VBR -> vbr = value == 1
                FileAttr.SAMPLE_RATE -> sampleRate = value.takeIf { it > 0 }
                FileAttr.BIT_DEPTH -> bitDepth = value.takeIf { it > 0 }
            }
        }
        // Some clients send bare names, some full paths.
        val full = if (dir == null || name.contains('\\')) name else "$dir\\$name"
        return SearchFile(full, size, ext, bitrate, duration, vbr, sampleRate, bitDepth, isPrivate)
    }

    companion object {
        const val MAX_STRING = 1_000_000
        const val MAX_ATTRIBUTES = 64
    }
}

/**
 * Reads a zlib-compressed payload as a stream, at most [limit] inflated bytes. The payload is
 * already in memory, so a read error means bad data: it is reported as [ProtocolException], not
 * as the [java.io.IOException] that would say the connection broke.
 */
internal inline fun <T> inflating(compressed: InputStream, limit: Long, block: (StreamReader) -> T): T {
    // Given its own Inflater, InflaterInputStream.close() doesn't free it: its native memory
    // would stay until the garbage collector runs, once per response.
    val inflater = java.util.zip.Inflater()
    return try {
        InflaterInputStream(compressed, inflater, 64 * 1024).use { z ->
            block(StreamReader(LimitedInputStream(z, limit)))
        }
    } catch (e: java.io.IOException) {
        throw ProtocolException("Bad compressed payload: ${e.message ?: e.javaClass.simpleName}")
    } finally {
        inflater.end()
    }
}

object ShareParser {
    private const val MAX_FILES = 2_000_000
    /** Folders cost memory even when empty, and don't count as files. */
    private const val MAX_DIRS = 500_000
    private const val MAX_INFLATED = 512L * 1024 * 1024

    /** SharedFileListResponse (peer code 5), zlib-compressed. */
    fun parseShareList(username: String, compressed: ByteArray): ShareIndex =
        parseShareList(username, ByteArrayInputStream(compressed))

    fun parseShareList(username: String, compressed: InputStream): ShareIndex = inflating(compressed, MAX_INFLATED) { r ->
        val folders = LinkedHashMap<String, List<SearchFile>>()
        var count = 0
        var dirCount = 0L
        fun readDirs(isPrivate: Boolean) {
            val dirs = r.u32()
            dirCount += dirs
            if (dirCount > MAX_DIRS) throw ProtocolException("Too many folders")
            for (d in 0 until dirs) {
                val (dir, files) = readDir(r, isPrivate, MAX_FILES - count)
                count += files.size
                folders[dir] = folders[dir]?.let { it + files } ?: files
            }
        }
        readDirs(isPrivate = false)
        if (!r.atEnd()) r.u32() // unknown, always 0
        if (!r.atEnd()) runCatching { readDirs(isPrivate = true) }
        ShareIndex(username, folders)
    }

    /** FolderContentsResponse (peer code 37), zlib-compressed. Returns token, requested folder, and contents. */
    fun parseFolderContents(compressed: ByteArray): Triple<Int, String, Map<String, List<SearchFile>>> =
        parseFolderContents(ByteArrayInputStream(compressed))

    fun parseFolderContents(compressed: InputStream): Triple<Int, String, Map<String, List<SearchFile>>> =
        inflating(compressed, MAX_INFLATED) { r ->
            val token = r.u32().toInt()
            val folder = r.str()
            val dirs = r.u32()
            if (dirs > MAX_DIRS) throw ProtocolException("Too many folders")
            val out = LinkedHashMap<String, List<SearchFile>>()
            var count = 0
            for (d in 0 until dirs) {
                val (dir, files) = readDir(r, isPrivate = false, room = MAX_FILES - count)
                count += files.size
                out[dir] = files
            }
            Triple(token, folder, out)
        }

    private fun readDir(r: StreamReader, isPrivate: Boolean, room: Int): Pair<String, List<SearchFile>> {
        val dir = r.str().trimEnd('\\')
        val n = r.u32()
        if (n > room) throw ProtocolException("Share list too large")
        // The count is untrusted: grow the list as entries actually arrive.
        val files = ArrayList<SearchFile>(minOf(n, 1024L).toInt())
        for (i in 0 until n) files += r.fileEntry(isPrivate, dir)
        return dir to files
    }
}
