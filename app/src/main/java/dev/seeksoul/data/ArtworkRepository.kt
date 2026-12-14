package dev.seeksoul.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import dev.seeksoul.slsk.AlbumGuess
import dev.seeksoul.slsk.AlbumQuery
import dev.seeksoul.slsk.Messages
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Album art loader. Order:
 *  1. Picture embedded in a downloaded file (MP3 ID3, FLAC, M4A), read locally.
 *  2. Cover Art Archive, found through a MusicBrainz search on artist + album, if online lookup is on.
 *
 * Images only ever go through Android's BitmapFactory, are size-capped, and are cached in memory
 * and in the app's cache folder (misses too, so we don't hammer MusicBrainz).
 */
class ArtworkRepository(private val context: Context, private val settings: SettingsRepository) {
    private val memory = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val diskDir = File(context.cacheDir, "artwork").apply { mkdirs() }
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Bitmap?>>()
    private val mbLock = Mutex()

    /** True once a saved song couldn't be opened because the app lost access to it (e.g. after a reinstall). */
    private val _needsMediaPermission = MutableStateFlow(false)
    val needsMediaPermission: StateFlow<Boolean> = _needsMediaPermission.asStateFlow()

    /** Bumped when access changes so screens retry art that failed. */
    private val _generation = MutableStateFlow(0)
    val generation: StateFlow<Int> = _generation.asStateFlow()

    fun onMediaPermissionChanged(granted: Boolean) {
        if (granted) {
            _needsMediaPermission.value = false
            _generation.value++
        }
    }

    /** Thrown when a lookup failed for a reason that may go away; such failures are not cached. */
    private class TransientArtError : Exception()
    private var lastMbCall = 0L

    /** Art for a finished download: embedded picture, then tags/path → online. */
    suspend fun forDownloadedFile(savedUri: String, remotePath: String): Bitmap? =
        load("file:$savedUri") {
            val (embedded, tags) = readEmbedded(Uri.parse(savedUri))
            embedded ?: (tags ?: AlbumGuess.fromPath(remotePath))?.let { onlineUncached(it) }
        }

    /** Thumbnail of a downloaded picture. */
    suspend fun forLocalImage(savedUri: String): Bitmap? = load("img:$savedUri") {
        val uri = Uri.parse(savedUri)
        try {
            context.contentResolver.openInputStream(uri)?.use { it.readCapped(MAX_LOCAL_IMAGE_BYTES) }?.let(::decode)
        } catch (e: java.io.FileNotFoundException) {
            null // deleted: a real miss, remembered
        } catch (e: SecurityException) {
            if (uri.authority == "media") _needsMediaPermission.value = true
            throw TransientArtError()
        }
    }

    /** Art for something not on the phone yet (search results, queued downloads). */
    suspend fun forRemotePath(remotePath: String): Bitmap? {
        val q = AlbumGuess.fromPath(remotePath) ?: return null
        return forAlbum(q)
    }

    suspend fun forAlbum(q: AlbumQuery): Bitmap? = load("album:${q.key}") { onlineUncached(q) }

    fun cached(key: String): Bitmap? = memory.get(key)

    fun clearCache() {
        memory.evictAll()
        diskDir.listFiles()?.forEach { it.delete() }
    }

    // ------------------------------------------------------------------

    /**
     * One lookup per key at a time: other callers wait for its answer. The lookup runs in the
     * caller that started it, so it stops when that card scrolls away (MusicBrainz allows one
     * request a second, and lookups for cards nobody sees would hold up the visible ones); a card
     * that was waiting for it then looks the art up itself.
     */
    private suspend fun load(key: String, fetch: suspend () -> Bitmap?): Bitmap? {
        while (true) {
            memory.get(key)?.let { return it }
            val mine = CompletableDeferred<Bitmap?>()
            val existing = inFlight.putIfAbsent(key, mine)
            if (existing != null) {
                try {
                    return existing.await()
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive() // we were cancelled ourselves
                    continue // the caller that was looking it up gave up: try again
                }
            }
            try {
                val result = withContext(Dispatchers.IO) { fromDisk(key) ?: fetchAndStore(key, fetch) }
                result?.let { memory.put(key, it) }
                mine.complete(result)
                return result
            } catch (e: Throwable) {
                if (e is CancellationException) mine.cancel() else mine.complete(null)
                throw e
            } finally {
                inFlight.remove(key, mine)
            }
        }
    }

    private fun diskFile(key: String) = File(diskDir, Messages.md5Hex(key) + ".jpg")
    private fun missFile(key: String) = File(diskDir, Messages.md5Hex(key) + ".miss")

    private fun fromDisk(key: String): Bitmap? {
        val f = diskFile(key)
        return if (f.exists()) decode(f.readBytes()) else null
    }

