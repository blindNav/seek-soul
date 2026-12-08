package dev.seeksoul.slsk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    @Test
    fun loginFrameLayout() {
        val bytes = Messages.login("alice", "pw")
        val r = MessageReader(bytes)
        assertEquals((bytes.size - 4).toLong(), r.u32())
        assertEquals(ServerCode.LOGIN, r.i32())
        assertEquals("alice", r.str())
        assertEquals("pw", r.str())
        assertEquals(160L, r.u32())
        assertEquals(Messages.md5Hex("alicepw"), r.str())
        assertEquals(1L, r.u32())
        assertEquals(0, r.remaining)
    }

    @Test
    fun md5MatchesKnownVector() {
        assertEquals("900150983cd24fb0d6963f7d28e17f72", Messages.md5Hex("abc"))
    }

    @Test
    fun ipDecodesBigEndianValue() {
        // 192.168.1.20 sent as u32 0xC0A80114 in little-endian byte order.
        val r = MessageReader(MessageBuilder().u32(0xC0A80114L).bytes())
        assertEquals("192.168.1.20", r.ip())
    }

    @Test
    fun peerInitFrame() {
        val r = MessageReader(Messages.peerInit("bob", "P"))
        r.u32()
        assertEquals(PeerInitCode.PEER_INIT, r.u8())
        assertEquals("bob", r.str())
        assertEquals("P", r.str())
        assertEquals(0, r.i32())
    }

    @Test
    fun latin1Fallback() {
        val raw = byteArrayOf(4, 0, 0, 0, 'c'.code.toByte(), 'a'.code.toByte(), 'f'.code.toByte(), 0xE9.toByte())
        assertEquals("café", MessageReader(raw).str())
    }

    @Test
    fun parsesSearchResponse() {
        fun file(b: MessageBuilder, name: String, size: Long, attrs: List<Pair<Int, Int>>) {
            b.u8(1).str(name).u64(size).str("").u32(attrs.size)
            attrs.forEach { (c, v) -> b.u32(c).u32(v) }
        }
        val b = MessageBuilder().str("carol").u32(42).u32(2)
        file(b, "@@music\\Artist\\Album\\01 Song.flac", 30_000_000, listOf(1 to 240, 4 to 96000, 5 to 24))
        file(b, "@@music\\Artist\\Album\\cover.jpg", 100_000, emptyList())
        b.bool(true).u32(500_000).u32(3).u32(0)
        b.u32(1)
        file(b, "@@music\\Artist\\Other\\02 B.mp3", 8_000_000, listOf(0 to 320, 1 to 200, 2 to 0))

        val resp = Messages.parseSearchResponse(deflate(b.bytes()))
        assertEquals("carol", resp.username)
        assertEquals(42, resp.token)
        assertEquals(3, resp.files.size)
        assertTrue(resp.slotFree)
        assertEquals(500_000L, resp.avgSpeed)
        assertEquals(3L, resp.queueLength)

        val flac = resp.files[0]
        assertEquals("flac", flac.ext)
        assertEquals(96000, flac.sampleRate)
        assertEquals(24, flac.bitDepth)
        assertEquals("@@music\\Artist\\Album", flac.folder)
        assertEquals("01 Song.flac", flac.baseName)
        assertNull(flac.bitrate)

        val mp3 = resp.files[2]
        assertTrue(mp3.isPrivate)
        assertEquals(320, mp3.bitrate)
        assertEquals(false, mp3.vbr)

        val audio = ResultProcessor.toAudioResults(resp)
        assertEquals(2, audio.size) // jpg dropped
        assertEquals(1000, audio[0].effectiveBitrate) // 30MB * 8 / 240s
        assertEquals("24-bit / 96 kHz", audio[0].qualityLabel)
    }

    @Test
    fun transferRequestUploadDirection() {
        val payload = MessageBuilder().u32(1).u32(7).str("a\\b.flac").u64(1234).bytes()
        val req = Messages.parseTransferRequest(MessageReader(payload))
        assertEquals(1, req.direction)
        assertEquals(7, req.token)
        assertEquals(1234L, req.size)
    }

    @Test
    fun transferResponseDenied() {
        val r = MessageReader(Messages.transferResponse(9, false, "Cancelled"))
        r.u32(); assertEquals(PeerCode.TRANSFER_RESPONSE, r.i32())
        assertEquals(9, r.i32())
        assertFalse(r.bool())
        assertEquals("Cancelled", r.str())
    }
}
