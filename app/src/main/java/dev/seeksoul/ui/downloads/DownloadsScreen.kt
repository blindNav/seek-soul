package dev.seeksoul.ui.downloads

import android.content.ActivityNotFoundException
import android.content.Intent
import android.Manifest
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ClearAll
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.TextButton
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
import dev.seeksoul.slsk.ImageFormat
import dev.seeksoul.ui.AlbumArt
import dev.seeksoul.ui.formatSize
import dev.seeksoul.ui.formatSpeed

@Composable
fun DownloadsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val manager = (context.applicationContext as SeekSoulApp).downloads
    val items by manager.items.collectAsStateWithLifecycle()
    val artwork = (context.applicationContext as SeekSoulApp).artwork
    val needsPermission by artwork.needsMediaPermission.collectAsStateWithLifecycle()
    val artGeneration by artwork.generation.collectAsStateWithLifecycle()
    val requestAudio = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        artwork.onMediaPermissionChanged(granted)
    }

    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Downloads", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            IconButton(onClick = manager::refreshQueuePositions) { Icon(Icons.Filled.Refresh, "Refresh queue positions") }
            IconButton(onClick = manager::clearFinished) { Icon(Icons.Filled.ClearAll, "Clear finished") }
        }
        if (needsPermission) {
            Card(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
            ) {
                Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Allow access to music files to show covers and play songs saved before a reinstall.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = {
                        requestAudio.launch(
                            if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
                            else Manifest.permission.READ_EXTERNAL_STORAGE,
                        )
                    }) { Text("Allow") }
                }
            }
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
                    art = {
                        val uri = item.savedUri
                        val isImage = ImageFormat.fromExtension(item.name.substringAfterLast('.', "")) != null
                        if (item.status == DownloadStatus.COMPLETED && uri != null && isImage) {
                            AlbumArt("img:$uri#$artGeneration") { artwork.forLocalImage(uri) }
                        } else if (item.status == DownloadStatus.COMPLETED && uri != null) {
                            AlbumArt("file:$uri#$artGeneration", initial = artwork.cached("file:$uri")) { artwork.forDownloadedFile(uri, item.filename) }
                        } else {
                            AlbumArt("path:${item.filename.substringBeforeLast('\\')}") { artwork.forRemotePath(item.filename) }
                        }
                    },
                    onCancel = { manager.cancel(item.id) },
                    onRetry = { manager.retry(item.id) },
                    onRemove = { manager.remove(item.id) },
                    onOpen = {
                        val uri = item.savedUri ?: return@DownloadCard
                        val intent = Intent(Intent.ACTION_VIEW)
                            .setDataAndType(Uri.parse(uri), "audio/*".let { if (ImageFormat.fromExtension(item.name.substringAfterLast('.', "")) != null) "image/*" else it })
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
private fun DownloadCard(item: DownloadItem, art: @Composable () -> Unit, onCancel: () -> Unit, onRetry: () -> Unit, onRemove: () -> Unit, onOpen: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 12.dp, top = 12.dp, bottom = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            art()
            Spacer(Modifier.width(12.dp))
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
                    val isImage = ImageFormat.fromExtension(item.name.substringAfterLast('.', "")) != null
                    IconButton(onClick = onOpen) {
                        Icon(if (isImage) Icons.Filled.Image else Icons.Filled.PlayArrow, if (isImage) "View" else "Play")
                    }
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
