package de.steppicrew.kerf.export

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import de.steppicrew.kerf.edit.Edit
import de.steppicrew.kerf.exports
import kotlinx.coroutines.flow.StateFlow

/** The screen's view of the process-wide [Exports]: an export keeps running when the screen goes. */
class ExportViewModel(
    application: Application,
) : AndroidViewModel(application) {
    private val exports = application.exports
    val state: StateFlow<ExportState> = exports.state

    fun export(edit: Edit) = exports.export(edit)

    fun cancel() = exports.cancel()

    fun dismiss() = exports.dismiss()
}
