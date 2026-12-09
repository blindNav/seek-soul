package dev.seeksoul.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.seeksoul.slsk.FileKind
import dev.seeksoul.slsk.MediaKinds
import dev.seeksoul.slsk.SearchFile

/** True when downloading [f] should be confirmed first: it is neither music nor a picture. */
fun needsDownloadWarning(f: SearchFile) = MediaKinds.kindOf(f) == FileKind.OTHER

/** Shown before the All files tab is used: results there can be any file, including malware. */
@Composable
fun AllFilesWarningDialog(onAccept: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        icon = { Icon(Icons.Filled.Warning, null, tint = MaterialTheme.colorScheme.error) },
        title = { Text("Files of any type") },
        text = {
            Text(
                "This tab lists every file other users share, not only music and pictures. Programs, apps (APK), " +
                    "scripts, archives and documents from strangers can contain malware or be something other " +
                    "than their name says.\n\nSeekSoul does not scan these files. Only download what you trust and " +
                    "have the right to, and check files before opening them.",
            )
        },
        confirmButton = { TextButton(onClick = onAccept) { Text("I understand") } },
        dismissButton = { TextButton(onClick = onCancel) { Text("Go back") } },
    )
}

/** Confirms downloading a file that is neither music nor a picture. */
@Composable
fun AnyFileDownloadDialog(f: SearchFile, user: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val ext = f.ext.ifEmpty { "no extension" }
    val executable = MediaKinds.isExecutable(f.ext)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Warning, null, tint = MaterialTheme.colorScheme.error) },
        title = { Text(if (executable) "Download a program?" else "Download this file?") },
        text = {
            Column {
                Text(f.baseName, fontWeight = FontWeight.SemiBold)
                Text("${ext.uppercase()} · ${formatSize(f.size)} · from $user", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(12.dp))
                Text(
                    if (executable) {
                        "This type can run code or install software when opened. Files like this are a common way " +
                            "to spread malware. Don't open or install it unless you know and trust where it came from."
                    } else {
                        "This is not a music or picture file and SeekSoul does not check it. It may not be what its " +
                            "name says."
                    },
                    color = if (executable) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Download anyway") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
