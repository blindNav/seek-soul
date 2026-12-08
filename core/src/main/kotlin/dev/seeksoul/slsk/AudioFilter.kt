package dev.seeksoul.slsk

enum class AudioFormat(val label: String, val extensions: Set<String>, val lossless: Boolean) {
    FLAC("FLAC", setOf("flac"), true),
    MP3("MP3", setOf("mp3"), false),
    AAC("AAC/M4A", setOf("m4a", "aac", "mp4"), false),
    OGG("OGG", setOf("ogg", "oga"), false),
    OPUS("Opus", setOf("opus"), false),
    WAV("WAV", setOf("wav"), true),
    AIFF("AIFF", setOf("aif", "aiff", "aifc"), true),
    ALAC_APE("APE", setOf("ape"), true),
    WAVPACK("WavPack", setOf("wv"), true),
    DSD("DSD", setOf("dsf", "dff"), true),
    WMA("WMA", setOf("wma"), false);

    companion object {
        private val byExt = entries.flatMap { f -> f.extensions.map { it to f } }.toMap()
        fun fromExtension(ext: String): AudioFormat? = byExt[ext.lowercase()]
    }
}

enum class BitrateMode { ANY, CBR, VBR }

/** How bitrate / sample rate / bit depth values are compared: at least the value, or exactly it. */
enum class QualityMatch(val label: String) { MINIMUM("Minimum"), EXACT("Exact") }

enum class SortOrder(val label: String) {
    QUALITY("Best quality"),
    SPEED("Fastest"),
    QUEUE("Shortest queue"),
    SIZE_DESC("Largest"),
    SIZE_ASC("Smallest"),
    NAME("Name"),
}

/** A single audio search hit with the uploader's stats attached. */
data class AudioResult(
    override val username: String,
    override val file: SearchFile,
    val format: AudioFormat,
    override val slotFree: Boolean,
    override val avgSpeed: Long,
    override val queueLength: Long,
) : PeerFile {
    val key: String get() = "$username\u0000${file.filename}"

    /** Reported bitrate, or one estimated from size/duration (common for FLAC). */
    val effectiveBitrate: Int? = file.bitrate ?: file.durationSec?.takeIf { it > 0 }?.let {
        ((file.size * 8) / it / 1000).toInt()
    }

    val qualityScore: Long
        get() = if (format.lossless) {
            1_000_000L + (file.bitDepth ?: 16) * 10_000L + (file.sampleRate ?: 44_100) / 10
        } else {
            (effectiveBitrate ?: 0).toLong()
        }

    val qualityLabel: String
        get() = when {
            format.lossless && (file.bitDepth != null || file.sampleRate != null) ->
                "${file.bitDepth ?: "?"}-bit / ${formatKhz(file.sampleRate)}"
            format.lossless -> effectiveBitrate?.let { "$it kbps" } ?: "Lossless"
            effectiveBitrate != null -> "$effectiveBitrate kbps" + if (file.vbr == true) " VBR" else ""
            else -> "?"
        }

    companion object {
        fun formatKhz(hz: Int?): String = when {
            hz == null -> "? kHz"
            hz % 1000 == 0 -> "${hz / 1000} kHz"
            else -> "%.1f kHz".format(hz / 1000.0)
        }
    }
}

