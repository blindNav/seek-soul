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
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Image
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
import dev.seeksoul.slsk.ImageFormat
import dev.seeksoul.slsk.ImageResult
import dev.seeksoul.slsk.PresetKind
import dev.seeksoul.slsk.SortOrder
import dev.seeksoul.ui.browse.LocalOpenFolder
import dev.seeksoul.ui.formatCount
import dev.seeksoul.ui.formatSize
import dev.seeksoul.ui.plural

/** Kept for editing: vector, layered and camera RAW files (no thumbnail). */
private val editableFormats = listOf(ImageFormat.SVG, ImageFormat.TIFF, ImageFormat.PSD, ImageFormat.RAW)

private val imageSorts = listOf(SortOrder.SIZE_DESC, SortOrder.SPEED, SortOrder.QUEUE, SortOrder.SIZE_ASC, SortOrder.NAME)

/** Picture results (cover scans, artwork, photos) from the same search as the Music tab. */
@Composable
fun ImagesPane(vm: SearchViewModel, images: ImageUi, queued: Set<String>, lastQuery: String?, searching: Boolean) {
    val filter by vm.imageFilter.collectAsStateWithLifecycle()
    val sort by vm.imageSort.collectAsStateWithLifecycle()
    var sortMenu by remember { mutableStateOf(false) }

    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        item { PresetChip(vm, PresetKind.IMAGE) }
        item {
            Box {
                FilterChip(
                    selected = false, onClick = { sortMenu = true }, label = { Text(sort.label) },
                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.Sort, null, Modifier.size(18.dp)) },
                )
                DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                    imageSorts.forEach { o ->
                        DropdownMenuItem(text = { Text(o.label) }, onClick = { vm.imageSort.value = o; sortMenu = false })
                    }
                }
            }
        }
        items(listOf(ImageFormat.JPEG, ImageFormat.PNG, ImageFormat.WEBP, ImageFormat.GIF) + editableFormats) { fmt ->
            FilterChip(
                selected = fmt in filter.formats,
                onClick = {
                    vm.imageFilter.value = filter.copy(formats = if (fmt in filter.formats) filter.formats - fmt else filter.formats + fmt)
                },
                label = { Text(fmt.label) },
            )
        }
        item {
            FilterChip(
                selected = filter.minSizeKb != null,
                onClick = { vm.imageFilter.value = filter.copy(minSizeKb = if (filter.minSizeKb == null) 300 else null) },
                label = { Text("Large (300 KB+)") },
            )
        }
        item {
            FilterChip(
                selected = filter.freeSlotOnly,
                onClick = { vm.imageFilter.value = filter.copy(freeSlotOnly = !filter.freeSlotOnly) },
                label = { Text("Free slot") },
            )
        }
    }
    if (lastQuery != null) {
        Text(
            "${plural(images.files.size, "picture")}  (of ${formatCount(images.total)})",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
    when {
        lastQuery == null -> EmptyHint("Search for pictures", "Album covers, scans and artwork that match your search appear here.")
        images.files.isEmpty() && searching -> EmptyHint("Searching…", "Results stream in from peers over ~20 seconds.")
        images.files.isEmpty() && images.total > 0 -> EmptyHint("No pictures match your filters", "${formatCount(images.total)} are hidden by filters.")
        images.files.isEmpty() -> EmptyHint("No pictures found", "Try the album name, or add words like cover or scans.")
        else -> LazyColumn(contentPadding = PaddingValues(vertical = 4.dp)) {
            items(images.files, key = { it.key }) { r ->
                ImageRow(r, queued = r.key in queued, onDownload = { vm.download(r) })
                HorizontalDivider(Modifier.padding(start = 16.dp))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ImageRow(r: ImageResult, queued: Boolean, onDownload: () -> Unit) {
    val userActions = LocalUserActions.current
    val openFolder = LocalOpenFolder.current
    Row(
        Modifier.fillMaxWidth().combinedClickable(enabled = !queued, onClick = onDownload, onLongClick = { userActions(r.username) }).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Image, null, tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(32.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(r.file.baseName, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                "${r.username} · ${r.file.folder.split('\\').takeLast(2).joinToString(" › ")}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Pill(r.format.label, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer, bold = true)
                InfoBadge(formatSize(r.file.size))
                AvailabilityBadges(r.slotFree, r.queueLength, r.avgSpeed)
            }
        }
        IconButton(onClick = { openFolder(r.username, r.file.folder) }) { Icon(Icons.Filled.FolderOpen, "Open folder") }
        IconButton(onClick = onDownload, enabled = !queued) {
            if (queued) Icon(Icons.Filled.CheckCircle, "Queued", tint = MaterialTheme.colorScheme.primary)
            else Icon(Icons.Filled.Download, "Download")
        }
    }
}
