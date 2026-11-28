package de.steppicrew.kerf.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import de.steppicrew.kerf.edit.Segment
import de.steppicrew.kerf.edit.Selection

/**
 * Timeline: kept segments on a solid track, removed parts tinted over the full height, a tick at
 * each of [ticksUs] (keyframes of a source, cuts of a result), the selection with its set [marksUs]
 * (the one at [attachedMarkUs] drawn as a handle) and the playhead. Dragging calls [onScrub]
 * continuously and [onScrubEnd] on release; a tap seeks directly with [onScrubEnd].
 */
@Composable
fun Timeline(
    durationUs: Long,
    ticksUs: LongArray,
    keptSegments: List<Segment>,
    selection: Selection?,
    marksUs: List<Long>,
    attachedMarkUs: Long?,
    positionUs: Long,
    onScrub: (Long) -> Unit,
    onScrubEnd: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val scrub by rememberUpdatedState(onScrub)
    val scrubEnd by rememberUpdatedState(onScrubEnd)

    fun usAt(
        x: Float,
        width: Int,
    ): Long = (x.toDouble() / width).coerceIn(0.0, 1.0).let { (it * durationUs).toLong() }

    Canvas(
        modifier
            .fillMaxWidth()
            .height(56.dp)
            .pointerInput(durationUs) {
                detectTapGestures { scrubEnd(usAt(it.x, size.width)) }
            }.pointerInput(durationUs) {
                var dragUs = 0L
                detectHorizontalDragGestures(
                    onDragStart = { dragUs = usAt(it.x, size.width).also(scrub) },
                    onDragEnd = { scrubEnd(dragUs) },
                    onDragCancel = { scrubEnd(dragUs) },
                ) { change, _ -> dragUs = usAt(change.position.x, size.width).also(scrub) }
            },
    ) {
        val scale = TimeScale(size.width, durationUs)
        drawTrack(scale, keptSegments, ticksUs, colors)
        drawSelection(scale, selection, marksUs, attachedMarkUs, colors)
        val x = scale.x(positionUs)
        drawLine(colors.primary, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx())
    }
}

private class TimeScale(
    private val width: Float,
    private val durationUs: Long,
) {
    fun x(us: Long): Float = (width * us.toDouble() / durationUs).toFloat()
}

/** Removed parts tinted over the full height, kept segments as a solid track, then the ticks. */
private fun DrawScope.drawTrack(
    scale: TimeScale,
    keptSegments: List<Segment>,
    ticksUs: LongArray,
    colors: ColorScheme,
) {
    val trackTop = size.height * TRACK_TOP
    val trackHeight = size.height - 2 * trackTop
    drawRect(colors.errorContainer)
    for (segment in keptSegments) {
        val left = scale.x(segment.startUs)
        drawRect(colors.surface, Offset(left, 0f), Size(scale.x(segment.endUs) - left, size.height))
        drawRect(colors.secondaryContainer, Offset(left, trackTop), Size(scale.x(segment.endUs) - left, trackHeight))
    }
    for (tick in ticksUs) {
        val x = scale.x(tick)
        drawLine(colors.outline, Offset(x, trackTop), Offset(x, size.height - trackTop), strokeWidth = 1.dp.toPx())
    }
}

private fun DrawScope.drawSelection(
    scale: TimeScale,
    selection: Selection?,
    marksUs: List<Long>,
    attachedMarkUs: Long?,
    colors: ColorScheme,
) {
    if (selection != null) {
        val left = scale.x(selection.startUs)
        drawRect(
            colors.tertiary.copy(alpha = SELECTION_ALPHA),
            Offset(left, 0f),
            Size(scale.x(selection.endUs) - left, size.height),
        )
    }
    for (mark in marksUs) {
        val x = scale.x(mark)
        val attached = mark == attachedMarkUs
        drawLine(colors.tertiary, Offset(x, 0f), Offset(x, size.height), strokeWidth = (if (attached) 3 else 2).dp.toPx())
        if (attached) {
            // A downward triangle on top: this mark follows the frame and keyframe steps.
            val half = HANDLE_HALF_WIDTH.dp.toPx()
            val handle =
                Path().apply {
                    moveTo(x - half, 0f)
                    lineTo(x + half, 0f)
                    lineTo(x, half * HANDLE_ASPECT)
                    close()
                }
            drawPath(handle, colors.tertiary)
        }
    }
}

private const val TRACK_TOP = 0.2f
private const val SELECTION_ALPHA = 0.25f
private const val HANDLE_HALF_WIDTH = 6
private const val HANDLE_ASPECT = 1.5f
