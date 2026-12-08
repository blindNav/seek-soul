package dev.seeksoul

import android.Manifest
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.seeksoul.data.Settings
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
}

private enum class Tab(val label: String, val icon: ImageVector) {
    SEARCH("Search", Icons.Filled.Search),
    DOWNLOADS("Downloads", Icons.Filled.Download),
    SETTINGS("Settings", Icons.Filled.Settings),
}

@Composable
private fun AppScaffold(app: SeekSoulApp) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val downloads by app.downloads.items.collectAsStateWithLifecycle()
    val activeCount = downloads.count { it.status.active }
    Scaffold(
        bottomBar = {
            NavigationBar {
                Tab.entries.forEachIndexed { i, t ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = {
                            if (t == Tab.DOWNLOADS && activeCount > 0) {
                                BadgedBox(badge = { Badge { Text("$activeCount") } }) { Icon(t.icon, null) }
                            } else Icon(t.icon, null)
                        },
                        label = { Text(t.label) },
                    )
                }
            }
        },
    ) { padding ->
        val modifier = Modifier.padding(padding)
        when (Tab.entries[tab]) {
            Tab.SEARCH -> SearchScreen(modifier, onOpenSettings = { tab = Tab.SETTINGS.ordinal })
            Tab.DOWNLOADS -> DownloadsScreen(modifier)
            Tab.SETTINGS -> SettingsScreen(modifier)
        }
    }
}
