package dev.seeksoul.ui.downloads

import android.content.ActivityNotFoundException
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.content.Intent
import android.Manifest
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FactCheck
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.VerticalAlignBottom
import androidx.compose.material.icons.filled.VerticalAlignTop
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import dev.seeksoul.data.FileCheck
import dev.seeksoul.data.MoveTo
import dev.seeksoul.slsk.ConnectionState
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.seeksoul.SeekSoulApp
import dev.seeksoul.data.DownloadItem
import dev.seeksoul.data.DownloadProgress
import kotlinx.coroutines.flow.StateFlow
import dev.seeksoul.data.DownloadStatus
import dev.seeksoul.slsk.ImageFormat
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import android.webkit.MimeTypeMap
import dev.seeksoul.slsk.AudioFormat
import dev.seeksoul.ui.AlbumArt
import dev.seeksoul.ui.formatClock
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
    val app = context.applicationContext as SeekSoulApp
    val loggedIn = app.client.state.collectAsStateWithLifecycle().value is ConnectionState.LoggedIn
    val maxActive = app.settings.settings.collectAsStateWithLifecycle(null).value?.maxActiveDownloads ?: 0

    @Composable
    fun Art(item: DownloadItem) {
        val uri = item.savedUri
        val ext = item.name.substringAfterLast('.', "")
        val isImage = ImageFormat.fromExtension(ext) != null
        if (item.status == DownloadStatus.COMPLETED && uri != null && isImage) {
            AlbumArt("img:$uri#$artGeneration") { artwork.forLocalImage(uri) }
        } else if (AudioFormat.fromExtension(ext) == null && !isImage) {
            // Not music or a picture: never parse it, just show the placeholder.
            AlbumArt("other:${item.filename}") { null }
        } else if (item.status == DownloadStatus.COMPLETED && uri != null) {
            AlbumArt("file:$uri#$artGeneration", initial = artwork.cached("file:$uri")) { artwork.forDownloadedFile(uri, item.filename) }
        } else {
            AlbumArt("path:${item.filename.substringBeforeLast('\\')}") { artwork.forRemotePath(item.filename) }
        }
    }

    fun open(item: DownloadItem) {
        val uri = item.savedUri ?: return
        val ext = item.name.substringAfterLast('.', "").lowercase()
        val type = when {
            ImageFormat.fromExtension(ext) != null -> "image/*"
            AudioFormat.fromExtension(ext) != null -> "audio/*"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(Uri.parse(uri), type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { context.startActivity(intent) } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "No app can open this file", Toast.LENGTH_SHORT).show()
        }
    }
    val requestAudio = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        artwork.onMediaPermissionChanged(granted)
    }

    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Downloads", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            if (items.any { it.status.active }) {
                TextButton(onClick = manager::pauseAll) { Text("Pause all") }
            } else if (items.any { it.status == DownloadStatus.PAUSED }) {
                TextButton(onClick = manager::resumeAll) { Text("Resume all") }
            }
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
        // The queue in its real order (top = next to start), then finished items, newest first.
        // Split again only when the list changes (a status change), not on every redraw.
        val (queue, finished) = remember(items) {
            items.filter { it.inQueue } to items.filterNot { it.inQueue }.sortedByDescending { it.id }
        }
        LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (queue.isNotEmpty()) {
                item(key = "h-queue") {
                    SectionHeader(
                        "In progress · ${queue.size}",
                        if (maxActive > 0) "Up to $maxActive at a time, in this order" else null,
                    )
                }
            }
            itemsIndexed(queue, key = { _, it -> it.id }, contentType = { _, _ -> "queued" }) { index, item ->
                // Booleans, not the list: the menu then stays the same lambda while the queue changes.
                val canUp = index > 0
                val canDown = index < queue.lastIndex
                DownloadCard(
                    item, loggedIn,
                    progress = if (item.status == DownloadStatus.DOWNLOADING) manager.progressOf(item.id) else null,
                    art = { Art(item) },
                    primary = {
                        when (item.status) {
                            DownloadStatus.PAUSED ->
                                IconButton(onClick = { manager.resume(item.id) }) { Icon(Icons.Filled.PlayArrow, "Resume") }
                            DownloadStatus.SAVING -> Unit // almost done: nothing to pause
                            else -> IconButton(onClick = { manager.pause(item.id) }) { Icon(Icons.Filled.Pause, "Pause") }
                        }
                    },
                    menu = { close ->
                        if (canUp) {
                            DropdownMenuItem(text = { Text("Move to top") }, onClick = { manager.move(item.id, MoveTo.TOP); close() },
                                leadingIcon = { Icon(Icons.Filled.VerticalAlignTop, null) })
                            DropdownMenuItem(text = { Text("Move up") }, onClick = { manager.move(item.id, MoveTo.UP); close() },
                                leadingIcon = { Icon(Icons.Filled.ArrowUpward, null) })
                        }
                        if (canDown) {
                            DropdownMenuItem(text = { Text("Move down") }, onClick = { manager.move(item.id, MoveTo.DOWN); close() },
                                leadingIcon = { Icon(Icons.Filled.ArrowDownward, null) })
                            DropdownMenuItem(text = { Text("Move to bottom") }, onClick = { manager.move(item.id, MoveTo.BOTTOM); close() },
                                leadingIcon = { Icon(Icons.Filled.VerticalAlignBottom, null) })
                        }
                        DropdownMenuItem(text = { Text("Cancel download") }, onClick = { manager.cancel(item.id); close() },
                            leadingIcon = { Icon(Icons.Filled.Close, null) })
                    },
                )
            }
            if (finished.isNotEmpty()) {
                item(key = "h-finished") { SectionHeader("Finished · ${finished.size}", null) }
            }
            items(finished, key = { it.id }, contentType = { "finished" }) { item ->
                val ext = item.name.substringAfterLast('.', "")
                val isImage = ImageFormat.fromExtension(ext) != null
                val isAudio = AudioFormat.fromExtension(ext) != null
                DownloadCard(
                    item, loggedIn,
                    progress = null,
                    art = { Art(item) },
                    primary = {
                        if (item.status == DownloadStatus.COMPLETED) {
                            IconButton(onClick = { open(item) }) {
                                when {
                                    isImage -> Icon(Icons.Filled.Image, "View")
                                    isAudio -> Icon(Icons.Filled.PlayArrow, "Play")
                                    else -> Icon(Icons.AutoMirrored.Filled.OpenInNew, "Open")
                                }
                            }
                        } else {
                            IconButton(onClick = { manager.retry(item.id) }) { Icon(Icons.Filled.Refresh, "Retry") }
                        }
                    },
                    menu = { close ->
                        if (item.status == DownloadStatus.COMPLETED && item.isFlac && item.check?.state != FileCheck.State.CHECKING) {
                            DropdownMenuItem(text = { Text(if (item.check == null) "Check file" else "Check again") },
                                onClick = { manager.recheck(item.id); close() },
                                leadingIcon = { Icon(Icons.Filled.FactCheck, null) })
                        }
                        DropdownMenuItem(text = { Text("Remove from list") }, onClick = { manager.remove(item.id); close() },
                            leadingIcon = { Icon(Icons.Filled.Delete, null) })
                    },
                )
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String, hint: String?) {
    Column(Modifier.padding(start = 4.dp, top = 4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun DownloadCard(
    item: DownloadItem,
    loggedIn: Boolean,
    /** Live progress, for a running transfer. Read here, so only this card redraws as it moves. */
    progress: StateFlow<DownloadProgress>?,
    art: @Composable () -> Unit,
    primary: @Composable () -> Unit,
    menu: @Composable ColumnScope.(close: () -> Unit) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 12.dp, top = 12.dp, bottom = 12.dp, end = 0.dp), verticalAlignment = Alignment.CenterVertically) {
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
                val live = progress?.collectAsStateWithLifecycle()?.value
                val bytes = live?.bytes ?: item.bytes
                when (item.status) {
                    DownloadStatus.DOWNLOADING ->
                        LinearProgressIndicator(progress = { DownloadItem.fraction(bytes, item.size) }, modifier = Modifier.fillMaxWidth())
                    DownloadStatus.PAUSED -> if (item.bytes > 0) {
                        LinearProgressIndicator(progress = { item.progress }, modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.outline)
                    }
                    DownloadStatus.CONNECTING, DownloadStatus.STARTING, DownloadStatus.SAVING -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    else -> Unit
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    statusText(item, loggedIn, bytes, live?.speedBps ?: 0),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (item.status == DownloadStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                item.check?.let { CheckLine(it) }
            }
            primary()
            var open by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { open = true }) { Icon(Icons.Filled.MoreVert, "More") }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) { menu { open = false } }
            }
        }
    }
}

