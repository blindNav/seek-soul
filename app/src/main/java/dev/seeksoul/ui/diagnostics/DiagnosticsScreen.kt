@file:OptIn(ExperimentalMaterial3Api::class)

package dev.seeksoul.ui.diagnostics

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.seeksoul.BuildConfig
import dev.seeksoul.SeekSoulApp
import dev.seeksoul.data.AppLog
import dev.seeksoul.data.DownloadStatus
import dev.seeksoul.data.Settings
import dev.seeksoul.slsk.ConnectionState
import dev.seeksoul.slsk.SoulseekClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun DiagnosticsScreen(onClose: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val app = context.applicationContext as SeekSoulApp
    val connection by app.client.state.collectAsStateWithLifecycle()
    val downloads by app.downloads.items.collectAsStateWithLifecycle()
    val log by AppLog.lines.collectAsStateWithLifecycle()
    val settings by app.settings.settings.collectAsStateWithLifecycle(initialValue = Settings())
    val scope = rememberCoroutineScope()
    // Counters aren't observable; refresh them every second while the screen is open.
    var tick by androidx.compose.runtime.remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1_000); tick++ } }
    BackHandler(onBack = onClose)

    val report = buildReport(app, connection, downloads.groupingBy { it.status }.eachCount(), log, tick)

    Column(modifier.fillMaxSize().testTag("diagnostics")) {
        TopAppBar(
            title = { Text("Diagnostics") },
            navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Close") } },
            actions = {
                TextButton(onClick = { copy(context, report) }) { Text("Copy") }
            },
        )
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Section("App") {
                Line("Version", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) ${BuildConfig.BUILD_TYPE}")
                Line("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
            }
            Section("Connection") {
                Line("State", describe(connection))
                Line("Server", app.client.serverAddress)
                Line("Listening port", app.client.listenPort.takeIf { it > 0 }?.toString() ?: "–")
                Line("Open peer connections", app.client.openPeerConnections.toString())
                Line("Peers waiting to be dialled", app.client.pendingDialCount.toString())
            }
            Section("Network counters") {
                val stats = app.client.stats.toSortedMap()
                if (stats.isEmpty()) Text("Nothing yet", style = MaterialTheme.typography.bodySmall)
                stats.forEach { (k, v) -> Line(describeCounter(k), v.toString()) }
            }
            Section("Downloads") {
                val byStatus = downloads.groupingBy { it.status }.eachCount()
                if (byStatus.isEmpty()) Text("None", style = MaterialTheme.typography.bodySmall)
                DownloadStatus.entries.forEach { st -> byStatus[st]?.let { Line(st.label, it.toString()) } }
            }
            ServerOverride(settings) { host, port ->
                scope.launch {
                    app.settings.setServer(host, port)
                    app.connect()
                }
            }
            Section("Log") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { copy(context, report) }) { Text("Copy report") }
                    TextButton(onClick = AppLog::clear) { Text("Clear log") }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    log.takeLast(200).joinToString("\n").ifEmpty { "Empty" },
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                )
            }
        }
    }
}

@Composable
private fun ServerOverride(settings: Settings, onApply: (String?, Int?) -> Unit) {
    var host by rememberSaveable(settings.serverHost) { mutableStateOf(settings.serverHost ?: "") }
    var port by rememberSaveable(settings.serverPort) { mutableStateOf(settings.serverPort?.toString() ?: "") }
    Section("Advanced: server") {
        Text(
            "Leave empty to use the official server (${SoulseekClient.DEFAULT_HOST}:${SoulseekClient.DEFAULT_PORT}). " +
                "Only change this for testing.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(host, { host = it.trim() }, label = { Text("Host") }, singleLine = true, modifier = Modifier.weight(2f))
            OutlinedTextField(
                port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { onApply(host.ifBlank { null }, port.toIntOrNull()) },
                enabled = host.isBlank() || port.toIntOrNull() in 1..65535,
            ) { Text("Save & reconnect") }
            if (settings.serverHost != null) TextButton(onClick = { onApply(null, null) }) { Text("Use official server") }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}

@Composable
private fun Line(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
}

private fun describe(c: ConnectionState) = when (c) {
    is ConnectionState.LoggedIn -> "Logged in as ${c.username}"
    ConnectionState.Connecting -> "Connecting"
    ConnectionState.Disconnected -> "Disconnected"
    is ConnectionState.Error -> "Error: ${c.message}"
}

private val serverNames = mapOf(
    3 to "peer addresses", 18 to "connect requests", 32 to "pings", 41 to "logged out elsewhere",
    64 to "room list", 69 to "privileged users", 83 to "parent min speed", 84 to "parent speed ratio",
    102 to "possible parents", 104 to "wishlist interval", 160 to "excluded search phrases", 1001 to "can't connect",
)

/** Human names for the client's raw counters. */
internal fun describeCounter(key: String): String = when {
    key == "accept" -> "Incoming connections accepted"
    key == "ctp-dropped" -> "Connect requests dropped (backlog full)"
    key.startsWith("ctp-ok:") -> "Connect requests answered (${key.substringAfter(':')})"
    key.startsWith("ctp-fail:") -> "Connect requests failed (${key.substringAfter(':')})"
    key.startsWith("ctp:") -> "Connect requests from server (${key.substringAfter(':')})"
    key == "resp-token-miss" -> "Search results for old searches"
    key == "resp-emit-drop" -> "Search results dropped (UI busy)"
    key == "peer-event-drop" -> "Transfer messages dropped (app busy)"
    key.startsWith("peer-bad:") -> "Bad peer messages (code ${key.substringAfter(':')})"
    key == "peer:9" -> "Search results received"
    key.startsWith("peer:") -> "Peer messages (code ${key.substringAfter(':')})"
    key.startsWith("server:") -> serverNames[key.substringAfter(':').toIntOrNull()]?.let { "Server: $it" }
        ?: "Server messages (code ${key.substringAfter(':')})"
    else -> key
}

private fun buildReport(
    app: SeekSoulApp, c: ConnectionState, downloads: Map<DownloadStatus, Int>, log: List<String>, @Suppress("UNUSED_PARAMETER") tick: Int,
): String = buildString {
    appendLine("SeekSoul ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) ${BuildConfig.BUILD_TYPE}")
    appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) ${Build.MANUFACTURER} ${Build.MODEL}")
    appendLine("State: ${describe(c)}  server=${app.client.serverAddress}  port=${app.client.listenPort}")
    appendLine("Peers open=${app.client.openPeerConnections} waiting=${app.client.pendingDialCount}")
    appendLine("Counters: " + app.client.stats.toSortedMap())
    appendLine("Downloads: " + downloads.mapKeys { it.key.name })
    appendLine("--- log ---")
    log.forEach(::appendLine)
}

private fun copy(context: Context, text: String) {
    val cm = context.getSystemService(ClipboardManager::class.java)
    cm.setPrimaryClip(ClipData.newPlainText("SeekSoul diagnostics", text))
    Toast.makeText(context, "Diagnostics copied (no password included)", Toast.LENGTH_SHORT).show()
}
