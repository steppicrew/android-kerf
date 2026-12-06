package de.steppicrew.kerf

import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import de.steppicrew.kerf.edit.Edit
import de.steppicrew.kerf.export.ExportViewModel
import de.steppicrew.kerf.ui.EditorState
import de.steppicrew.kerf.ui.EditorViewModel
import de.steppicrew.kerf.ui.Mark
import de.steppicrew.kerf.ui.Tool
import de.steppicrew.kerf.ui.ViewMode
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Debug builds only (the release twin does nothing): test hooks driven by `am start`, since input
 * cannot be injected on the test phone. Add extras to the VIEW intent that opens a video:
 *
 *     adb shell am start -a android.intent.action.VIEW -t video/mp4 -d <content uri> \
 *       --grant-read-uri-permission -n de.steppicrew.kerf.debug/de.steppicrew.kerf.MainActivity \
 *       --es kerf.debug.remove 2000000:5000000 --es kerf.debug.marks 9000000:12000000
 *
 * - `--ez kerf.debug.pro true|false`  turns faked Kerf Pro on or off (the menu's debug switch), before any cut
 * - `--ez kerf.debug.tour true` shows the tour (any other debug run hides it, without marking it seen)
 * - `--ez kerf.debug.smartcut true|false` switches smart cut as the menu does (needs Pro), before any cut
 * - `kerf.debug.append uri,…`  appends those videos (needs Pro; the VIEW intent's own URI is readable)
 * - `kerf.debug.remove a:b,…`  removes those source ranges (µs) through the Remove button's path
 * - `kerf.debug.marks a:b`     sets the selection marks, either may be empty (`:b`)
 * - `kerf.debug.position us`   moves the playhead
 * - `kerf.debug.mode result`   switches to the result preview
 * - `kerf.debug.tool cut_points` moves cut points instead of the playhead (selects the nearest)
 * - `kerf.debug.keep a:b,…`    keeps those ranges (starts snapped back to keyframes, or frames with smart cut) and exports
 * - `kerf.debug.drop i,…`      with `keep`: leaves out those tracks of the first video (indices in its track list)
 * - `--ez kerf.debug.save true` taps Save: opens the track sheet if the video has tracks to choose
 */
object DebugIntents {
    fun handle(
        activity: ComponentActivity,
        intent: Intent,
        editor: EditorViewModel,
        export: ExportViewModel,
    ) {
        val extras = intent.extras ?: return
        if (extras.keySet().none { it.startsWith("kerf.debug.") }) return
        activity.lifecycleScope.launch {
            editor.state.filterIsInstance<EditorState.Ready>().first()
            if (intent.getBooleanExtra("kerf.debug.tour", false)) editor.tour.start() else editor.tour.hide()
            if (intent.hasExtra("kerf.debug.pro")) {
                val fake = intent.getBooleanExtra("kerf.debug.pro", false)
                activity.entitlement.setFake(fake)
                activity.entitlement.state.first { it.fake == fake }
            }
            if (intent.hasExtra("kerf.debug.smartcut")) {
                val on = intent.getBooleanExtra("kerf.debug.smartcut", false)
                editor.setSmartCut(on)
                editor.state.first { (it as? EditorState.Ready)?.let { r -> r.sequence.smartCut == on || r.message != null } == true }
            }
            intent.getStringExtra("kerf.debug.append")?.split(',')?.forEach { editor.appendNow(Uri.parse(it.trim())) }
            stage(intent, editor)
            val drop =
                intent
                    .getStringExtra("kerf.debug.drop")
                    ?.split(',')
                    ?.map { it.trim().toInt() }
                    ?.toSet()
                    .orEmpty()
            intent.getStringExtra("kerf.debug.keep")?.let { keepAndExport(editor, export, it, drop) }
            if (intent.getBooleanExtra("kerf.debug.save", false)) export.save((editor.state.value as EditorState.Ready).realEdit)
            Log.i("Kerf", "debug scene ready") // scripts/store-screenshots.sh waits for this line
        }
    }

    /** Cuts, marks, playhead, view and tool, in the order the extras' descriptions list them. */
    private fun stage(
        intent: Intent,
        editor: EditorViewModel,
    ) {
        intent.getStringExtra("kerf.debug.remove")?.let { ranges ->
            ranges(ranges).forEach { (from, to) ->
                from?.let { mark(editor, Mark.IN, it) }
                to?.let { mark(editor, Mark.OUT, it) }
                editor.remove()
            }
        }
        intent.getStringExtra("kerf.debug.marks")?.let { marks ->
            val (from, to) = ranges(marks).single()
            from?.let { mark(editor, Mark.IN, it) }
            to?.let { mark(editor, Mark.OUT, it) }
        }
        intent.getStringExtra("kerf.debug.position")?.let { editor.seekTo(it.toLong()) }
        if (intent.getStringExtra("kerf.debug.tool") == "cut_points") editor.setTool(Tool.CUT_POINTS)
        if (intent.getStringExtra("kerf.debug.mode") == "result") editor.setMode(ViewMode.RESULT)
    }

    private fun mark(
        editor: EditorViewModel,
        mark: Mark,
        us: Long,
    ) {
        editor.seekTo(us)
        editor.mark(mark)
    }

    private fun ranges(text: String): List<Pair<Long?, Long?>> =
        text.split(',').map { range ->
            val (from, to) = range.split(':').map { it.trim().toLongOrNull() }
            from to to
        }

    private fun keepAndExport(
        editor: EditorViewModel,
        export: ExportViewModel,
        keep: String,
        drop: Set<Int>,
    ) {
        val sequence = (editor.state.value as EditorState.Ready).sequence
        val source = sequence.source
        val ranges =
            ranges(keep).map { (from, to) ->
                (source.starts.floor(from ?: 0) ?: source.starts.first) to minOf(to ?: source.durationUs, source.durationUs)
            }
        var edit = Edit.of(source).keepRange(source.uri, ranges.first().first, ranges.last().second)
        ranges.zipWithNext().forEach { (a, b) -> edit = edit.removeRange(source.uri, a.second, b.first) }
        val real = sequence.real(edit)
        Log.i("Kerf", "debug export of ${real.segments} without tracks $drop")
        export.export(real, drop)
    }
}
