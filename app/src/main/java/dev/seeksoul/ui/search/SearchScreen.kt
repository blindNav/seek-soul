@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package dev.seeksoul.ui.search

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.platform.LocalContext
import dev.seeksoul.SeekSoulApp
import dev.seeksoul.slsk.AudioFormat
import dev.seeksoul.ui.AlbumArt
import dev.seeksoul.slsk.AudioResult
import dev.seeksoul.slsk.ConnectionState
import dev.seeksoul.slsk.FolderGroup
import dev.seeksoul.slsk.SortOrder
import dev.seeksoul.ui.formatCount
import dev.seeksoul.ui.formatDuration
import dev.seeksoul.ui.formatSize
import dev.seeksoul.ui.formatSpeed
import dev.seeksoul.ui.plural

@Composable
fun SearchScreen(modifier: Modifier = Modifier, onOpenSettings: () -> Unit, vm: SearchViewModel = viewModel()) {
    val connection by vm.connection.collectAsStateWithLifecycle()
    val query by vm.query.collectAsStateWithLifecycle()
    val filter by vm.filter.collectAsStateWithLifecycle()
    val sort by vm.sort.collectAsStateWithLifecycle()
    val grouped by vm.groupByFolder.collectAsStateWithLifecycle()
    val searching by vm.searching.collectAsStateWithLifecycle()
    val lastQuery by vm.lastQuery.collectAsStateWithLifecycle()
    val ui by vm.ui.collectAsStateWithLifecycle()
    val queued by vm.queuedKeys.collectAsStateWithLifecycle()
    val hasCredentials by vm.hasCredentials.collectAsStateWithLifecycle()
    var showFilters by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val loggedIn = connection is ConnectionState.LoggedIn

    Column(modifier.fillMaxSize()) {
        OutlinedTextField(
            value = query,
            onValueChange = { vm.query.value = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            placeholder = { Text("Artist, album or track") },
            leadingIcon = { Icon(Icons.Filled.Search, null) },
            trailingIcon = {
                if (query.isNotEmpty()) IconButton(onClick = vm::clear) { Icon(Icons.Filled.Clear, "Clear") }
            },
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            enabled = loggedIn,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { vm.search(); focus.clearFocus() }),
        )

        if (!loggedIn) {
            ConnectionCard(
                connection,
                onConnect = { if (hasCredentials) vm.connect() else onOpenSettings() },
                onOpenSettings = onOpenSettings,
            )
            return@Column
        }

        QuickFilters(
            filterCount = filter.activeCount,
            losslessOnly = filter.losslessOnly,
            min320 = filter.minBitrate == 320,
            freeSlot = filter.freeSlotOnly,
            grouped = grouped,
            sort = sort,
            onOpenFilters = { showFilters = true },
            onLossless = { vm.filter.value = filter.copy(losslessOnly = !filter.losslessOnly) },
            onMin320 = { vm.filter.value = filter.copy(minBitrate = if (filter.minBitrate == 320) null else 320) },
            onFreeSlot = { vm.filter.value = filter.copy(freeSlotOnly = !filter.freeSlotOnly) },
            onGrouped = { vm.groupByFolder.value = !grouped },
            onSort = { vm.sort.value = it },
        )

        if (lastQuery != null) {
            val shown = if (grouped) "${plural(ui.groups.size, "folder")} · ${plural(ui.files.size, "track")}"
            else plural(ui.files.size, "track")
            Text(
                "$shown  (of ${formatCount(ui.totalFiles)} from ${plural(ui.totalUsers, "user")})",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        AnimatedVisibility(searching) { LinearProgressIndicator(Modifier.fillMaxWidth()) }

        when {
            lastQuery == null -> EmptyHint("Search the Soulseek network", "Only audio files are shown. Use filters to narrow by format and quality.")
            ui.files.isEmpty() && searching -> EmptyHint("Searching…", "Results stream in from peers over ~20 seconds.")
            ui.files.isEmpty() && ui.totalFiles > 0 -> EmptyHint("No results match your filters", "${formatCount(ui.totalFiles)} files are hidden by filters.")
            ui.files.isEmpty() -> EmptyHint("No results", "Try fewer or different words.")
            grouped -> LazyColumn(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(ui.groups, key = { it.key }) { g ->
                    FolderCard(g, queued, onDownloadAll = { vm.downloadFolder(g) }, onDownload = vm::download)
                }
            }
            else -> LazyColumn(contentPadding = PaddingValues(vertical = 4.dp)) {
                items(ui.files, key = { it.key }) { r ->
                    TrackRow(r, queued = r.key in queued, showLocation = true, onDownload = { vm.download(r) })
                    HorizontalDivider(Modifier.padding(start = 16.dp))
                }
            }
        }
    }

    if (showFilters) {
        FilterSheet(filter, onChange = { vm.filter.value = it }, onDismiss = { showFilters = false })
    }
}

@Composable
private fun QuickFilters(
    filterCount: Int, losslessOnly: Boolean, min320: Boolean, freeSlot: Boolean, grouped: Boolean, sort: SortOrder,
    onOpenFilters: () -> Unit, onLossless: () -> Unit, onMin320: () -> Unit, onFreeSlot: () -> Unit,
    onGrouped: () -> Unit, onSort: (SortOrder) -> Unit,
) {
    var sortMenu by remember { mutableStateOf(false) }
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            FilterChip(
                selected = filterCount > 0,
                onClick = onOpenFilters,
                label = { Text(if (filterCount > 0) "Filters · $filterCount" else "Filters") },
                leadingIcon = { Icon(Icons.Filled.Tune, null, Modifier.size(18.dp)) },
            )
        }
        item {
            Box {
                FilterChip(
                    selected = false,
                    onClick = { sortMenu = true },
                    label = { Text(sort.label) },
                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.Sort, null, Modifier.size(18.dp)) },
                )
                DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                    SortOrder.entries.forEach { o ->
                        DropdownMenuItem(text = { Text(o.label) }, onClick = { onSort(o); sortMenu = false })
                    }
                }
            }
        }
        item { FilterChip(selected = grouped, onClick = onGrouped, label = { Text("Albums") },
            leadingIcon = { Icon(Icons.Filled.Folder, null, Modifier.size(18.dp)) }) }
        item { FilterChip(selected = losslessOnly, onClick = onLossless, label = { Text("Lossless") }) }
        item { FilterChip(selected = min320, onClick = onMin320, label = { Text("320+ kbps") }) }
        item { FilterChip(selected = freeSlot, onClick = onFreeSlot, label = { Text("Free slot") }) }
    }
}

