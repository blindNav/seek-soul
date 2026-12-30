package dev.seeksoul.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import dev.seeksoul.slsk.AudioFormat
import dev.seeksoul.slsk.ImageFormat
import dev.seeksoul.slsk.ImageMagic
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** Moves a finished temp file to the user's chosen folder (SAF tree) or to Music/SeekSoul. */
open class FileSaver(private val context: Context) {

    /**
     * @param subfolders folder names below the download folder, outermost first ("Album", "CD1").
     *   Used only when "Folder per album" is on. Names come from other users: each is sanitized,
     *   and names that are empty afterwards (such as "..") are dropped.
     */
    open fun save(temp: File, fileName: String, subfolders: List<String>, settings: Settings): Uri {
        val safeName = sanitize(fileName)
        val safeSubs = if (settings.subfolderPerAlbum) subfolders.map(::sanitize).filter { it.isNotBlank() } else emptyList()
        val tree = settings.downloadTreeUri
        return if (tree != null) saveToTree(temp, tree.toUri(), safeName, safeSubs)
        else saveToMediaStore(temp, safeName, safeSubs.joinToString("/").ifEmpty { null })
    }

    private fun saveToTree(temp: File, treeUri: Uri, name: String, subs: List<String>): Uri {
        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?.takeIf { it.canWrite() }
            ?: throw IOException("Download folder is not writable; pick it again in Settings")
        // octet-stream keeps the display name (including extension) as given.
        val target = folder(root, treeUri, subs).createFile("application/octet-stream", name)
            // The folder may have been deleted or renamed since it was found: look it up again once.
            ?: run { forgetFolders(treeUri); folder(root, treeUri, subs).createFile("application/octet-stream", name) }
            ?: throw IOException("Could not create $name")
        try {
            copy(temp, target.uri)
        } catch (e: Exception) {
            // A half-written file would sit next to the retry's copy as "Song (1).flac".
            runCatching { target.delete() }
            throw e
        }
        return target.uri
    }

    /**
     * Folders already found or made below a picked folder ("tree/Album/CD1" -> folder). Looking a
     * folder up asks the document provider about every entry of its parent, one query each, which
     * takes long in a download folder with hundreds of albums.
     */
    private val folders = ConcurrentHashMap<String, DocumentFile>()
    private val folderLocks = ConcurrentHashMap<String, Any>()

    private fun folder(root: DocumentFile, treeUri: Uri, subs: List<String>): DocumentFile {
        var dir = root
        var path = treeUri.toString()
        for (sub in subs) {
            path += "/$sub"
            val parent = dir
            dir = folders[path] ?: synchronized(folderLocks.computeIfAbsent(path) { Any() }) {
                // One at a time per folder: two files of an album finishing together would otherwise
                // both create it, and the document provider would name the second one "Album (1)".
                folders[path] ?: (
                    parent.findFile(sub)?.takeIf { it.isDirectory }
                        ?: parent.createDirectory(sub) ?: throw IOException("Could not create folder $sub")
                    ).also { folders[path] = it }
            }
        }
        return dir
    }

    private fun forgetFolders(treeUri: Uri) {
        val prefix = "$treeUri/"
        folders.keys.removeIf { it.startsWith(prefix) }
    }

    /** Deletes a file this class saved (e.g. its download was cancelled while it was being saved). */
    fun delete(uri: Uri) {
        runCatching {
            if (DocumentsContract.isDocumentUri(context, uri)) DocumentsContract.deleteDocument(context.contentResolver, uri)
            else context.contentResolver.delete(uri, null, null)
        }.onFailure { AppLog.w("Could not delete $uri", it) }
    }

    private fun saveToMediaStore(temp: File, name: String, sub: String?): Uri {
        val ext = name.substringAfterLast('.', "").lowercase()
        val isImage = ImageFormat.fromExtension(ext) != null
        val isAudio = AudioFormat.fromExtension(ext) != null
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: when {
            isImage -> "image/$ext"
            isAudio -> "audio/$ext"
            else -> "application/octet-stream"
        }
        val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_DOWNLOADS
        // Android only allows audio under Music/ and pictures under Pictures/ (without extra permissions);
        // any other type goes to Download/.
        val (collection, topDir) = when {
            isImage -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_PICTURES
            isAudio -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_MUSIC
            else -> downloads
        }
        fun relPath(top: String) = buildString {
            append(top).append("/SeekSoul")
            if (sub != null) append('/').append(sub)
        }
        fun values(top: String) = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath(top))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = runCatching { resolver.insert(collection, values(topDir)) }.getOrNull()
            ?: runCatching { resolver.insert(downloads.first, values(downloads.second)) }.getOrNull()
            // MediaStore can refuse a MIME type it doesn't know; a generic one is always accepted.
            ?: resolver.insert(downloads.first, values(downloads.second).apply { put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream") })
            ?: throw IOException("Could not create $name in shared storage")
        try {
            copy(temp, uri)
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }

    private fun copy(src: File, dest: Uri) {
        val out = context.contentResolver.openOutputStream(dest, "w") ?: throw IOException("Cannot open $dest")
        out.use { o -> src.inputStream().use { it.copyTo(o, 256 * 1024) } }
    }

    companion object {
        /** SVGs above this are rejected: they are read whole to look for scripts. */
        private const val MAX_SVG_BYTES = 10L * 1024 * 1024

        /**
         * True when [file] really is a picture of type [format]: its first bytes match and, for formats Android
         * can decode, the decoder reads its size. SVGs must also be free of scripts. Anything else (e.g. a
         * renamed program) is rejected.
         */
        fun isRealImage(file: File, format: ImageFormat): Boolean {
            val buf = ByteArray(ImageMagic.HEAD_SIZE)
            val n = runCatching {
                file.inputStream().use { input ->
                    var total = 0
                    while (total < buf.size) {
                        val r = input.read(buf, total, buf.size - total)
                        if (r < 0) break
                        total += r
                    }
                    total
                }
            }.getOrDefault(-1)
            if (n < 4) return false
            val head = buf.copyOf(n)
            if (!format.previewable) {
                if (!ImageMagic.matches(format, head)) return false
                if (format != ImageFormat.SVG) return true
                return file.length() <= MAX_SVG_BYTES && !ImageMagic.svgHasActiveContent(file.readText())
            }
            if (!ImageMagic.matchesAnyPreviewable(head)) return false
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(file.path, opts)
            return opts.outWidth > 0 && opts.outHeight > 0
        }

        private val illegal = Regex("""[\\/:*?"<>|\u0000-\u001F]""")
        fun sanitize(s: String): String = s.replace(illegal, "_").trim().trimEnd('.').take(200)
    }
}
