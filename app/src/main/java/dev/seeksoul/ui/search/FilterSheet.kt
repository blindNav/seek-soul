@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package dev.seeksoul.ui.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.seeksoul.slsk.AudioFilter
import dev.seeksoul.slsk.AudioFormat
import dev.seeksoul.slsk.BitrateMode
import dev.seeksoul.slsk.QualityMatch

// rememberModalBottomSheetState is deprecated in material3 1.5 in favour of rememberBottomSheetState;
// kept until that replacement's skip-partial behaviour is confirmed.
@Suppress("DEPRECATION")
@Composable
fun FilterSheet(filter: AudioFilter, onChange: (AudioFilter) -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding(),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Filters", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                TextButton(onClick = { onChange(AudioFilter()) }, enabled = filter.activeCount > 0) { Text("Reset") }
            }

            Section("Format")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AudioFormat.entries.forEach { fmt ->
                    FilterChip(
                        selected = fmt in filter.formats,
                        onClick = {
                            onChange(filter.copy(formats = if (fmt in filter.formats) filter.formats - fmt else filter.formats + fmt))
                        },
                        label = { Text(fmt.label) },
                    )
                }
            }
            SwitchRow("Lossless only", "FLAC, WAV, AIFF, APE, WavPack, DSD", filter.losslessOnly) {
                onChange(filter.copy(losslessOnly = it))
            }
            SwitchRow("CD-ready", "Lossless 16-bit / 44.1 kHz only: burns to audio CD without resampling", filter.cdReady) {
                onChange(filter.copy(cdReady = it))
            }

            Section("Quality values")
            Segmented(QualityMatch.entries, filter.qualityMatch, { it.label }) { onChange(filter.copy(qualityMatch = it)) }
            Text(
                if (filter.qualityMatch == QualityMatch.EXACT) "Bitrate, sample rate and bit depth must equal the chosen value"
                else "Bitrate, sample rate and bit depth must be at least the chosen value",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
            val prefix = if (filter.qualityMatch == QualityMatch.EXACT) "" else "Minimum "

            Section("${prefix}bitrate (lossy files)".replaceFirstChar(Char::uppercase))
            Segmented(
                options = listOf(null, 128, 192, 256, 320),
                selected = filter.minBitrate,
                label = { it?.toString() ?: "Any" },
            ) { onChange(filter.copy(minBitrate = it)) }

            Section("Bitrate mode")
            Segmented(BitrateMode.entries, filter.bitrateMode, { it.name.lowercase().replaceFirstChar(Char::uppercase) }) {
                onChange(filter.copy(bitrateMode = it))
            }

            Section("${prefix}sample rate".replaceFirstChar(Char::uppercase))
            Segmented(
                options = listOf(null, 44_100, 48_000, 96_000, 192_000),
                selected = filter.minSampleRate,
                label = { it?.let { hz -> if (hz % 1000 == 0) "${hz / 1000}k" else "%.1fk".format(hz / 1000.0) } ?: "Any" },
            ) { onChange(filter.copy(minSampleRate = it)) }

            Section("${prefix}bit depth".replaceFirstChar(Char::uppercase))
            Segmented(listOf(null, 16, 24), filter.minBitDepth, { it?.let { b -> "$b-bit" } ?: "Any" }) {
                onChange(filter.copy(minBitDepth = it))
            }
            SwitchRow("Hide unknown quality", "Skip files that report no bitrate or sample rate", filter.hideUnknownQuality) {
                onChange(filter.copy(hideUnknownQuality = it))
            }

            HorizontalDivider(Modifier.padding(vertical = 12.dp))
            Section("Availability")
            SwitchRow("Free upload slot only", "Downloads can start right away", filter.freeSlotOnly) {
                onChange(filter.copy(freeSlotOnly = it))
            }
            Segmented(
                options = listOf(null, 0, 10, 50, 200),
                selected = filter.maxQueue,
                label = { it?.let { q -> "≤$q" } ?: "Any queue" },
            ) { onChange(filter.copy(maxQueue = it)) }

            Section("File size (MB)")
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                NumberField("Min", filter.minSizeMb, Modifier.weight(1f)) { onChange(filter.copy(minSizeMb = it)) }
                NumberField("Max", filter.maxSizeMb, Modifier.weight(1f)) { onChange(filter.copy(maxSizeMb = it)) }
            }

            Section("Duration")
            Segmented(
                options = listOf(null, 60, 120, 600),
                selected = filter.minDurationSec,
                label = { when (it) { null -> "Any"; 600 -> "≥10 min"; else -> "≥${it / 60} min" } },
            ) { onChange(filter.copy(minDurationSec = it)) }

            Section("Path contains")
            OutlinedTextField(
                value = filter.includeWords, onValueChange = { onChange(filter.copy(includeWords = it)) },
                placeholder = { Text("e.g. remaster 2011") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = filter.excludeWords, onValueChange = { onChange(filter.copy(excludeWords = it)) },
                label = { Text("Exclude words") }, placeholder = { Text("e.g. live karaoke") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
    )
}

@Composable
private fun SwitchRow(title: String, subtitle: String?, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = checked, onCheckedChange = onChecked)
    }
}

@Composable
private fun <T> Segmented(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { i, opt ->
            SegmentedButton(
                selected = opt == selected,
                onClick = { onSelect(opt) },
                shape = SegmentedButtonDefaults.itemShape(index = i, count = options.size),
                icon = {},
                label = { Text(label(opt), maxLines = 1, style = MaterialTheme.typography.labelMedium) },
            )
        }
    }
}

@Composable
private fun NumberField(label: String, value: Int?, modifier: Modifier, onValue: (Int?) -> Unit) {
    OutlinedTextField(
        value = value?.toString() ?: "",
        onValueChange = { s -> onValue(s.filter(Char::isDigit).take(6).toIntOrNull()) },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier,
    )
}