@Composable
private fun FolderCard(
    g: FolderGroup, queued: Set<String>, onDownloadAll: () -> Unit, onDownload: (AudioResult) -> Unit,
) {
    var expanded by rememberSaveable(g.key) { mutableStateOf(false) }
    val allQueued = g.files.all { it.key in queued }
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.clickable { expanded = !expanded }.padding(start = 12.dp, end = 8.dp, top = 12.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                val artwork = (LocalContext.current.applicationContext as SeekSoulApp).artwork
                val path = g.files.first().file.filename
                AlbumArt("path:${g.folder}", size = 64.dp) { artwork.forRemotePath(path) }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(g.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${g.username} · ${plural(g.files.size, "track")} · ${formatSize(g.totalSize)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null, Modifier.padding(8.dp))
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    g.formats.forEach { FormatBadge(it) }
                    InfoBadge(g.best.qualityLabel)
                    AvailabilityBadges(g.slotFree, g.queueLength, g.avgSpeed)
                }
                if (allQueued) {
                    Icon(Icons.Filled.CheckCircle, "Queued", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(12.dp))
                } else {
                    FilledTonalButton(onClick = onDownloadAll, contentPadding = PaddingValues(horizontal = 12.dp)) {
                        Icon(Icons.Filled.Download, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("All")
                    }
                }
            }
        }
        AnimatedVisibility(expanded) {
            Column {
                HorizontalDivider()
                g.files.forEach { r ->
                    TrackRow(r, queued = r.key in queued, showLocation = false, onDownload = { onDownload(r) })
                }
            }
        }
    }
}

@Composable
private fun TrackRow(r: AudioResult, queued: Boolean, showLocation: Boolean, onDownload: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = !queued, onClick = onDownload).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(r.file.baseName.substringBeforeLast('.'), style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (showLocation) {
                Text(
                    "${r.username} · ${r.file.folder.split('\\').takeLast(2).joinToString(" › ")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(4.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FormatBadge(r.format)
                InfoBadge(r.qualityLabel)
                InfoBadge(formatSize(r.file.size))
                formatDuration(r.file.durationSec)?.let { InfoBadge(it) }
                if (showLocation) AvailabilityBadges(r.slotFree, r.queueLength, r.avgSpeed)
            }
        }
        IconButton(onClick = onDownload, enabled = !queued) {
            if (queued) Icon(Icons.Filled.CheckCircle, "Queued", tint = MaterialTheme.colorScheme.primary)
            else Icon(Icons.Filled.Download, "Download")
        }
    }
}

@Composable
private fun FormatBadge(f: AudioFormat) {
    val c = MaterialTheme.colorScheme
    Pill(f.label, if (f.lossless) c.tertiaryContainer else c.secondaryContainer, if (f.lossless) c.onTertiaryContainer else c.onSecondaryContainer, bold = true)
}

@Composable
private fun InfoBadge(text: String) {
    Pill(text, MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun AvailabilityBadges(slotFree: Boolean, queue: Long, speed: Long) {
    val c = MaterialTheme.colorScheme
    if (slotFree) Pill("Free slot", c.primaryContainer, c.onPrimaryContainer)
    else Pill("Queue $queue", c.errorContainer, c.onErrorContainer)
    if (speed > 0) InfoBadge(formatSpeed(speed))
}

@Composable
private fun Pill(text: String, bg: Color, fg: Color, bold: Boolean = false) {
    Surface(color = bg, contentColor = fg, shape = RoundedCornerShape(6.dp)) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (bold) FontWeight.Bold else null,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            maxLines = 1,
        )
    }
}

@Composable
private fun ConnectionCard(state: ConnectionState, onConnect: () -> Unit, onOpenSettings: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().padding(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.CloudOff, null)
                Spacer(Modifier.width(12.dp))
                Text(
                    when (state) {
                        is ConnectionState.Connecting -> "Connecting…"
                        is ConnectionState.Error -> state.message
                        else -> "Not connected to Soulseek"
                    },
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onConnect, enabled = state !is ConnectionState.Connecting) { Text("Connect") }
                TextButton(onClick = onOpenSettings) { Text("Account settings") }
            }
        }
    }
}

@Composable
private fun EmptyHint(title: String, body: String) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.Filled.LibraryMusic, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.outline)
        Spacer(Modifier.height(12.dp))
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
