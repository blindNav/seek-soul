package dev.seeksoul.slsk

/**
 * @property previewable Android can decode it into a thumbnail. The others (vector, layered and camera RAW
 * files, kept for editing) are downloaded as-is and checked by their header only.
 */
enum class ImageFormat(val label: String, val extensions: Set<String>, val previewable: Boolean = true) {
    JPEG("JPG", setOf("jpg", "jpeg", "jfif")),
    PNG("PNG", setOf("png")),
    WEBP("WEBP", setOf("webp")),
    GIF("GIF", setOf("gif")),
    BMP("BMP", setOf("bmp")),
    HEIC("HEIC", setOf("heic", "heif")),
    SVG("SVG", setOf("svg"), previewable = false),
    TIFF("TIFF", setOf("tif", "tiff"), previewable = false),
    PSD("PSD", setOf("psd"), previewable = false),
    /** TIFF-based camera RAW: Adobe DNG, Canon CR2, Nikon NEF, Sony ARW. */
    RAW("RAW", setOf("dng", "cr2", "nef", "arw"), previewable = false);

    companion object {
        private val byExt = entries.flatMap { f -> f.extensions.map { it to f } }.toMap()
        fun fromExtension(ext: String): ImageFormat? = byExt[ext.lowercase()]
    }
}

/** Checks a downloaded file's first bytes against the format its extension claims. */
object ImageMagic {
    /** How many leading bytes [matches] wants (an SVG's root tag can sit after a long XML prolog). */
    const val HEAD_SIZE = 4096

    fun matches(format: ImageFormat, head: ByteArray): Boolean {
        fun at(i: Int, vararg b: Int) = head.size >= i + b.size &&
            b.withIndex().all { (k, v) -> head[i + k].toInt() and 0xFF == v }
        val tiff = at(0, 0x49, 0x49, 0x2A, 0x00) || at(0, 0x4D, 0x4D, 0x00, 0x2A) || // TIFF, little/big endian
            at(0, 0x49, 0x49, 0x2B, 0x00) || at(0, 0x4D, 0x4D, 0x00, 0x2B)           // BigTIFF
        return when (format) {
            ImageFormat.JPEG -> at(0, 0xFF, 0xD8, 0xFF)
            ImageFormat.PNG -> at(0, 0x89, 0x50, 0x4E, 0x47)
            ImageFormat.GIF -> at(0, 0x47, 0x49, 0x46, 0x38)
            ImageFormat.BMP -> at(0, 0x42, 0x4D)
            ImageFormat.WEBP -> at(0, 0x52, 0x49, 0x46, 0x46) && at(8, 0x57, 0x45, 0x42, 0x50)
            ImageFormat.HEIC -> at(4, 0x66, 0x74, 0x79, 0x70) // ISO-BMFF "ftyp" box
            ImageFormat.PSD -> at(0, 0x38, 0x42, 0x50, 0x53) // "8BPS"
            ImageFormat.TIFF, ImageFormat.RAW -> tiff
            ImageFormat.SVG -> isSvgText(head)
        }
    }

    /** True when the header matches any format Android can decode (files are often saved with the wrong one). */
    fun matchesAnyPreviewable(head: ByteArray): Boolean =
        ImageFormat.entries.any { it.previewable && matches(it, head) }

