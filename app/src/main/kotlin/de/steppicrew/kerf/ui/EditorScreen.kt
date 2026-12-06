// The player button states are still @UnstableApi in Media3.
@file:OptIn(UnstableApi::class)

package de.steppicrew.kerf.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.compose.state.rememberPlayPauseButtonState
import de.steppicrew.kerf.R
import de.steppicrew.kerf.billing.ProBadge
import de.steppicrew.kerf.billing.ProDialog
import de.steppicrew.kerf.billing.proLocked
import de.steppicrew.kerf.edit.Segment
import de.steppicrew.kerf.edit.cutEdges
import de.steppicrew.kerf.edit.cutPointsUs
import de.steppicrew.kerf.edit.keepStartUs
import de.steppicrew.kerf.edit.locate
import de.steppicrew.kerf.edit.removeEndUs
import de.steppicrew.kerf.export.ExportState
import de.steppicrew.kerf.export.ExportViewModel

private val VIDEO_TYPES = arrayOf("video/mp4", "video/quicktime", "video/x-matroska", "video/webm")

@Composable
fun EditorScreen(
    viewModel: EditorViewModel,
    exportViewModel: ExportViewModel,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let(viewModel::open)
        }
    val openVideo = { picker.launch(VIDEO_TYPES) }
    val askNotifications = rememberNotificationRequest()
    // When an export really starts: not on Save, which may first open the track sheet and be cancelled.
    val exportState by exportViewModel.state.collectAsStateWithLifecycle()
    val exporting = exportState is ExportState.Running
    LaunchedEffect(exporting) { if (exporting) askNotifications() }

    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
        when (val s = state) {
            EditorState.Empty -> StartScreen(openVideo) { viewModel.open(it.uri.toUri()) }
            EditorState.Loading -> CircularProgressIndicator()
            is EditorState.Failed -> {
                BackHandler(onBack = viewModel::close)
                FailedMessage(s.reason, openVideo)
            }
            is EditorState.Ready ->
                Editor(viewModel, s, openVideo) { exportViewModel.save(s.realEdit) }
        }
    }
    ExportDialogs(exportViewModel)
    val choosing by exportViewModel.choosing.collectAsStateWithLifecycle()
    choosing?.let { pending ->
        TrackSheet(
            choice = pending.choice,
            locked = proLocked(),
            onShowPro = { viewModel.showPro(true) },
            onSave = exportViewModel::choose,
            onDismiss = exportViewModel::dismissChoice,
        )
    }
}

/**
 * Asks once per export for the notification permission (Android 13+), which shows an export's
 * progress and result while Kerf is in the background. The export runs either way, and Android
 * itself stops asking after the user declined twice.
 */
@Composable
private fun rememberNotificationRequest(): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    return {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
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
                OpenError.NO_ACCESS -> R.string.error_no_access
            }
        Text(stringResource(message), modifier = Modifier.padding(horizontal = 24.dp))
        // Without access the same video is picked again, otherwise usually another one.
        val open = if (reason == OpenError.NO_ACCESS) R.string.open_video else R.string.open_other_video
        Button(onClick = onOpen) { Text(stringResource(open)) }
    }
}

@Composable
private fun Editor(
    viewModel: EditorViewModel,
    state: EditorState.Ready,
    onOpen: () -> Unit,
    onExport: () -> Unit,
) {
    val positionUs by viewModel.positionUs.collectAsStateWithLifecycle()
    val tourTargets = remember { TourTargets() }
    val tour by viewModel.tour.step.collectAsStateWithLifecycle()
    // Back closes the video, to the recent projects; from there it leaves the app. During the tour it ends the tour.
    BackHandler(onBack = viewModel::close)
    BackHandler(enabled = tour != null, onBack = viewModel.tour::end)

    TourHost(tourTargets) {
        Box(Modifier.fillMaxSize()) {
            EditorContent(viewModel, state, positionUs, onOpen, onExport)
            tour?.let { TourOverlay(tourTargets, it, onNext = viewModel.tour::next, onEnd = viewModel.tour::end) }
        }
    }
    if (state.showPro) ProDialog(onDismiss = { viewModel.showPro(false) })
}

