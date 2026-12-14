package dev.seeksoul.ui

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Album
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Square album cover. [key] identifies the art (so recomposition doesn't reload it); [load] fetches it.
 * Shows a disc icon while loading or when no art exists.
 */
@Composable
fun AlbumArt(key: String, size: Dp = 56.dp, modifier: Modifier = Modifier, initial: Bitmap? = null, load: suspend () -> Bitmap?) {
    val bitmap by produceState(initialValue = initial, key) { if (value == null) value = runCatching { load() }.getOrNull() }
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier.size(size).clip(shape).background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        val b = bitmap
        if (b != null) {
            // One wrapper per bitmap, so redraws reuse the same painter.
            val image = remember(b) { b.asImageBitmap() }
            Image(image, contentDescription = "Album art", contentScale = ContentScale.Crop, modifier = Modifier.size(size))
        } else {
            Icon(Icons.Filled.Album, null, tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(size * 0.5f))
        }
    }
}