@Composable
private fun CheckLine(check: FileCheck) {
    val (icon, color) = when (check.state) {
        FileCheck.State.CHECKING -> null to MaterialTheme.colorScheme.onSurfaceVariant
        FileCheck.State.OK -> Icons.Filled.CheckCircle to MaterialTheme.colorScheme.primary
        FileCheck.State.WARNING -> Icons.Filled.Warning to MaterialTheme.colorScheme.tertiary
        FileCheck.State.DAMAGED -> Icons.Filled.Error to MaterialTheme.colorScheme.error
    }
    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon == null) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
        else Icon(icon, null, Modifier.size(16.dp), tint = color)
        Spacer(Modifier.width(6.dp))
        Text(check.summary, style = MaterialTheme.typography.labelMedium, color = color)
    }
}

private fun statusText(i: DownloadItem, loggedIn: Boolean, bytes: Long, speedBps: Long): String = when (i.status) {
    DownloadStatus.DOWNLOADING ->
        "${formatSize(bytes)} of ${formatSize(i.size)} · ${(DownloadItem.fraction(bytes, i.size) * 100).toInt()}% · ${formatSpeed(speedBps)}"
    DownloadStatus.QUEUED -> "Queued by user" + (i.placeInQueue?.let { " · position $it" } ?: "")
    DownloadStatus.COMPLETED -> "Completed · ${formatSize(i.size)}"
    DownloadStatus.FAILED -> "Failed: ${i.error ?: "unknown error"}" +
        (i.retryAt?.let { " · next try at ${formatClock(it)}" } ?: "")
    DownloadStatus.WAITING -> if (loggedIn) "Waiting for a free slot" else "Waiting for connection"
    DownloadStatus.PAUSED -> "Paused" + (if (i.bytes > 0) " · ${formatSize(i.bytes)} of ${formatSize(i.size)}" else "")
    else -> i.status.label
}
