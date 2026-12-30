package dev.seeksoul.ui.settings

import dev.seeksoul.data.SettingsRepository
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import dev.seeksoul.data.SearchPrefs
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.seeksoul.SeekSoulApp
import dev.seeksoul.data.Settings
import dev.seeksoul.keepsDownloadsAlive
import dev.seeksoul.data.ThemeMode
import dev.seeksoul.slsk.ConnectionState
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(modifier: Modifier = Modifier, onOpenDiagnostics: () -> Unit = {}) {
    val context = LocalContext.current
    val app = context.applicationContext as SeekSoulApp
    val repo = app.settings
    val scope = rememberCoroutineScope()
    val settings by repo.settings.collectAsStateWithLifecycle(initialValue = null)
    val connection by app.client.state.collectAsStateWithLifecycle()
    val s = settings ?: return

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(uri, flags)
            // Release the previous folder's grant so we don't accumulate them.
            s.downloadTreeUri?.let { old ->
                if (old != uri.toString()) runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(old), flags) }
            }
            val label = DocumentFile.fromTreeUri(context, uri)?.name ?: uri.lastPathSegment
            scope.launch { repo.setDownloadTree(uri.toString(), label) }
        }
    }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineSmall)

        // Keyed: when the saved account changes (a restore), the form must not keep the old one's values,
        // also not from the state saved when this screen was left.
        key(s.username, s.password) {
            AccountCard(s, connection,
                // In the app's scope: switching tabs right after Save must not stop the login halfway.
                onSave = { u, p -> app.appScope.launch { repo.setCredentials(u, p); app.connect() } },
                onDisconnect = { app.client.disconnect() },
                onAutoConnect = { scope.launch { repo.setAutoConnect(it) } },
            )
        }

        SettingsCard("Downloads") {
            Text("Save location", style = MaterialTheme.typography.bodyLarge)
            Text(
                s.downloadFolderLabel ?: "Music/SeekSoul (default)",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { pickFolder.launch(s.downloadTreeUri?.let(Uri::parse)) }) { Text("Choose folder") }
                if (s.downloadTreeUri != null) {
                    TextButton(onClick = { scope.launch { repo.setDownloadTree(null, null) } }) { Text("Use default") }
                }
            }
            SwitchRow("Folder per album", "Keep the uploader's album folder name", s.subfolderPerAlbum) {
                scope.launch { repo.setSubfolderPerAlbum(it) }
            }
            SwitchRow("Pictures with folders", "When downloading a whole folder, also take its cover and scans", s.folderImages) {
                scope.launch { repo.setFolderImages(it) }
            }
            Text(
                if (s.downloadTreeUri == null) "With the default location, pictures go to Pictures/SeekSoul (Android keeps " +
                    "pictures out of the Music folder). Choose a folder to keep covers next to the music."
                else "Music and pictures are saved together in the chosen folder.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
            Text("Downloads at once", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 12.dp))
            Text(
                "∞ requests everything right away. With a limit, waiting downloads start in the order of the Downloads list (use ⋮ to reorder). " +
                    "A download waiting in a user's queue also takes a place.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val limits = listOf(0, 1, 2, 3, 5)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                limits.forEachIndexed { i, n ->
                    SegmentedButton(
                        selected = s.maxActiveDownloads == n,
                        onClick = { scope.launch { repo.setMaxActiveDownloads(n) } },
                        shape = SegmentedButtonDefaults.itemShape(i, limits.size),
                        label = {
                            Text(
                                if (n == 0) "∞" else "$n", maxLines = 1,
                                modifier = if (n == 0) Modifier.semantics { contentDescription = "No limit" } else Modifier,
                            )
                        },
                    )
                }
            }
            SwitchRow(
                "Check FLAC files",
                "After download, verify the file isn't damaged or cut short, and warn when it looks converted from MP3 or another lossy format",
                s.checkFlac,
            ) { scope.launch { repo.setCheckFlac(it) } }
        }

        SettingsCard("Appearance") {
            Text("Theme", style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(8.dp))
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                ThemeMode.entries.forEachIndexed { i, mode ->
                    SegmentedButton(
                        selected = s.theme == mode,
                        onClick = { scope.launch { repo.setTheme(mode) } },
                        shape = SegmentedButtonDefaults.itemShape(i, ThemeMode.entries.size),
                        label = { Text(mode.label) },
                    )
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SwitchRow("Dynamic color", "Use colors from your wallpaper", s.dynamicColor) {
                    scope.launch { repo.setDynamicColor(it) }
                }
            }
        }

        SettingsCard("Album art") {
            Text(
                "Downloaded files show the cover embedded in them. When there is none, and for search results, " +
                    "SeekSoul can look the album up on MusicBrainz and the Cover Art Archive.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SwitchRow("Look up cover art online", "Sends artist and album names to musicbrainz.org", s.onlineArtwork) { on ->
                scope.launch {
                    repo.setOnlineArtwork(on)
                    if (on) app.artwork.clearCache() // forget misses recorded while lookups were off
                }
            }
        }

        SearchSettingsCard(repo)

        BackupCard(s, app.backup, repo)

        SettingsCard("App data") {
            Text(
                "Settings and the download list are stored inside the app (private storage, kept when you " +
                    "update the app, deleted when you uninstall it). Unfinished downloads are kept there too " +
                    "until they complete. Finished music goes to the save location above.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SettingsCard("Network") {
            var port by rememberSaveable(s.listenPort) { mutableStateOf(s.listenPort.toString()) }
            OutlinedTextField(
                value = port,
                onValueChange = { v ->
                    port = v.filter(Char::isDigit).take(5)
                    port.toIntOrNull()?.takeIf { it in 1024..65535 }?.let { scope.launch { repo.setListenPort(it) } }
                },
                label = { Text("Listening port") },
                supportingText = {
                    Text("Used on reconnect. Most mobile networks block incoming connections; downloads still work from users who accept connections.")
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        UpdatesCard(s, app.updates, repo)

        SettingsCard("Help") {
            OutlinedButton(onClick = onOpenDiagnostics) { Text("Diagnostics") }
            Text(
                "Connection state, network counters and a log. Use \"Copy report\" when something doesn't work.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }

        Text(
            "SeekSoul is an unofficial Soulseek client. It does not share files. Only download what you have the right to.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun AccountCard(
    s: Settings, connection: ConnectionState,
    onSave: (String, String) -> Unit, onDisconnect: () -> Unit, onAutoConnect: (Boolean) -> Unit,
) {
    var username by rememberSaveable { mutableStateOf(s.username) }
    val passwordState = rememberTextFieldState(s.password)
    val password = passwordState.text.toString()
    var showPassword by rememberSaveable { mutableStateOf(false) }

    SettingsCard("Soulseek account") {
        val (statusText, statusColor) = when (connection) {
            is ConnectionState.LoggedIn -> "Connected as ${connection.username}" to MaterialTheme.colorScheme.primary
            is ConnectionState.Connecting -> "Connecting…" to MaterialTheme.colorScheme.onSurfaceVariant
            is ConnectionState.Error ->
                (connection.message + if (connection.retryable) " · reconnecting automatically" else "") to MaterialTheme.colorScheme.error
            ConnectionState.Disconnected -> "Not connected" to MaterialTheme.colorScheme.onSurfaceVariant
        }
        Text(statusText, color = statusColor, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = username, onValueChange = { username = it.trim() },
            label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedSecureTextField(
            state = passwordState,
            label = { Text("Password") }, modifier = Modifier.fillMaxWidth(),
            textObfuscationMode = if (showPassword) TextObfuscationMode.Visible else TextObfuscationMode.RevealLastTyped,
            trailingIcon = {
                IconButton(onClick = { showPassword = !showPassword }) {
                    Icon(if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, "Toggle password")
                }
            },
        )
        Text(
            "New usernames are registered on first login. Keep the password: it can't be recovered.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { onSave(username, password) },
                enabled = username.isNotBlank() && password.isNotBlank() && connection !is ConnectionState.Connecting,
            ) { Text(if (connection is ConnectionState.LoggedIn) "Reconnect" else "Connect") }
            // Also while connecting or reconnecting, so the user can stop the automatic retries.
            if (connection.keepsDownloadsAlive) {
                OutlinedButton(onClick = onDisconnect) { Text(if (connection is ConnectionState.LoggedIn) "Disconnect" else "Stop") }
            }
        }
        SwitchRow("Connect on app start", null, s.autoConnect, onAutoConnect)
    }
}

@Composable
internal fun SettingsCard(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
internal fun SwitchRow(title: String, subtitle: String?, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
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
private fun SearchSettingsCard(repo: SettingsRepository) {
    val scope = rememberCoroutineScope()
    val prefs by repo.searchPrefs.collectAsStateWithLifecycle(initialValue = SearchPrefs())
    SettingsCard("Search") {
        SwitchRow("Remember searches", "Suggest recent searches under the search field", prefs.historyEnabled) { on ->
            scope.launch { repo.setSearchHistoryEnabled(on) }
        }
        if (prefs.history.isNotEmpty()) {
            TextButton(onClick = { scope.launch { repo.clearSearchHistory() } }) {
                Text("Clear ${prefs.history.size} recent search${if (prefs.history.size == 1) "" else "es"}")
            }
        }
        Spacer(Modifier.height(8.dp))
        Text("Ignored users", style = MaterialTheme.typography.bodyLarge)
        Text(
            if (prefs.ignoredUsers.isEmpty()) "None. Long-press a search result, or use the button in a user's shared folders, to ignore them."
            else "Their results are hidden from search.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        prefs.ignoredUsers.sortedBy { it.lowercase() }.forEach { user ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(user, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = { scope.launch { repo.setUserIgnored(user, false) } }) { Text("Remove") }
            }
        }
    }
}
