package de.steppicrew.kerf

import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import de.steppicrew.kerf.edit.Edit
import de.steppicrew.kerf.export.ExportViewModel
import de.steppicrew.kerf.export.Exporter
import de.steppicrew.kerf.export.HeadEncoder
import de.steppicrew.kerf.mp4.ReencodedHead
import de.steppicrew.kerf.mp4.RemuxSegment
import de.steppicrew.kerf.ui.EditorState
import de.steppicrew.kerf.ui.EditorViewModel
import de.steppicrew.kerf.ui.Mark
import de.steppicrew.kerf.ui.Tool
import de.steppicrew.kerf.ui.ViewMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Debug builds only (the release twin does nothing): test hooks driven by `am start`, since input
 * cannot be injected on the test phone. Add extras to the VIEW intent that opens a video:
 *
 *     adb shell am start -a android.intent.action.VIEW -t video/mp4 -d <content uri> \
 *       --grant-read-uri-permission -n de.steppicrew.kerf.debug/de.steppicrew.kerf.MainActivity \
 *       --es kerf.debug.remove 2000000:5000000 --es kerf.debug.marks 9000000:12000000
 *
 * - `--ez kerf.debug.pro true|false`  turns faked Kerf Pro on or off (the menu's debug switch), before any cut
 * - `kerf.debug.append uri,…`  appends those videos (needs Pro; the VIEW intent's own URI is readable)
 * - `kerf.debug.remove a:b,…`  removes those source ranges (µs) through the Remove button's path
 * - `kerf.debug.marks a:b`     sets the selection marks, either may be empty (`:b`)
 * - `kerf.debug.position us`   moves the playhead
 * - `kerf.debug.mode result`   switches to the result preview
 * - `kerf.debug.tool cut_points` moves cut points instead of the playhead (selects the nearest)
 * - `kerf.debug.keep a:b,…`    keeps those ranges (starts snapped back to keyframes) and exports
 * - `kerf.debug.drop i,…`      with `keep`: leaves out those tracks of the first video (indices in its track list)
 * - `--ez kerf.debug.save true` taps Save: opens the track sheet if the video has tracks to choose
 * - `kerf.debug.smartexport a:b` smart cut spike: exports `[a, b)` of the opened video, re-encoding from
 *   `a` to the next keyframe, into Movies/Kerf
 * - `kerf.debug.smarthead us`  smart cut spike: re-encodes from that frame to the next keyframe into
 *   `cache/smarthead.h264` (Annex B, parameter sets first) and logs what the encoder did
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
            if (intent.hasExtra("kerf.debug.pro")) {
                val fake = intent.getBooleanExtra("kerf.debug.pro", false)
                activity.entitlement.setFake(fake)
                activity.entitlement.state.first { it.fake == fake }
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
            intent.getStringExtra("kerf.debug.smartexport")?.let { smartExport(activity, editor, it) }
            intent.getStringExtra("kerf.debug.smarthead")?.let { smartHead(activity, editor, it.toLong()) }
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

    private suspend fun smartExport(
        activity: ComponentActivity,
        editor: EditorViewModel,
        range: String,
    ) {
        val (fromUs, toUs) = ranges(range).single()
        val source = (editor.state.value as EditorState.Ready).source
        val from = fromUs ?: 0
        val keyframe = source.keyframes.ceil(from + 1)
        val result =
            withContext(Dispatchers.IO) {
                runCatching {
                    val head =
                        if (source.keyframes.isKeyframe(from) || keyframe == null) {
                            null
                        } else {
                            HeadEncoder.encode(activity, Uri.parse(source.uri), from, keyframe)
                        }
                    val reencoded = head?.let { h -> ReencodedHead(h.frames.map { it.data }, h.parameterSets) }
                    val segment = RemuxSegment(0, from, toUs ?: source.durationUs, reencoded)
                    val uri = Exporter(activity).export(listOf(source.uri), listOf(segment), emptySet()) {}
                    "${head?.frames?.size ?: 0} frames re-encoded by ${head?.encoder} in ${head?.tookMs} ms -> $uri"
                }
            }
        result.onSuccess { Log.i("Kerf", "smart export $it") }.onFailure { Log.w("Kerf", "smart export failed", it) }
    }

    private suspend fun smartHead(
        activity: ComponentActivity,
        editor: EditorViewModel,
        fromUs: Long,
    ) {
        val source = (editor.state.value as EditorState.Ready).source
        val toUs = source.keyframes.ceil(fromUs + 1)
        if (toUs == null) {
            Log.w("Kerf", "smart head: no keyframe after $fromUs")
            return
        }
        val result = withContext(Dispatchers.IO) { runCatching { HeadEncoder.encode(activity, Uri.parse(source.uri), fromUs, toUs) } }
        val head = result.getOrNull()
        if (head == null) {
            Log.w("Kerf", "smart head failed", result.exceptionOrNull())
            return
        }
        File(activity.cacheDir, "smarthead.h264").outputStream().use { out ->
            head.parameterSets.forEach(out::write)
            head.frames.forEach { out.write(it.data) }
        }
        val frames = head.frames.joinToString(" ") { "${it.ptsUs}${if (it.isKey) "K" else ""}/${it.data.size}" }
        Log.i(
            "Kerf",
            "smart head ${head.encoder} ${head.mime} $fromUs..$toUs: ${head.frames.size} frames in ${head.tookMs} ms, " +
                "${head.bitRate} bit/s, parameter sets ${head.parameterSets.map { it.size }}; $frames",
        )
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
                (source.keyframes.floor(from ?: 0) ?: source.keyframes.first) to minOf(to ?: source.durationUs, source.durationUs)
            }
        var edit = Edit.of(source).keepRange(source.uri, ranges.first().first, ranges.last().second)
        ranges.zipWithNext().forEach { (a, b) -> edit = edit.removeRange(source.uri, a.second, b.first) }
        val real = sequence.real(edit)
        Log.i("Kerf", "debug export of ${real.segments} without tracks $drop")
        export.export(real, drop)
    }
}
