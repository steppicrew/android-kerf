package de.steppicrew.kerf

import android.content.Intent
import androidx.activity.ComponentActivity
import de.steppicrew.kerf.export.ExportViewModel
import de.steppicrew.kerf.ui.EditorViewModel

/** Release twin of the debug test hooks: does nothing, so they never ship. */
object DebugIntents {
    @Suppress("UnusedParameter")
    fun handle(
        activity: ComponentActivity,
        intent: Intent,
        editor: EditorViewModel,
        export: ExportViewModel,
    ) = Unit
}
