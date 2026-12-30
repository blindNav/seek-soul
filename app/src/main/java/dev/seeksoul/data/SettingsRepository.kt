package dev.seeksoul.data

import android.content.Context
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.retryWhen
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dev.seeksoul.slsk.FilterPreset
import dev.seeksoul.slsk.SearchHistory
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

enum class ThemeMode(val label: String) { SYSTEM("System"), LIGHT("Light"), DARK("Dark") }

data class Settings(
    val username: String = "",
    val password: String = "",
    val autoConnect: Boolean = true,
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    /** SAF tree URI chosen by the user; null = default Music/SeekSoul. */
    val downloadTreeUri: String? = null,
    val downloadFolderLabel: String? = null,
    val subfolderPerAlbum: Boolean = true,
    val listenPort: Int = 2234,
    /** SAF document URI of the backup file (may live on Google Drive); null = no backup file. */
    val backupUri: String? = null,
    val backupLabel: String? = null,
    val backupAutoSync: Boolean = true,
    val backupIncludePassword: Boolean = false,
    val lastBackupAt: Long? = null,
    /** Look up missing cover art on MusicBrainz / Cover Art Archive (sends artist + album names). */
    val onlineArtwork: Boolean = true,
    /** When downloading a whole folder, also take its pictures (cover.jpg, scans, ...). */
    val folderImages: Boolean = true,
    /** Server override (Diagnostics → Advanced); null = the official Soulseek server. */
    val serverHost: String? = null,
    val serverPort: Int? = null,
    val autoCheckUpdates: Boolean = true,
    val lastUpdateCheck: Long? = null,
    /** How many downloads may be requested or running at once; 0 = no limit. */
    val maxActiveDownloads: Int = 0,
    /** Verify FLAC files after download and look for signs of a lossy source. */
    val checkFlac: Boolean = true,
) {
    val effectiveHost: String get() = serverHost ?: dev.seeksoul.slsk.SoulseekClient.DEFAULT_HOST
    val effectivePort: Int get() = serverPort ?: dev.seeksoul.slsk.SoulseekClient.DEFAULT_PORT
}

data class SearchPrefs(
    val history: List<String> = emptyList(),
    val historyEnabled: Boolean = true,
    /** The user's own presets; built-in ones are in [FilterPreset.BUILT_IN]. */
    val presets: List<FilterPreset> = emptyList(),
    val ignoredUsers: Set<String> = emptySet(),
)

/** Moves a password saved in plain text by versions before 0.6 into the encrypted key. */
private object EncryptPasswordMigration : DataMigration<Preferences> {
    private val plain = stringPreferencesKey("password")
    private val enc = stringPreferencesKey("password_enc")
    override suspend fun shouldMigrate(currentData: Preferences) = currentData.contains(plain)
    override suspend fun migrate(currentData: Preferences): Preferences = currentData.toMutablePreferences().apply {
        val p = this[plain].orEmpty()
        remove(plain)
        if (p.isNotEmpty()) this[enc] = PasswordCipher.encrypt(p)
    }.toPreferences()
    override suspend fun cleanUp() = Unit
}

private val Context.dataStore by preferencesDataStore(
    "settings",
    // A damaged file (e.g. cut off by a power loss) would otherwise fail every read, and the app
    // would crash at each start until its data is cleared. Starting from defaults is better.
    corruptionHandler = ReplaceFileCorruptionHandler { e ->
        AppLog.w("Settings were unreadable and were reset", e)
        emptyPreferences()
    },
    produceMigrations = { listOf(EncryptPasswordMigration) },
)

class SettingsRepository(private val context: Context) {
    /**
     * The stored preferences. A read error is tried again (after 1 s, then up to 30 s apart) instead of
     * failing or ending every collector; defaults are not sent meanwhile, as they could be acted on
     * (no download folder, auto-connect off). A damaged file is handled by the corruption handler.
     */
    private val data: Flow<Preferences> = context.dataStore.data.retryWhen { e, attempt ->
        if (e !is IOException) return@retryWhen false
        AppLog.w("Could not read the settings (try ${attempt + 1})", e)
        delay(minOf(1_000L shl attempt.coerceAtMost(5).toInt(), 30_000L))
        true
    }

