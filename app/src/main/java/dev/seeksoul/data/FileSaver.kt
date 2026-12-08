package dev.seeksoul.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.IOException

/** Moves a finished temp file to the user's chosen folder (SAF tree) or to Music/SeekSoul. */
class FileSaver(private val context: Context) {

    fun save(temp: File, fileName: String, subfolder: String?, settings: Settings): Uri {
        val safeName = sanitize(fileName)
        val safeSub = subfolder?.let(::sanitize)?.takeIf { it.isNotBlank() && settings.subfolderPerAlbum }
        val tree = settings.downloadTreeUri
        return if (tree != null) saveToTree(temp, Uri.parse(tree), safeName, safeSub)
        else saveToMediaStore(temp, safeName, safeSub)
    }

    private fun saveToTree(temp: File, treeUri: Uri, name: String, sub: String?): Uri {
        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?.takeIf { it.canWrite() }
            ?: throw IOException("Download folder is not writable; pick it again in Settings")
        val dir = if (sub == null) root else root.findFile(sub)?.takeIf { it.isDirectory }
            ?: root.createDirectory(sub) ?: throw IOException("Could not create folder $sub")
        // octet-stream keeps the display name (including extension) as given.
        val target = dir.createFile("application/octet-stream", name)
            ?: throw IOException("Could not create $name")
        copy(temp, target.uri)
        return target.uri
    }

    private fun saveToMediaStore(temp: File, name: String, sub: String?): Uri {
        val ext = name.substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "audio/$ext"
        val relPath = buildString {
            append(Environment.DIRECTORY_MUSIC).append("/SeekSoul")
            if (sub != null) append('/').append(sub)
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = runCatching { resolver.insert(collection, values) }.getOrNull()
            ?: resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values.apply {
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath.replaceFirst(Environment.DIRECTORY_MUSIC, Environment.DIRECTORY_DOWNLOADS))
            })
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
        private val illegal = Regex("""[\\/:*?"<>|\u0000-\u001F]""")
        fun sanitize(s: String): String = s.replace(illegal, "_").trim().trimEnd('.').take(200)
    }
}
