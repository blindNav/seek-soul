package dev.seeksoul

import android.app.Application
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.seeksoul.data.AppLog
import dev.seeksoul.data.ArtworkRepository
import dev.seeksoul.data.BackupManager
import dev.seeksoul.data.DownloadManager
import dev.seeksoul.data.FileSaver
import dev.seeksoul.data.NetworkMonitor
import dev.seeksoul.data.SettingsRepository
import dev.seeksoul.data.UpdateChecker
import dev.seeksoul.service.DownloadService
import dev.seeksoul.slsk.ConnectionState
import dev.seeksoul.slsk.Reconnector
import dev.seeksoul.slsk.SoulseekClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * True while downloads can go on: we are logged in, logging in, or lost the connection for a
 * reason that [Reconnector] will try to repair. False after a disconnect by the user, a wrong
 * password or a login from another client.
 */
val ConnectionState.keepsDownloadsAlive: Boolean
    get() = this is ConnectionState.LoggedIn || this is ConnectionState.Connecting ||
        (this is ConnectionState.Error && retryable)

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
    lateinit var network: NetworkMonitor
        private set

    /** One login at a time: the user, the app start and the reconnect loop can all ask for one. */
    private val connectLock = Mutex()
    @Volatile private var serviceWanted = false

    override fun onCreate() {
        super.onCreate()
        settings = SettingsRepository(this)
        client = SoulseekClient(appScope, log = AppLog::i)
        network = NetworkMonitor(this)
        downloads = DownloadManager(this, client, settings, FileSaver(this), appScope)
        artwork = ArtworkRepository(this, settings)
        updates = UpdateChecker(settings)
        appScope.launch { updates.checkIfDue() }
        backup = BackupManager(this, settings, downloads, client, appScope, connect = { connect() })
        Reconnector(appScope, client.state, network.online, log = AppLog::i) { connect(reconnect = true) }

        appScope.launch {
            val s = settings.current()
            if (s.autoConnect && s.username.isNotBlank() && s.password.isNotBlank()) {
                connect()
            }
        }
        // Keep the process alive with a foreground service while downloads are in flight, also
        // while the connection is being restored.
        appScope.launch {
            combine(downloads.items, client.state) { list, state ->
                state.keepsDownloadsAlive && list.any { it.status.active }
            }.distinctUntilChanged().collect { needed ->
                serviceWanted = needed
                if (needed) startDownloadService()
            }
        }
    }

    /**
     * Starts the download service again if downloads still need it. Android can stop it
     * ([DownloadService.onTimeout]) or refuse to start it while the app is in the background,
     * so the activity calls this each time it comes to the front.
     */
    fun ensureDownloadService() {
        if (serviceWanted) startDownloadService()
    }

    private fun startDownloadService() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, DownloadService::class.java))
        } catch (e: Exception) {
            // Typically: not allowed to start it from the background. Transfers go on while the
            // process lives; the next ensureDownloadService() tries again.
            AppLog.w("Could not start the background download service", e)
        }
    }

    /**
     * Logs in with the saved account.
     *
     * @param reconnect log in only if the connection is still lost: not when the user has
     *   disconnected or logged in meanwhile.
     */
    suspend fun connect(reconnect: Boolean = false): Result<String> {
        val wasLoggedIn = client.state.value is ConnectionState.LoggedIn
        return connectLock.withLock { connectLocked(reconnect, wasLoggedIn) }
    }

    private suspend fun connectLocked(reconnect: Boolean, wasLoggedIn: Boolean): Result<String> {
        val state = client.state.value
        // Someone else logged in while this call waited for its turn.
        if (state is ConnectionState.LoggedIn && (reconnect || !wasLoggedIn)) return Result.success(state.greeting)
        if (reconnect && !(state is ConnectionState.Error && state.retryable)) {
            return Result.failure(IllegalStateException("Not reconnecting: the connection is no longer lost"))
        }
        val s = settings.current()
        if (s.username.isBlank() || s.password.isBlank()) return Result.failure(IllegalStateException("Enter a username and password"))
        AppLog.i("Connecting to ${s.effectiveHost}:${s.effectivePort} as ${s.username}")
        return client.login(s.username, s.password, s.listenPort, s.effectiveHost, s.effectivePort)
            .onFailure { AppLog.w("Login failed", it) }
    }
}