    private suspend fun fetchAndStore(key: String, fetch: suspend () -> Bitmap?): Bitmap? {
        val miss = missFile(key)
        if (miss.exists() && System.currentTimeMillis() - miss.lastModified() < MISS_TTL_MS) return null
        val bmp = try {
            fetch()
        } catch (e: CancellationException) {
            throw e // the card scrolled away: nothing was learned about this album
        } catch (_: TransientArtError) {
            return null
        } catch (_: java.io.IOException) {
            return null // offline or a network error: try again next time, don't remember a miss
        } catch (_: Exception) {
            null
        }
        if (bmp != null) {
            runCatching { diskFile(key).outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) } }
            miss.delete()
        } else {
            runCatching { miss.writeText("") }
        }
        return bmp
    }

    /** Returns the embedded picture (if any) and the album tags (for an online fallback). */
    private fun readEmbedded(uri: Uri): Pair<Bitmap?, AlbumQuery?> {
        // Check we can open the file first: MediaMetadataRetriever reports a lost grant as a generic error.
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.close() ?: throw TransientArtError()
        } catch (e: SecurityException) {
            if (uri.authority == "media") _needsMediaPermission.value = true
            throw TransientArtError()
        } catch (e: java.io.FileNotFoundException) {
            return null to null // file deleted: a real miss
        }
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(context, uri)
            val pic = r.embeddedPicture?.takeIf { it.size <= MAX_IMAGE_BYTES }?.let(::decode)
            val artist = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
                ?: r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            val album = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
            val tags = if (!artist.isNullOrBlank() && !album.isNullOrBlank()) AlbumQuery(artist.trim(), album.trim()) else null
            pic to tags
        } catch (_: Exception) {
            null to null
        } finally {
            runCatching { r.release() }
        }
    }

    private suspend fun onlineUncached(q: AlbumQuery): Bitmap? {
        if (!settings.current().onlineArtwork) return null
        // Offline, or the servers said "slow down": no lookups at all for a while, so cards that
        // scroll into view don't each try again (failures like these are not remembered per album).
        if (System.currentTimeMillis() < onlineBackoffUntil) throw TransientArtError()
        try {
            for (mbid in searchReleaseGroups(q)) {
                val bytes = httpGet("$CAA/release-group/$mbid/front-250", acceptImage = true) ?: continue
                decode(bytes)?.let { return it }
            }
            return null
        } catch (e: TransientArtError) {
            onlineBackoffUntil = System.currentTimeMillis() + ONLINE_BACKOFF_MS
            throw e
        } catch (e: java.io.IOException) {
            onlineBackoffUntil = System.currentTimeMillis() + ONLINE_BACKOFF_MS
            throw TransientArtError()
        }
    }

    @Volatile private var onlineBackoffUntil = 0L

    /** MusicBrainz release-group search; at most one request per second as their rules ask. */
    private suspend fun searchReleaseGroups(q: AlbumQuery): List<String> {
        val lucene = "releasegroup:\"${escape(q.album)}\" AND artist:\"${escape(q.artist)}\""
        val url = "$MB/release-group/?fmt=json&limit=3&query=" + URLEncoder.encode(lucene, "UTF-8")
        val body = mbLock.withLock {
            val wait = lastMbCall + MB_INTERVAL_MS - System.currentTimeMillis()
            if (wait > 0) delay(wait)
            try { httpGet(url, acceptImage = false) } finally { lastMbCall = System.currentTimeMillis() }
        } ?: return emptyList()
        val groups = JSONObject(body.decodeToString()).optJSONArray("release-groups") ?: return emptyList()
        return (0 until groups.length()).mapNotNull { i ->
            val g = groups.getJSONObject(i)
            g.optString("id").takeIf { it.isNotEmpty() && g.optInt("score") >= MIN_SCORE }
        }
    }

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun httpGet(url: String, acceptImage: Boolean): ByteArray? {
        var current = URL(url)
        repeat(5) { // follow redirects manually so we only ever go to https
            val c = current.openConnection() as HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = 10_000
                c.readTimeout = 15_000
                c.setRequestProperty("User-Agent", USER_AGENT)
                c.setRequestProperty("Accept", if (acceptImage) "image/jpeg, image/png, image/webp" else "application/json")
                when (val code = c.responseCode) {
                    in 300..399 -> {
                        val next = URL(current, c.getHeaderField("Location") ?: return null)
                        if (next.protocol != "https") return null
                        current = next
                    }
                    200 -> {
                        if (acceptImage && c.contentType?.startsWith("image/") != true) return null
                        return c.inputStream.use { it.readCapped(MAX_IMAGE_BYTES) }
                    }
                    // Busy or rate-limited: may work later, so not remembered as a miss.
                    429, in 500..599 -> throw TransientArtError()
                    else -> return null
                }
            } finally {
                c.disconnect()
            }
        }
        return null
    }

    private fun InputStream.readCapped(max: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > max) return null
        }
        return out.toByteArray()
    }

    /** Decodes at most ~THUMB_PX on the longest side. Returns null for anything that isn't an image. */
    private fun decode(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= THUMB_PX) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    companion object {
        private const val MB = "https://musicbrainz.org/ws/2"
        private const val CAA = "https://coverartarchive.org"
        // MusicBrainz asks for an identifying User-Agent; add a contact URL here if you publish the app.
        private val USER_AGENT = "SeekSoul/${dev.seeksoul.BuildConfig.VERSION_NAME} (Android)"
        private const val MB_INTERVAL_MS = 1_100L
        private const val MIN_SCORE = 80
        private const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
        private const val MAX_LOCAL_IMAGE_BYTES = 64 * 1024 * 1024
        private const val THUMB_PX = 256
        private const val MISS_TTL_MS = 7L * 24 * 60 * 60 * 1000
        private const val ONLINE_BACKOFF_MS = 60_000L
    }
}