    private fun isSvgText(head: ByteArray): Boolean {
        if (head.any { it.toInt() == 0 }) return false // binary, not XML text
        val text = String(head, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        return text.startsWith("<") && "<svg" in text.lowercase()
    }

    private val activeSvg = Regex("""<script|<foreignobject|javascript:|<[^>]*\son[a-z]+\s*=""", RegexOption.IGNORE_CASE)

    /** True when an SVG can run code if opened in a browser (scripts, event handlers, embedded HTML). */
    fun svgHasActiveContent(svg: String): Boolean = activeSvg.containsMatchIn(svg)
}

/** Fields shared by audio and image hits, used for generic sorting. */
interface PeerFile {
    val username: String
    val file: SearchFile
    val slotFree: Boolean
    val avgSpeed: Long
    val queueLength: Long
}

/**
 * Orders for search results. Written out by hand: compareBy/thenBy box every Long they compare,
 * and sorting 25,000 results takes hundreds of thousands of comparisons.
 */
internal object PeerOrder {
    val SLOT_FREE = Comparator<PeerFile> { a, b -> if (a.slotFree == b.slotFree) 0 else if (a.slotFree) -1 else 1 }
    val FASTEST = Comparator<PeerFile> { a, b -> b.avgSpeed.compareTo(a.avgSpeed) }
    val SHORTEST_QUEUE = Comparator<PeerFile> { a, b -> a.queueLength.compareTo(b.queueLength) }
    val LARGEST = Comparator<PeerFile> { a, b -> b.file.size.compareTo(a.file.size) }
    val SMALLEST = Comparator<PeerFile> { a, b -> a.file.size.compareTo(b.file.size) }
    val NAME = Comparator<PeerFile> { a, b -> SearchFile.BASE_NAME_ORDER.compare(a.file, b.file) }
}

data class ImageResult(
    override val username: String,
    override val file: SearchFile,
    val format: ImageFormat,
    override val slotFree: Boolean,
    override val avgSpeed: Long,
    override val queueLength: Long,
) : PeerFile {
    val key: String = "$username\u0000${file.filename}"
}

data class ImageFilter(
    val formats: Set<ImageFormat> = emptySet(),
    val minSizeKb: Int? = null,
    val freeSlotOnly: Boolean = false,
) {
    val activeCount: Int get() = listOf(formats.isNotEmpty(), minSizeKb != null, freeSlotOnly).count { it }

    fun matches(r: ImageResult): Boolean {
        if (formats.isNotEmpty() && r.format !in formats) return false
        if (minSizeKb != null && r.file.size < minSizeKb * 1024L) return false
        if (freeSlotOnly && !r.slotFree) return false
        return true
    }
}

enum class FileKind { AUDIO, IMAGE, OTHER }

/** Any search hit, whatever its type (the "All files" tab). */
data class FileResult(
    override val username: String,
    override val file: SearchFile,
    override val slotFree: Boolean,
    override val avgSpeed: Long,
    override val queueLength: Long,
) : PeerFile {
    val key: String = "$username\u0000${file.filename}"
    // Read by the filter for every result on every pass: worked out once.
    val kind: FileKind = MediaKinds.kindOf(file)
    val category: FileCategory = MediaKinds.categoryOf(file)
}

/** Broad file groups for the All files tab, by extension. */
enum class FileCategory(val label: String) {
    AUDIO("Music"), IMAGE("Pictures"), VIDEO("Video"), DOCUMENT("Documents"), ARCHIVE("Archives"),
    PROGRAM("Programs"), OTHER("Other"),
}

data class FileFilter(
    /** Lower-case extension without the dot; null shows every type. */
    val extension: String? = null,
    val category: FileCategory? = null,
    val otherOnly: Boolean = false,
    /** Hide programs, installers and scripts ([MediaKinds.isExecutable]). */
    val hidePrograms: Boolean = false,
    val freeSlotOnly: Boolean = false,
    val maxSizeMb: Int? = null,
    /** Only files that report a duration are checked; others pass. */
    val maxDurationSec: Int? = null,
) {
    val activeCount: Int
        get() = listOf(
            extension != null, category != null, otherOnly, hidePrograms, freeSlotOnly, maxSizeMb != null, maxDurationSec != null,
        ).count { it }

    fun matches(r: FileResult): Boolean {
        if (extension != null && r.file.ext != extension) return false
        if (category != null && r.category != category) return false
        if (otherOnly && r.kind != FileKind.OTHER) return false
        if (hidePrograms && MediaKinds.isExecutable(r.file.ext)) return false
        if (freeSlotOnly && !r.slotFree) return false
        if (maxSizeMb != null && r.file.size > maxSizeMb * 1024L * 1024L) return false
        if (maxDurationSec != null) {
            val d = r.file.durationSec
            if (d != null && d > maxDurationSec) return false
        }
        return true
    }
}

object MediaKinds {
    fun isAudio(f: SearchFile) = AudioFormat.fromExtension(f.ext) != null
    fun isImage(f: SearchFile) = ImageFormat.fromExtension(f.ext) != null

