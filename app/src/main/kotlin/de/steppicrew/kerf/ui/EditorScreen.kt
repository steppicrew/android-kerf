// The player button states are still @UnstableApi in Media3.
@file:OptIn(UnstableApi::class)

package de.steppicrew.kerf.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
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
                keptSegments = state.edit.segments.filter { it.sourceUri == source.uri },
                markInUs = state.markInUs,
                markOutUs = state.markOutUs,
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
                    stringResource(R.string.result_duration, formatUs(state.edit.durationUs)),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            EditActions(viewModel, state)
            state.message?.let {
                Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            Transport(viewModel, state)
        }
    }
}

@Composable
private fun EditActions(
    viewModel: EditorViewModel,
    state: EditorState.Ready,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = viewModel::markIn, modifier = Modifier.weight(1f), contentPadding = ActionPadding) {
            ActionLabel(R.string.mark_in)
        }
        OutlinedButton(onClick = viewModel::markOut, modifier = Modifier.weight(1f), contentPadding = ActionPadding) {
            ActionLabel(R.string.mark_out)
        }
        val hasSelection = state.selection != null
        FilledTonalButton(
            onClick = viewModel::keep,
            enabled = hasSelection,
            modifier = Modifier.weight(1f),
            contentPadding = ActionPadding,
        ) {
            ActionLabel(R.string.keep)
        }
        FilledTonalButton(
            onClick = viewModel::remove,
            enabled = hasSelection,
            modifier = Modifier.weight(1f),
            contentPadding = ActionPadding,
        ) {
            ActionLabel(R.string.remove)
        }
    }
}

// Four buttons share a phone's width; the default 24 dp side padding wraps German labels mid-word.
private val ActionPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)

@Composable
private fun ActionLabel(
    @StringRes text: Int,
) {
    Text(stringResource(text), maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun Transport(
    viewModel: EditorViewModel,
    state: EditorState.Ready,
) {
    val playPause = rememberPlayPauseButtonState(viewModel.preview.player)

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = viewModel::undo, enabled = state.history.canUndo) {
            Icon(painterResource(R.drawable.ic_undo), stringResource(R.string.undo))
        }
        FilledTonalIconButton(onClick = { viewModel.stepKeyframe(-1) }) {
            Icon(painterResource(R.drawable.ic_previous_keyframe), stringResource(R.string.previous_keyframe))
        }
        FilledIconButton(onClick = playPause::onClick, enabled = playPause.isEnabled, modifier = Modifier.size(56.dp)) {
            if (playPause.showPlay) {
                Icon(painterResource(R.drawable.ic_play), stringResource(R.string.play))
            } else {
                Icon(painterResource(R.drawable.ic_pause), stringResource(R.string.pause))
            }
        }
        FilledTonalIconButton(onClick = { viewModel.stepKeyframe(1) }) {
            Icon(painterResource(R.drawable.ic_next_keyframe), stringResource(R.string.next_keyframe))
        }
        IconButton(onClick = viewModel::redo, enabled = state.history.canRedo) {
            Icon(painterResource(R.drawable.ic_redo), stringResource(R.string.redo))
        }
    }
}
