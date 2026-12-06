package de.steppicrew.kerf.ui

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.steppicrew.kerf.R
import de.steppicrew.kerf.edit.CutEdge
import de.steppicrew.kerf.edit.CutResult
import de.steppicrew.kerf.edit.Edit
import de.steppicrew.kerf.edit.History
import de.steppicrew.kerf.edit.Selection
import de.steppicrew.kerf.edit.Sequence
import de.steppicrew.kerf.edit.Source
import de.steppicrew.kerf.edit.Timestamps
import de.steppicrew.kerf.edit.cutEdges
import de.steppicrew.kerf.edit.cutPointsUs
import de.steppicrew.kerf.edit.frameAt
import de.steppicrew.kerf.edit.keep
import de.steppicrew.kerf.edit.locate
import de.steppicrew.kerf.edit.moveCut
import de.steppicrew.kerf.edit.outputStartUs
import de.steppicrew.kerf.edit.outputUsOf
import de.steppicrew.kerf.edit.remove
import de.steppicrew.kerf.edit.removeCut
import de.steppicrew.kerf.edit.selection
import de.steppicrew.kerf.entitlement
import de.steppicrew.kerf.export.HeadEncoder
import de.steppicrew.kerf.export.SmartCutSupport
import de.steppicrew.kerf.media.Thumbnails
import de.steppicrew.kerf.media.VideoIndexer
import de.steppicrew.kerf.media.displayName
import de.steppicrew.kerf.mkv.MkvFormatException
import de.steppicrew.kerf.mp4.Mp4FormatException
import de.steppicrew.kerf.player.PreviewPlayer
import de.steppicrew.kerf.project.Project
import de.steppicrew.kerf.project.ProjectPart
import de.steppicrew.kerf.projects
import de.steppicrew.kerf.settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.abs

sealed interface EditorState {
    data object Empty : EditorState

    data object Loading : EditorState

    data class Failed(
        val reason: OpenError,
    ) : EditorState

    data class Ready(
        /** The open video, or several joined: edited as one virtual [source]. */
        val sequence: Sequence,
        /** Edits and selection marks, so undo brings back a deleted mark or the selection a cut was made from. */
        val history: History<Snapshot>,
        val mode: ViewMode = ViewMode.EDIT,
        /** What a drag on the timeline moves: the playhead, or cut points. */
        val tool: Tool = Tool.PLAYHEAD,
        /** The cut point the steps move and a drag moves; only while moving cut points. */
        val selected: Border? = null,
        /** The Kerf Pro dialog is open: asked for from the menu, or a cut needs Pro. */
        val showPro: Boolean = false,
        /** Whether these videos can be smart cut here; null until checked (when smart cut is first wanted). */
        val smartCutSupport: SmartCutSupport? = null,
        /** Feedback for the last action, e.g. why a cut was refused. */
        @param:StringRes val message: Int? = null,
    ) : EditorState {
        val edit: Edit get() = history.present.edit

        val source: Source get() = sequence.source

        /** The edit as the real files: what the result plays and export writes. */
        val realEdit: Edit get() = sequence.real(edit)

        /** Selection marks: source frames set from the playhead; either may be unset. */
        val markInUs: Long? get() = history.present.markInUs
        val markOutUs: Long? get() = history.present.markOutUs
        val selection: Selection? get() = source.selection(markInUs, markOutUs)
    }
}

enum class Mark { IN, OUT }

/** One undo step: the edit and the selection marks. */
data class Snapshot(
    val edit: Edit,
    val markInUs: Long? = null,
    val markOutUs: Long? = null,
)

enum class Tool { PLAYHEAD, CUT_POINTS }

/** A cut point: a selection mark, or the edge of a kept segment where a part is removed. */
sealed interface Border {
    data class OfMark(
        val mark: Mark,
    ) : Border

    data class OfCut(
        val edge: CutEdge,
    ) : Border
}

/** EDIT shows the source, with removed parts, and allows cutting; RESULT plays what export will write. */
enum class ViewMode { EDIT, RESULT }

enum class OpenError { UNSUPPORTED, UNREADABLE, NO_ACCESS }

/**
 * The editor's position is source time in [ViewMode.EDIT] and output time in [ViewMode.RESULT];
 * the player instead knows a playlist item and a time inside it. These convert between the two.
 */