@Composable
private fun EditorContent(
    viewModel: EditorViewModel,
    state: EditorState.Ready,
    positionUs: Long,
    onOpen: () -> Unit,
    onExport: () -> Unit,
) {
    val appendPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let(viewModel::append)
        }
    val appendVideo = { appendPicker.launch(VIDEO_TYPES) }
    val editing = state.mode == ViewMode.EDIT
    val edit = state.edit
    val source = state.source
    val keyframeTicks = remember(source) { source.keyframes.toLongArray() }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ModeSwitch(state.mode, viewModel::setMode, Modifier.weight(1f).tourTarget(TourTarget.MODE))
            IconButton(onClick = onOpen) {
                Icon(painterResource(R.drawable.ic_open), stringResource(R.string.open_other_video))
            }
            FilledTonalIconButton(onClick = onExport, modifier = Modifier.tourTarget(TourTarget.SAVE)) {
                Icon(painterResource(R.drawable.ic_export), stringResource(R.string.export))
            }
            Box(Modifier.tourTarget(TourTarget.MENU)) {
                OverflowMenu(
                    smartCut = state.sequence.smartCut,
                    onShowPro = { viewModel.showPro(true) },
                    onClose = viewModel::close,
                    onAppend = appendVideo,
                    onSmartCut = viewModel::setSmartCut,
                    onTour = viewModel.tour::start,
                )
            }
        }
        VideoView(viewModel.preview.player, Modifier.weight(1f).fillMaxWidth())
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.tourTarget(TourTarget.TIMELINE)) { Ltr { EditorTimeline(viewModel, state, positionUs, keyframeTicks) } }
            Ltr {
                TimeRow(positionUs, if (editing) source.durationUs else edit.durationUs, edit.durationUs.takeIf { editing })
            }
            if (editing) Box(Modifier.tourTarget(TourTarget.TOOL)) { ToolSwitch(state.tool, viewModel::setTool) }
            Ltr { EditActions(viewModel, state) }
            Hint(state)
            Box(Modifier.tourTarget(TourTarget.STEPS)) { Ltr { Transport(viewModel, state) } }
        }
    }
}

/**
 * Time runs left to right on the timeline in every language, so what belongs to it does too: the
 * times under it, the in/out marks and the step buttons, whose arrows point along it. Text and
 * switches elsewhere follow the language (Arabic right to left).
 */
@Composable
private fun Ltr(content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr, content = content)

