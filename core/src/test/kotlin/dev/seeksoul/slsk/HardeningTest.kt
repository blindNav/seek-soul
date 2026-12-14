package dev.seeksoul.slsk

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/** Untrusted input from peers, and the connection handling that guards against it. */
class HardeningTest {
    /** Counts bytes read, to prove a length header alone doesn't make the reader allocate it. */
    private class Trickle(private val data: ByteArray) : InputStream() {
        var pos = 0
        override fun read(): Int = if (pos < data.size) data[pos++].toInt() and 0xFF else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= data.size) return -1
            val n = minOf(len, data.size - pos, 1000)
            System.arraycopy(data, pos, b, off, n)
            pos += n
            return n
        }
    }

    @Test fun announcedLengthIsNotAllocatedUpFront() {
        // 100 MB announced, 5 KB sent: the reader must fail at the end of the data, not run out of memory first.
        val r = runCatching { Trickle(ByteArray(5_000)).readGrowing(100_000_000) }
        assertTrue(r.exceptionOrNull() is java.io.EOFException)
    }

    @Test fun readGrowingReturnsExactBytes() {
        val data = ByteArray(700_000) { (it % 251).toByte() }
        val got = Trickle(data).readGrowing(data.size)
        assertTrue(data.contentEquals(got))
    }

    private fun connectedPair(): Pair<Connection, Socket> {
        ServerSocket(0).use { ss ->
            val client = Socket("127.0.0.1", ss.localPort)
            val server = ss.accept()
            return Connection(server) to client
        }
    }

    @Test fun messageLongerThanItsCodeAllowsIsRejectedBeforeItsBody() {
        val (conn, peer) = connectedPair()
        peer.getOutputStream().apply {
            write(MessageBuilder().u32(50_000_000L).u32(PeerCode.PLACE_IN_QUEUE_RESPONSE).bytes())
            flush()
        }
        val e = runCatching { conn.readMessage { 4096 } }.exceptionOrNull()
        assertTrue("got $e", e is ProtocolException)
        conn.close(); peer.close()
    }

    @Test fun idleReadReturnsNullAndTheNextMessageStillReads() {
        val (conn, peer) = connectedPair()
        conn.socket.soTimeout = 100
        assertNull(conn.readMessageOrIdle { Connection.MAX_MESSAGE })
        peer.getOutputStream().apply {
            write(MessageBuilder.frame(PeerCode.UPLOAD_FAILED, MessageBuilder().str("a\\b.flac").bytes()))
            flush()
        }
        val (code, r) = conn.readMessageOrIdle { Connection.MAX_MESSAGE }!!
        assertEquals(PeerCode.UPLOAD_FAILED, code)
        assertEquals("a\\b.flac", r.str())
        conn.close(); peer.close()
    }

    private fun searchResponse(token: Int): ByteArray {
        val b = MessageBuilder().str("carol").u32(token).u32(1)
        b.u8(1).str("@@m\\A\\01.flac").u64(10).str("").u32(0)
        b.bool(true).u32(1).u32(0)
        return deflate(b.bytes())
    }

    @Test fun staleSearchTokenIsDroppedBeforeTheFiles() {
        assertNull(Messages.parseSearchResponse(ByteArrayInputStream(searchResponse(7))) { it == 8 })
        assertEquals(1, Messages.parseSearchResponse(ByteArrayInputStream(searchResponse(8))) { it == 8 }!!.files.size)
    }

    @Test fun corruptOrTruncatedPayloadIsAProtocolErrorNotAConnectionError() {
        val good = searchResponse(1)
        val corrupt = good.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0x55).toByte() }
        val truncated = deflate(MessageBuilder().str("carol").u32(1).u32(5).bytes())
        for (bytes in listOf(corrupt, truncated, byteArrayOf(1, 2, 3))) {
            val e = runCatching { Messages.parseSearchResponse(bytes) }.exceptionOrNull()
            assertTrue("got $e", e is ProtocolException)
        }
        val shares = runCatching { ShareParser.parseShareList("x", byteArrayOf(9, 9, 9)) }.exceptionOrNull()
        assertTrue("got $shares", shares is ProtocolException)
    }

    @Test fun absurdFileCountsAreRejected() {
        val b = MessageBuilder().u32(1).str("@@share\\Music").u32(4_000_000_000L)
        val e = runCatching { ShareParser.parseShareList("x", deflate(b.bytes())) }.exceptionOrNull()
        assertTrue("got $e", e is ProtocolException)
    }

    @Test fun stringsDecodeAsUtf8OrLatin1() {
        fun decode(b: ByteArray) = decodeString(b, 0, b.size)
        assertEquals("plain ascii", decode("plain ascii".toByteArray()))
        assertEquals("Björk – Jóga", decode("Björk – Jóga".toByteArray(Charsets.UTF_8)))
        // Old clients sent Latin-1: not valid UTF-8, read as Latin-1.
        assertEquals("Café", decode("Café".toByteArray(Charsets.ISO_8859_1)))
    }

    @Test fun sortsMatchTheSimpleDefinitions() {
        fun res(user: String, path: String, size: Long, slot: Boolean, speed: Long, queue: Long, br: Int?, lossless: Boolean) =
            AudioResult(
                user, SearchFile(path, size, "", bitrate = br, sampleRate = if (lossless) 44_100 else null, bitDepth = if (lossless) 16 else null),
                if (lossless) AudioFormat.FLAC else AudioFormat.MP3, slot, speed, queue,
            )
        val items = listOf(
            res("a", "x\\b/Zed.mp3", 5, false, 900, 3, 320, false),
            res("b", "x\\alpha.flac", 9, true, 100, 0, null, true),
            res("c", "y/Beta.mp3", 7, true, 5_000, 9, 128, false),
            res("d", "z\\beta.flac", 9, true, 300, 1, null, true),
            res("e", "Älpha.mp3", 1, false, 1, 0, 192, false),
        )
        assertEquals(
            items.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.file.baseName }).map { it.username },
            ResultProcessor.process(items, AudioFilter(), SortOrder.NAME).map { it.username },
        )
        assertEquals(
            items.sortedWith(compareByDescending<AudioResult> { it.slotFree }.thenByDescending { it.qualityScore }.thenByDescending { it.avgSpeed })
                .map { it.username },
            ResultProcessor.process(items, AudioFilter(), SortOrder.QUALITY).map { it.username },
        )
        assertEquals(
            items.sortedWith(compareBy<AudioResult> { it.queueLength }.thenByDescending { it.avgSpeed }).map { it.username },
            ResultProcessor.process(items, AudioFilter(), SortOrder.QUEUE).map { it.username },
        )
        val files = items.map { FileResult(it.username, it.file, it.slotFree, it.avgSpeed, it.queueLength) }
        assertEquals(
            files.sortedWith(compareByDescending<FileResult> { it.slotFree }.thenByDescending { it.file.size }).map { it.username },
            files.sortedWith(MediaKinds.comparator(SortOrder.SIZE_DESC)).map { it.username },
        )
    }

    @Test fun extensionIsWorkedOutOnceAndShared() {
        val a = SearchFile("@@m\\A.B\\01.FLAC", 1, "")
        val b = SearchFile("@@m\\x\\02.flac", 1, ".Flac")
        assertEquals("flac", a.ext)
        assertTrue(a.ext === b.ext)
        assertEquals("", SearchFile("@@m\\a.b\\noext", 1, "").ext)
    }

    @Test fun quietPeerConnectionIsClosed() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val counts = CopyOnWriteArrayList<String>()
        val pool = PeerPool(
            scope, dialFailureTtlMs = 0, sendServer = {}, ourName = { "me" }, nextToken = { 1 },
            maxLength = { _, _ -> 4096 }, onMessage = { _, _, _, _ -> }, count = { counts += it }, log = {},
            idleTimeoutMs = 300, idleCheckMs = 100,
        )
        val (conn, peer) = connectedPair()
        pool.register("bob", conn)
        assertEquals(1, pool.size)
        withTimeout(5_000) { while (pool.size > 0) delay(20) }
        assertFalse(conn.isOpen)
        assertTrue("peer-idle-close" in counts)
        peer.close(); scope.cancel()
    }

    @Test fun busyPeerConnectionStaysOpen() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val got = CopyOnWriteArrayList<Int>()
        val pool = PeerPool(
            scope, dialFailureTtlMs = 0, sendServer = {}, ourName = { "me" }, nextToken = { 1 },
            maxLength = { _, _ -> 4096 }, onMessage = { _, _, code, _ -> got += code }, count = {}, log = {},
            idleTimeoutMs = 400, idleCheckMs = 100,
        )
        val (conn, peer) = connectedPair()
        pool.register("bob", conn)
        val out = peer.getOutputStream()
        repeat(8) {
            out.write(MessageBuilder.frame(PeerCode.UPLOAD_FAILED, MessageBuilder().str("f").bytes())); out.flush()
            delay(150)
        }
        assertTrue(conn.isOpen)
        assertEquals(8, got.size)
        conn.close(); peer.close(); scope.cancel()
    }

    @Test fun tooManyPeerConnectionsCloseTheLeastRecentlyUsed() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val pool = PeerPool(
            scope, dialFailureTtlMs = 0, sendServer = {}, ourName = { "me" }, nextToken = { 1 },
            maxLength = { _, _ -> 4096 }, onMessage = { _, _, _, _ -> }, count = {}, log = {}, maxConnections = 2,
        )
        val pairs = (1..3).map { connectedPair().also { delay(5) } }
        pairs.forEachIndexed { i, (conn, _) -> pool.register("u$i", conn) }
        withTimeout(5_000) { while (pairs[0].first.isOpen) delay(20) }
        assertTrue(pairs[1].first.isOpen && pairs[2].first.isOpen)
        pairs.forEach { (c, p) -> c.close(); p.close() }
        scope.cancel()
    }

    @Test fun pendingWaitersAreCancelledTogether() = runBlocking {
        val p = Pending<String, Int>()
        val a = p.add("a")
        val shared1 = p.shared("b")
        val shared2 = p.shared("b")
        assertTrue(shared1 === shared2)
        assertTrue(p.complete("a", 1))
        assertEquals(1, a.await())
        p.cancelAll()
        assertTrue(shared1.isCancelled)
        assertEquals(0, p.size)
        if (p.complete("b", 2)) fail("nothing should wait for b any more")
    }

    @Test fun sharedWaiterOutlivesACallerThatGaveUp() = runBlocking {
        val p = Pending<String, Int>()
        val first = p.shared("bob")
        val second = p.shared("bob")
        p.remove("bob", first) // the first caller was cancelled
        assertTrue("the answer still reaches the second caller", p.complete("bob", 7))
        assertEquals(7, second.await())
        val third = p.shared("bob")
        p.remove("bob", third)
        assertEquals(0, p.size)
    }

    @Test fun connectionFromAnEndedSessionIsClosedNotKept() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val pool = PeerPool(
            scope, dialFailureTtlMs = 0, sendServer = {}, ourName = { "me" }, nextToken = { 1 },
            maxLength = { _, _ -> 4096 }, onMessage = { _, _, _, _ -> }, count = {}, log = {},
        )
        val started = pool.epoch
        val (kept, p1) = connectedPair()
        val (replaced, p2) = connectedPair()
        pool.register("bob", replaced, started)
        pool.register("bob", kept, started) // replaces it for sending; both still read
        pool.reset()
        assertFalse("replaced connections are closed too", replaced.isOpen)
        assertFalse(kept.isOpen)
        val (late, p3) = connectedPair()
        assertFalse(pool.register("carol", late, started)) // e.g. a handshake that finished after the end
        assertFalse(late.isOpen)
        assertEquals(0, pool.size)
        listOf(p1, p2, p3).forEach { it.close() }
        scope.cancel()
    }
}
