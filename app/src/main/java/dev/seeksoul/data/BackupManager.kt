package dev.seeksoul.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.seeksoul.slsk.SoulseekClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.FileNotFoundException
import java.io.IOException

sealed interface SyncState {
    data object Idle : SyncState
    data object Working : SyncState
    data class Done(val message: String) : SyncState
    data class Failed(val message: String) : SyncState
}

/**
 * Exports settings + the download list to one JSON file and restores from it.
 *
 * The file is any document the user picks through the system file picker, so it can live in
 * Google Drive (via the Drive app's document provider), on the device, or on a USB stick. No Google
 * API keys or sign-in are needed; Drive uploads the file itself.
 */
class BackupManager(
    private val context: Context,
    private val settings: SettingsRepository,
    private val downloads: DownloadManager,
    private val client: SoulseekClient,
    private val scope: CoroutineScope,
    private val connect: suspend () -> Unit,
) {
    private val _state = MutableStateFlow<SyncState>(SyncState.Idle)
    val state: StateFlow<SyncState> = _state.asStateFlow()
    private val lock = Mutex()

    init { startAutoSync() }

    /** Takes a lasting grant on a file picked with CreateDocument/OpenDocument and makes it the backup file. */
    suspend fun setBackupFile(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        context.contentResolver.takePersistableUriPermission(uri, flags)
        settings.current().backupUri?.let { old ->
            if (old != uri.toString()) runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(old), flags) }
        }
        settings.setBackupFile(uri.toString(), displayName(uri))
    }

    suspend fun forgetBackupFile() {
        settings.current().backupUri?.let { old ->
            runCatching {
                context.contentResolver.releasePersistableUriPermission(
                    Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
        }
        settings.setBackupFile(null, null)
    }

    /** Writes the backup to the configured file. */
    suspend fun syncNow(): Result<Unit> = lock.withLock {
        val s = settings.current()
        val uri = s.backupUri ?: return Result.failure(IllegalStateException("Choose a backup file first"))
        _state.value = SyncState.Working
        val result = runCatching {
            withContext(Dispatchers.IO) { write(Uri.parse(uri), buildBackup(s).toString(2)) }
            settings.setLastBackupAt(System.currentTimeMillis())
            Unit
        }
        _state.value = result.fold(
            { SyncState.Done("Backup saved") },
            { SyncState.Failed(describe(it)) },
        )
        result
    }

    /**
     * [restore] in the app's scope: it must not stop halfway (settings replaced, downloads not yet
     * merged) because the screen that asked for it went away.
     */
    fun restoreInBackground(uri: Uri) = scope.launch(Dispatchers.Default) { restore(uri) }

    /** Reads a backup file and applies it: settings are replaced, downloads are merged. */
    suspend fun restore(uri: Uri): Result<String> = lock.withLock {
        _state.value = SyncState.Working
        val result = runCatching {
            val text = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() }
                    ?: throw IOException("Cannot open the file")
            }
            val root = JSONObject(text)
            require(root.optString("format") == FORMAT) { "This is not a SeekSoul backup file" }
            val version = root.optInt("version")
            require(version in 1..FORMAT_VERSION) { "Backup was made by a newer SeekSoul (format $version); update the app" }

            val before = settings.current()
            val s = root.optJSONObject("settings") ?: JSONObject()
            val restored = RestoredSettings(
                username = s.optString("username"),
                password = s.optString("password").takeIf { s.has("password") },
                autoConnect = s.optBoolean("autoConnect", true),
                theme = runCatching { ThemeMode.valueOf(s.optString("theme")) }.getOrDefault(ThemeMode.SYSTEM),
                dynamicColor = s.optBoolean("dynamicColor", true),
                subfolderPerAlbum = s.optBoolean("subfolderPerAlbum", true),
                listenPort = s.optInt("listenPort", 2234),
                downloadTreeUri = s.optString("downloadTreeUri").takeIf { it.isNotEmpty() && hasGrant(it) },
                downloadFolderLabel = s.optString("downloadFolderLabel").takeIf { it.isNotEmpty() },
            )
            settings.restore(restored)
            // Keep syncing to the file we restored from, if no backup file is set and the provider allows writing.
            if (before.backupUri == null) runCatching { setBackupFile(uri) }
            val added = downloads.restore(DownloadManager.fromJson(root.optJSONArray("downloads") ?: org.json.JSONArray()))

            // Reconnect if the account changed and we now have a full login.
            val after = settings.current()
            if (after.username.isNotBlank() && after.password.isNotBlank() &&
                (after.username != before.username || after.password != before.password || !client.isLoggedIn)
            ) {
                scope.launch { connect() }
            }

            buildString {
                append("Restored settings and $added download")
                if (added != 1) append('s')
                if (restored.password == null && after.password.isBlank()) append(". Enter your password in Settings")
                if (s.optString("downloadTreeUri").isNotEmpty() && restored.downloadTreeUri == null) {
                    append(". Pick the download folder again")
                }
            }
        }
        _state.value = result.fold({ SyncState.Done(it) }, { SyncState.Failed(describe(it)) })
        result
    }

    fun clearStatus() { _state.value = SyncState.Idle }

    // ------------------------------------------------------------------

    @OptIn(FlowPreview::class)
    private fun startAutoSync() {
        scope.launch {
            combine(downloads.savedVersion, settings.settings) { v, s -> Triple(v, s.copy(lastBackupAt = null), s) }
                .distinctUntilChanged { a, b -> a.first == b.first && a.second == b.second }
                .drop(1) // don't write on app start
                .debounce(AUTO_SYNC_DEBOUNCE_MS)
                .collect { (_, _, s) ->
                    if (s.backupAutoSync && s.backupUri != null) syncNow()
                }
        }
    }

    private fun buildBackup(s: Settings) = JSONObject().apply {
        put("format", FORMAT)
        put("version", FORMAT_VERSION)
        put("exportedAt", System.currentTimeMillis())
        put("settings", JSONObject().apply {
            put("username", s.username)
            if (s.backupIncludePassword) put("password", s.password)
            put("autoConnect", s.autoConnect)
            put("theme", s.theme.name)
            put("dynamicColor", s.dynamicColor)
            put("subfolderPerAlbum", s.subfolderPerAlbum)
            put("listenPort", s.listenPort)
            s.downloadTreeUri?.let { put("downloadTreeUri", it) }
            s.downloadFolderLabel?.let { put("downloadFolderLabel", it) }
        })
        put("downloads", DownloadManager.toJson(downloads.snapshot()))
    }

    private fun write(uri: Uri, text: String) {
        val bytes = text.toByteArray()
        val resolver = context.contentResolver
        // "wt" truncates; a few providers only support "w".
        val out = runCatching { resolver.openOutputStream(uri, "wt") }.getOrNull()
            ?: resolver.openOutputStream(uri, "w")
            ?: throw IOException("Cannot open the backup file for writing")
        out.use { it.write(bytes) }
    }

    private fun hasGrant(uri: String) = context.contentResolver.persistedUriPermissions.any {
        it.uri.toString() == uri && it.isWritePermission
    }

    private fun displayName(uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment ?: uri.toString()

    private fun describe(e: Throwable): String = when (e) {
        is SecurityException, is FileNotFoundException -> "Lost access to the backup file. Choose it again"
        is org.json.JSONException -> "The file is not a valid backup"
        else -> e.message ?: e.javaClass.simpleName
    }

    companion object {
        const val FORMAT = "seeksoul-backup"
        const val FORMAT_VERSION = 1
        const val AUTO_SYNC_DEBOUNCE_MS = 5_000L
        const val DEFAULT_FILE_NAME = "seeksoul-backup.json"
    }
}
