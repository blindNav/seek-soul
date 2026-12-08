package dev.seeksoul.slsk.flac

import dev.seeksoul.slsk.fake.TestSignals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * Fixtures are real libFLAC output (made by FlacFixtureGenerator on Android) of TestSignals audio,
 * so decoded samples can be compared exactly.
 */
class FlacTest {
    private fun fixture(name: String) = javaClass.getResourceAsStream("/flac/$name")!!.readBytes()

    private fun decodeAll(bytes: ByteArray): Pair<FlacStreamInfo, IntArray> {
        val d = FlacDecoder(ByteArrayInputStream(bytes))
        val out = ArrayList<Int>()
        while (true) {
            val f = d.readFrame() ?: break
            for (i in 0 until f.blockSize) for (c in f.samples.indices) out += f.samples[c][i]
        }
        return d.info to out.toIntArray()
    }

    private fun assertDecodesTo(name: String, expected: TestSignals.Pcm) {
        val (info, samples) = decodeAll(fixture(name))
        assertEquals(expected.channels, info.channels)
        assertEquals(expected.bits, info.bitsPerSample)
        assertEquals(expected.frames.toLong(), info.totalSamples)
        assertArrayEquals(name, expected.samples, samples)
        val report = FlacChecker.check(ByteArrayInputStream(fixture(name)))
        assertEquals(FlacIntegrity.Ok(md5Verified = true), report.integrity)
    }

    @Test fun decodesLpcStereo() = assertDecodesTo("stereo16-level5.flac", TestSignals.music(1.5))
    @Test fun decodesMaxCompression() = assertDecodesTo("stereo16-level8.flac", TestSignals.music(1.5, seed = 8))
    @Test fun decodesFixedMono() = assertDecodesTo("mono16-level0.flac", TestSignals.music(1.5, channels = 1, seed = 9))
    @Test fun decodes24Bit() = assertDecodesTo("stereo24-level5.flac", TestSignals.music(1.0, bits = 24, seed = 11))

    @Test fun flippedByteIsDamage() {
        val bytes = fixture("stereo16-level5.flac")
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x10).toByte()
        val i = FlacChecker.check(ByteArrayInputStream(bytes)).integrity
        assertTrue("$i", i is FlacIntegrity.Damaged && i.atSeconds!! in 0.5..1.0)
    }

    @Test fun cutFileIsIncomplete() {
        val bytes = fixture("stereo16-level5.flac")
        val report = FlacChecker.check(ByteArrayInputStream(bytes.copyOf(bytes.size * 6 / 10)))
        val i = report.integrity
        assertTrue("$i", i is FlacIntegrity.Truncated && i.atSeconds in 0.6..1.0 && i.totalSeconds == 1.5)
        assertTrue(report.summary, report.summary.startsWith("Incomplete: audio ends at 0:00 of 0:01"))
    }

    @Test fun wrongMd5() {
        val bytes = fixture("stereo16-level5.flac")
        bytes[30] = (bytes[30].toInt() xor 1).toByte()
        assertEquals(FlacIntegrity.Md5Mismatch, FlacChecker.check(ByteArrayInputStream(bytes)).integrity)
    }

    @Test fun notFlac() {
        val mp3 = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0, 0, 0, 0, 2, 0, 0) + ByteArray(100)
        assertTrue(FlacChecker.check(ByteArrayInputStream(mp3)).integrity is FlacIntegrity.NotFlac)
        assertTrue(FlacChecker.check(ByteArrayInputStream(ByteArray(0))).integrity is FlacIntegrity.NotFlac)
        assertTrue(FlacChecker.check(ByteArrayInputStream("RIFF....WAVE".toByteArray())).integrity is FlacIntegrity.NotFlac)
    }

    @Test fun toleratesId3TagsAroundTheStream() {
        val flac = fixture("mono16-level0.flac")
        val id3v2 = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0, 0, 20) + ByteArray(20)
        val id3v1 = "TAG".toByteArray() + ByteArray(125)
        val r = FlacChecker.check(ByteArrayInputStream(id3v2 + flac + id3v1))
        assertEquals(FlacIntegrity.Ok(md5Verified = true), r.integrity)
    }

    @Test fun lowpassedFlacIsFlaggedAsFake() {
        val r = FlacChecker.check(ByteArrayInputStream(fixture("stereo16-lowpass16k.flac")))
        assertEquals(FlacIntegrity.Ok(md5Verified = true), r.integrity)
        assertEquals(SpectrumVerdict.Kind.LIKELY_LOSSY, r.spectrum!!.kind)
        assertTrue("${r.spectrum}", r.spectrum!!.cutoffHz!! in 15_500..16_250)
        assertTrue(r.summary, r.summary.startsWith("Sound stops at 16.0 kHz") || r.summary.startsWith("Sound stops at 15."))
    }

    @Test fun fullBandFlacLooksGenuine() {
        val r = FlacChecker.check(ByteArrayInputStream(fixture("stereo16-level5.flac")))
        assertEquals(SpectrumVerdict.Kind.GENUINE, r.spectrum!!.kind)
        assertEquals("Verified: audio matches its MD5 signature", r.summary)
    }

    // --- spectrum heuristics on generated PCM (no FLAC needed)

    private fun verdict(pcm: TestSignals.Pcm): SpectrumVerdict {
        val a = SpectrumAnalyzer(pcm.sampleRate)
        val scale = 1.0 / (1 shl (pcm.bits - 1)) / pcm.channels
        for (i in 0 until pcm.frames) {
            var mix = 0L
            for (c in 0 until pcm.channels) mix += pcm.samples[i * pcm.channels + c]
            a.add(mix * scale)
        }
        return a.verdict()
    }

    @Test fun cutoffBands() {
        assertEquals(SpectrumVerdict.Kind.GENUINE, verdict(TestSignals.music(3.0)).kind)
        verdict(TestSignals.music(3.0, lowpassHz = 18_000)).let {
            assertEquals(SpectrumVerdict.Kind.LIKELY_LOSSY, it.kind)
            assertTrue(it.message, it.message.contains("160–256"))
        }
        assertEquals(SpectrumVerdict.Kind.POSSIBLY_LOSSY, verdict(TestSignals.music(3.0, lowpassHz = 19_600)).kind)
        assertEquals(SpectrumVerdict.Kind.GENUINE, verdict(TestSignals.music(3.0, lowpassHz = 20_500)).kind)
    }

    @Test fun hiResUpsampledFromCd() {
        val v = verdict(TestSignals.music(2.0, sampleRate = 96_000, lowpassHz = 21_000))
        assertEquals(SpectrumVerdict.Kind.UPSAMPLED, v.kind)
        assertEquals(SpectrumVerdict.Kind.GENUINE, verdict(TestSignals.music(2.0, sampleRate = 96_000)).kind)
    }

    @Test fun silenceIsInconclusive() {
        val silent = TestSignals.Pcm(44_100, 2, 16, IntArray(44_100 * 2 * 5))
        assertEquals(SpectrumVerdict.Kind.INCONCLUSIVE, verdict(silent).kind)
    }
}
