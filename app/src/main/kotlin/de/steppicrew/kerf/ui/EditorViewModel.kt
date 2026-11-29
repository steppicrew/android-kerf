package de.steppicrew.kerf.ui

import android.app.Application
import android.net.Uri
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
import de.steppicrew.kerf.edit.Source
import de.steppicrew.kerf.edit.Timestamps
import de.steppicrew.kerf.edit.cutPointsUs
import de.steppicrew.kerf.edit.frameAt
import de.steppicrew.kerf.edit.keep
import de.steppicrew.kerf.edit.locate
import de.steppicrew.kerf.edit.moveCut
import de.steppicrew.kerf.edit.outputStartUs
import de.steppicrew.kerf.edit.outputUsOf
import de.steppicrew.kerf.edit.remove
import de.steppicrew.kerf.edit.selection
import de.steppicrew.kerf.entitlement
import de.steppicrew.kerf.media.VideoIndexer
import de.steppicrew.kerf.media.displayName
import de.steppicrew.kerf.mkv.MkvFormatException
import de.steppicrew.kerf.mp4.Mp4FormatException
import de.steppicrew.kerf.player.PreviewPlayer
import de.steppicrew.kerf.project.Project
import de.steppicrew.kerf.projects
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
import java.io.IOException

sealed interface EditorState {
    data object Empty : EditorState

    data object Loading : EditorState

    data class Failed(
        val reason: OpenError,
    ) : EditorState

    data class Ready(
        val source: Source,
        val history: History<Edit>,
        val mode: ViewMode = ViewMode.EDIT,
        /** Selection marks: source frames set from the playhead; either may be unset. */
        val markInUs: Long? = null,
        val markOutUs: Long? = null,
        /** The mark just set, which follows the playhead through frame and keyframe steps until a scrub. */
        val attachedMark: Mark? = null,
        /** The Kerf Pro dialog is open: asked for from the menu, or a cut needs Pro. */
        val showPro: Boolean = false,
        /** Feedback for the last action, e.g. why a cut was refused. */
        @param:StringRes val message: Int? = null,
    ) : EditorState {
        val edit: Edit get() = history.present
        val selection: Selection? get() = source.selection(markInUs, markOutUs)
    }
}

enum class Mark { IN, OUT }

/** EDIT shows the source, with removed parts, and allows cutting; RESULT plays what export will write. */
enum class ViewMode { EDIT, RESULT }

enum class OpenError { UNSUPPORTED, UNREADABLE, NO_ACCESS }

/**
 * The editor's position is source time in [ViewMode.EDIT] and output time in [ViewMode.RESULT];
 * the player instead knows a playlist item and a time inside it. These convert between the two.
 */
private fun EditorState.Ready.playerTarget(us: Long): Pair<Int, Long> =
    when (mode) {
        ViewMode.EDIT -> 0 to us
        ViewMode.RESULT ->
            edit.locate(us).let { position ->
                position.segmentIndex to position.sourceUs - edit.segments[position.segmentIndex].startUs
            }
    }

private fun EditorState.Ready.positionOf(
    itemIndex: Int,
    itemUs: Long,
): Long =
    when (mode) {
        ViewMode.EDIT -> itemUs
        ViewMode.RESULT -> edit.outputStartUs(itemIndex.coerceAtMost(edit.segments.lastIndex)) + itemUs
    }

private fun EditorState.Ready.markUs(mark: Mark): Long? =
    when (mark) {
        Mark.IN -> markInUs
        Mark.OUT -> markOutUs
    }

private fun EditorState.Ready.withMark(
    mark: Mark,
    us: Long,
): EditorState.Ready =
    when (mark) {
        Mark.IN -> copy(markInUs = us)
        Mark.OUT -> copy(markOutUs = us)
    }

/** Where the step buttons stop: keyframes of the source, or the cuts of the result. */
private fun EditorState.Ready.stepStops(): Timestamps =
    when (mode) {
        ViewMode.EDIT -> source.keyframes
        ViewMode.RESULT -> Timestamps(longArrayOf(0) + edit.cutPointsUs())
    }

