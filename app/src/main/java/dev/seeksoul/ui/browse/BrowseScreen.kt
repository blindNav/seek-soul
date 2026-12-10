@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package dev.seeksoul.ui.browse

import dev.seeksoul.ui.search.IgnoreUserDialog
import androidx.compose.material.icons.filled.PersonAddAlt1
import androidx.compose.material.icons.filled.PersonOff
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.seeksoul.SeekSoulApp
import dev.seeksoul.slsk.AudioFormat
import dev.seeksoul.slsk.AudioResult
import dev.seeksoul.slsk.ImageFormat
import dev.seeksoul.slsk.SearchFile
import dev.seeksoul.slsk.ShareIndex
import dev.seeksoul.ui.AlbumArt
import dev.seeksoul.ui.AnyFileDownloadDialog
import dev.seeksoul.ui.needsDownloadWarning
import dev.seeksoul.slsk.MediaKinds
import dev.seeksoul.ui.formatCount
import dev.seeksoul.ui.formatDuration
import dev.seeksoul.ui.formatSize
import dev.seeksoul.ui.plural
import dev.seeksoul.ui.search.FormatBadge
import dev.seeksoul.ui.search.InfoBadge

@Composable
fun BrowseScreen(vm: BrowseViewModel, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val s by vm.state.collectAsStateWithLifecycle()
    val queued by vm.queuedKeys.collectAsStateWithLifecycle()
    BackHandler { if (!vm.back()) onClose() }
    val ignoredUsers by vm.ignoredUsers.collectAsStateWithLifecycle()
    var confirmIgnore by remember { mutableStateOf(false) }
    if (confirmIgnore) {
        val ignored = s.user in ignoredUsers
        IgnoreUserDialog(s.user, ignored, onConfirm = { vm.setIgnored(s.user, !ignored); confirmIgnore = false }, onDismiss = { confirmIgnore = false })
    }

    Column(modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Column {
                    Text(s.user, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val idx = s.index
                    Text(
                        when {
                            idx != null && s.complete -> "${plural(idx.folders.size, "folder")} · ${plural(idx.totalFiles, "file")} shared"
                            s.loading -> "Getting shared folders…"
                            else -> "Shared folders"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Close") } },
            actions = {
                val ignored = s.user in ignoredUsers
                if (s.user.isNotEmpty()) {
                    IconButton(onClick = { confirmIgnore = true }) {
                        Icon(
                            if (ignored) Icons.Filled.PersonAddAlt1 else Icons.Filled.PersonOff,
                            if (ignored) "Stop ignoring ${s.user}" else "Ignore ${s.user}",
                        )
                    }
                }
                if (s.path.isNotEmpty()) {
                    IconButton(onClick = { vm.navigate(ShareIndex.parentOf(s.path)) }) { Icon(Icons.Filled.ArrowUpward, "Parent folder") }
                }
            },
        )
        if (s.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        Breadcrumbs(s.user, s.path, onNavigate = vm::navigate)
        s.error?.let { err ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                TextButton(onClick = vm::retry) { Text("Retry") }
            }
        }

        val idx = s.index
        if (idx == null) {
            Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                if (s.loading) {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(16.dp))
                    Text("Asking ${s.user} for their shared folders…", style = MaterialTheme.typography.bodyMedium)
                    Text("Large libraries can take a minute.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            return@Column
        }
        FolderContents(idx, s.path, s.complete, queued, vm)
    }
}

@Composable
private fun Breadcrumbs(user: String, path: String, onNavigate: (String) -> Unit) {
    val parts = if (path.isEmpty()) emptyList() else path.split('\\')
    val listState = rememberLazyListState()
    // Keep the current folder (last crumb) in view.
    LaunchedEffect(path) { listState.scrollToItem(parts.size) }
    LazyRow(state = listState, contentPadding = PaddingValues(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        item { Crumb(user, selected = parts.isEmpty()) { onNavigate("") } }
        itemsIndexed(parts) { i, part ->
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.outline)
            Crumb(part, selected = i == parts.lastIndex) { onNavigate(parts.take(i + 1).joinToString("\\")) }
        }
    }
}

@Composable
private fun Crumb(text: String, selected: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 8.dp)) {
        Text(text, fontWeight = if (selected) FontWeight.Bold else null, maxLines = 1)
    }
}

@Composable
private fun FolderContents(idx: ShareIndex, path: String, complete: Boolean, queued: Set<String>, vm: BrowseViewModel) {
    val files = idx.filesIn(path).sortedBy { it.baseName.lowercase() }
    val subfolders = idx.subfolders(path)
    val siblings = if (path.isNotEmpty() && complete) idx.siblings(path) else emptyList()
    val artwork = (LocalContext.current.applicationContext as SeekSoulApp).artwork
    var confirm by remember { mutableStateOf<SearchFile?>(null) }
    confirm?.let { f ->
        AnyFileDownloadDialog(f, idx.username, onConfirm = { vm.download(f); confirm = null }, onDismiss = { confirm = null })
    }

    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
        if (path.isNotEmpty()) item(key = "header") {
            ElevatedCard(Modifier.fillMaxWidth().padding(12.dp)) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    AlbumArt("browse:${idx.username}:$path", size = 88.dp) { artwork.forRemotePath("$path\\x") }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(ShareIndex.nameOf(path), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOfNotNull(
                                if (files.isNotEmpty()) "${plural(files.size, "file")} · ${formatSize(files.sumOf { it.size })}" else null,
                                if (subfolders.isNotEmpty()) plural(subfolders.size, "folder") else null,
                            ).joinToString(" · ").ifEmpty { "Empty folder" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(8.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (files.isNotEmpty()) {
                                FilledTonalButton(onClick = { vm.downloadFolder(path, withSubfolders = false) }) {
                                    Icon(Icons.Filled.Download, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Folder")
                                }
                            }
                            if (subfolders.isNotEmpty()) {
                                OutlinedButton(onClick = { vm.downloadFolder(path, withSubfolders = true) }) { Text("With subfolders") }
                            }
                        }
                    }
                }
            }
        }

        if (path.isNotEmpty()) item(key = "up") {
            FolderRow(Icons.Filled.ArrowUpward, "Parent folder", ShareIndex.nameOf(ShareIndex.parentOf(path)).ifEmpty { idx.username }) {
                vm.navigate(ShareIndex.parentOf(path))
            }
        }
        if (subfolders.isNotEmpty()) {
            item(key = "h-sub") { SectionTitle("Folders") }
            items(subfolders, key = { "sub:$it" }) { sub ->
                FolderRow(Icons.Filled.Folder, ShareIndex.nameOf(sub), folderSummary(idx, sub)) { vm.navigate(sub) }
            }
        }
        if (files.isNotEmpty()) {
            item(key = "h-files") { SectionTitle("Files") }
            items(files, key = { "file:${it.filename}" }) { f ->
                FileRow(f, queued = "${idx.username}\u0000${f.filename}" in queued, onDownload = {
                    if (needsDownloadWarning(f)) confirm = f else vm.download(f)
                })
                HorizontalDivider(Modifier.padding(start = 56.dp))
            }
        }
        if (siblings.isNotEmpty()) {
            item(key = "h-sib") { SectionTitle("Related: other folders in ${ShareIndex.nameOf(ShareIndex.parentOf(path)).ifEmpty { idx.username }}") }
            items(siblings, key = { "sib:$it" }) { sib ->
                FolderRow(Icons.Filled.Folder, ShareIndex.nameOf(sib), folderSummary(idx, sib)) { vm.navigate(sib) }
            }
        }
        if (!complete) item(key = "partial") {
            Text(
                "Showing this folder only. Parent and related folders appear when the full list arrives.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp),
            )
        }
    }
}

private fun folderSummary(idx: ShareIndex, path: String): String {
    val n = idx.filesIn(path).size
    val subs = idx.subfolders(path).size
    return listOfNotNull(
        if (n > 0) "${formatCount(n)} file${if (n == 1) "" else "s"}" else null,
        if (subs > 0) "${formatCount(subs)} folder${if (subs == 1) "" else "s"}" else null,
    ).joinToString(" · ").ifEmpty { "Empty" }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

@Composable
private fun FolderRow(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, subtitle: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.outline)
    }
}

