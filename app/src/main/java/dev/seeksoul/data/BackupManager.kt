package dev.seeksoul.data

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import dev.seeksoul.slsk.SoulseekClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.FileNotFoundException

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
    private val documents: BackupDocuments = PickedDocuments(context),
    private val autoSyncDebounceMs: Long = AUTO_SYNC_DEBOUNCE_MS,
    private val connect: suspend () -> Unit,
) {
    private val _state = MutableStateFlow<SyncState>(SyncState.Idle)
    val state: StateFlow<SyncState> = _state.asStateFlow()
    private val lock = Mutex()
    /** Automatic writes wait while this is above 0. */
    private val holds = MutableStateFlow(0)

    init { startAutoSync() }

    /**
     * Holds automatic writes back until [resumeAutoSync], e.g. while the user decides what to do with a
     * picked file: it may be the current backup file, and must not be overwritten before they chose.
     */
    fun pauseAutoSync() = holds.update { it + 1 }

    fun resumeAutoSync() = holds.update { it - 1 }

    /** Makes a picked file the backup file. Does not read or write it. */
    private suspend fun setBackupFile(uri: Uri) {
        documents.keepAccess(uri)
        settings.current().backupUri?.let { old -> if (old != uri.toString()) documents.releaseAccess(old.toUri()) }
        settings.setBackupFile(uri.toString(), documents.name(uri))
    }

    suspend fun forgetBackupFile() {
        settings.current().backupUri?.let { documents.releaseAccess(it.toUri()) }
        settings.setBackupFile(null, null)
    }

    /** [replace] in the app's scope, so leaving the screen doesn't stop it halfway. */
    fun replaceInBackground(uri: Uri) = scope.launch(Dispatchers.Default) { replace(uri) }

    /** Makes [uri] the backup file and overwrites it with this device's data. */
    suspend fun replace(uri: Uri): Result<Unit> = lock.withLock {
        runCatching { setBackupFile(uri) }.onFailure {
            _state.value = SyncState.Failed(describe(it))
            return Result.failure(it)
        }
        writeBackup()
    }

    /** Writes the backup to the configured file. */
    suspend fun syncNow(): Result<Unit> = lock.withLock { writeBackup() }

    /** Call with [lock] held. */
    private suspend fun writeBackup(): Result<Unit> {
        val s = settings.current()
        val uri = s.backupUri ?: return Result.failure(IllegalStateException("Choose a backup file first"))
        _state.value = SyncState.Working
        val result = runCatching {
            withContext(Dispatchers.IO) { documents.write(uri.toUri(), buildBackup(s).toString(2)) }
            settings.setLastBackupAt(System.currentTimeMillis())
            Unit
        }
        _state.value = result.fold(
            { SyncState.Done("Backup saved") },
            { SyncState.Failed(describe(it)) },
        )
        return result
    }

    /**
     * [restore] in the app's scope: it must not stop halfway (settings replaced, downloads not yet
     * merged) because the screen that asked for it went away. Automatic writes wait from the moment
     * this is called, so none can replace the file before it is read.
     */
    fun restoreInBackground(uri: Uri): Job {
        pauseAutoSync()
        return scope.launch(Dispatchers.Default) { restore(uri) }.also { job -> job.invokeOnCompletion { resumeAutoSync() } }
    }

    /**
     * Reads a backup file and applies it: settings are replaced, downloads are merged. The file
     * becomes the backup file if it can be written.
     */
    suspend fun restore(uri: Uri): Result<String> = lock.withLock {
        _state.value = SyncState.Working
        val result = runCatching {
            val text = withContext(Dispatchers.IO) { documents.read(uri) }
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
            val after = settings.current()
            // Another account: the old session must not ask for the restored downloads.
            if (after.username != before.username) client.disconnect()
            val added = downloads.restore(DownloadManager.fromJson(root.optJSONArray("downloads") ?: org.json.JSONArray()))

            // From now on sync to the file we restored from, if its provider allows writing.
            val syncsHere = before.backupUri == uri.toString() ||
                (documents.canWrite(uri) && runCatching { setBackupFile(uri) }.isSuccess)

            // Reconnect if the account changed and we now have a full login.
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
                if (!syncsHere) {
                    append(". This file is read-only, so ")
                    append(before.backupLabel?.let { "backups still go to $it" } ?: "it isn't used for syncing")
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
                .debounce(autoSyncDebounceMs)
                .collect {
                    holds.first { it == 0 }
                    val s = settings.current() // may have changed while held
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

    private fun hasGrant(uri: String) = context.contentResolver.persistedUriPermissions.any {
        it.uri.toString() == uri && it.isWritePermission
    }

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
