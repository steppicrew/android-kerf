package de.steppicrew.kerf.export

import android.content.Context
import android.net.Uri
import android.util.Log
import de.steppicrew.kerf.edit.Edit
import de.steppicrew.kerf.mkv.MkvFormatException
import de.steppicrew.kerf.mp4.IncompatibleSourcesException
import de.steppicrew.kerf.mp4.Mp4FormatException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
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
        val mimeType: String,
    ) : ExportState

    data class Failed(
        val reason: ExportError,
    ) : ExportState
}

enum class ExportError { UNSUPPORTED, INCOMPATIBLE, WRITE_FAILED, SMART_CUT, FOLDER }

/**
 * The one export that may run, for the whole process: it outlives the screen. While it runs,
 * [ExportService] keeps the process in the foreground with a notification, so Android does not
 * stop the export when the user leaves Kerf. The screen and the notification both show [state].
 */
class Exports(
    private val context: Context,
) {
    private val scope = MainScope()
    private val exporter = Exporter(context)
    private val _state = MutableStateFlow<ExportState>(ExportState.Idle)
    val state: StateFlow<ExportState> = _state.asStateFlow()
    private var job: Job? = null

    /** Whether a Kerf screen is in front: the notification then needs no result of its own. */
    @Volatile
    var screenVisible = false

    /** Exports [edit] without the first video's tracks in [drop]. */
    fun export(
        edit: Edit,
        drop: Set<Int> = emptySet(),
    ) {
        if (job?.isActive == true) return
        _state.value = ExportState.Running(0f)
        ExportService.start(context)
        job =
            scope.launch {
                _state.value =
                    try {
                        val uri = exporter.export(edit, drop) { _state.value = ExportState.Running(it) }
                        ExportState.Done(uri, context.contentResolver.getType(uri) ?: "video/*")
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
                    } catch (e: ExportFolderException) {
                        Log.w(TAG, "Export folder unusable", e)
                        ExportState.Failed(ExportError.FOLDER)
                    } catch (e: HeadEncodingException) {
                        Log.w(TAG, "Smart cut failed", e)
                        ExportState.Failed(ExportError.SMART_CUT)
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
