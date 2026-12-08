package dev.seeksoul.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import dev.seeksoul.data.ThemeMode

private val Light = lightColorScheme(
    primary = Color(0xFF5B4BB7),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE5DEFF),
    onPrimaryContainer = Color(0xFF170065),
    secondary = Color(0xFF5E5C71),
    secondaryContainer = Color(0xFFE4DFF9),
    tertiary = Color(0xFF00696E),
    tertiaryContainer = Color(0xFF9CF0F5),
    onTertiaryContainer = Color(0xFF002022),
    background = Color(0xFFFCF8FF),
    surface = Color(0xFFFCF8FF),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFC8BFFF),
    onPrimary = Color(0xFF2C1A87),
    primaryContainer = Color(0xFF43329E),
    onPrimaryContainer = Color(0xFFE5DEFF),
    secondary = Color(0xFFC8C3DC),
    secondaryContainer = Color(0xFF464559),
    tertiary = Color(0xFF80D4D9),
    tertiaryContainer = Color(0xFF004F53),
    onTertiaryContainer = Color(0xFF9CF0F5),
    background = Color(0xFF131218),
    surface = Color(0xFF131218),
)

@Composable
fun isDark(mode: ThemeMode): Boolean = when (mode) {
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
}

@Composable
fun SeekSoulTheme(dark: Boolean, dynamicColor: Boolean, content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val scheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> Dark
        else -> Light
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
