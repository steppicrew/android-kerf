// The player button states are still @UnstableApi in Media3.
@file:OptIn(UnstableApi::class)

package de.steppicrew.kerf.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.compose.state.rememberPlayPauseButtonState
import de.steppicrew.kerf.R

private val VIDEO_TYPES = arrayOf("video/mp4", "video/quicktime")

@Composable
fun EditorScreen(viewModel: EditorViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let(viewModel::open)
        }
    val openVideo = { picker.launch(VIDEO_TYPES) }

    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
        when (val s = state) {
            EditorState.Empty -> Button(onClick = openVideo) { Text(stringResource(R.string.open_video)) }
            EditorState.Loading -> CircularProgressIndicator()
            is EditorState.Failed -> FailedMessage(s.reason, openVideo)
            is EditorState.Ready -> Editor(viewModel, s, openVideo)
        }
    }
}

@Composable
private fun FailedMessage(
    reason: OpenError,
    onOpen: () -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        val message =
            when (reason) {
                OpenError.UNSUPPORTED -> R.string.error_unsupported
                OpenError.UNREADABLE -> R.string.error_unreadable
            }
        Text(stringResource(message), modifier = Modifier.padding(horizontal = 24.dp))
        Button(onClick = onOpen) { Text(stringResource(R.string.open_other_video)) }
    }
}

@Composable
private fun Editor(
    viewModel: EditorViewModel,
    state: EditorState.Ready,
    onOpen: () -> Unit,
) {
    val positionUs by viewModel.positionUs.collectAsStateWithLifecycle()
    val source = state.source

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onOpen) { Text(stringResource(R.string.open_other_video)) }
        }
        VideoView(viewModel.preview.player, Modifier.weight(1f).fillMaxWidth())
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Timeline(
                durationUs = source.durationUs,
                keyframes = source.keyframes,
                positionUs = positionUs,
                onScrub = viewModel::scrubTo,
                onScrubEnd = viewModel::seekExact,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    stringResource(R.string.position, formatUs(positionUs), formatUs(source.durationUs)),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    pluralStringResource(R.plurals.keyframe_count, source.keyframes.size, source.keyframes.size),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Transport(viewModel)
        }
    }
}

@Composable
private fun Transport(viewModel: EditorViewModel) {
    val playPause = rememberPlayPauseButtonState(viewModel.preview.player)
    val previousKeyframe = stringResource(R.string.previous_keyframe)
    val nextKeyframe = stringResource(R.string.next_keyframe)
    val playPauseLabel = stringResource(if (playPause.showPlay) R.string.play else R.string.pause)

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
        FilledTonalButton(
            onClick = { viewModel.stepKeyframe(-1) },
            modifier = Modifier.semantics { contentDescription = previousKeyframe },
        ) { Text("⇤") }
        Button(
            onClick = playPause::onClick,
            enabled = playPause.isEnabled,
            modifier = Modifier.semantics { contentDescription = playPauseLabel },
        ) { Text(if (playPause.showPlay) "▶" else "⏸") }
        FilledTonalButton(
            onClick = { viewModel.stepKeyframe(1) },
            modifier = Modifier.semantics { contentDescription = nextKeyframe },
        ) { Text("⇥") }
    }
}