private fun EditorState.Ready.playerTarget(us: Long): Pair<Int, Long> =
    when (mode) {
        ViewMode.EDIT -> sequence.toItem(us)
        ViewMode.RESULT ->
            realEdit.let { real ->
                real.locate(us).let { position ->
                    position.segmentIndex to position.sourceUs - real.segments[position.segmentIndex].startUs
                }
            }
    }

private fun EditorState.Ready.positionOf(
    itemIndex: Int,
    itemUs: Long,
): Long =
    when (mode) {
        ViewMode.EDIT -> sequence.fromItem(itemIndex, itemUs)
        ViewMode.RESULT -> realEdit.let { it.outputStartUs(itemIndex.coerceAtMost(it.segments.lastIndex)) + itemUs }
    }

private fun EditorState.Ready.markUs(mark: Mark): Long? =
    when (mark) {
        Mark.IN -> markInUs
        Mark.OUT -> markOutUs
    }

private fun Snapshot.withMark(
    mark: Mark,
    us: Long?,
): Snapshot =
    when (mark) {
        Mark.IN -> copy(markInUs = us)
        Mark.OUT -> copy(markOutUs = us)
    }

/** [us] for [mark], stopped at the other mark: dragged or stepped, the start never passes the end. */
private fun Snapshot.clamped(
    mark: Mark,
    us: Long,
): Long =
    when (mark) {
        Mark.IN -> markOutUs?.let { minOf(us, it) } ?: us
        Mark.OUT -> markInUs?.let { maxOf(us, it) } ?: us
    }

/** With other marks, as an undo step of its own: setting, moving or deleting a mark can be undone. */
private fun EditorState.Ready.withMarks(
    inUs: Long?,
    outUs: Long?,
): EditorState.Ready = copy(history = history.push(history.present.copy(markInUs = inUs, markOutUs = outUs)))

private fun EditorState.Ready.withMark(
    mark: Mark,
    us: Long?,
): EditorState.Ready = copy(history = history.push(history.present.withMark(mark, us)))

/** Every cut point with its time, in time order. */
internal fun EditorState.Ready.borders(): List<Pair<Border, Long>> {
    val marks = Mark.entries.mapNotNull { mark -> markUs(mark)?.let { Border.OfMark(mark) to it } }
    val cuts = edit.cutEdges(source).map { (edge, us) -> Border.OfCut(edge) to us }
    return (marks + cuts).sortedBy { it.second }
}

/** The frame that shows [border]: a mark's own, a segment's first, or the last before a segment's end. */
private fun EditorState.Ready.shownUs(border: Border): Long? =
    when (border) {
        is Border.OfMark -> markUs(border.mark)
        is Border.OfCut -> {
            val segment = edit.segments.getOrNull(border.edge.segmentIndex)
            when {
                segment == null -> null
                border.edge.isStart -> segment.startUs
                else -> source.frames.floor(segment.endUs - 1) ?: segment.startUs
            }
        }
    }

/** Drops a selected cut point that no longer exists, e.g. after undo. */
private fun EditorState.Ready.validated(): EditorState.Ready {
    val gone =
        when (val selected = selected) {
            is Border.OfCut -> edit.cutEdges(source).none { it.first == selected.edge }
            is Border.OfMark -> markUs(selected.mark) == null
            null -> false
        }
    return if (gone) copy(selected = null) else this
}

/** Why smart cut is not possible, as a message; null if it is. */
@StringRes
private fun SmartCutSupport.reason(): Int? =
    when (this) {
        SmartCutSupport.SUPPORTED -> null
        SmartCutSupport.CODEC -> R.string.smart_cut_codec
        SmartCutSupport.HDR -> R.string.smart_cut_hdr
        SmartCutSupport.DEVICE -> R.string.smart_cut_device
    }

/** Where the step buttons stop: keyframes of the source, or the cuts of the result. */
private fun EditorState.Ready.stepStops(): Timestamps =
    when (mode) {
        ViewMode.EDIT -> source.keyframes
        ViewMode.RESULT -> Timestamps(longArrayOf(0) + edit.cutPointsUs())
    }

