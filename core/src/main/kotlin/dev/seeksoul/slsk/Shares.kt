package dev.seeksoul.slsk

import java.io.BufferedInputStream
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

/** Streaming little-endian reader, so large share lists don't need to be inflated in one piece. */
internal class StreamReader(input: InputStream) {
    private val inp = BufferedInputStream(input, 64 * 1024)

    fun u8(): Int = inp.read().also { if (it < 0) throw EOFException() }
    fun u32(): Long {
        val b = inp.readNBytesOrThrow(4)
        return (b[0].toLong() and 0xFF) or ((b[1].toLong() and 0xFF) shl 8) or
            ((b[2].toLong() and 0xFF) shl 16) or ((b[3].toLong() and 0xFF) shl 24)
    }
    fun u64(): Long {
        val b = inp.readNBytesOrThrow(8)
        var v = 0L
        for (i in 0 until 8) v = v or ((b[i].toLong() and 0xFF) shl (8 * i))
        return v
    }
    fun str(): String {
        val len = u32()
        if (len > 1_000_000) throw ProtocolException("String too long: $len")
        val b = inp.readNBytesOrThrow(len.toInt())
        return decodeString(b, 0, b.size)
    }
    fun atEnd(): Boolean { inp.mark(1); val c = inp.read(); inp.reset(); return c < 0 }

    private fun InputStream.readNBytesOrThrow(n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = read(b, off, n - off)
            if (r < 0) throw EOFException()
            off += r
        }
        return b
    }
}

object ShareParser {
    private const val MAX_FILES = 2_000_000

    /** SharedFileListResponse (peer code 5), zlib-compressed. */
    fun parseShareList(username: String, compressed: ByteArray): ShareIndex {
        val r = StreamReader(InflaterInputStream(ByteArrayInputStream(compressed)))
        val folders = LinkedHashMap<String, List<SearchFile>>()
        var count = 0
        fun readDirs(isPrivate: Boolean) {
            val dirs = r.u32()
            for (d in 0 until dirs) {
                val (dir, files) = readDir(r, isPrivate)
                count += files.size
                if (count > MAX_FILES) throw ProtocolException("Share list too large")
                folders[dir] = (folders[dir].orEmpty() + files)
            }
        }
        readDirs(isPrivate = false)
        if (!r.atEnd()) r.u32() // unknown, always 0
        if (!r.atEnd()) runCatching { readDirs(isPrivate = true) }
        return ShareIndex(username, folders)
    }

    /** FolderContentsResponse (peer code 37), zlib-compressed. Returns token, requested folder, and contents. */
    fun parseFolderContents(compressed: ByteArray): Triple<Int, String, Map<String, List<SearchFile>>> {
        val r = StreamReader(InflaterInputStream(ByteArrayInputStream(compressed)))
        val token = r.u32().toInt()
        val folder = r.str()
        val dirs = r.u32()
        val out = LinkedHashMap<String, List<SearchFile>>()
        for (d in 0 until dirs) {
            val (dir, files) = readDir(r, isPrivate = false)
            out[dir] = files
        }
        return Triple(token, folder, out)
    }

    private fun readDir(r: StreamReader, isPrivate: Boolean): Pair<String, List<SearchFile>> {
        val dir = r.str().trimEnd('\\')
        val n = r.u32()
        if (n > MAX_FILES) throw ProtocolException("Too many files in $dir")
        val files = ArrayList<SearchFile>(n.toInt())
        for (i in 0 until n) {
            r.u8() // code
            val name = r.str()
            val size = r.u64()
            val ext = r.str()
            val attrs = r.u32()
            var bitrate: Int? = null; var duration: Int? = null; var vbr: Boolean? = null
            var sampleRate: Int? = null; var bitDepth: Int? = null
            for (a in 0 until attrs) {
                val code = r.u32().toInt(); val value = r.u32().toInt()
                when (code) {
                    FileAttr.BITRATE -> bitrate = value.takeIf { it > 0 }
                    FileAttr.DURATION -> duration = value.takeIf { it > 0 }
                    FileAttr.VBR -> vbr = value == 1
                    FileAttr.SAMPLE_RATE -> sampleRate = value.takeIf { it > 0 }
                    FileAttr.BIT_DEPTH -> bitDepth = value.takeIf { it > 0 }
                }
            }
            // Some clients send bare names, some full paths.
            val full = if (name.contains('\\')) name else "$dir\\$name"
            files += SearchFile(full, size, ext, bitrate, duration, vbr, sampleRate, bitDepth, isPrivate)
        }
        return dir to files
    }
}
