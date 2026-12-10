@file:OptIn(ExperimentalFoundationApi::class)

package dev.seeksoul.ui.search

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.seeksoul.slsk.FileCategory
import dev.seeksoul.slsk.FileKind
import dev.seeksoul.slsk.FileResult
import dev.seeksoul.slsk.MediaKinds
import dev.seeksoul.slsk.PresetKind
import dev.seeksoul.slsk.SortOrder
import dev.seeksoul.ui.AnyFileDownloadDialog
import dev.seeksoul.ui.browse.LocalOpenFolder
import dev.seeksoul.ui.formatCount
import dev.seeksoul.ui.formatSize
import dev.seeksoul.ui.needsDownloadWarning
import dev.seeksoul.ui.plural

private val fileSorts = listOf(SortOrder.SIZE_DESC, SortOrder.SPEED, SortOrder.QUEUE, SortOrder.SIZE_ASC, SortOrder.NAME)

/** Every result of the search, whatever its type. Non-media downloads are confirmed first. */
@Composable
fun FilesPane(vm: SearchViewModel, ui: FilesUi, queued: Set<String>, lastQuery: String?, searching: Boolean) {
    val filter by vm.fileFilter.collectAsStateWithLifecycle()
    val sort by vm.fileSort.collectAsStateWithLifecycle()
    var sortMenu by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<FileResult?>(null) }

    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        item { PresetChip(vm, PresetKind.FILES) }
        item {
            Box {
                FilterChip(
                    selected = false, onClick = { sortMenu = true }, label = { Text(sort.label) },
                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.Sort, null, Modifier.size(18.dp)) },
                )
                DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                    fileSorts.forEach { o ->
                        DropdownMenuItem(text = { Text(o.label) }, onClick = { vm.fileSort.value = o; sortMenu = false })
                    }
                }
            }
        }
        item {
            FilterChip(
                selected = filter.otherOnly,
                onClick = { vm.fileFilter.value = filter.copy(otherOnly = !filter.otherOnly) },
                label = { Text("Not music/pictures") },
            )
        }
        item {
            FilterChip(
                selected = filter.hidePrograms,
                onClick = { vm.fileFilter.value = filter.copy(hidePrograms = !filter.hidePrograms) },
                label = { Text("Hide programs") },
            )
        }
        item {
            ChoiceChip(
                label = filter.maxSizeMb?.let { "≤ ${formatSize(it * 1024L * 1024L)}" } ?: "Max size",
                selected = filter.maxSizeMb != null,
                options = listOf(null, 10, 100, 1024, 4096),
                optionLabel = { it?.let { mb -> "Up to ${formatSize(mb * 1024L * 1024L)}" } ?: "Any size" },
                onPick = { vm.fileFilter.value = filter.copy(maxSizeMb = it) },
            )
        }
        item {
            ChoiceChip(
                label = filter.maxDurationSec?.let { "≤ ${it / 60} min" } ?: "Max length",
                selected = filter.maxDurationSec != null,
                options = listOf(null, 5 * 60, 10 * 60, 30 * 60, 60 * 60),
                optionLabel = { it?.let { s -> "Up to ${s / 60} min" } ?: "Any length" },
                onPick = { vm.fileFilter.value = filter.copy(maxDurationSec = it) },
            )
        }
        item {
            FilterChip(
                selected = filter.freeSlotOnly,
                onClick = { vm.fileFilter.value = filter.copy(freeSlotOnly = !filter.freeSlotOnly) },
                label = { Text("Free slot") },
            )
        }
        // A chosen type stays visible even when it drops out of the most common ones.
        val exts = (ui.topExtensions + listOfNotNull(filter.extension)).distinct()
        items(exts) { ext ->
            FilterChip(
                selected = filter.extension == ext,
                onClick = { vm.fileFilter.value = filter.copy(extension = if (filter.extension == ext) null else ext) },
                label = { Text(".$ext") },
            )
        }
    }
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(FileCategory.entries) { cat ->
            FilterChip(
                selected = filter.category == cat,
                onClick = { vm.fileFilter.value = filter.copy(category = if (filter.category == cat) null else cat) },
                label = { Text(cat.label) },
            )
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Warning, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            "Files here are not checked. Programs, APKs and archives can contain malware.",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }
    if (lastQuery != null) {
        Text(
            "${plural(ui.files.size, "file")}  (of ${formatCount(ui.total)})",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
    when {
        lastQuery == null -> EmptyHint("Search for any file", "Every file type that matches your search appears here.")
        ui.files.isEmpty() && searching -> EmptyHint("Searching…", "Results stream in from peers over ~20 seconds.")
        ui.files.isEmpty() && ui.total > 0 -> EmptyHint("No files match your filters", "${formatCount(ui.total)} are hidden by filters.")
        ui.files.isEmpty() -> EmptyHint("No files found", "Try different words.")
        else -> LazyColumn(contentPadding = PaddingValues(vertical = 4.dp)) {
            items(ui.files, key = { it.key }) { r ->
                FileResultRow(r, queued = r.key in queued, onDownload = {
                    if (needsDownloadWarning(r.file)) confirm = r else vm.download(r)
                })
                HorizontalDivider(Modifier.padding(start = 16.dp))
            }
        }
    }

    confirm?.let { r ->
        AnyFileDownloadDialog(
            r.file, r.username,
            onConfirm = { vm.download(r); confirm = null },
            onDismiss = { confirm = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FileResultRow(r: FileResult, queued: Boolean, onDownload: () -> Unit) {
    val userActions = LocalUserActions.current
    val openFolder = LocalOpenFolder.current
    val executable = MediaKinds.isExecutable(r.file.ext)
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().combinedClickable(enabled = !queued, onClick = onDownload, onLongClick = { userActions(r.username) }).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            when (r.kind) {
                FileKind.AUDIO -> Icons.Filled.AudioFile
                FileKind.IMAGE -> Icons.Filled.Image
                FileKind.OTHER -> if (executable) Icons.Filled.Warning else Icons.AutoMirrored.Filled.InsertDriveFile
            },
            null,
            tint = if (executable) c.error else c.outline,
            modifier = Modifier.size(32.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(r.file.baseName, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                "${r.username} · ${r.file.folder.split('\\').takeLast(2).joinToString(" › ")}",
                style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val ext = r.file.ext.ifEmpty { "?" }.uppercase()
                if (executable) Pill(ext, c.errorContainer, c.onErrorContainer, bold = true)
                else Pill(ext, c.secondaryContainer, c.onSecondaryContainer, bold = true)
                InfoBadge(formatSize(r.file.size))
                AvailabilityBadges(r.slotFree, r.queueLength, r.avgSpeed)
            }
        }
        IconButton(onClick = { openFolder(r.username, r.file.folder) }) { Icon(Icons.Filled.FolderOpen, "Open folder") }
        IconButton(onClick = onDownload, enabled = !queued) {
            if (queued) Icon(Icons.Filled.CheckCircle, "Queued", tint = c.primary)
            else Icon(Icons.Filled.Download, "Download")
        }
    }
}

/** A chip that opens a menu of [options]; picking one calls [onPick]. */
@Composable
private fun <T> ChoiceChip(label: String, selected: Boolean, options: List<T>, optionLabel: (T) -> String, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(selected = selected, onClick = { open = true }, label = { Text(label) })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { o -> DropdownMenuItem(text = { Text(optionLabel(o)) }, onClick = { onPick(o); open = false }) }
        }
    }
}