    private object Keys {
        val username = stringPreferencesKey("username")
        /** Encrypted with [PasswordCipher]; the old plain "password" key is migrated away. */
        val password = stringPreferencesKey("password_enc")
        val autoConnect = booleanPreferencesKey("auto_connect")
        val theme = stringPreferencesKey("theme")
        val dynamicColor = booleanPreferencesKey("dynamic_color")
        val treeUri = stringPreferencesKey("tree_uri")
        val treeLabel = stringPreferencesKey("tree_label")
        val subfolder = booleanPreferencesKey("subfolder_per_album")
        val listenPort = intPreferencesKey("listen_port")
        val backupUri = stringPreferencesKey("backup_uri")
        val backupLabel = stringPreferencesKey("backup_label")
        val backupAutoSync = booleanPreferencesKey("backup_auto_sync")
        val backupIncludePassword = booleanPreferencesKey("backup_include_password")
        val lastBackupAt = longPreferencesKey("last_backup_at")
        val onlineArtwork = booleanPreferencesKey("online_artwork")
        val folderImages = booleanPreferencesKey("folder_images")
        val serverHost = stringPreferencesKey("server_host")
        val serverPort = intPreferencesKey("server_port")
        val autoCheckUpdates = booleanPreferencesKey("auto_check_updates")
        val lastUpdateCheck = longPreferencesKey("last_update_check")
        val maxActiveDownloads = intPreferencesKey("max_active_downloads")
        val checkFlac = booleanPreferencesKey("check_flac")
        val searchHistory = stringPreferencesKey("search_history")
        val searchHistoryEnabled = booleanPreferencesKey("search_history_enabled")
        val filterPresets = stringPreferencesKey("filter_presets")
        val ignoredUsers = stringSetPreferencesKey("ignored_users")
    }

    /** Search-screen data, kept apart from [settings] so editing it doesn't re-emit everything else. */
    val searchPrefs: Flow<SearchPrefs> = data.map {
        SearchPrefs(
            history = SearchHistory.decode(it[Keys.searchHistory]),
            historyEnabled = it[Keys.searchHistoryEnabled] ?: true,
            presets = FilterPreset.decodeAll(it[Keys.filterPresets]),
            ignoredUsers = it[Keys.ignoredUsers].orEmpty(),
        )
    }.distinctUntilChanged()

    suspend fun addSearchHistory(query: String) = context.dataStore.edit {
        if (it[Keys.searchHistoryEnabled] == false) return@edit
        it[Keys.searchHistory] = SearchHistory.encode(SearchHistory.add(SearchHistory.decode(it[Keys.searchHistory]), query))
    }
    suspend fun removeSearchHistory(query: String) = context.dataStore.edit {
        it[Keys.searchHistory] = SearchHistory.encode(SearchHistory.decode(it[Keys.searchHistory]).filterNot { q -> q == query })
    }
    suspend fun clearSearchHistory() = context.dataStore.edit { it.remove(Keys.searchHistory) }
    suspend fun setSearchHistoryEnabled(v: Boolean) = context.dataStore.edit {
        it[Keys.searchHistoryEnabled] = v
        if (!v) it.remove(Keys.searchHistory)
    }

    /** Saves [preset], replacing one of the same kind and name. */
    suspend fun savePreset(preset: FilterPreset) = context.dataStore.edit {
        val list = FilterPreset.decodeAll(it[Keys.filterPresets])
            .filterNot { p -> p.kind == preset.kind && p.name.equals(preset.name, ignoreCase = true) }
        it[Keys.filterPresets] = FilterPreset.encodeAll(list + preset)
    }
    suspend fun deletePreset(preset: FilterPreset) = context.dataStore.edit {
        it[Keys.filterPresets] = FilterPreset.encodeAll(
            FilterPreset.decodeAll(it[Keys.filterPresets]).filterNot { p -> p.kind == preset.kind && p.name == preset.name },
        )
    }

    suspend fun setUserIgnored(username: String, ignored: Boolean) = context.dataStore.edit {
        val now = it[Keys.ignoredUsers].orEmpty()
        it[Keys.ignoredUsers] = if (ignored) now + username else now - username
    }

    val settings: Flow<Settings> = data.map { it.toSettings() }

    suspend fun current(): Settings = settings.first()

    private fun Preferences.toSettings() = Settings(
        username = this[Keys.username] ?: "",
        password = this[Keys.password]?.let { PasswordCipher.decrypt(it) } ?: "",
        autoConnect = this[Keys.autoConnect] ?: true,
        theme = this[Keys.theme]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.SYSTEM,
        dynamicColor = this[Keys.dynamicColor] ?: true,
        downloadTreeUri = this[Keys.treeUri],
        downloadFolderLabel = this[Keys.treeLabel],
        subfolderPerAlbum = this[Keys.subfolder] ?: true,
        listenPort = this[Keys.listenPort] ?: 2234,
        backupUri = this[Keys.backupUri],
        backupLabel = this[Keys.backupLabel],
        backupAutoSync = this[Keys.backupAutoSync] ?: true,
        backupIncludePassword = this[Keys.backupIncludePassword] ?: false,
        lastBackupAt = this[Keys.lastBackupAt],
        onlineArtwork = this[Keys.onlineArtwork] ?: true,
        folderImages = this[Keys.folderImages] ?: true,
        serverHost = this[Keys.serverHost],
        serverPort = this[Keys.serverPort],
        autoCheckUpdates = this[Keys.autoCheckUpdates] ?: true,
        lastUpdateCheck = this[Keys.lastUpdateCheck],
        maxActiveDownloads = this[Keys.maxActiveDownloads] ?: 0,
        checkFlac = this[Keys.checkFlac] ?: true,
    )