/** The saved project's edit, marks and playhead if they still fit the file, else a fresh start. */
private fun Source.restore(project: Project?): Pair<EditorState.Ready, Long> {
    val edit =
        project?.takeIf { it.durationUs == durationUs }?.let { saved ->
            try {
                Edit.of(this, saved.segments)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Saved edit no longer fits $uri", e)
                null
            }
        }
    if (project == null || edit == null) return EditorState.Ready(this, History(Edit.of(this))) to 0L

    fun fitting(us: Long?) = us?.takeIf { it in 0..durationUs }
    val ready = EditorState.Ready(this, History(edit), markInUs = fitting(project.markInUs), markOutUs = fitting(project.markOutUs))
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

    // The history before the cut being dragged was moved; null when no cut is dragged.
    private var cutDragBase: History<Edit>? = null

    // While dragging, the UI's position leads; polling the lagging player would make the playhead jump back.
    private var scrubbing = false

    // The open video's file name, for the recent projects list.
    private var sourceName = ""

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
                    a.source === b.source && a.edit.segments == b.edit.segments && a.markInUs == b.markInUs && a.markOutUs == b.markOutUs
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
                        sourceName = app.displayName(uri) ?: uri.lastPathSegment.orEmpty()
                        val video = Project(source.uri, sourceName, source.durationUs, emptyList())
                        val (ready, positionUs) = source.restore(app.projects.find(video))
                        preview.showSource(source.uri, positionUs)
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

    /** Saves the project and goes back to the start screen with the recent projects. */
    fun close() {
        save()
        openJob?.cancel()
        preview.pause()
        preview.clear()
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
                uri = ready.source.uri,
                name = sourceName,
                durationUs = ready.source.durationUs,
                segments = ready.edit.segments.map { it.startUs to it.endUs },
                markInUs = ready.markInUs,
                markOutUs = ready.markOutUs,
                positionUs = positionUs,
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
            ViewMode.RESULT -> preview.showResult(edit.segments, index, itemUs)
            ViewMode.EDIT -> preview.showSource(ready.source.uri, itemUs)
        }
        _positionUs.value = us
        _state.value = next
    }

    /** Dragging on the timeline: fast keyframe seeks; lets go of an attached mark. */
    fun scrubTo(us: Long) {
        updateEditing { it.copy(attachedMark = null) }
        seek(us, exact = false)
    }

    /** A tap or release on the timeline: an exact seek; lets go of an attached mark. */
    fun seekTo(us: Long) {
        updateEditing { it.copy(attachedMark = null) }
        seek(us, exact = true)
    }

    /** Jumps to the previous (negative) or next (positive) keyframe, or cut in the result. */
    fun step(steps: Int) {
        val ready = _state.value as? EditorState.Ready ?: return
        val from = if (ready.mode == ViewMode.EDIT) ready.source.frameAt(_positionUs.value) else _positionUs.value
        moveTo(ready.stepStops().step(from, steps))
    }

    /** Steps by single frames; only in the source view, where marks are set. */
    fun stepFrame(steps: Int) {
        val ready = _state.value as? EditorState.Ready ?: return
        if (ready.mode != ViewMode.EDIT) return
        moveTo(ready.source.frames.step(ready.source.frameAt(_positionUs.value), steps))
    }

    /** Sets a mark on the frame shown; it stays attached to the playhead for fine-tuning by steps. */
    fun mark(mark: Mark) =
        updateEditing { it.withMark(mark, it.source.frameAt(_positionUs.value)).copy(attachedMark = mark, message = null) }

    /** Drags a mark on the timeline onto the frame under the finger, which the player shows. */
    fun dragMark(
        mark: Mark,
        us: Long,
        done: Boolean,
    ) {
        val ready = editing() ?: return
        val frame = ready.source.frameAt(us)
        _state.value = ready.withMark(mark, frame).copy(attachedMark = mark, message = null)
        seek(frame, exact = done)
    }

    /**
     * Drags a cut on the timeline. The whole drag is one undo step: each move replaces the edit from
     * the drag's start, and the player shows the frame the cut lands on.
     */
    fun dragCut(
        edge: CutEdge,
        us: Long,
        done: Boolean,
    ) {
        val ready = editing() ?: return
        val base = cutDragBase ?: ready.history.also { cutDragBase = it }
        val move = base.present.moveCut(ready.source, edge, us)
        _state.value = ready.copy(history = base.push(move.edit), message = null)
        if (done) cutDragBase = null
        seek(move.shownUs, exact = done)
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
        // The edge under the finger stays attached, so the step buttons fine-tune it afterwards.
        val follows = if (to >= from) Mark.OUT else Mark.IN
        _state.value = ready.copy(markInUs = minOf(from, to), markOutUs = maxOf(from, to), attachedMark = follows, message = null)
        seek(to, exact = done)
    }

    /** Jumps to [mark] and attaches it, so the steps move it and [deleteMark] removes it. */
    fun selectMark(mark: Mark) {
        val ready = editing() ?: return
        val us = ready.markUs(mark) ?: return
        _state.value = ready.copy(attachedMark = mark, message = null)
        seek(us, exact = true)
    }

    /** Selects the other mark, or with none selected the next one after the playhead (wrapping). */
    fun nextMark() {
        val ready = editing() ?: return
        val marks = Mark.entries.mapNotNull { mark -> ready.markUs(mark)?.let { mark to it } }.sortedBy { it.second }
        if (marks.isEmpty()) return
        val current = marks.indexOfFirst { it.first == ready.attachedMark }
        val position = ready.source.frameAt(_positionUs.value)
        val next =
            if (current >= 0) {
                marks[(current + 1) % marks.size]
            } else {
                marks.firstOrNull { it.second > position } ?: marks.first()
            }
        selectMark(next.first)
    }

    /** Deletes the selected mark, or both marks when none is selected. */
    fun deleteMark() =
        updateEditing {
            when (it.attachedMark) {
                Mark.IN -> it.copy(markInUs = null, attachedMark = null, message = null)
                Mark.OUT -> it.copy(markOutUs = null, attachedMark = null, message = null)
                null -> it.copy(markInUs = null, markOutUs = null, message = null)
            }
        }

    private fun editing(): EditorState.Ready? = (_state.value as? EditorState.Ready)?.takeIf { it.mode == ViewMode.EDIT }

    /** Seeks exactly to a step target; an attached mark moves along, so marks can be adjusted frame by frame. */
    private fun moveTo(us: Long) {
        updateEditing { ready -> ready.attachedMark?.let { ready.withMark(it, us) } ?: ready }
        seek(us, exact = true)
    }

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

    fun undo() = updateEditing { it.copy(history = it.history.undo(), message = null) }

    fun redo() = updateEditing { it.copy(history = it.history.redo(), message = null) }

    private fun cut(operation: (Edit, Source, Selection) -> CutResult) =
        updateEditing { ready ->
            val selection = ready.selection ?: return@updateEditing ready.copy(message = R.string.select_range_first)
            when (val result = operation(ready.edit, ready.source, selection)) {
                is CutResult.Done if !getApplication<Application>().entitlement.allows(result.edit) -> ready.copy(showPro = true)
                is CutResult.Done ->
                    ready.copy(
                        history = ready.history.push(result.edit),
                        markInUs = null,
                        markOutUs = null,
                        attachedMark = null,
                        message = null,
                    )
                CutResult.Unchanged -> ready.copy(message = R.string.cut_unchanged)
                CutResult.NoKeyframe -> ready.copy(message = R.string.cut_no_keyframe)
                CutResult.NothingLeft -> ready.copy(message = R.string.cut_nothing_left)
            }
        }

    /** Edits apply to the source, so they only happen in [ViewMode.EDIT]; the result playlist would go stale. */
    private fun updateEditing(transform: (EditorState.Ready) -> EditorState.Ready) {
        _state.update { if (it is EditorState.Ready && it.mode == ViewMode.EDIT) transform(it) else it }
    }

    override fun onCleared() {
        preview.release()
    }

    private companion object {
        const val POSITION_POLL_MS = 33L
        const val SAVE_DELAY_MS = 500L
    }
}