@Composable
private fun TimeRow(
    positionUs: Long,
    totalUs: Long,
    resultUs: Long?,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            stringResource(R.string.position, formatUs(positionUs), formatUs(totalUs)),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (resultUs != null) {
            Text(
                stringResource(R.string.result_duration, formatUs(resultUs)),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/** Where Keep and Remove would cut, where that differs from the selection's marks. */
private fun snapsUs(state: EditorState.Ready): List<Long> {
    val selection = state.selection ?: return emptyList()
    val snaps = listOfNotNull(state.edit.keepStartUs(state.source, selection), state.edit.removeEndUs(state.source, selection))
    return snaps.filter { it != selection.startUs && it != selection.endUs }
}

/** The source with its keyframes and removed parts, or the result with its cuts. */
@Composable
private fun EditorTimeline(
    viewModel: EditorViewModel,
    state: EditorState.Ready,
    positionUs: Long,
    keyframeTicks: LongArray,
) {
    val edit = state.edit
    val source = state.source
    val thumbnails by viewModel.thumbnails.collectAsStateWithLifecycle()
    if (state.mode == ViewMode.EDIT) {
        Timeline(
            durationUs = source.durationUs,
            ticksUs = keyframeTicks,
            keptSegments = edit.segments.filter { it.sourceUri == source.uri },
            selection = state.selection,
            marks = listOfNotNull(state.markInUs?.let { Mark.IN to it }, state.markOutUs?.let { Mark.OUT to it }).toMap(),
            positionUs = positionUs,
            onScrub = viewModel::scrubTo,
            tool = state.tool,
            selected = state.selected,
            onSelect = viewModel::selectRange,
            cuts = remember(edit, source) { edit.cutEdges(source) },
            snapsUs = snapsUs(state),
            boundariesUs = state.sequence.boundariesUs,
            onBorderSelect = viewModel::selectBorder,
            onBorderDrag = viewModel::dragBorder,
            thumbnails = thumbnails,
            onScrubEnd = viewModel::seekTo,
        )
    } else {
        Timeline(
            durationUs = edit.durationUs,
            ticksUs = edit.cutPointsUs(),
            keptSegments = listOf(Segment(source.uri, 0, edit.durationUs)),
            selection = null,
            marks = emptyMap(),
            positionUs = positionUs,
            onScrub = viewModel::scrubTo,
            onScrubEnd = viewModel::seekTo,
            thumbnails = thumbnails,
            // The result's time runs through its segments; each slot shows its source frame.
            sourceUsOf = { edit.locate(it.coerceIn(0, edit.durationUs - 1)).sourceUs },
        )
    }
}

@Composable
private fun ModeSwitch(
    mode: ViewMode,
    onSelect: (ViewMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val labels = mapOf(ViewMode.EDIT to R.string.mode_edit, ViewMode.RESULT to R.string.mode_result)
    SingleChoiceSegmentedButtonRow(modifier) {
        ViewMode.entries.forEachIndexed { index, entry ->
            SegmentedButton(
                selected = mode == entry,
                onClick = { onSelect(entry) },
                shape = SegmentedButtonDefaults.itemShape(index, ViewMode.entries.size),
                // No checkmark: the fill shows the choice, and long labels ("Bearbeiten") need the room.
                icon = {},
            ) { Text(stringResource(labels.getValue(entry)), maxLines = 1) }
        }
    }
}

/**
 * Feedback for the last action, else what the timeline does with the current tool. Always two
 * lines high, so switching tools never moves the timeline under the finger.
 */
@Composable
private fun Hint(state: EditorState.Ready) {
    val message = state.message
    val hint =
        when {
            state.mode != ViewMode.EDIT -> null
            state.tool == Tool.PLAYHEAD -> R.string.hint_playhead
            state.borders().isEmpty() -> R.string.hint_no_cut_points
            else -> R.string.hint_cut_points
        }
    Text(
        (message ?: hint)?.let { stringResource(it) }.orEmpty(),
        color = if (message != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
        minLines = 2,
    )
}

/** What a drag on the timeline and the step buttons move: the playhead, or the selected cut point. */
@Composable
private fun ToolSwitch(
    tool: Tool,
    onSelect: (Tool) -> Unit,
) {
    val labels = mapOf(Tool.PLAYHEAD to R.string.tool_playhead, Tool.CUT_POINTS to R.string.tool_cut_points)
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        Tool.entries.forEachIndexed { index, entry ->
            SegmentedButton(
                selected = tool == entry,
                onClick = { onSelect(entry) },
                shape = SegmentedButtonDefaults.itemShape(index, Tool.entries.size),
                icon = {},
            ) { Text(stringResource(labels.getValue(entry)), maxLines = 1) }
        }
    }
}

/** In/Out, selecting or deleting a mark, and Keep/Remove. Disabled in the result view: edits apply to the source. */
@Composable
private fun EditActions(
    viewModel: EditorViewModel,
    state: EditorState.Ready,
) {
    val editing = state.mode == ViewMode.EDIT
    val canCut = editing && state.selection != null
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        MarkButton(
            isSet = state.markInUs != null,
            enabled = editing,
            onClick = { viewModel.mark(Mark.IN) },
            modifier = Modifier.tourTarget(TourTarget.MARK_IN),
        ) {
            Icon(painterResource(R.drawable.ic_mark_in), stringResource(R.string.mark_in))
        }
        MarkButton(
            isSet = state.markOutUs != null,
            enabled = editing,
            onClick = { viewModel.mark(Mark.OUT) },
            modifier = Modifier.tourTarget(TourTarget.MARK_OUT),
        ) {
            Icon(painterResource(R.drawable.ic_mark_out), stringResource(R.string.mark_out))
        }
        val hasMarks = editing && (state.markInUs != null || state.markOutUs != null)
        IconButton(
            onClick = viewModel::nextBorder,
            enabled = editing && state.borders().isNotEmpty(),
            modifier = Modifier.tourTarget(TourTarget.NEXT_MARK),
        ) {
            Icon(painterResource(R.drawable.ic_next_mark), stringResource(R.string.next_mark))
        }
        IconButton(onClick = viewModel::deleteBorder, enabled = hasMarks || (editing && state.selected != null)) {
            Icon(painterResource(R.drawable.ic_delete_mark), stringResource(R.string.delete_mark))
        }
        FilledTonalIconButton(onClick = viewModel::keep, enabled = canCut, modifier = Modifier.tourTarget(TourTarget.KEEP)) {
            Icon(painterResource(R.drawable.ic_keep), stringResource(R.string.keep))
        }
        // Removing at the start or end is free; a part from the middle needs Pro.
        ProBadge {
            FilledTonalIconButton(onClick = viewModel::remove, enabled = canCut, modifier = Modifier.tourTarget(TourTarget.REMOVE)) {
                Icon(painterResource(R.drawable.ic_remove), stringResource(R.string.remove))
            }
        }
    }
}

@Composable
private fun Transport(
    viewModel: EditorViewModel,
    state: EditorState.Ready,
) {
    val playPause = rememberPlayPauseButtonState(viewModel.preview.player)
    val editing = state.mode == ViewMode.EDIT
    val previous = if (editing) R.string.previous_keyframe else R.string.previous_cut
    val next = if (editing) R.string.next_keyframe else R.string.next_cut

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = viewModel::undo, enabled = editing && state.history.canUndo) {
            Icon(painterResource(R.drawable.ic_undo), stringResource(R.string.undo))
        }
        val previousKeyframe = rememberRepeatingClick { viewModel.step(-1) }
        FilledTonalIconButton(onClick = previousKeyframe.onClick, interactionSource = previousKeyframe.interactionSource) {
            Icon(painterResource(R.drawable.ic_previous_keyframe), stringResource(previous))
        }
        val previousFrame = rememberRepeatingClick { viewModel.stepFrame(-1) }
        IconButton(onClick = previousFrame.onClick, enabled = editing, interactionSource = previousFrame.interactionSource) {
            Icon(painterResource(R.drawable.ic_previous_frame), stringResource(R.string.previous_frame))
        }
        FilledIconButton(onClick = {
            if (!viewModel.preview.replayIfEnded()) playPause.onClick()
        }, enabled = playPause.isEnabled, modifier = Modifier.size(56.dp)) {
            if (playPause.showPlay) {
                Icon(painterResource(R.drawable.ic_play), stringResource(R.string.play))
            } else {
                Icon(painterResource(R.drawable.ic_pause), stringResource(R.string.pause))
            }
        }
        val nextFrame = rememberRepeatingClick { viewModel.stepFrame(1) }
        IconButton(onClick = nextFrame.onClick, enabled = editing, interactionSource = nextFrame.interactionSource) {
            Icon(painterResource(R.drawable.ic_next_frame), stringResource(R.string.next_frame))
        }
        val nextKeyframe = rememberRepeatingClick { viewModel.step(1) }
        FilledTonalIconButton(onClick = nextKeyframe.onClick, interactionSource = nextKeyframe.interactionSource) {
            Icon(painterResource(R.drawable.ic_next_keyframe), stringResource(next))
        }
        IconButton(onClick = viewModel::redo, enabled = editing && state.history.canRedo) {
            Icon(painterResource(R.drawable.ic_redo), stringResource(R.string.redo))
        }
    }
}

/** In or Out: filled in the marks' colour once that mark is set, so it shows even when it is off screen. */
@Composable
private fun MarkButton(
    isSet: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: @Composable () -> Unit,
) {
    val setLabel = stringResource(R.string.mark_is_set)
    val modifier = modifier.semantics { if (isSet) stateDescription = setLabel }
    if (isSet) {
        val colors =
            IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        FilledTonalIconButton(onClick = onClick, modifier = modifier, enabled = enabled, colors = colors) { icon() }
    } else {
        OutlinedIconButton(onClick = onClick, modifier = modifier, enabled = enabled) { icon() }
    }
}
