package de.steppicrew.kerf.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.steppicrew.kerf.R
import de.steppicrew.kerf.export.ExportError
import de.steppicrew.kerf.export.ExportState
import de.steppicrew.kerf.export.ExportViewModel

/** Progress with Cancel while exporting, then where the video went or why it failed. */
@Composable
fun ExportDialogs(viewModel: ExportViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    when (val s = state) {
        ExportState.Idle -> Unit
        is ExportState.Running -> {
            KeepScreenOn()
            AlertDialog(
                onDismissRequest = {}, // only Cancel stops an export
                title = { Text(stringResource(R.string.export_running)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth())
                        Text(stringResource(R.string.export_percent, (s.progress * PERCENT).toInt()))
                    }
                },
                confirmButton = {},
                dismissButton = { TextButton(onClick = viewModel::cancel) { Text(stringResource(R.string.cancel)) } },
            )
        }
        is ExportState.Done ->
            AlertDialog(
                onDismissRequest = viewModel::dismiss,
                title = { Text(stringResource(R.string.export_done)) },
                text = { Text(stringResource(R.string.export_saved_to)) },
                confirmButton = {
                    TextButton(onClick = {
                        val view =
                            Intent(Intent.ACTION_VIEW)
                                .setDataAndType(s.uri, "video/mp4")
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        try {
                            context.startActivity(view)
                        } catch (_: ActivityNotFoundException) {
                            // No video player installed; the file is saved either way.
                        }
                        viewModel.dismiss()
                    }) { Text(stringResource(R.string.export_open)) }
                },
                dismissButton = { TextButton(onClick = viewModel::dismiss) { Text(stringResource(R.string.ok)) } },
            )
        is ExportState.Failed ->
            AlertDialog(
                onDismissRequest = viewModel::dismiss,
                title = { Text(stringResource(R.string.export_failed)) },
                text = {
                    val message =
                        when (s.reason) {
                            ExportError.UNSUPPORTED -> R.string.export_error_unsupported
                            ExportError.INCOMPATIBLE -> R.string.export_error_incompatible
                            ExportError.WRITE_FAILED -> R.string.export_error_write
                        }
                    Text(stringResource(message))
                },
                confirmButton = { TextButton(onClick = viewModel::dismiss) { Text(stringResource(R.string.ok)) } },
            )
    }
}

private const val PERCENT = 100
