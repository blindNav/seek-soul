package dev.seeksoul.ui.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.seeksoul.BuildConfig
import dev.seeksoul.data.Settings
import dev.seeksoul.data.SettingsRepository
import dev.seeksoul.data.UpdateChecker
import dev.seeksoul.data.UpdateState
import dev.seeksoul.ui.formatSize
import kotlinx.coroutines.launch

@Composable
fun UpdatesCard(s: Settings, updates: UpdateChecker, repo: SettingsRepository) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by updates.state.collectAsStateWithLifecycle()
    fun open(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
        }
    }

    SettingsCard("Updates") {
        Text("Installed: ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(4.dp))
        when (val st = state) {
            UpdateState.Idle -> Text(
                "New versions are published on GitHub (${BuildConfig.UPDATE_REPO}).",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            UpdateState.Checking -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Text("  Checking…", style = MaterialTheme.typography.bodySmall)
            }
            is UpdateState.UpToDate -> Text("You have the latest version.", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
            is UpdateState.Failed -> Text(st.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            is UpdateState.Available -> {
                val r = st.release
                Text("Version ${r.version} is available", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
                if (r.notes.isNotBlank()) {
                    Text(r.notes.take(600), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (r.apkUrl != null) {
                        Button(onClick = { open(r.apkUrl) }) {
                            Text("Download APK" + (r.apkSize?.let { " (${formatSize(it)})" } ?: ""))
                        }
                    }
                    TextButton(onClick = { open(r.pageUrl) }) { Text("Release page") }
                }
                Text(
                    "Open the downloaded APK to install it. It updates this app and keeps your data.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = { scope.launch { updates.check() } }, enabled = state != UpdateState.Checking) {
            Text("Check for updates")
        }
        SwitchRow("Check automatically", "Once a day, when the app starts", s.autoCheckUpdates) {
            scope.launch { repo.setAutoCheckUpdates(it) }
        }
    }
}
