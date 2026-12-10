package dev.seeksoul.slsk

/** When a failed download is tried again without the user asking. */
object RetryPolicy {
    private const val MINUTE = 60_000L

    /** Wait before automatic retry 1, 2, …. After the last one the download stays failed. */
    val delaysMs: List<Long> = listOf(1, 5, 15, 30, 60, 120).map { it * MINUTE }

    /** Wait before the next automatic retry, or null when [attemptsSoFar] used them all. */
    fun nextDelayMs(attemptsSoFar: Int): Long? = delaysMs.getOrNull(attemptsSoFar.coerceAtLeast(0))

    // Refusals about the uploader's limits or state at this moment, as listed under "Transfer
    // Rejection Reasons" in the Nicotine+ protocol notes. Any other reason ("File not shared.",
    // "Banned", a custom message) is final: asking again would not change it.
    private val transientDenials = listOf("too many files", "too many megabytes", "pending shutdown", "user limit of")

    fun isTransientDenial(reason: String): Boolean {
        val r = reason.trim().lowercase()
        return transientDenials.any { r.startsWith(it) }
    }
}

/** Where a downloaded file goes below the download folder. */
object SavePath {
    const val MAX_DEPTH = 6
    private val albumParts = setOf("scans", "scan", "artwork", "art", "covers", "cover", "booklet", "images", "extras")

    /** True for folders that only mean something inside an album folder: "CD1", "Disc 2", "Scans". */
    fun isPartOfAlbum(folder: String): Boolean =
        AlbumGuess.isDiscFolder(folder) || folder.trim().lowercase() in albumParts

    /**
     * Folder names, outermost first, under which to save [filename] (a full remote path).
     *
     * With [baseFolder] (the remote folder the user chose to download) the result starts at that
     * folder's own name and keeps the path below it: `Album`, `Album/CD1`, `Album/Scans`.
     * Without it the file's own folder is used. In both cases a folder such as `CD1` is never the
     * first name: its parent is added, so two albums that both have a `CD1` stay apart.
     */
    fun folders(filename: String, baseFolder: String? = null): List<String> {
        val dirs = segments(filename).dropLast(1)
        if (dirs.isEmpty()) return emptyList()
        val base = baseFolder?.let(::segments).orEmpty()
        val underBase = base.isNotEmpty() && base.size <= dirs.size && dirs.subList(0, base.size) == base
        var root = if (underBase) base.size - 1 else dirs.lastIndex
        while (root > 0 && isPartOfAlbum(dirs[root])) root--
        return dirs.subList(root, dirs.size).take(MAX_DEPTH)
    }

    private fun segments(path: String): List<String> = path.replace('/', '\\').split('\\').filter { it.isNotBlank() }
}