/**
 * The saved project's edit, marks and playhead if they still fit the videos (the first, and all
 * it was joined with), else a fresh start.
 */
private fun Sequence.restore(project: Project?): Pair<EditorState.Ready, Long> {
    val complete = project != null && project.durationUs == parts.first().durationUs && project.appended.size == parts.size - 1
    val edit =
        project?.takeIf { complete }?.let { saved ->
            try {
                // Saved with smart cut, its starts may be any frame; without it now, they go back to keyframes.
                Edit.of(source.withSmartCut(true), saved.segments).on(source)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Saved edit no longer fits ${saved.uri}", e)
                null
            }
        }
    if (project == null || edit == null) return EditorState.Ready(this, History(Snapshot(Edit.of(source)))) to 0L

    fun fitting(us: Long?) = us?.takeIf { it in 0..source.durationUs }
    val ready = EditorState.Ready(this, History(Snapshot(edit, fitting(project.markInUs), fitting(project.markOutUs))))
    return ready to (fitting(project.positionUs) ?: 0L)
}

private const val TAG = "Kerf"

class EditorViewModel(
    application: Application,
) : AndroidViewModel(application) {
    val preview = PreviewPlayer(application)

    private val _state = MutableStateFlow<EditorState>(EditorState.Empty)
    val state: StateFlow<EditorState> = _state.asStateFlow()

    private val _positionUs = MutableStateFlow(0L)
    val positionUs: StateFlow<Long> = _positionUs.asStateFlow()

    private var openJob: Job? = null

    /** The tour of the editor; it starts by itself on the first video opened. */
    val tour = Tour(application.settings)

    /**
     * The history before the drag in progress: each move of a mark, a cut or a selection is pushed
     * onto it, so a whole drag is one undo step.
     */
    private var dragBase: History<Snapshot>? = null

    /** Steps of one cut point in quick succession, e.g. a held step button: one undo step. */
    private class StepRun(
        val border: Border,
        val base: History<Snapshot>,
        var at: Long,
    )

    private var stepRun: StepRun? = null

    // While dragging, the UI's position leads; polling the lagging player would make the playhead jump back.
    private var scrubbing = false

    /** The display names of the open videos, for the recent projects list. */
    private var names = emptyList<String>()

    private val _thumbnails = MutableStateFlow<Thumbnails?>(null)

    /** Frames of the open video for the timeline. */
    val thumbnails: StateFlow<Thumbnails?> = _thumbnails.asStateFlow()

    init {
        viewModelScope.launch {
            while (isActive) {
                val ready = _state.value as? EditorState.Ready
                if (!scrubbing && ready != null) _positionUs.value = ready.positionOf(preview.itemIndex, preview.positionUs)
                delay(POSITION_POLL_MS)
            }
        }
        // Opening and every change to the edit or the marks is saved, after a pause so a drag is written once.
        viewModelScope.launch {
            state
                .filterIsInstance<EditorState.Ready>()
                .distinctUntilChanged { a, b ->
                    a.sequence === b.sequence &&
                        a.edit.segments == b.edit.segments &&
                        a.markInUs == b.markInUs &&
                        a.markOutUs == b.markOutUs
                }.collectLatest {
                    delay(SAVE_DELAY_MS)
                    save()
                }
        }
    }

    /** Opens a video, continuing its saved project if there is one. */
    fun open(uri: Uri) {
        save()
        openJob?.cancel()
        _state.value = EditorState.Loading
        val app = getApplication<Application>()
        app.projects.keepAccess(uri)
        openJob =
            viewModelScope.launch {
                _state.value =
                    try {
                        val source = VideoIndexer.index(app, uri)
                        val name = app.displayName(uri) ?: uri.lastPathSegment.orEmpty()
                        val saved = app.projects.find(Project(source.uri, name, source.durationUs, emptyList()))
                        val parts = reopen(app, NamedSource(source, name), saved?.appended.orEmpty())
                        names = parts.map { it.name }
                        val support = if (wantsSmartCut()) smartCutSupport(parts.map { it.source.uri }) else null
                        val sequence = Sequence(parts.map { it.source }).withSmartCut(support == SmartCutSupport.SUPPORTED)
                        showThumbnails(Thumbnails(app, sequence))
                        val (restored, positionUs) = sequence.restore(saved)
                        val ready = restored.copy(smartCutSupport = support, message = support?.reason())
                        tour.startIfNew()
                        val (item, itemUs) = sequence.toItem(positionUs)
                        preview.showSequence(sequence, item, itemUs)
                        _positionUs.value = positionUs
                        ready
                    } catch (e: Mp4FormatException) {
                        Log.w(TAG, "Unsupported file $uri", e)
                        EditorState.Failed(OpenError.UNSUPPORTED)
                    } catch (e: MkvFormatException) {
                        Log.w(TAG, "Unsupported file $uri", e)
                        EditorState.Failed(OpenError.UNSUPPORTED)
                    } catch (e: IOException) {
                        Log.w(TAG, "Cannot read $uri", e)
                        EditorState.Failed(OpenError.UNREADABLE)
                    } catch (e: SecurityException) {
                        // A shared video's permission ends with the process; reopened from the list, it is gone.
                        Log.w(TAG, "No permission for $uri", e)
                        EditorState.Failed(OpenError.NO_ACCESS)
                    }
            }
    }

    /** Smart cut is switched on, and Kerf Pro allows it. */
    private suspend fun wantsSmartCut(): Boolean {
        val app = getApplication<Application>()
        return app.settings.smartCutNow() && app.entitlement.allowsSmartCut
    }

    /** Whether all of [uris] can be smart cut on this device; the first reason why not otherwise. */
    private suspend fun smartCutSupport(uris: List<String>): SmartCutSupport =
        withContext(Dispatchers.IO) {
            val app = getApplication<Application>()
            uris.asSequence().map { HeadEncoder.check(app, Uri.parse(it)) }.firstOrNull { it != SmartCutSupport.SUPPORTED }
                ?: SmartCutSupport.SUPPORTED
        }

    /**
     * Switches smart cut [on] or off: cuts may then start at any frame, or only at keyframes, where
     * the edit's starts (in the whole undo history) move back to. Needs Kerf Pro and videos that
     * allow it; if they do not, it stays off and the message says why.
     */
    fun setSmartCut(on: Boolean) {
        val app = getApplication<Application>()
        val before = _state.value as? EditorState.Ready ?: return
        if (on && !app.entitlement.allowsSmartCut) return showPro(true)
        viewModelScope.launch {
            val support = if (on) before.smartCutSupport ?: smartCutSupport(before.sequence.parts.map { it.uri }) else null
            val ready = (_state.value as? EditorState.Ready)?.takeIf { it.sequence === before.sequence } ?: return@launch
            if (on && support != SmartCutSupport.SUPPORTED) {
                _state.value = ready.copy(smartCutSupport = support, message = support?.reason())
                return@launch
            }
            app.settings.setSmartCut(on)
            val sequence = ready.sequence.withSmartCut(on)
            val history = ready.history.map { it.copy(edit = it.edit.on(sequence.source)) }
            dragBase = null
            stepRun = null
            val switched = ready.copy(sequence = sequence, history = history, smartCutSupport = support ?: ready.smartCutSupport)
            _state.value = switched.copy(message = if (on) R.string.smart_cut_on else null).validated()
        }
    }

    /**
     * Appends a video to join it with the open ones (Kerf Pro): all of it is kept, after the rest.
     * Refused with a message if it cannot be read or its streams differ. Undo takes it out again.
     */
    fun append(uri: Uri) {
        viewModelScope.launch { appendNow(uri) }
    }

    suspend fun appendNow(uri: Uri) {
        val app = getApplication<Application>()
        val before = _state.value as? EditorState.Ready ?: return
        if (!app.entitlement.allowsJoining) {
            showPro(true)
        } else {
            app.projects.keepAccess(uri)
            val result = append(app, before.sequence, uri)
            // Meanwhile the video may have been closed, or another appended.
            val ready = (_state.value as? EditorState.Ready)?.takeIf { it.sequence === before.sequence }
            when {
                ready == null -> Unit
                result is AppendResult.Refused -> _state.value = ready.copy(message = result.message)
                result is AppendResult.Appended -> joined(ready, result)
            }
        }
    }

    private fun joined(
        ready: EditorState.Ready,
        result: AppendResult.Appended,
    ) {
        val app = getApplication<Application>()
        val longer = result.sequence
        names = names + result.part.name
        val moved = ready.history.map { it.copy(edit = ready.sequence.moveTo(it.edit, longer)) }
        val joined = moved.push(moved.present.copy(edit = withAppended(moved.present.edit, longer)))
        showThumbnails(Thumbnails(app, longer))
        val startUs = longer.boundariesUs.last()
        preview.pause()
        val (item, itemUs) = longer.toItem(startUs)
        preview.showSequence(longer, item, itemUs)
        _positionUs.value = startUs
        _state.value = ready.copy(sequence = longer, history = joined, mode = ViewMode.EDIT, selected = null, message = null)
    }

    /** Saves the project and goes back to the start screen with the recent projects. */
    fun close() {
        save()
        openJob?.cancel()
        preview.pause()
        preview.clear()
        showThumbnails(null)
        _state.value = EditorState.Empty
    }

    /** Saves the open project now, e.g. when the app goes to the background; the playhead is kept too. */
    fun save() {
        val ready = _state.value as? EditorState.Ready ?: return
        val positionUs =
            when (ready.mode) {
                ViewMode.EDIT -> _positionUs.value
                ViewMode.RESULT -> ready.edit.locate(_positionUs.value).sourceUs
            }
        getApplication<Application>().projects.save(
            Project(
                uri =
                    ready.sequence.parts
                        .first()
                        .uri,
                name = names.first(),
                durationUs =
                    ready.sequence.parts
                        .first()
                        .durationUs,
                segments = ready.edit.segments.map { it.startUs to it.endUs },
                markInUs = ready.markInUs,
                markOutUs = ready.markOutUs,
                positionUs = positionUs,
                appended =
                    ready.sequence.parts.drop(1).mapIndexed { i, part ->
                        ProjectPart(part.uri, names.getOrElse(i + 1) { "" }, part.durationUs)
                    },
            ),
        )
    }

    /** Switches between the source and the result, keeping the playhead on the same frame. */
    fun setMode(mode: ViewMode) {
        val ready = _state.value as? EditorState.Ready ?: return
        if (ready.mode == mode) return
        val edit = ready.edit
        val us =
            when (mode) {
                ViewMode.RESULT -> edit.outputUsOf(ready.source.uri, _positionUs.value)
                ViewMode.EDIT -> edit.locate(_positionUs.value).sourceUs
            }
        val next = ready.copy(mode = mode, message = null)
        preview.pause()
        val (index, itemUs) = next.playerTarget(us)
        when (mode) {
            ViewMode.RESULT -> preview.showResult(next.realEdit, index, itemUs)
            ViewMode.EDIT -> preview.showSequence(ready.sequence, index, itemUs)
        }
        _positionUs.value = us
        _state.value = next
    }

    /** Dragging on the timeline: fast keyframe seeks. */
    fun scrubTo(us: Long) = seek(us, exact = false)

    /** A tap or release on the timeline: an exact seek. */
    fun seekTo(us: Long) = seek(us, exact = true)

    /**
     * Jumps to the previous (negative) or next (positive) keyframe, or cut in the result. With a
     * cut point selected, moves that instead.
     */
    fun step(steps: Int) {
        val ready = _state.value as? EditorState.Ready ?: return
        val selected = ready.selected
        if (ready.mode == ViewMode.EDIT && selected != null) {
            moveBorder(ready, selected, ready.source.keyframes, steps)
            return
        }
        val from = if (ready.mode == ViewMode.EDIT) ready.source.frameAt(_positionUs.value) else _positionUs.value
        seek(ready.stepStops().step(from, steps), exact = true)
    }

    /** Steps by single frames, the playhead or the selected cut point; only in the source view. */
    fun stepFrame(steps: Int) {
        val ready = editing() ?: return
        val selected = ready.selected
        // A segment starts on a keyframe, so a cut's start steps by keyframes either way.
        val stops = if (selected is Border.OfCut && selected.edge.isStart) ready.source.keyframes else ready.source.frames
        if (selected != null) {
            moveBorder(ready, selected, stops, steps)
        } else {
            seek(stops.step(ready.source.frameAt(_positionUs.value), steps), exact = true)
        }
    }

    private fun moveBorder(
        ready: EditorState.Ready,
        border: Border,
        stops: Timestamps,
        steps: Int,
    ) {
        val from = ready.shownUs(border) ?: return
        val now = SystemClock.uptimeMillis()
        val run = stepRun?.takeIf { it.border == border && now - it.at < STEP_RUN_MS } ?: StepRun(border, ready.history, now)
        run.at = now
        stepRun = run
        dragBase = run.base
        dragBorder(border, stops.step(from, steps), done = true)
    }

    /** Switches between moving the playhead and moving cut points; the latter selects the one nearest the playhead. */
    fun setTool(tool: Tool) {
        val ready = editing() ?: return
        val nearest = ready.borders().minByOrNull { abs(it.second - _positionUs.value) }?.first
        val selected = if (tool == Tool.CUT_POINTS) nearest else null
        _state.value = ready.copy(tool = tool, selected = selected, message = null)
        selected?.let { selectBorder(it) }
    }

    /**
     * Sets a mark on the frame shown; while moving cut points, it becomes the selected one. Already
     * on that frame, the mark goes again: a misplaced one is taken back with the same button. The
     * start never lies after the end: set on the wrong side of the other mark, it replaces it.
     */
    fun mark(mark: Mark) =
        updateEditing {
            val frame = it.source.frameAt(_positionUs.value)
            val other = if (mark == Mark.IN) Mark.OUT else Mark.IN
            val otherUs = it.markUs(other)
            val wrongSide = otherUs != null && if (mark == Mark.IN) frame > otherUs else frame < otherUs
            when {
                it.markUs(mark) == frame -> {
                    val selected = it.selected.takeUnless { s -> s == Border.OfMark(mark) }
                    it.withMark(mark, null).copy(selected = selected, message = null)
                }
                wrongSide -> {
                    val marks = if (mark == Mark.IN) frame to null else null to frame
                    val selected = if (it.tool == Tool.CUT_POINTS) Border.OfMark(mark) else null
                    it.withMarks(marks.first, marks.second).copy(selected = selected, message = null)
                }
                else -> {
                    val selected = if (it.tool == Tool.CUT_POINTS) Border.OfMark(mark) else it.selected
                    it.withMark(mark, frame).copy(selected = selected, message = null)
                }
            }
        }

    /** Selects [border] and shows its frame, so the steps move it and [deleteBorder] deletes it. */
    fun selectBorder(border: Border) {
        val ready = editing() ?: return
        val us = ready.shownUs(border) ?: return
        _state.value = ready.copy(selected = border, message = null)
        seek(us, exact = true)
    }

    /**
     * Moves [border] to [us]: a mark onto that frame, a cut the way [moveCut] does. A whole drag is
     * one undo step: each move replaces the edit from the drag's start. The player shows the frame.
     */
    fun dragBorder(
        border: Border,
        us: Long,
        done: Boolean,
    ) {
        val ready = editing() ?: return
        when (border) {
            is Border.OfMark -> {
                val base = dragBase ?: ready.history.also { dragBase = it }
                val frame = base.present.clamped(border.mark, ready.source.frameAt(us))
                _state.value = ready.copy(history = base.push(base.present.withMark(border.mark, frame)), selected = border, message = null)
                if (done) dragBase = null
                seek(frame, exact = done)
            }
            is Border.OfCut -> {
                val base = dragBase ?: ready.history.also { dragBase = it }
                val move = base.present.edit.moveCut(ready.source, border.edge, us)
                // Moved onto its neighbour, the cut is gone: the two segments became one.
                val merged = move.edit.segments.size != base.present.edit.segments.size
                val history = base.push(base.present.copy(edit = move.edit))
                val moved = ready.copy(history = history, selected = if (merged) null else border, message = null)
                _state.value = moved.validated()
                if (done) dragBase = null
                seek(move.shownUs, exact = done)
            }
        }
    }

    /** Holding and dragging on the timeline selects from where it was held to the finger. */
    fun selectRange(
        fromUs: Long,
        toUs: Long,
        done: Boolean,
    ) {
        val ready = editing() ?: return
        val from = ready.source.frameAt(fromUs)
        val to = ready.source.frameAt(toUs)
        val base = dragBase ?: ready.history.also { dragBase = it }
        val marks = base.present.copy(markInUs = minOf(from, to), markOutUs = maxOf(from, to))
        _state.value = ready.copy(history = base.push(marks), message = null)
        if (done) dragBase = null
        seek(to, exact = done)
    }

    /** Selects the next cut point after the selected one or the playhead (wrapping); switches to moving cut points. */
    fun nextBorder() {
        val ready = editing() ?: return
        val borders = ready.borders()
        if (borders.isEmpty()) return
        val current = borders.indexOfFirst { it.first == ready.selected }
        val position = ready.source.frameAt(_positionUs.value)
        val next =
            if (current >= 0) {
                borders[(current + 1) % borders.size]
            } else {
                borders.firstOrNull { it.second > position } ?: borders.first()
            }
        _state.value = ready.copy(tool = Tool.CUT_POINTS)
        selectBorder(next.first)
    }

    /**
     * Deletes the selected cut point: a mark goes, a cut is taken out so the removed part next to it
     * comes back. With none selected, both marks go. Each is an undo step.
     */
    fun deleteBorder() =
        updateEditing {
            when (val selected = it.selected) {
                is Border.OfMark -> it.withMark(selected.mark, null)
                is Border.OfCut ->
                    it.copy(
                        history = it.history.push(it.history.present.copy(edit = it.edit.removeCut(it.source, selected.edge))),
                    )
                null -> it.withMarks(null, null)
            }.copy(selected = null, message = null)
        }

    private fun editing(): EditorState.Ready? = (_state.value as? EditorState.Ready)?.takeIf { it.mode == ViewMode.EDIT }

    private fun seek(
        us: Long,
        exact: Boolean,
    ) {
        val ready = _state.value as? EditorState.Ready ?: return
        // During a drag the UI's position leads; an exact seek ends the drag.
        scrubbing = !exact
        _positionUs.value = us
        val (index, itemUs) = ready.playerTarget(us)
        if (exact) preview.seekExact(index, itemUs) else preview.scrubTo(index, itemUs)
    }

    fun keep() = cut { edit, source, selection -> edit.keep(source, selection) }

    fun remove() = cut { edit, source, selection -> edit.remove(source, selection) }

    fun showPro(show: Boolean) = _state.update { if (it is EditorState.Ready) it.copy(showPro = show) else it }

    fun undo() = updateEditing { it.copy(history = it.history.undo(), message = null).validated() }

    fun redo() = updateEditing { it.copy(history = it.history.redo(), message = null).validated() }

    private fun cut(operation: (Edit, Source, Selection) -> CutResult) =
        updateEditing { ready ->
            val selection = ready.selection ?: return@updateEditing ready.copy(message = R.string.select_range_first)
            when (val result = operation(ready.edit, ready.source, selection)) {
                is CutResult.Done if !getApplication<Application>().entitlement.allows(ready.sequence.real(result.edit)) ->
                    ready.copy(showPro = true)
                is CutResult.Done ->
                    ready.copy(history = ready.history.push(Snapshot(result.edit)), selected = null, message = null)
                CutResult.Unchanged -> ready.copy(message = R.string.cut_unchanged)
                CutResult.NoKeyframe -> ready.copy(message = R.string.cut_no_keyframe)
                CutResult.NothingLeft -> ready.copy(message = R.string.cut_nothing_left)
            }
        }

    /** Edits apply to the source, so they only happen in [ViewMode.EDIT]; the result playlist would go stale. */
    private fun updateEditing(transform: (EditorState.Ready) -> EditorState.Ready) {
        _state.update { if (it is EditorState.Ready && it.mode == ViewMode.EDIT) transform(it) else it }
    }

    private fun showThumbnails(thumbnails: Thumbnails?) {
        _thumbnails.value?.close()
        _thumbnails.value = thumbnails
    }

    override fun onCleared() {
        showThumbnails(null)
        preview.release()
    }

    private companion object {
        const val POSITION_POLL_MS = 33L

        /** Steps of the same cut point this close together count as one, e.g. while a step button is held. */
        const val STEP_RUN_MS = 1000L
        const val SAVE_DELAY_MS = 500L
    }
}
