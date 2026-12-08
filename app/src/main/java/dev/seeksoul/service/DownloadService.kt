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
import dev.seeksoul.data.DownloadStatus
import dev.seeksoul.slsk.ConnectionState
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Foreground service that keeps the connection and transfers alive while downloads are active. */
class DownloadService : LifecycleService() {

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_downloads), NotificationManager.IMPORTANCE_LOW)
        )
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, build("Preparing downloads…", null),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        val app = application as SeekSoulApp
        lifecycleScope.launch {
            combine(app.downloads.items, app.client.state) { items, state -> items to state }.collect { (items, state) ->
                val active = items.filter { it.status.active }
                if (active.isEmpty() || state !is ConnectionState.LoggedIn) {
                    stopSelf()
                    return@collect
                }
                val downloading = active.filter { it.status == DownloadStatus.DOWNLOADING }
                val title = when {
                    downloading.isNotEmpty() -> "Downloading ${downloading.size} file(s)"
                    else -> "${active.size} download(s) waiting in queues"
                }
                val progress = downloading.takeIf { it.isNotEmpty() }?.let { d ->
                    val total = d.sumOf { it.size }.coerceAtLeast(1)
                    (d.sumOf { it.bytes } * 100 / total).toInt()
                }
                nm.notify(NOTIFICATION_ID, build(title, progress, downloading.firstOrNull()?.name))
            }
        }
    }

    /** Android 15+ caps dataSync services; stop cleanly when the system asks. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    private fun build(title: String, progress: Int?, text: String? = null): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .apply { if (progress != null) setProgress(100, progress, false) }
            .build()
    }

    companion object {
        const val CHANNEL = "downloads"
        const val NOTIFICATION_ID = 1
    }
}
