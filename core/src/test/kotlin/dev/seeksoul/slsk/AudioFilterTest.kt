package dev.seeksoul.slsk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioFilterTest {
    private fun res(
        name: String, size: Long = 10_000_000, bitrate: Int? = null, dur: Int? = 200, vbr: Boolean? = null,
        sr: Int? = null, bd: Int? = null, free: Boolean = true, speed: Long = 100, queue: Long = 0, user: String = "u",
    ): AudioResult {
        val f = SearchFile(name, size, "", bitrate, dur, vbr, sr, bd)
        return AudioResult(user, f, AudioFormat.fromExtension(f.ext)!!, free, speed, queue)
    }

    private val flac = res("A\\x.flac", size = 30_000_000, sr = 44100, bd = 16)
    private val hires = res("A\\y.flac", size = 90_000_000, sr = 96000, bd = 24)
    private val mp3cbr = res("B\\z.mp3", bitrate = 320, vbr = false)
    private val mp3low = res("B\\w.mp3", bitrate = 128, vbr = false, free = false, queue = 50)
    private val mp3vbr = res("C\\v.mp3", bitrate = 245, vbr = true)

    @Test fun losslessOnly() {
        val f = AudioFilter(losslessOnly = true)
        assertTrue(f.matches(flac)); assertFalse(f.matches(mp3cbr))
    }

    @Test fun minBitrateKeepsLossless() {
        val f = AudioFilter(minBitrate = 256)
        assertTrue(f.matches(flac)); assertTrue(f.matches(mp3cbr)); assertFalse(f.matches(mp3low)); assertFalse(f.matches(mp3vbr))
    }

    @Test fun hiResFilters() {
        val f = AudioFilter(minBitDepth = 24, minSampleRate = 88200)
        assertTrue(f.matches(hires)); assertFalse(f.matches(flac)); assertFalse(f.matches(mp3cbr))
    }

    @Test fun exactMatch() {
        val exact = AudioFilter(minBitrate = 256, qualityMatch = QualityMatch.EXACT)
        assertFalse(exact.matches(mp3cbr)) // 320 != 256
        assertTrue(AudioFilter(minBitrate = 320, qualityMatch = QualityMatch.EXACT).matches(mp3cbr))
        assertTrue(AudioFilter(minBitDepth = 16, qualityMatch = QualityMatch.EXACT).matches(flac))
        assertFalse(AudioFilter(minBitDepth = 16, qualityMatch = QualityMatch.EXACT).matches(hires))
        assertTrue(AudioFilter(minBitDepth = 16).matches(hires)) // minimum keeps 24-bit
        assertTrue(AudioFilter(minSampleRate = 44_100, qualityMatch = QualityMatch.EXACT).matches(flac))
        assertFalse(AudioFilter(minSampleRate = 44_100, qualityMatch = QualityMatch.EXACT).matches(hires))
    }

    @Test fun bitrateMode() {
        assertTrue(AudioFilter(bitrateMode = BitrateMode.VBR).matches(mp3vbr))
        assertFalse(AudioFilter(bitrateMode = BitrateMode.VBR).matches(mp3cbr))
        assertTrue(AudioFilter(bitrateMode = BitrateMode.CBR).matches(mp3cbr))
    }

    @Test fun availabilityAndWords() {
        assertFalse(AudioFilter(freeSlotOnly = true).matches(mp3low))
        assertFalse(AudioFilter(maxQueue = 10).matches(mp3low))
        assertTrue(AudioFilter(includeWords = "b z").matches(mp3cbr))
        assertFalse(AudioFilter(excludeWords = "z.mp3").matches(mp3cbr))
    }

    @Test fun cdReadyKeepsOnlyLossless16Bit44k() {
        val f = AudioFilter(cdReady = true)
        assertTrue(f.matches(flac))
        assertTrue(f.matches(res("A\\x.wav", sr = 44100, bd = 16)))
        assertFalse(f.matches(hires))
        assertFalse(f.matches(res("A\\x.flac", sr = 48000, bd = 16)))
        assertFalse(f.matches(res("A\\x.flac", sr = 44100, bd = 24)))
        assertFalse(f.matches(res("A\\x.flac"))) // unknown sample rate / bit depth
        assertFalse(f.matches(res("A\\x.dsf", sr = 44100, bd = 16)))
        assertFalse(f.matches(mp3cbr))
        assertEquals(1, f.activeCount)
    }

    @Test fun formatsAndCount() {
        val f = AudioFilter(formats = setOf(AudioFormat.MP3), freeSlotOnly = true)
        assertEquals(2, f.activeCount)
        assertFalse(f.matches(flac))
    }

    @Test fun qualitySortPutsFreeSlotAndLosslessFirst() {
        val sorted = ResultProcessor.process(listOf(mp3low, mp3cbr, flac, hires), AudioFilter(), SortOrder.QUALITY)
        assertEquals(listOf(hires, flac, mp3cbr, mp3low), sorted)
    }

    @Test fun groupsByUserAndFolder() {
        val groups = ResultProcessor.group(listOf(hires, mp3cbr, flac, mp3vbr))
        assertEquals(listOf("A", "B", "C"), groups.map { it.folder })
        assertEquals(2, groups[0].files.size)
    }
}
