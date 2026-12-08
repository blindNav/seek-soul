package dev.seeksoul.ui.browse

import androidx.compose.runtime.staticCompositionLocalOf

/** Opens the folder browser at (username, folder path). Provided by the app scaffold. */
val LocalOpenFolder = staticCompositionLocalOf<(String, String) -> Unit> { { _, _ -> } }
