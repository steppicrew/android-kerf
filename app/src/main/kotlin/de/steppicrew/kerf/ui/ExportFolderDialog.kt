package de.steppicrew.kerf.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.steppicrew.kerf.R
import de.steppicrew.kerf.export.MediaStoreTarget
import de.steppicrew.kerf.export.exportFolderLabel
import de.steppicrew.kerf.settings

/**
 * Opens the export folder dialog when the returned function is called; choosing a folder goes
 * through the system's folder picker. Keep it composed while the picker is open (outside a menu).
 */
@Composable
fun rememberExportFolderChooser(): () -> Unit {
    val settings = LocalContext.current.settings
    var show by remember { mutableStateOf(false) }
    val folder by settings.exportFolder.collectAsStateWithLifecycle()
    val pick =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
            if (tree != null) settings.setExportFolder(tree)
        }
    if (show) {
        ExportFolderDialog(
            folder = folder,
            onChoose = {
                show = false
                pick.launch(folder)
            },
            onDefault = {
                show = false
                settings.setExportFolder(null)
            },
            onDismiss = { show = false },
        )
    }
    return { show = true }
}

/** Where exports go: Movies/Kerf, or a folder chosen with the system's folder picker. */
@Composable
private fun ExportFolderDialog(
    folder: Uri?,
    onChoose: () -> Unit,
    onDefault: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val label = remember(folder) { folder?.let { exportFolderLabel(context, it) } ?: MediaStoreTarget.DEFAULT_FOLDER }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.export_folder_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.export_folder_current))
                Text(label, style = MaterialTheme.typography.titleMedium)
            }
        },
        confirmButton = { TextButton(onClick = onChoose) { Text(stringResource(R.string.export_folder_choose)) } },
        dismissButton = {
            if (folder != null) {
                TextButton(onClick = onDefault) { Text(stringResource(R.string.export_folder_default, MediaStoreTarget.DEFAULT_FOLDER)) }
            } else {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            }
        },
    )
}
