package de.steppicrew.kerf

import android.content.Intent
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import de.steppicrew.kerf.edit.Edit
import de.steppicrew.kerf.export.ExportViewModel
import de.steppicrew.kerf.ui.EditorState
import de.steppicrew.kerf.ui.EditorViewModel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Debug builds only (the release twin does nothing): test hooks driven by `am start`, since input
 * cannot be injected on the test phone.
 *
 *     adb shell am start -a android.intent.action.VIEW -t video/mp4 -d <content uri> \
 *       --grant-read-uri-permission -n de.steppicrew.kerf.debug/de.steppicrew.kerf.MainActivity \
 *       --es kerf.debug.keep 2000000:9000000,30000000:40000000
 *
 * keeps those source ranges (µs; starts snapped back to keyframes) and exports the result.
 */
object DebugIntents {
    fun handle(
        activity: ComponentActivity,
        intent: Intent,
        editor: EditorViewModel,
        export: ExportViewModel,
    ) {
        val keep = intent.getStringExtra("kerf.debug.keep") ?: return
        activity.lifecycleScope.launch {
            val ready = editor.state.filterIsInstance<EditorState.Ready>().first()
            val source = ready.source
            val ranges =
                keep.split(',').map { range ->
                    val (from, to) = range.split(':').map { it.trim().toLong() }
                    (source.keyframes.floor(from) ?: source.keyframes.first) to minOf(to, source.durationUs)
                }
            var edit = Edit.of(source).keepRange(source.uri, ranges.first().first, ranges.last().second)
            ranges.zipWithNext().forEach { (a, b) -> edit = edit.removeRange(source.uri, a.second, b.first) }
            Log.i("Kerf", "debug export of ${edit.segments}")
            export.export(edit)
        }
    }
}
