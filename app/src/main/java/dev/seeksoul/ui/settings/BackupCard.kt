package dev.seeksoul.ui.settings

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.seeksoul.data.BackupManager
import dev.seeksoul.data.Settings
import dev.seeksoul.data.SettingsRepository
import dev.seeksoul.data.SyncState
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BackupCard(s: Settings, backup: BackupManager, repo: SettingsRepository) {
    val scope = rememberCoroutineScope()
    val state by backup.state.collectAsStateWithLifecycle()
    var pendingRestore by rememberSaveable { mutableStateOf<String?>(null) }
    /** An existing file picked for syncing; nothing happens to it until the user chose what to do. */
    var pendingExisting by rememberSaveable { mutableStateOf<String?>(null) }
    if (pendingRestore != null || pendingExisting != null) {
        DisposableEffect(backup) {
            backup.pauseAutoSync()
            onDispose { backup.resumeAutoSync() }
        }
    }

    val createFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        if (uri != null) backup.replaceInBackground(uri)
    }
    val openExisting = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) pendingExisting = uri.toString()
    }
    val pickRestore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) pendingRestore = uri.toString()
    }

    SettingsCard("Backup & sync") {
        Text(
            "Saves your settings and download list to a file you choose. Pick Google Drive in the file " +
                "picker to keep the file in Drive (the Google Drive app must be installed).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        Text("Backup file", style = MaterialTheme.typography.bodyLarge)
        Text(
            s.backupLabel ?: "Not set",
            style = MaterialTheme.typography.bodyMedium,
            color = if (s.backupUri != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        s.lastBackupAt?.let {
            Text(
                "Last synced " + if (System.currentTimeMillis() - it < 60_000) "just now"
                else DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (s.backupUri != null) {
                Button(onClick = { scope.launch { backup.syncNow() } }, enabled = state !is SyncState.Working) { Text("Sync now") }
            }
            FilledTonalButton(onClick = { createFile.launch(BackupManager.DEFAULT_FILE_NAME) }) { Text("New file…") }
            OutlinedButton(onClick = { openExisting.launch(arrayOf("application/json", "application/octet-stream", "text/*")) }) {
                Text("Use existing…")
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { pickRestore.launch(arrayOf("application/json", "application/octet-stream", "text/*")) }) {
                Text("Restore from file…")
            }
            if (s.backupUri != null) {
                TextButton(onClick = { scope.launch { backup.forgetBackupFile() } }) { Text("Stop syncing") }
            }
        }
        when (val st = state) {
            SyncState.Working -> CircularProgressIndicator(Modifier.height(24.dp))
            is SyncState.Done -> Text(st.message, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
            is SyncState.Failed -> Text(st.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            SyncState.Idle -> Unit
        }
        SwitchRow("Sync automatically", "Write the file a few seconds after anything changes", s.backupAutoSync) {
            scope.launch { repo.setBackupAutoSync(it) }
        }
        SwitchRow(
            "Include password",
            "Lets a restore log in right away. The file is plain text, so anyone who can open it sees the password",
            s.backupIncludePassword,
        ) { scope.launch { repo.setBackupIncludePassword(it) } }
    }

    pendingExisting?.let { uri ->
        AlertDialog(
            onDismissRequest = { pendingExisting = null },
            title = { Text("Use this file?") },
            text = {
                Text(
                    "Restore: your settings are replaced by the ones in the file and its downloads are added to your list. " +
                        "Later backups go to this file.\n\n" +
                        "Replace: everything in the file is overwritten with this device's settings and downloads.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    backup.restoreInBackground(uri.toUri())
                    pendingExisting = null
                }) { Text("Restore") }
            },
            dismissButton = {
                TextButton(onClick = { pendingExisting = null }) { Text("Cancel") }
                TextButton(onClick = {
                    backup.replaceInBackground(uri.toUri())
                    pendingExisting = null
                }) { Text("Replace with this device's data", color = MaterialTheme.colorScheme.error) }
            },
        )
    }

    pendingRestore?.let { uri ->
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text("Restore backup?") },
            text = { Text("Your settings will be replaced by the ones in the file. Downloads in the file are added to your list; nothing is removed. Later backups go to this file.") },
            confirmButton = {
                TextButton(onClick = {
                    backup.restoreInBackground(uri.toUri())
                    pendingRestore = null
                }) { Text("Restore") }
            },
            dismissButton = { TextButton(onClick = { pendingRestore = null }) { Text("Cancel") } },
        )
    }
}