    fun kindOf(f: SearchFile): FileKind = when {
        isAudio(f) -> FileKind.AUDIO
        isImage(f) -> FileKind.IMAGE
        else -> FileKind.OTHER
    }

    // .mp4 is not here: SeekSoul treats it as AAC audio (see AudioFormat.AAC).
    private val video = setOf(
        "m4v", "mkv", "avi", "mov", "wmv", "flv", "webm", "mpg", "mpeg", "m2ts", "ts", "vob", "3gp", "ogv",
    )
    private val document = setOf(
        "pdf", "epub", "mobi", "azw3", "djvu", "doc", "docx", "odt", "rtf", "txt", "md", "nfo", "log", "cue",
        "xls", "xlsx", "ods", "csv", "ppt", "pptx", "odp", "htm", "html", "sfv", "m3u", "m3u8", "pls",
    )
    private val archive = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "zst", "cab", "lzh", "arj")

    /** Programs win over other groups, so a macro-enabled document or a disk image counts as a program. */
    fun categoryOf(f: SearchFile): FileCategory {
        val ext = f.ext
        return when {
            isExecutable(ext) -> FileCategory.PROGRAM
            isAudio(f) -> FileCategory.AUDIO
            isImage(f) -> FileCategory.IMAGE
            ext in video -> FileCategory.VIDEO
            ext in document -> FileCategory.DOCUMENT
            ext in archive -> FileCategory.ARCHIVE
            else -> FileCategory.OTHER
        }
    }

    fun toFileResults(resp: SearchResponse): List<FileResult> =
        resp.files.map { FileResult(resp.username, it, resp.slotFree, resp.avgSpeed, resp.queueLength) }

    /** The [limit] most common extensions among [files], most common first (files without one are skipped). */
    fun topExtensions(files: List<FileResult>, limit: Int): List<String> =
        files.mapNotNull { it.file.ext.takeIf(String::isNotEmpty) }
            .groupingBy { it }.eachCount()
            .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(limit).map { it.key }

    /**
     * File types that can run code or install software when opened. Downloading them gets the
     * strongest warning; every non-music, non-picture file gets a warning.
     */
    private val executable = setOf(
        "exe", "msi", "com", "scr", "pif", "bat", "cmd", "ps1", "vbs", "vbe", "js", "jse", "wsf", "hta",
        "lnk", "dll", "sys", "cpl", "jar", "apk", "xapk", "apks", "aab", "sh", "run", "bin", "app", "dmg",
        "pkg", "deb", "rpm", "appimage", "iso", "img", "reg", "docm", "xlsm", "pptm",
    )

    fun isExecutable(ext: String) = ext.lowercase() in executable

    fun toImageResults(resp: SearchResponse): List<ImageResult> = resp.files.mapNotNull { f ->
        val fmt = ImageFormat.fromExtension(f.ext) ?: return@mapNotNull null
        ImageResult(resp.username, f, fmt, resp.slotFree, resp.avgSpeed, resp.queueLength)
    }

    /** Sorting for anything that isn't ranked by audio quality (QUALITY falls back to largest first). */
    @Suppress("UNCHECKED_CAST") // a comparator of PeerFile orders any PeerFile
    fun <T : PeerFile> comparator(order: SortOrder): Comparator<T> = when (order) {
        SortOrder.QUALITY, SortOrder.SIZE_DESC -> PeerOrder.SLOT_FREE then PeerOrder.LARGEST
        SortOrder.SPEED -> PeerOrder.SLOT_FREE then PeerOrder.FASTEST
        SortOrder.QUEUE -> PeerOrder.SHORTEST_QUEUE then PeerOrder.FASTEST
        SortOrder.SIZE_ASC -> PeerOrder.SMALLEST
        SortOrder.NAME -> PeerOrder.NAME
    } as Comparator<T>

    /** True when every plain word of [query] appears in [folder] (words starting with '-' are exclusions). */
    fun folderMatchesQuery(folder: String, query: String): Boolean {
        val path = folder.lowercase()
        val words = query.lowercase().split(' ').filter { it.isNotBlank() }
        return words.filterNot { it.startsWith('-') }.all { it.trim('"', '*') in path } &&
            words.filter { it.startsWith('-') && it.length > 1 }.none { it.drop(1) in path }
    }
}
