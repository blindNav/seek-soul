package dev.seeksoul.slsk

import java.net.URLDecoder
import java.net.URLEncoder

enum class HideReason { BANNED_PHRASE, IGNORED_USER }

/** What [HideRules.apply] kept, and how many results each rule matched (whether or not they are shown). */
data class Visible<T>(val items: List<T>, val banned: Int, val ignored: Int)

/**
 * Hides results the server asked clients not to show (excluded search phrases, matched case-insensitively
 * anywhere in the file path) and results from users the user ignored. Each rule has its own "show anyway" switch.
 */
class HideRules(
    phrases: List<String> = emptyList(),
    private val ignoredUsers: Set<String> = emptySet(),
    val showBanned: Boolean = false,
    val showIgnored: Boolean = false,
) {
    private val phrases = phrases.map { it.lowercase().trim() }.filter { it.isNotEmpty() }.distinct()

    fun reason(username: String, path: String): HideReason? = when {
        username in ignoredUsers -> HideReason.IGNORED_USER
        hasPhrase(path) -> HideReason.BANNED_PHRASE
        else -> null
    }

    /**
     * Results are filtered again every few hundred milliseconds while a search runs, so each
     * path's answer is kept: a path is lower-cased and checked against the phrases once.
     */
    private val phraseHits = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private fun hasPhrase(path: String): Boolean {
        if (phrases.isEmpty()) return false
        phraseHits[path]?.let { return it }
        val p = path.lowercase()
        val hit = phrases.any { it in p }
        if (phraseHits.size >= MAX_CACHED) phraseHits.clear()
        phraseHits[path] = hit
        return hit
    }

    private companion object {
        const val MAX_CACHED = 200_000
    }

    fun <T> apply(items: List<T>, username: (T) -> String, path: (T) -> String): Visible<T> {
        if (phrases.isEmpty() && ignoredUsers.isEmpty()) return Visible(items, 0, 0)
        var banned = 0
        var ignored = 0
        val kept = items.filter {
            when (reason(username(it), path(it))) {
                null -> true
                HideReason.BANNED_PHRASE -> { banned++; showBanned }
                HideReason.IGNORED_USER -> { ignored++; showIgnored }
            }
        }
        return Visible(kept, banned, ignored)
    }
}

/** Recent searches, most recent first, without case-insensitive duplicates. */
object SearchHistory {
    const val MAX = 30

    fun add(history: List<String>, query: String, max: Int = MAX): List<String> {
        val q = query.trim()
        if (q.isEmpty()) return history
        return (listOf(q) + history.filterNot { it.equals(q, ignoreCase = true) }).take(max)
    }

    /** History entries containing [typed] (all of them when it is blank), excluding an exact match. */
    fun suggestions(history: List<String>, typed: String, limit: Int = 8): List<String> {
        val t = typed.trim()
        return history.filter { t.isEmpty() || (it.contains(t, ignoreCase = true) && !it.equals(t, ignoreCase = true)) }
            .take(limit)
    }

    fun encode(history: List<String>): String = history.joinToString("\n") { it.replace('\n', ' ') }
    fun decode(s: String?): List<String> = s.orEmpty().split('\n').filter { it.isNotBlank() }
}

enum class PresetKind { AUDIO, IMAGE, FILES }

/** A named filter. [filter] is the encoded form from [FilterCodec]. */
data class FilterPreset(val name: String, val kind: PresetKind, val filter: String, val builtIn: Boolean = false) {
    companion object {
        val BUILT_IN: List<FilterPreset> = listOf(
            FilterPreset("CD-ready", PresetKind.AUDIO, FilterCodec.encode(AudioFilter(cdReady = true)), builtIn = true),
            FilterPreset(
                "Hi-res lossless", PresetKind.AUDIO,
                FilterCodec.encode(AudioFilter(losslessOnly = true, minBitDepth = 24)), builtIn = true,
            ),
            FilterPreset(
                "MP3 320", PresetKind.AUDIO,
                FilterCodec.encode(AudioFilter(formats = setOf(AudioFormat.MP3), minBitrate = 320)), builtIn = true,
            ),
            FilterPreset(
                "Covers", PresetKind.IMAGE,
                FilterCodec.encode(ImageFilter(formats = setOf(ImageFormat.JPEG, ImageFormat.PNG), minSizeKb = 300)), builtIn = true,
            ),
            FilterPreset(
                "Editable", PresetKind.IMAGE,
                FilterCodec.encode(ImageFilter(formats = ImageFormat.entries.filterNot { it.previewable }.toSet())), builtIn = true,
            ),
            FilterPreset(
                "Documents", PresetKind.FILES,
                FilterCodec.encode(FileFilter(category = FileCategory.DOCUMENT)), builtIn = true,
            ),
            FilterPreset(
                "No programs", PresetKind.FILES,
                FilterCodec.encode(FileFilter(hidePrograms = true)), builtIn = true,
            ),
        )

        /** One preset per line: kind, name and filter, each URL-encoded and tab-separated. */
        fun encodeAll(presets: List<FilterPreset>): String =
            presets.filterNot { it.builtIn }.joinToString("\n") { listOf(it.kind.name, enc(it.name), enc(it.filter)).joinToString("\t") }

        fun decodeAll(s: String?): List<FilterPreset> = s.orEmpty().split('\n').mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size != 3) return@mapNotNull null
            val kind = runCatching { PresetKind.valueOf(parts[0]) }.getOrNull() ?: return@mapNotNull null
            FilterPreset(dec(parts[1]), kind, dec(parts[2]))
        }
    }
}

