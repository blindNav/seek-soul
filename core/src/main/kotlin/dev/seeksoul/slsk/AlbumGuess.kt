package dev.seeksoul.slsk

/** Artist + album to look up cover art for. */
data class AlbumQuery(val artist: String, val album: String) {
    val key: String get() = "${artist.lowercase()}\u0000${album.lowercase()}"
}

/**
 * Guesses artist and album from a Soulseek folder path such as
 * `@@share\Music\Boards of Canada\Geogaddi (2002) [FLAC]\01 Ready Lets Go.flac` or
 * `Music\Boards of Canada - Geogaddi [2002] 24-96`.
 */
object AlbumGuess {
    private val discFolder = Regex(
        """^(\d+\s*(["']|inch)?\s*)?(cd|disc|disk|vinyl|lp|side|vol\.?|volume)\s*[-_.]?\s*([0-9]+|[a-d])\b.*$""",
        RegexOption.IGNORE_CASE,
    )
    private val brackets = Regex("""\s*[\[({][^\])}]*[\])}]""")
    private val whitespace = Regex("""\s+""")
    private val leadingYear = Regex("""^\(?(19|20)\d{2}\)?\s*[-.]?\s*""")
    private val trailingJunk = Regex(
        """\s*[-_.]?\s*\b(flac|mp3|320|v0|v2|web|cd|vinyl|lossless|hi-?res|24\s*-?\s*bit|16\s*-?\s*bit|24-\d{2,3}|16-44|(19|20)\d{2})\b.*$""",
        RegexOption.IGNORE_CASE,
    )
    private val genericFolders = setOf(
        "music", "mp3", "flac", "albums", "album", "audio", "downloads", "download", "complete", "shared",
        "share", "my music", "musique", "musik", "music library", "lossless", "new", "new songs", "various", "va",
    )

    /** True for a folder that holds one disc or side of an album: "CD1", "Disc 2", "Side A". */
    fun isDiscFolder(name: String): Boolean = discFolder.matches(name.trim())

    fun fromPath(path: String): AlbumQuery? {
        val parts = path.replace('/', '\\').split('\\').filter { it.isNotBlank() }
        if (parts.size < 2) return null
        // Folder segments only (drop the file name), skipping disc folders like "CD1".
        val folders = parts.dropLast(1).toMutableList()
        while (folders.isNotEmpty() && discFolder.matches(folders.last().trim())) folders.removeAt(folders.lastIndex)
        val albumFolder = folders.lastOrNull() ?: return null

        val yearPrefixed = leadingYear.containsMatchIn(albumFolder.trim()) &&
            albumFolder.trim().substringBefore(" - ").trim('(', ')', ' ').all(Char::isDigit)
        val (rawArtist, rawAlbum) = if (albumFolder.contains(" - ") && !yearPrefixed) {
            albumFolder.substringBefore(" - ") to albumFolder.substringAfter(" - ")
        } else {
            val parent = folders.getOrNull(folders.lastIndex - 1) ?: return null
            parent to albumFolder
        }
        val artist = clean(rawArtist)
        val album = clean(leadingYear.replace(rawAlbum.trim(), ""))
        if (artist.length < 2 || album.length < 2) return null
        if (artist.lowercase() in genericFolders || artist.startsWith("@@")) return null
        return AlbumQuery(artist, album)
    }

    fun clean(s: String): String = s
        .replace(brackets, "")
        .replace(trailingJunk, "")
        .replace('_', ' ')
        .replace(whitespace, " ")
        .trim(' ', '-', '.')
}
