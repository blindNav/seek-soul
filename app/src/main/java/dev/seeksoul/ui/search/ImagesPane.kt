@file:OptIn(ExperimentalFoundationApi::class)

package dev.seeksoul.ui.search

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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
fun ImagesPane(vm: SearchViewModel, queued: Set<String>, lastQuery: String?, searching: Boolean) {
    // Collected here, not by the screen: the picture results are only worked out while this tab shows.
    val images by vm.images.collectAsStateWithLifecycle()
    val filter by vm.imageFilter.collectAsStateWithLifecycle()
    val sort by vm.imageSort.collectAsStateWithLifecycle()

    HiddenResultsBar(vm, images.banned, images.ignored)
    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        item { PresetChip(vm, PresetKind.IMAGE) }
        item { SortChip(sort, imageSorts) { vm.imageSort.value = it } }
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

@Composable
private fun ImageRow(r: ImageResult, queued: Boolean, onDownload: () -> Unit) {
    val userActions = LocalUserActions.current
    val openFolder = LocalOpenFolder.current
    ResultRow(
        title = r.file.baseName,
        location = locationLabel(r.username, r.file.folder),
        queued = queued,
        onDownload = onDownload,
        onOpenFolder = { openFolder(r.username, r.file.folder) },
        onLongClick = { userActions(r.username) },
        leading = { Icon(Icons.Filled.Image, null, tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(32.dp)) },
    ) {
        Pill(r.format.label, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer, bold = true)
        InfoBadge(formatSize(r.file.size))
        AvailabilityBadges(r.slotFree, r.queueLength, r.avgSpeed)
    }
}