private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
private fun dec(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault("")

/**
 * Turns filters into short `key=value&...` strings for saved presets, and back. Unknown keys and bad values are
 * skipped, so presets saved by an older or newer version still load.
 */
object FilterCodec {
    private fun join(map: Map<String, String?>): String =
        map.filterValues { it != null }.entries.joinToString("&") { "${it.key}=${enc(it.value!!)}" }

    private fun split(s: String): Map<String, String> = s.split('&').mapNotNull { part ->
        val i = part.indexOf('=')
        if (i <= 0) null else part.substring(0, i) to dec(part.substring(i + 1))
    }.toMap()

    private inline fun <reified E : Enum<E>> enums(v: String?): Set<E> =
        v.orEmpty().split(',').mapNotNull { n -> runCatching { enumValueOf<E>(n) }.getOrNull() }.toSet()

    private fun <E : Enum<E>> names(set: Set<E>) = set.takeIf { it.isNotEmpty() }?.joinToString(",") { it.name }
    private fun flag(b: Boolean) = if (b) "1" else null

    fun encode(f: AudioFilter): String = join(
        mapOf(
            "formats" to names(f.formats), "lossless" to flag(f.losslessOnly), "cd" to flag(f.cdReady),
            "minBitrate" to f.minBitrate?.toString(), "minSampleRate" to f.minSampleRate?.toString(),
            "minBitDepth" to f.minBitDepth?.toString(),
            "bitrateMode" to f.bitrateMode.takeIf { it != BitrateMode.ANY }?.name,
            "freeSlot" to flag(f.freeSlotOnly), "maxQueue" to f.maxQueue?.toString(),
            "minSizeMb" to f.minSizeMb?.toString(), "maxSizeMb" to f.maxSizeMb?.toString(),
            "minDuration" to f.minDurationSec?.toString(), "hideUnknown" to flag(f.hideUnknownQuality),
            "match" to f.qualityMatch.takeIf { it != QualityMatch.MINIMUM }?.name,
            "include" to f.includeWords.ifBlank { null }, "exclude" to f.excludeWords.ifBlank { null },
        ),
    )

    fun decodeAudio(s: String): AudioFilter {
        val m = split(s)
        return AudioFilter(
            formats = enums(m["formats"]),
            losslessOnly = m["lossless"] == "1",
            cdReady = m["cd"] == "1",
            minBitrate = m["minBitrate"]?.toIntOrNull(),
            minSampleRate = m["minSampleRate"]?.toIntOrNull(),
            minBitDepth = m["minBitDepth"]?.toIntOrNull(),
            bitrateMode = m["bitrateMode"]?.let { runCatching { BitrateMode.valueOf(it) }.getOrNull() } ?: BitrateMode.ANY,
            freeSlotOnly = m["freeSlot"] == "1",
            maxQueue = m["maxQueue"]?.toIntOrNull(),
            minSizeMb = m["minSizeMb"]?.toIntOrNull(),
            maxSizeMb = m["maxSizeMb"]?.toIntOrNull(),
            minDurationSec = m["minDuration"]?.toIntOrNull(),
            hideUnknownQuality = m["hideUnknown"] == "1",
            qualityMatch = m["match"]?.let { runCatching { QualityMatch.valueOf(it) }.getOrNull() } ?: QualityMatch.MINIMUM,
            includeWords = m["include"].orEmpty(),
            excludeWords = m["exclude"].orEmpty(),
        )
    }

    fun encode(f: ImageFilter): String = join(
        mapOf("formats" to names(f.formats), "minSizeKb" to f.minSizeKb?.toString(), "freeSlot" to flag(f.freeSlotOnly)),
    )

    fun decodeImage(s: String): ImageFilter {
        val m = split(s)
        return ImageFilter(
            formats = enums(m["formats"]),
            minSizeKb = m["minSizeKb"]?.toIntOrNull(),
            freeSlotOnly = m["freeSlot"] == "1",
        )
    }

    fun encode(f: FileFilter): String = join(
        mapOf(
            "ext" to f.extension, "category" to f.category?.name, "other" to flag(f.otherOnly),
            "noPrograms" to flag(f.hidePrograms), "freeSlot" to flag(f.freeSlotOnly),
            "maxSizeMb" to f.maxSizeMb?.toString(), "maxDuration" to f.maxDurationSec?.toString(),
        ),
    )

    fun decodeFiles(s: String): FileFilter {
        val m = split(s)
        return FileFilter(
            extension = m["ext"]?.ifBlank { null },
            category = m["category"]?.let { runCatching { FileCategory.valueOf(it) }.getOrNull() },
            otherOnly = m["other"] == "1",
            hidePrograms = m["noPrograms"] == "1",
            freeSlotOnly = m["freeSlot"] == "1",
            maxSizeMb = m["maxSizeMb"]?.toIntOrNull(),
            maxDurationSec = m["maxDuration"]?.toIntOrNull(),
        )
    }
}
