package dev.seeksoul

import android.Manifest
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.seeksoul.ui.browse.BrowseScreen
import dev.seeksoul.ui.browse.BrowseViewModel
import dev.seeksoul.ui.browse.LocalOpenFolder
import dev.seeksoul.ui.diagnostics.DiagnosticsScreen
import dev.seeksoul.data.Settings
import dev.seeksoul.data.UpdateState
import dev.seeksoul.ui.downloads.DownloadsScreen
import dev.seeksoul.ui.search.SearchScreen
import dev.seeksoul.ui.settings.SettingsScreen
import dev.seeksoul.ui.theme.SeekSoulTheme
import dev.seeksoul.ui.theme.isDark

class MainActivity : ComponentActivity() {
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        val app = application as SeekSoulApp
        setContent {
            val settings by app.settings.settings.collectAsStateWithLifecycle(initialValue = Settings())
            val dark = isDark(settings.theme)
            DisposableEffect(dark) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark },
                    navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark },
                )
                onDispose {}
            }
            SeekSoulTheme(dark = dark, dynamicColor = settings.dynamicColor) {
                AppScaffold(app)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Android may have stopped the download service, or refused to start it in the background.
        (application as SeekSoulApp).ensureDownloadService()
    }
}

private enum class Tab(val label: String, val icon: ImageVector) {
    SEARCH("Search", Icons.Filled.Search),
    DOWNLOADS("Downloads", Icons.Filled.Download),
    SETTINGS("Settings", Icons.Filled.Settings),
}

@Composable
private fun AppScaffold(app: SeekSoulApp) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val tabStates = rememberSaveableStateHolder()
    val browseVm: BrowseViewModel = viewModel()
    val browse by browseVm.state.collectAsStateWithLifecycle()
    var browsing by rememberSaveable { mutableStateOf(false) }
    var diagnostics by rememberSaveable { mutableStateOf(false) }
    val openFolder: (String, String) -> Unit = { user, path -> browseVm.open(user, path); browsing = true }
    // Only the count: the scaffold must not redraw whenever a download changes.
    val activeCount by app.downloads.activeCount.collectAsStateWithLifecycle()
    val update by app.updates.state.collectAsStateWithLifecycle()
    Scaffold(
        bottomBar = {
            NavigationBar {
                Tab.entries.forEachIndexed { i, t ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i; browsing = false; diagnostics = false },
                        icon = {
                            if (t == Tab.DOWNLOADS && activeCount > 0) {
                                BadgedBox(badge = { Badge { Text("$activeCount") } }) { Icon(t.icon, null) }
                            } else if (t == Tab.SETTINGS && update is UpdateState.Available) {
                                BadgedBox(badge = { Badge() }) { Icon(t.icon, "Settings, update available") }
                            } else Icon(t.icon, null)
                        },
                        label = { Text(t.label) },
                    )
                }
            }
        },
    ) { padding ->
        val modifier = Modifier.padding(padding)
        CompositionLocalProvider(LocalOpenFolder provides openFolder) {
            // Keep the search screen composed under the browser so results and scroll position survive.
            // Each tab keeps its saved state (scroll position, open folders, dialogs) while another one shows.
            tabStates.SaveableStateProvider(tab) {
                when (Tab.entries[tab]) {
                    Tab.SEARCH -> SearchScreen(modifier, onOpenSettings = { tab = Tab.SETTINGS.ordinal })
                    Tab.DOWNLOADS -> DownloadsScreen(modifier)
                    Tab.SETTINGS -> SettingsScreen(modifier, onOpenDiagnostics = { diagnostics = true })
                }
            }
            if (diagnostics) {
                Surface(Modifier.fillMaxSize()) { DiagnosticsScreen(onClose = { diagnostics = false }, modifier = modifier) }
            }
            if (browsing && browse.user.isNotEmpty()) {
                Surface(Modifier.fillMaxSize()) {
                    BrowseScreen(browseVm, onClose = { browsing = false }, modifier = modifier)
                }
            }
        }
    }
}
