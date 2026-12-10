package dev.seeksoul.ui.search

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmarks
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.seeksoul.slsk.FilterPreset
import dev.seeksoul.slsk.PresetKind
import dev.seeksoul.ui.formatCount

/** Opens the actions for a result's user (ignore / stop ignoring). Provided by [SearchScreen]. */
val LocalUserActions = staticCompositionLocalOf<(String) -> Unit> { {} }

/**
 * Chips that show how many results the server's excluded phrases and the ignore list hide, and let the
 * user show them anyway. Nothing is shown when neither rule matched anything.
 */
@Composable
fun HiddenResultsBar(vm: SearchViewModel, banned: Int, ignored: Int) {
    if (banned == 0 && ignored == 0) return
    val showBanned by vm.showBanned.collectAsStateWithLifecycle()
    val showIgnored by vm.showIgnored.collectAsStateWithLifecycle()
    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (banned > 0) item {
            FilterChip(
                selected = showBanned,
                onClick = { vm.showBanned.value = !showBanned },
                label = { Text(if (showBanned) "Showing ${formatCount(banned)} server-hidden" else "${formatCount(banned)} hidden by server") },
                leadingIcon = { Icon(Icons.Filled.VisibilityOff, null, Modifier.size(18.dp)) },
            )
        }
        if (ignored > 0) item {
            FilterChip(
                selected = showIgnored,
                onClick = { vm.showIgnored.value = !showIgnored },
                label = { Text(if (showIgnored) "Showing ${formatCount(ignored)} from ignored users" else "${formatCount(ignored)} from ignored users") },
                leadingIcon = { Icon(Icons.Filled.VisibilityOff, null, Modifier.size(18.dp)) },
            )
        }
    }
}

/** A chip whose menu applies, saves and deletes filter presets for one tab. */
@Composable
fun PresetChip(vm: SearchViewModel, kind: PresetKind) {
    val prefs by vm.prefs.collectAsStateWithLifecycle()
    // Read the tab's filter so "applied" checkmarks update when it changes.
    when (kind) {
        PresetKind.AUDIO -> vm.filter.collectAsStateWithLifecycle().value
        PresetKind.IMAGE -> vm.imageFilter.collectAsStateWithLifecycle().value
        PresetKind.FILES -> vm.fileFilter.collectAsStateWithLifecycle().value
    }
    var menu by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val presets = FilterPreset.BUILT_IN.filter { it.kind == kind } + prefs.presets.filter { it.kind == kind }
    val applied = presets.firstOrNull(vm::isApplied)

    Box {
        FilterChip(
            selected = applied != null,
            onClick = { menu = true },
            label = { Text(applied?.name ?: "Presets") },
            leadingIcon = { Icon(Icons.Filled.Bookmarks, null, Modifier.size(18.dp)) },
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            presets.forEach { p ->
                DropdownMenuItem(
                    text = { Text(p.name) },
                    onClick = { vm.applyPreset(p); menu = false },
                    leadingIcon = { if (p == applied) Icon(Icons.Filled.Check, null) else Spacer(Modifier.size(24.dp)) },
                    trailingIcon = if (p.builtIn) null else {
                        { IconButton(onClick = { vm.deletePreset(p) }) { Icon(Icons.Filled.Close, "Delete preset ${p.name}") } }
                    },
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text("Save current filters…") },
                onClick = { menu = false; saving = true },
                leadingIcon = { Icon(Icons.Filled.Save, null) },
            )
        }
    }

    if (saving) {
        var name by remember { mutableStateOf("") }
        val clash = presets.any { it.builtIn && it.name.equals(name.trim(), ignoreCase = true) }
        AlertDialog(
            onDismissRequest = { saving = false },
            title = { Text("Save preset") },
            text = {
                OutlinedTextField(
                    value = name, onValueChange = { name = it.take(40) }, singleLine = true,
                    label = { Text("Name") },
                    supportingText = {
                        Text(if (clash) "A built-in preset already has this name" else "A preset with the same name is replaced")
                    },
                    isError = clash,
                )
            },
            confirmButton = {
                TextButton(enabled = name.isNotBlank() && !clash, onClick = { vm.savePreset(kind, name); saving = false }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { saving = false }) { Text("Cancel") } },
        )
    }
}

/** Recent searches matching what is typed, shown under the search field while it has focus. */
@Composable
fun HistorySuggestions(items: List<String>, onPick: (String) -> Unit, onRemove: (String) -> Unit, onClearAll: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        items.forEach { q ->
            Row(
                Modifier.fillMaxWidth().clickable { onPick(q) }.padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.History, null, tint = MaterialTheme.colorScheme.outline)
                Spacer(Modifier.width(16.dp))
                Text(q, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                IconButton(onClick = { onRemove(q) }) { Icon(Icons.Filled.Close, "Remove $q from history") }
            }
        }
        TextButton(onClick = onClearAll, modifier = Modifier.padding(start = 8.dp)) { Text("Clear search history") }
    }
}

/** Asks whether to ignore [user] (or stop ignoring them). */
@Composable
fun IgnoreUserDialog(user: String, ignored: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (ignored) "Stop ignoring $user?" else "Ignore $user?") },
        text = {
            Text(
                if (ignored) "Their results will show in search again."
                else "Their results are hidden from search. Use the \"from ignored users\" chip to show them, " +
                    "or remove them under Settings › Ignored users.",
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text(if (ignored) "Stop ignoring" else "Ignore") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
