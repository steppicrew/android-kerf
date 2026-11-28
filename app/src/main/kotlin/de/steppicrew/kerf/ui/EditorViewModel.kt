package de.steppicrew.kerf.ui

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.steppicrew.kerf.R
import de.steppicrew.kerf.edit.CutResult
import de.steppicrew.kerf.edit.Edit
import de.steppicrew.kerf.edit.History
import de.steppicrew.kerf.edit.Keyframes
import de.steppicrew.kerf.edit.Selection
import de.steppicrew.kerf.edit.Source
import de.steppicrew.kerf.edit.cutPointsUs
import de.steppicrew.kerf.edit.keep
import de.steppicrew.kerf.edit.locate
import de.steppicrew.kerf.edit.outputStartUs
import de.steppicrew.kerf.edit.outputUsOf
import de.steppicrew.kerf.edit.remove
import de.steppicrew.kerf.media.VideoIndexer
import de.steppicrew.kerf.mp4.Mp4FormatException
import de.steppicrew.kerf.player.PreviewPlayer
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
        /** Selection ends in source time, set from the playhead; either may be unset. */
        val markInUs: Long? = null,
        val markOutUs: Long? = null,
        /** Feedback for the last action, e.g. why a cut was refused. */
        @param:StringRes val message: Int? = null,
    ) : EditorState {
        val edit: Edit get() = history.present
        val selection: Selection?
            get() = if (markInUs != null && markOutUs != null && markInUs != markOutUs) Selection(markInUs, markOutUs) else null
    }
}

/** EDIT shows the source, with removed parts, and allows cutting; RESULT plays what export will write. */
enum class ViewMode { EDIT, RESULT }

enum class OpenError { UNSUPPORTED, UNREADABLE }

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

/** Where the step buttons stop: keyframes of the source, or the cuts of the result. */
private fun EditorState.Ready.stepStops(): Keyframes =
    when (mode) {
        ViewMode.EDIT -> source.keyframes
        ViewMode.RESULT -> Keyframes(longArrayOf(0) + edit.cutPointsUs())
    }

class EditorViewModel(
    application: Application,
) : AndroidViewModel(application) {
    val preview = PreviewPlayer(application)

    private val _state = MutableStateFlow<EditorState>(EditorState.Empty)
    val state: StateFlow<EditorState> = _state.asStateFlow()

    private val _positionUs = MutableStateFlow(0L)
    val positionUs: StateFlow<Long> = _positionUs.asStateFlow()

    private var openJob: Job? = null

    // While dragging, the UI's position leads; polling the lagging player would make the playhead jump back.
    private var scrubbing = false

    init {
        viewModelScope.launch {
            while (isActive) {
                val ready = _state.value as? EditorState.Ready
                if (!scrubbing && ready != null) _positionUs.value = ready.positionOf(preview.itemIndex, preview.positionUs)
                delay(POSITION_POLL_MS)
            }
        }
    }

    fun open(uri: Uri) {
        openJob?.cancel()
        _state.value = EditorState.Loading
        openJob =
            viewModelScope.launch {
                _state.value =
                    try {
                        val source = VideoIndexer.index(getApplication(), uri)
                        preview.showSource(source.uri, 0)
                        _positionUs.value = 0
                        EditorState.Ready(source, History(Edit.of(source)))
                    } catch (e: Mp4FormatException) {
                        Log.w(TAG, "Unsupported file $uri", e)
                        EditorState.Failed(OpenError.UNSUPPORTED)
                    } catch (e: IOException) {
                        Log.w(TAG, "Cannot read $uri", e)
                        EditorState.Failed(OpenError.UNREADABLE)
                    }
            }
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

    fun scrubTo(us: Long) {
        val ready = _state.value as? EditorState.Ready ?: return
        scrubbing = true
        _positionUs.value = us
        val (index, itemUs) = ready.playerTarget(us)
        preview.scrubTo(index, itemUs)
    }

    fun seekExact(us: Long) {
        val ready = _state.value as? EditorState.Ready ?: return
        scrubbing = false
        _positionUs.value = us
        val (index, itemUs) = ready.playerTarget(us)
        preview.seekExact(index, itemUs)
    }

    /** Jumps to the previous (negative) or next (positive) keyframe, or cut in the result. */
    fun step(steps: Int) {
        val ready = _state.value as? EditorState.Ready ?: return
        seekExact(ready.stepStops().step(_positionUs.value, steps))
    }

    fun markIn() = updateEditing { it.copy(markInUs = _positionUs.value, message = null) }

    fun markOut() = updateEditing { it.copy(markOutUs = _positionUs.value, message = null) }

    fun keep() = cut { edit, source, selection -> edit.keep(source, selection) }

    fun remove() = cut { edit, source, selection -> edit.remove(source, selection) }

    fun undo() = updateEditing { it.copy(history = it.history.undo(), message = null) }

    fun redo() = updateEditing { it.copy(history = it.history.redo(), message = null) }

    private fun cut(operation: (Edit, Source, Selection) -> CutResult) =
        updateEditing { ready ->
            val selection = ready.selection ?: return@updateEditing ready.copy(message = R.string.select_range_first)
            when (val result = operation(ready.edit, ready.source, selection)) {
                is CutResult.Done ->
                    ready.copy(history = ready.history.push(result.edit), markInUs = null, markOutUs = null, message = null)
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
        const val TAG = "Kerf"
        const val POSITION_POLL_MS = 33L
    }
}
