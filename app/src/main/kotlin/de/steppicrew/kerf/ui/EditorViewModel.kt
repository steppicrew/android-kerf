package de.steppicrew.kerf.ui

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.steppicrew.kerf.edit.Edit
import de.steppicrew.kerf.edit.History
import de.steppicrew.kerf.edit.Source
import de.steppicrew.kerf.media.VideoIndexer
import de.steppicrew.kerf.mp4.Mp4FormatException
import de.steppicrew.kerf.player.PreviewPlayer
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    ) : EditorState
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
