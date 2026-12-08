package dev.seeksoul

import android.app.Application
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.seeksoul.data.AppLog
import dev.seeksoul.data.ArtworkRepository
import dev.seeksoul.data.BackupManager
import dev.seeksoul.data.DownloadManager
import dev.seeksoul.data.FileSaver
import dev.seeksoul.data.SettingsRepository
import dev.seeksoul.data.UpdateChecker
import dev.seeksoul.service.DownloadService
import dev.seeksoul.slsk.ConnectionState
import dev.seeksoul.slsk.SoulseekClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class SeekSoulApp : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var settings: SettingsRepository
        private set
    lateinit var client: SoulseekClient
        private set
    lateinit var downloads: DownloadManager
        private set
    lateinit var backup: BackupManager
        private set
    lateinit var artwork: ArtworkRepository
        private set
    lateinit var updates: UpdateChecker
        private set

    override fun onCreate() {
        super.onCreate()
        settings = SettingsRepository(this)
        client = SoulseekClient(appScope, log = AppLog::i)
        downloads = DownloadManager(this, client, settings, FileSaver(this), appScope)
        artwork = ArtworkRepository(this, settings)
        updates = UpdateChecker(settings)
        appScope.launch { updates.checkIfDue() }
        backup = BackupManager(this, settings, downloads, client, appScope, connect = { connect() })

        appScope.launch {
            val s = settings.current()
            if (s.autoConnect && s.username.isNotBlank() && s.password.isNotBlank()) {
                connect()
            }
        }
        // Keep the process alive with a foreground service while downloads are in flight.
        appScope.launch {
            combine(downloads.items, client.state) { list, state ->
                state is ConnectionState.LoggedIn && list.any { it.status.active }
            }.distinctUntilChanged().collect { needed ->
                if (needed) {
                    runCatching { ContextCompat.startForegroundService(this@SeekSoulApp, Intent(this@SeekSoulApp, DownloadService::class.java)) }
                }
            }
        }
    }

    suspend fun connect(): Result<String> {
        val s = settings.current()
        if (s.username.isBlank() || s.password.isBlank()) return Result.failure(IllegalStateException("Enter a username and password"))
        AppLog.i("Connecting to ${s.effectiveHost}:${s.effectivePort} as ${s.username}")
        return client.login(s.username, s.password, s.listenPort, s.effectiveHost, s.effectivePort)
            .onFailure { AppLog.w("Login failed", it) }
    }
}
