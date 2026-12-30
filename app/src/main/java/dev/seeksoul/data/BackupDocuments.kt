package dev.seeksoul.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import java.io.IOException

/** The documents backups are read from and written to (tests pass their own). */
interface BackupDocuments {
    /** Keeps read and write access to a picked document. Throws [SecurityException] when it was not granted. */
    fun keepAccess(uri: Uri)
    fun releaseAccess(uri: Uri)
    fun canWrite(uri: Uri): Boolean
    fun read(uri: Uri): String
    /** Replaces the whole content. */
    fun write(uri: Uri, text: String)
    fun name(uri: Uri): String
}

/** Documents picked through the system file picker. */
internal class PickedDocuments(private val context: Context) : BackupDocuments {
    private val resolver get() = context.contentResolver

    override fun keepAccess(uri: Uri) = resolver.takePersistableUriPermission(uri, ACCESS)

    override fun releaseAccess(uri: Uri) {
        runCatching { resolver.releasePersistableUriPermission(uri, ACCESS) }
    }

    override fun canWrite(uri: Uri): Boolean = DocumentFile.fromSingleUri(context, uri)?.canWrite() == true

    override fun read(uri: Uri): String =
        resolver.openInputStream(uri)?.use { it.readBytes().decodeToString() } ?: throw IOException("Cannot open the file")

    override fun write(uri: Uri, text: String) {
        val bytes = text.toByteArray()
        // "wt" truncates; a few providers only support "w".
        val out = runCatching { resolver.openOutputStream(uri, "wt") }.getOrNull()
            ?: resolver.openOutputStream(uri, "w")
            ?: throw IOException("Cannot open the backup file for writing")
        out.use { it.write(bytes) }
    }

    override fun name(uri: Uri): String = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment ?: uri.toString()

    private companion object {
        const val ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}
