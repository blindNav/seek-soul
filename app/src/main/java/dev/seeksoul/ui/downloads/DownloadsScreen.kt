package dev.seeksoul.ui.downloads

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ClearAll
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.seeksoul.SeekSoulApp
import dev.seeksoul.data.DownloadItem
import dev.seeksoul.data.DownloadStatus
import dev.seeksoul.ui.formatSize
import dev.seeksoul.ui.formatSpeed

@Composable
fun DownloadsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val manager = (context.applicationContext as SeekSoulApp).downloads
    val items by manager.items.collectAsStateWithLifecycle()

    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Downloads", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            IconButton(onClick = manager::refreshQueuePositions) { Icon(Icons.Filled.Refresh, "Refresh queue positions") }
            IconButton(onClick = manager::clearFinished) { Icon(Icons.Filled.ClearAll, "Clear finished") }
        }
        if (items.isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(Icons.Filled.Download, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.outline)
                Spacer(Modifier.height(12.dp))
                Text("No downloads yet", style = MaterialTheme.typography.titleMedium)
            }
            return@Column
        }
        // Active first (newest on top), then finished.
        val sorted = items.sortedWith(compareByDescending<DownloadItem> { it.status.active }.thenByDescending { it.id })
        LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(sorted, key = { it.id }) { item ->
                DownloadCard(
                    item,
                    onCancel = { manager.cancel(item.id) },
                    onRetry = { manager.retry(item.id) },
                    onRemove = { manager.remove(item.id) },
                    onOpen = {
                        val uri = item.savedUri ?: return@DownloadCard
                        val intent = Intent(Intent.ACTION_VIEW)
                            .setDataAndType(Uri.parse(uri), "audio/*")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        try { context.startActivity(intent) } catch (_: ActivityNotFoundException) {
                            Toast.makeText(context, "No app can play this file", Toast.LENGTH_SHORT).show()
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun DownloadCard(item: DownloadItem, onCancel: () -> Unit, onRetry: () -> Unit, onRemove: () -> Unit, onOpen: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(item.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    "${item.username} · ${item.folderName}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                when (item.status) {
                    DownloadStatus.DOWNLOADING -> LinearProgressIndicator(progress = { item.progress }, modifier = Modifier.fillMaxWidth())
                    DownloadStatus.CONNECTING, DownloadStatus.STARTING -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    else -> Unit
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    statusText(item),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (item.status == DownloadStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            when {
                item.status.active -> IconButton(onClick = onCancel) { Icon(Icons.Filled.Close, "Cancel") }
                item.status == DownloadStatus.COMPLETED -> {
                    IconButton(onClick = onOpen) { Icon(Icons.Filled.PlayArrow, "Open") }
                    IconButton(onClick = onRemove) { Icon(Icons.Filled.Delete, "Remove from list") }
                }
                else -> {
                    IconButton(onClick = onRetry) { Icon(Icons.Filled.Refresh, "Retry") }
                    IconButton(onClick = onRemove) { Icon(Icons.Filled.Delete, "Remove") }
                }
            }
        }
    }
}

private fun statusText(i: DownloadItem): String = when (i.status) {
    DownloadStatus.DOWNLOADING ->
        "${formatSize(i.bytes)} of ${formatSize(i.size)} · ${(i.progress * 100).toInt()}% · ${formatSpeed(i.speedBps)}"
    DownloadStatus.QUEUED -> "Queued by user" + (i.placeInQueue?.let { " · position $it" } ?: "")
    DownloadStatus.COMPLETED -> "Completed · ${formatSize(i.size)}"
    DownloadStatus.FAILED -> "Failed: ${i.error ?: "unknown error"}"
    else -> i.status.label
}
