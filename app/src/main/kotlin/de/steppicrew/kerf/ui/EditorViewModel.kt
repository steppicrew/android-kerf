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
import de.steppicrew.kerf.edit.Selection
import de.steppicrew.kerf.edit.Source
import de.steppicrew.kerf.edit.keep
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

enum class OpenError { UNSUPPORTED, UNREADABLE }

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
                if (!scrubbing) _positionUs.value = preview.positionUs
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
                        preview.open(uri)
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

    fun scrubTo(us: Long) {
        scrubbing = true
        _positionUs.value = us
        preview.scrubTo(us)
    }

    fun seekExact(us: Long) {
        scrubbing = false
        _positionUs.value = us
        preview.seekExact(us)
    }

    fun markIn() = updateReady { it.copy(markInUs = _positionUs.value, message = null) }

    fun markOut() = updateReady { it.copy(markOutUs = _positionUs.value, message = null) }

    fun keep() = cut { edit, source, selection -> edit.keep(source, selection) }

    fun remove() = cut { edit, source, selection -> edit.remove(source, selection) }

    fun undo() = updateReady { it.copy(history = it.history.undo(), message = null) }

    fun redo() = updateReady { it.copy(history = it.history.redo(), message = null) }

    private fun cut(operation: (Edit, Source, Selection) -> CutResult) =
        updateReady { ready ->
            val selection = ready.selection ?: return@updateReady ready.copy(message = R.string.select_range_first)
            when (val result = operation(ready.edit, ready.source, selection)) {
                is CutResult.Done ->
                    ready.copy(history = ready.history.push(result.edit), markInUs = null, markOutUs = null, message = null)
                CutResult.Unchanged -> ready.copy(message = R.string.cut_unchanged)
                CutResult.NoKeyframe -> ready.copy(message = R.string.cut_no_keyframe)
                CutResult.NothingLeft -> ready.copy(message = R.string.cut_nothing_left)
            }
        }

    private fun updateReady(transform: (EditorState.Ready) -> EditorState.Ready) {
        _state.update { if (it is EditorState.Ready) transform(it) else it }
    }

    /** Jumps to the previous (negative) or next (positive) keyframe. */
    fun stepKeyframe(steps: Int) {
        val ready = _state.value as? EditorState.Ready ?: return
        seekExact(ready.source.keyframes.step(_positionUs.value, steps))
    }

    override fun onCleared() {
        preview.release()
    }

    private companion object {
        const val TAG = "Kerf"
        const val POSITION_POLL_MS = 33L
    }
}