data class AudioFilter(
    val formats: Set<AudioFormat> = emptySet(),
    val losslessOnly: Boolean = false,
    /**
     * Only lossless PCM files that report exactly 16-bit / 44.1 kHz (audio CD format), so they
     * can be burned without resampling or dithering. Files that don't report both values are dropped.
     */
    val cdReady: Boolean = false,
    /** kbps; applies to lossy files only (lossless always passes). */
    val minBitrate: Int? = null,
    val minSampleRate: Int? = null,
    val minBitDepth: Int? = null,
    val bitrateMode: BitrateMode = BitrateMode.ANY,
    val freeSlotOnly: Boolean = false,
    val maxQueue: Int? = null,
    val minSizeMb: Int? = null,
    val maxSizeMb: Int? = null,
    val minDurationSec: Int? = null,
    val hideUnknownQuality: Boolean = false,
    val qualityMatch: QualityMatch = QualityMatch.MINIMUM,
    val includeWords: String = "",
    val excludeWords: String = "",
) {
    /** Number of non-default criteria, for the filter badge. */
    val activeCount: Int
        get() = listOf(
            formats.isNotEmpty(), losslessOnly, cdReady, minBitrate != null, minSampleRate != null, minBitDepth != null,
            bitrateMode != BitrateMode.ANY, freeSlotOnly, maxQueue != null, minSizeMb != null, maxSizeMb != null,
            minDurationSec != null, hideUnknownQuality, includeWords.isNotBlank(), excludeWords.isNotBlank(),
        ).count { it }

    fun matches(r: AudioResult): Boolean {
        val f = r.file
        if (formats.isNotEmpty() && r.format !in formats) return false
        if (losslessOnly && !r.format.lossless) return false
        if (cdReady && !isCdReady(r)) return false
        if (minBitrate != null && !r.format.lossless) {
            val br = r.effectiveBitrate ?: return false
            if (!fits(br, minBitrate)) return false
        }
        // Unknown sample rate / bit depth never satisfies an explicit value.
        if (minSampleRate != null && !fits(f.sampleRate ?: return false, minSampleRate)) return false
        if (minBitDepth != null && !fits(f.bitDepth ?: return false, minBitDepth)) return false
        when (bitrateMode) {
            BitrateMode.ANY -> Unit
            BitrateMode.CBR -> if (r.format.lossless || f.vbr != false) return false
            BitrateMode.VBR -> if (r.format.lossless || f.vbr != true) return false
        }
        if (hideUnknownQuality && r.effectiveBitrate == null && f.sampleRate == null) return false
        if (freeSlotOnly && !r.slotFree) return false
        if (maxQueue != null && r.queueLength > maxQueue) return false
        val mb = f.size / (1024.0 * 1024.0)
        if (minSizeMb != null && mb < minSizeMb) return false
        if (maxSizeMb != null && mb > maxSizeMb) return false
        if (minDurationSec != null && (f.durationSec ?: 0) < minDurationSec) return false
        if (includeWords.isNotBlank() || excludeWords.isNotBlank()) {
            val path = f.filename.lowercase()
            if (words(includeWords).any { it !in path }) return false
            if (words(excludeWords).any { it in path }) return false
        }
        return true
    }

    private fun isCdReady(r: AudioResult) =
        r.format.lossless && r.format != AudioFormat.DSD &&
            r.file.bitDepth == CD_BIT_DEPTH && r.file.sampleRate == CD_SAMPLE_RATE

    private fun fits(value: Int, wanted: Int) =
        if (qualityMatch == QualityMatch.EXACT) value == wanted else value >= wanted

    private fun words(s: String) = s.lowercase().split(' ', ',').filter { it.isNotBlank() }

    companion object {
        const val CD_BIT_DEPTH = 16
        const val CD_SAMPLE_RATE = 44_100
    }
}

/** Results from one user in one remote folder (usually an album). */
data class FolderGroup(
    val username: String,
    val folder: String,
    val files: List<AudioResult>,
) {
    val key: String get() = "$username\u0000$folder"
    val name: String get() = folder.substringAfterLast('\\').substringAfterLast('/').ifEmpty { folder }
    val totalSize: Long get() = files.sumOf { it.file.size }
    val best: AudioResult get() = files.maxBy { it.qualityScore }
    val slotFree: Boolean get() = files.first().slotFree
    val avgSpeed: Long get() = files.first().avgSpeed
    val queueLength: Long get() = files.first().queueLength
    val formats: Set<AudioFormat> get() = files.mapTo(linkedSetOf()) { it.format }
}

object ResultProcessor {
    /** Converts raw responses into audio-only results (non-audio files are dropped). */
    fun toAudioResults(resp: SearchResponse): List<AudioResult> = resp.files.mapNotNull { f ->
        val fmt = AudioFormat.fromExtension(f.ext) ?: return@mapNotNull null
        AudioResult(resp.username, f, fmt, resp.slotFree, resp.avgSpeed, resp.queueLength)
    }

    fun comparator(order: SortOrder): Comparator<AudioResult> = when (order) {
        // Free slot first, then quality, then speed.
        SortOrder.QUALITY -> compareByDescending<AudioResult> { it.slotFree }
            .thenByDescending { it.qualityScore }.thenByDescending { it.avgSpeed }
        SortOrder.SPEED -> compareByDescending<AudioResult> { it.slotFree }.thenByDescending { it.avgSpeed }
        SortOrder.QUEUE -> compareBy<AudioResult> { it.queueLength }.thenByDescending { it.avgSpeed }
        SortOrder.SIZE_DESC -> compareByDescending { it.file.size }
        SortOrder.SIZE_ASC -> compareBy { it.file.size }
        SortOrder.NAME -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.file.baseName }
    }

    fun process(all: List<AudioResult>, filter: AudioFilter, order: SortOrder): List<AudioResult> =
        all.filter(filter::matches).sortedWith(comparator(order))

    fun group(sorted: List<AudioResult>): List<FolderGroup> =
        sorted.groupBy { it.username to it.file.folder }
            // groupBy keeps first-occurrence order, so groups follow their best-ranked file.
            .map { (k, v) -> FolderGroup(k.first, k.second, v.sortedBy { it.file.filename.lowercase() }) }
}