    suspend fun setCredentials(username: String, password: String) = context.dataStore.edit {
        it[Keys.username] = username
        it[Keys.password] = PasswordCipher.encrypt(password)
    }
    suspend fun setAutoConnect(v: Boolean) = context.dataStore.edit { it[Keys.autoConnect] = v }
    suspend fun setTheme(v: ThemeMode) = context.dataStore.edit { it[Keys.theme] = v.name }
    suspend fun setDynamicColor(v: Boolean) = context.dataStore.edit { it[Keys.dynamicColor] = v }
    suspend fun setSubfolderPerAlbum(v: Boolean) = context.dataStore.edit { it[Keys.subfolder] = v }
    suspend fun setListenPort(v: Int) = context.dataStore.edit { it[Keys.listenPort] = v.coerceIn(1024, 65535) }
    suspend fun setDownloadTree(uri: String?, label: String?) = context.dataStore.edit {
        if (uri == null) { it.remove(Keys.treeUri); it.remove(Keys.treeLabel) }
        else { it[Keys.treeUri] = uri; it[Keys.treeLabel] = label ?: uri }
    }

    suspend fun setBackupFile(uri: String?, label: String?) = context.dataStore.edit {
        if (uri == null) { it.remove(Keys.backupUri); it.remove(Keys.backupLabel) }
        else { it[Keys.backupUri] = uri; it[Keys.backupLabel] = label ?: uri }
    }
    suspend fun setBackupAutoSync(v: Boolean) = context.dataStore.edit { it[Keys.backupAutoSync] = v }
    suspend fun setBackupIncludePassword(v: Boolean) = context.dataStore.edit { it[Keys.backupIncludePassword] = v }
    suspend fun setAutoCheckUpdates(v: Boolean) = context.dataStore.edit { it[Keys.autoCheckUpdates] = v }
    suspend fun setMaxActiveDownloads(v: Int) = context.dataStore.edit { it[Keys.maxActiveDownloads] = v.coerceIn(0, 50) }
    suspend fun setCheckFlac(v: Boolean) = context.dataStore.edit { it[Keys.checkFlac] = v }
    suspend fun setLastUpdateCheck(v: Long) = context.dataStore.edit { it[Keys.lastUpdateCheck] = v }
    suspend fun setServer(host: String?, port: Int?) = context.dataStore.edit {
        if (host.isNullOrBlank() || port == null) { it.remove(Keys.serverHost); it.remove(Keys.serverPort) }
        else { it[Keys.serverHost] = host.trim(); it[Keys.serverPort] = port }
    }
    suspend fun setFolderImages(v: Boolean) = context.dataStore.edit { it[Keys.folderImages] = v }
    suspend fun setOnlineArtwork(v: Boolean) = context.dataStore.edit { it[Keys.onlineArtwork] = v }
    suspend fun setLastBackupAt(v: Long) = context.dataStore.edit { it[Keys.lastBackupAt] = v }

    /**
     * Applies settings read from a backup file. Device-specific values (backup file, folder grant) are handled by the caller.
     * The saved password belongs to the saved username: when the backup is for another account and has
     * no password, it is cleared. A backup made without an account leaves the current one alone.
     */
    suspend fun restore(r: RestoredSettings) = context.dataStore.edit {
        if (r.username.isNotBlank()) {
            if (r.password != null) it[Keys.password] = PasswordCipher.encrypt(r.password)
            else if (it[Keys.username] != r.username) it.remove(Keys.password)
            it[Keys.username] = r.username
        }
        it[Keys.autoConnect] = r.autoConnect
        it[Keys.theme] = r.theme.name
        it[Keys.dynamicColor] = r.dynamicColor
        it[Keys.subfolder] = r.subfolderPerAlbum
        it[Keys.listenPort] = r.listenPort
        if (r.downloadTreeUri != null) { it[Keys.treeUri] = r.downloadTreeUri; it[Keys.treeLabel] = r.downloadFolderLabel ?: r.downloadTreeUri }
    }
}

data class RestoredSettings(
    val username: String,
    val password: String?,
    val autoConnect: Boolean,
    val theme: ThemeMode,
    val dynamicColor: Boolean,
    val subfolderPerAlbum: Boolean,
    val listenPort: Int,
    /** Only kept when this device still holds a grant for the folder. */
    val downloadTreeUri: String?,
    val downloadFolderLabel: String?,
)
