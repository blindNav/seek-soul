@file:OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)

package dev.seeksoul.ui.search

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.seeksoul.slsk.SortOrder

/** "user · Artist › Album": who shares a file, and the last two folders of its path. */
internal fun locationLabel(username: String, folder: String): String =
    "$username · ${folder.split('\\').takeLast(2).joinToString(" › ")}"

/**
 * One file in a result list (search tabs, a browsed folder): an optional [leading] icon, the
 * [title], where it is, its [badges], and buttons to open its folder and to download it.
 */
@Composable
internal fun ResultRow(
    title: String,
    location: String?,
    queued: Boolean,
    onDownload: () -> Unit,
    onOpenFolder: (() -> Unit)?,
    onLongClick: (() -> Unit)?,
    titleStyle: TextStyle = MaterialTheme.typography.bodyLarge,
    verticalPadding: Dp = 8.dp,
    leadingGap: Dp = 12.dp,
    /** Space above the badges. */
    badgeGap: Dp = 4.dp,
    /** Space between lines of badges, when they wrap. */
    badgeLineGap: Dp = 4.dp,
    leading: (@Composable () -> Unit)? = null,
    badges: @Composable FlowRowScope.() -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .combinedClickable(enabled = !queued, onClick = onDownload, onLongClick = onLongClick)
            .padding(start = 16.dp, end = 4.dp, top = verticalPadding, bottom = verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(leadingGap))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = titleStyle, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (location != null) {
                Text(
                    location,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (badgeGap > 0.dp) Spacer(Modifier.height(badgeGap))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(badgeLineGap), content = badges)
        }
        if (onOpenFolder != null) {
            IconButton(onClick = onOpenFolder) { Icon(Icons.Filled.FolderOpen, "Open folder") }
        }
        IconButton(onClick = onDownload, enabled = !queued) {
            if (queued) Icon(Icons.Filled.CheckCircle, "Queued", tint = MaterialTheme.colorScheme.primary)
            else Icon(Icons.Filled.Download, "Download")
        }
    }
}

/** The sort chip of a result tab: shows the current order, and a menu of [options]. */
@Composable
internal fun SortChip(sort: SortOrder, options: List<SortOrder>, onPick: (SortOrder) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(
            selected = false,
            onClick = { open = true },
            label = { Text(sort.label) },
            leadingIcon = { Icon(Icons.AutoMirrored.Filled.Sort, null, Modifier.size(18.dp)) },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { o -> DropdownMenuItem(text = { Text(o.label) }, onClick = { onPick(o); open = false }) }
        }
    }
}

/** A chip that opens a menu of [options]; picking one calls [onPick]. */
@Composable
internal fun <T> ChoiceChip(label: String, selected: Boolean, options: List<T>, optionLabel: (T) -> String, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(selected = selected, onClick = { open = true }, label = { Text(label) })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { o -> DropdownMenuItem(text = { Text(optionLabel(o)) }, onClick = { onPick(o); open = false }) }
        }
    }
}
