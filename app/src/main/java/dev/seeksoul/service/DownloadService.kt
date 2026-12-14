package dev.seeksoul.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import dev.seeksoul.MainActivity
import dev.seeksoul.R
import dev.seeksoul.SeekSoulApp
import dev.seeksoul.data.AppLog
import dev.seeksoul.data.DownloadStatus
import dev.seeksoul.keepsDownloadsAlive
import dev.seeksoul.slsk.ConnectionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps the connection and transfers alive while downloads are active,
 * including while a lost connection is being restored.
 */
@OptIn(FlowPreview::class)
class DownloadService : LifecycleService() {
    private lateinit var notifications: NotificationManager
    private var shown: Notification? = null

    override fun onCreate() {
        super.onCreate()
        notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_downloads), NotificationManager.IMPORTANCE_LOW)
        )
        notifications.cancel(STOPPED_NOTIFICATION_ID)
        if (!foreground(build("Preparing downloads…", null))) return
        val app = application as SeekSoulApp
        val downloads = app.downloads
        lifecycleScope.launch {
            // Worked out off the main thread, and posted at most once a second: Android drops
            // notification updates that come faster, and each one is a call into the system.
            combine(downloads.items, app.client.state, app.network.online, downloads.progressTicks) { items, state, online, _ ->
                val active = items.filter { it.status.active }
                if (active.isEmpty() || !state.keepsDownloadsAlive) return@combine null
                val downloading = active.filter { it.status == DownloadStatus.DOWNLOADING }
                val title = when {
                    downloading.isNotEmpty() -> "Downloading ${downloading.size} file(s)"
                    state !is ConnectionState.LoggedIn && !online -> "Waiting for network · ${active.size} download(s)"
                    state !is ConnectionState.LoggedIn -> "Reconnecting · ${active.size} download(s) waiting"
                    else -> "${active.size} download(s) waiting in queues"
                }
                val percent = downloading.takeIf { it.isNotEmpty() }?.let { d ->
                    val total = d.sumOf { it.size }.coerceAtLeast(1)
                    (d.sumOf { downloads.bytesNow(it) } * 100 / total).toInt()
                }
                Summary(title, percent, downloading.firstOrNull()?.name)
            }.distinctUntilChanged().flowOn(Dispatchers.Default).sample(UPDATE_MS).collect { summary ->
                if (summary == null) {
                    stopSelf()
                    return@collect
                }
                val notification = build(summary.title, summary.percent, summary.text)
                shown = notification
                notifications.notify(NOTIFICATION_ID, notification)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Each startForegroundService() call has to be answered with startForeground(), also when
        // the service was already running.
        shown?.let(::foreground)
        return super.onStartCommand(intent, flags, startId)
    }

    /** Android limits how long a dataSync service may run; it must stop when told to. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppLog.w("Android stopped the background download service: its time limit was reached")
        showStopped()
        stopSelf()
    }

    /** False when Android refused, e.g. because the time limit is already used up. */
    private fun foreground(notification: Notification): Boolean = try {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        shown = notification
        true
    } catch (e: Exception) {
        AppLog.w("Could not keep downloads running in the background", e)
        showStopped()
        stopSelf()
        false
    }

    /** Tells the user why downloads may stop, and how to continue. Removed when the service starts again. */
    private fun showStopped() {
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("Android paused background downloads")
            .setContentText("Open SeekSoul to continue.")
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .build()
        runCatching { notifications.notify(STOPPED_NOTIFICATION_ID, notification) }
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )

    private fun build(title: String, progress: Int?, text: String? = null): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
            .apply { if (progress != null) setProgress(100, progress, false) }
            .build()

    private data class Summary(val title: String, val percent: Int?, val text: String?)

    companion object {
        const val UPDATE_MS = 1_000L
        const val CHANNEL = "downloads"
        const val NOTIFICATION_ID = 1
        const val STOPPED_NOTIFICATION_ID = 2
    }
}
