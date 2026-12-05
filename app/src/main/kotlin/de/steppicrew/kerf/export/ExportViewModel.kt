package de.steppicrew.kerf.export

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.steppicrew.kerf.edit.Edit
import de.steppicrew.kerf.entitlement
import de.steppicrew.kerf.exports
import de.steppicrew.kerf.mkv.MkvFormatException
import de.steppicrew.kerf.mp4.Mp4FormatException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException

/** Saving [edit] waits for the user to choose which of [choice]'s tracks to keep. */
class ChoosingTracks(
    val edit: Edit,
    val choice: TrackChoice,
)

/** The screen's view of the process-wide [Exports]: an export keeps running when the screen goes. */
class ExportViewModel(
    application: Application,
) : AndroidViewModel(application) {
    private val exports = application.exports
    private val entitlement = application.entitlement
    val state: StateFlow<ExportState> = exports.state

    private val _choosing = MutableStateFlow<ChoosingTracks?>(null)

    /** Set while the track sheet is open. */
    val choosing: StateFlow<ChoosingTracks?> = _choosing.asStateFlow()

    /**
     * Saves [edit]. With more than one audio track or any subtitles, it first asks which tracks to
     * keep ([choosing]); a plain video saves at once.
     */
    fun save(edit: Edit) {
        viewModelScope.launch {
            val choice =
                try {
                    Exporter(getApplication()).streams(edit)
                } catch (e: IOException) {
                    unlisted(e)
                } catch (e: SecurityException) {
                    unlisted(e)
                } catch (e: Mp4FormatException) {
                    unlisted(e)
                } catch (e: MkvFormatException) {
                    unlisted(e)
                }
            if (choice?.worthAsking == true) _choosing.value = ChoosingTracks(edit, choice) else export(edit)
        }
    }

    /** Saves the edit being chosen for, without the tracks in [drop]. */
    fun choose(drop: Set<Int>) {
        val choosing = _choosing.value ?: return
        _choosing.value = null
        export(choosing.edit, drop)
    }

    fun dismissChoice() {
        _choosing.value = null
    }

    /** Exports [edit] without the first video's tracks in [drop]; without Pro, every track is kept. */
    fun export(
        edit: Edit,
        drop: Set<Int> = emptySet(),
    ) = exports.export(edit, if (entitlement.allowsTrackSelection) drop else emptySet())

    fun cancel() = exports.cancel()

    fun dismiss() = exports.dismiss()

    /** The tracks could not be read: save without asking, and let the export report what is wrong. */
    private fun unlisted(e: Exception): TrackChoice? {
        Log.w("Kerf", "Cannot list tracks", e)
        return null
    }
}
