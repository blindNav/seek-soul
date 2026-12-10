package dev.seeksoul.slsk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SearchPrefsTest {
    private data class Hit(val user: String, val path: String)
    private val hits = listOf(
        Hit("alice", "Music\\Band\\Banned Phrase Album\\01.flac"),
        Hit("bob", "Music\\Other\\02.flac"),
        Hit("spammer", "Music\\Other\\03.flac"),
        Hit("spammer", "Music\\BANNED phrase\\04.flac"),
    )

    private fun apply(rules: HideRules) = rules.apply(hits, { it.user }, { it.path })

    @Test fun hidesBannedPhrasesAndIgnoredUsers() {
        val v = apply(HideRules(listOf("banned phrase"), setOf("spammer")))
        assertEquals(listOf("bob"), v.items.map { it.user })
        assertEquals(1, v.banned) // spammer's banned file counts as ignored (user rule wins)
        assertEquals(2, v.ignored)
    }

    @Test fun showSwitchesBringResultsBack() {
        assertEquals(2, apply(HideRules(listOf("banned phrase"), setOf("spammer"), showBanned = true)).items.size)
        assertEquals(3, apply(HideRules(listOf("banned phrase"), setOf("spammer"), showIgnored = true)).items.size)
        assertEquals(4, apply(HideRules(listOf("banned phrase"), setOf("spammer"), showBanned = true, showIgnored = true)).items.size)
    }

    @Test fun noRulesKeepsEverything() {
        val v = apply(HideRules(listOf("  ", ""), emptySet()))
        assertEquals(4, v.items.size)
        assertNull(HideRules().reason("x", "anything"))
    }

    @Test fun historyDedupesAndLimits() {
        var h = emptyList<String>()
        h = SearchHistory.add(h, "Boards of Canada")
        h = SearchHistory.add(h, "aphex twin")
        h = SearchHistory.add(h, "  boards of canada ")
        assertEquals(listOf("boards of canada", "aphex twin"), h)
        assertEquals(3, (1..10).fold(emptyList<String>()) { acc, i -> SearchHistory.add(acc, "q$i", max = 3) }.size)
        assertEquals(listOf("aphex twin"), SearchHistory.suggestions(h, "TWIN"))
        assertEquals(emptyList<String>(), SearchHistory.suggestions(h, "aphex twin")) // exact match not suggested
        assertEquals(h, SearchHistory.decode(SearchHistory.encode(h)))
    }

    @Test fun audioFilterRoundTrips() {
        val f = AudioFilter(
            formats = setOf(AudioFormat.FLAC, AudioFormat.WAV), losslessOnly = true, cdReady = true, minBitrate = 256,
            minSampleRate = 44_100, minBitDepth = 16, bitrateMode = BitrateMode.CBR, freeSlotOnly = true, maxQueue = 10,
            minSizeMb = 1, maxSizeMb = 900, minDurationSec = 60, hideUnknownQuality = true,
            qualityMatch = QualityMatch.EXACT, includeWords = "a&b=c d", excludeWords = "live, remix",
        )
        assertEquals(f, FilterCodec.decodeAudio(FilterCodec.encode(f)))
        assertEquals(AudioFilter(), FilterCodec.decodeAudio(FilterCodec.encode(AudioFilter())))
        assertEquals("", FilterCodec.encode(AudioFilter()))
    }

    @Test fun imageAndFileFiltersRoundTrip() {
        val i = ImageFilter(formats = setOf(ImageFormat.SVG, ImageFormat.RAW), minSizeKb = 300, freeSlotOnly = true)
        assertEquals(i, FilterCodec.decodeImage(FilterCodec.encode(i)))
        val f = FileFilter(
            extension = "pdf", category = FileCategory.DOCUMENT, otherOnly = true, hidePrograms = true,
            freeSlotOnly = true, maxSizeMb = 100, maxDurationSec = 600,
        )
        assertEquals(f, FilterCodec.decodeFiles(FilterCodec.encode(f)))
    }

    @Test fun decodingIgnoresUnknownAndBadValues() {
        val f = FilterCodec.decodeAudio("formats=FLAC,NOPE&minBitrate=abc&future=1&lossless=1&garbage")
        assertEquals(AudioFilter(formats = setOf(AudioFormat.FLAC), losslessOnly = true), f)
    }

    @Test fun presetsRoundTripWithoutBuiltIns() {
        val mine = listOf(
            FilterPreset("My\tweird\nname & co", PresetKind.AUDIO, FilterCodec.encode(AudioFilter(cdReady = true))),
            FilterPreset("Scans", PresetKind.IMAGE, FilterCodec.encode(ImageFilter(minSizeKb = 1000))),
        )
        assertEquals(mine, FilterPreset.decodeAll(FilterPreset.encodeAll(mine + FilterPreset.BUILT_IN)))
        assertEquals(emptyList<FilterPreset>(), FilterPreset.decodeAll("BOGUS\tx\ty\nonly-two\tparts"))
    }

    @Test fun builtInPresetsDecodeToWhatTheyName() {
        val cd = FilterPreset.BUILT_IN.first { it.name == "CD-ready" }
        assertEquals(AudioFilter(cdReady = true), FilterCodec.decodeAudio(cd.filter))
        val editable = FilterPreset.BUILT_IN.first { it.name == "Editable" }
        assertEquals(setOf(ImageFormat.SVG, ImageFormat.TIFF, ImageFormat.PSD, ImageFormat.RAW), FilterCodec.decodeImage(editable.filter).formats)
    }

    @Test fun fileCategoriesAndNewFilters() {
        fun r(name: String, size: Long = 1, dur: Int? = null) =
            FileResult("u", SearchFile(name, size, "", durationSec = dur), true, 1, 0)
        assertEquals(FileCategory.PROGRAM, r("a\\setup.exe").category)
        assertEquals(FileCategory.PROGRAM, r("a\\report.docm").category)
        assertEquals(FileCategory.DOCUMENT, r("a\\book.pdf").category)
        assertEquals(FileCategory.ARCHIVE, r("a\\scans.zip").category)
        assertEquals(FileCategory.VIDEO, r("a\\clip.mkv").category)
        assertEquals(FileCategory.AUDIO, r("a\\song.mp4").category) // .mp4 counts as AAC audio
        assertEquals(FileCategory.IMAGE, r("a\\cover.psd").category)
        assertEquals(FileCategory.OTHER, r("a\\thing.xyz").category)

        val mb = 1024L * 1024L
        assertEquals(false, FileFilter(hidePrograms = true).matches(r("a\\setup.exe")))
        assertEquals(false, FileFilter(maxSizeMb = 10).matches(r("a\\big.zip", size = 11 * mb)))
        assertEquals(true, FileFilter(maxSizeMb = 10).matches(r("a\\ok.zip", size = 10 * mb)))
        assertEquals(false, FileFilter(maxDurationSec = 300).matches(r("a\\long.mkv", dur = 301)))
        assertEquals(true, FileFilter(maxDurationSec = 300).matches(r("a\\unknown.mkv"))) // no duration reported
        assertEquals(2, FileFilter(category = FileCategory.DOCUMENT, maxSizeMb = 5).activeCount)
    }
}
