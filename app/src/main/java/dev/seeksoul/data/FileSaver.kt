package dev.seeksoul.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import dev.seeksoul.slsk.ImageFormat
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
        val isImage = ImageFormat.fromExtension(ext) != null
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: if (isImage) "image/$ext" else "audio/$ext"
        // Android only allows audio under Music/ and pictures under Pictures/ (without extra permissions).
        val (collection, topDir) = if (isImage) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_PICTURES
        } else {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_MUSIC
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
            ?: resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values(Environment.DIRECTORY_DOWNLOADS))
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
        /**
         * True when [file] really is a picture: its first bytes match a known image format and Android's
         * decoder can read its size. Anything else (e.g. a renamed program) is rejected.
         */
        fun isRealImage(file: File): Boolean {
            val head = ByteArray(12)
            val n = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(-1)
            if (n < 4) return false
            fun at(i: Int, vararg b: Int) = b.withIndex().all { (k, v) -> head[i + k].toInt() and 0xFF == v }
            val magicOk = at(0, 0xFF, 0xD8, 0xFF) ||                       // JPEG
                at(0, 0x89, 0x50, 0x4E, 0x47) ||                              // PNG
                at(0, 0x47, 0x49, 0x46, 0x38) ||                              // GIF
                at(0, 0x42, 0x4D) ||                                          // BMP
                (n >= 12 && at(0, 0x52, 0x49, 0x46, 0x46) && at(8, 0x57, 0x45, 0x42, 0x50)) || // WEBP
                (n >= 12 && at(4, 0x66, 0x74, 0x79, 0x70))                    // HEIC/HEIF (ftyp box)
            if (!magicOk) return false
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(file.path, opts)
            return opts.outWidth > 0 && opts.outHeight > 0
        }

        private val illegal = Regex("""[\\/:*?"<>|\u0000-\u001F]""")
        fun sanitize(s: String): String = s.replace(illegal, "_").trim().trimEnd('.').take(200)
    }
}