@Composable
private fun FileRow(f: SearchFile, queued: Boolean, onDownload: () -> Unit) {
    val audio = AudioFormat.fromExtension(f.ext)
    val image = ImageFormat.fromExtension(f.ext)
    // Music and pictures download directly; any other type asks for confirmation first (see FolderContents).
    val executable = MediaKinds.isExecutable(f.ext)
    Row(
        Modifier.fillMaxWidth().clickable(enabled = !queued, onClick = onDownload).padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            when {
                audio != null -> Icons.Filled.AudioFile
                image != null -> Icons.Filled.Image
                executable -> Icons.Filled.Warning
                else -> Icons.AutoMirrored.Filled.InsertDriveFile
            },
            null, tint = if (executable) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline,
        )
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                f.baseName, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (audio != null) {
                    FormatBadge(audio)
                    InfoBadge(AudioResult("", f, audio, false, 0, 0).qualityLabel)
                    formatDuration(f.durationSec)?.let { InfoBadge(it) }
                } else if (image != null) {
                    InfoBadge(image.label)
                } else {
                    InfoBadge(f.ext.ifEmpty { "?" }.uppercase())
                }
                InfoBadge(formatSize(f.size))
            }
        }
        IconButton(onClick = onDownload, enabled = !queued) {
            if (queued) Icon(Icons.Filled.CheckCircle, "Queued", tint = MaterialTheme.colorScheme.primary)
            else Icon(Icons.Filled.Download, "Download")
        }
    }
}
