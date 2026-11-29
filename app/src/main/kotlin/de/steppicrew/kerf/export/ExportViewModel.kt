package de.steppicrew.kerf.export

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.steppicrew.kerf.edit.Edit
import de.steppicrew.kerf.mkv.MkvFormatException
import de.steppicrew.kerf.mp4.IncompatibleSourcesException
import de.steppicrew.kerf.mp4.Mp4FormatException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException

sealed interface ExportState {
    data object Idle : ExportState

    data class Running(
        val progress: Float,
    ) : ExportState

    data class Done(
        val uri: Uri,
    ) : ExportState

    data class Failed(
        val reason: ExportError,
    ) : ExportState
}

enum class ExportError { UNSUPPORTED, INCOMPATIBLE, WRITE_FAILED }

/** Runs one export at a time in the background; survives configuration changes. */
class ExportViewModel(
    application: Application,
) : AndroidViewModel(application) {
    private val exporter = Exporter(application)
    private val _state = MutableStateFlow<ExportState>(ExportState.Idle)
    val state: StateFlow<ExportState> = _state.asStateFlow()
    private var job: Job? = null

    fun export(edit: Edit) {
        if (job?.isActive == true) return
        _state.value = ExportState.Running(0f)
        job =
            viewModelScope.launch {
                _state.value =
                    try {
                        ExportState.Done(exporter.export(edit) { _state.value = ExportState.Running(it) })
                    } catch (e: CancellationException) {
                        _state.value = ExportState.Idle
                        throw e
                    } catch (e: Mp4FormatException) {
                        Log.w(TAG, "Export unsupported", e)
                        ExportState.Failed(ExportError.UNSUPPORTED)
                    } catch (e: MkvFormatException) {
                        Log.w(TAG, "Export unsupported", e)
                        ExportState.Failed(ExportError.UNSUPPORTED)
                    } catch (e: IncompatibleSourcesException) {
                        Log.w(TAG, "Sources cannot be joined", e)
                        ExportState.Failed(ExportError.INCOMPATIBLE)
                    } catch (e: IOException) {
                        Log.w(TAG, "Export failed", e)
                        ExportState.Failed(ExportError.WRITE_FAILED)
                    }
            }
    }

    fun cancel() {
        job?.cancel()
        _state.value = ExportState.Idle
    }

    fun dismiss() {
        if (job?.isActive != true) _state.value = ExportState.Idle
    }

    private companion object {
        const val TAG = "Kerf"
    }
}
