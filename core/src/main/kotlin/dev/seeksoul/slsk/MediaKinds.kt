package dev.seeksoul.slsk

enum class ImageFormat(val label: String, val extensions: Set<String>) {
    JPEG("JPG", setOf("jpg", "jpeg", "jfif")),
    PNG("PNG", setOf("png")),
    WEBP("WEBP", setOf("webp")),
    GIF("GIF", setOf("gif")),
    BMP("BMP", setOf("bmp")),
    HEIC("HEIC", setOf("heic", "heif"));

    companion object {
        private val byExt = entries.flatMap { f -> f.extensions.map { it to f } }.toMap()
        fun fromExtension(ext: String): ImageFormat? = byExt[ext.lowercase()]
    }
}

/** Fields shared by audio and image hits, used for generic sorting. */
interface PeerFile {
    val username: String
    val file: SearchFile
    val slotFree: Boolean
    val avgSpeed: Long
    val queueLength: Long
}

data class ImageResult(
    override val username: String,
    override val file: SearchFile,
    val format: ImageFormat,
    override val slotFree: Boolean,
    override val avgSpeed: Long,
    override val queueLength: Long,
) : PeerFile {
    val key: String get() = "$username\u0000${file.filename}"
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

object MediaKinds {
    fun isAudio(f: SearchFile) = AudioFormat.fromExtension(f.ext) != null
    fun isImage(f: SearchFile) = ImageFormat.fromExtension(f.ext) != null

    fun toImageResults(resp: SearchResponse): List<ImageResult> = resp.files.mapNotNull { f ->
        val fmt = ImageFormat.fromExtension(f.ext) ?: return@mapNotNull null
        ImageResult(resp.username, f, fmt, resp.slotFree, resp.avgSpeed, resp.queueLength)
    }

    /** Sorting for anything that isn't ranked by audio quality (QUALITY falls back to largest first). */
    fun <T : PeerFile> comparator(order: SortOrder): Comparator<T> = when (order) {
        SortOrder.QUALITY, SortOrder.SIZE_DESC -> compareByDescending<T> { it.slotFree }.thenByDescending { it.file.size }
        SortOrder.SPEED -> compareByDescending<T> { it.slotFree }.thenByDescending { it.avgSpeed }
        SortOrder.QUEUE -> compareBy<T> { it.queueLength }.thenByDescending { it.avgSpeed }
        SortOrder.SIZE_ASC -> compareBy { it.file.size }
        SortOrder.NAME -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.file.baseName }
    }

    /** True when every plain word of [query] appears in [folder] (words starting with '-' are exclusions). */
    fun folderMatchesQuery(folder: String, query: String): Boolean {
        val path = folder.lowercase()
        val words = query.lowercase().split(' ').filter { it.isNotBlank() }
        return words.filterNot { it.startsWith('-') }.all { it.trim('"', '*') in path } &&
            words.filter { it.startsWith('-') && it.length > 1 }.none { it.drop(1) in path }
    }
}
