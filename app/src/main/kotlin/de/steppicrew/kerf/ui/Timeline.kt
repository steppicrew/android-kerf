package de.steppicrew.kerf.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import de.steppicrew.kerf.edit.Keyframes
import de.steppicrew.kerf.edit.Segment

/**
 * Source timeline: kept segments on a solid track, removed parts left empty, a tick per keyframe,
 * the In/Out selection and the playhead. Dragging calls [onScrub] continuously and [onScrubEnd]
 * on release; a tap seeks directly with [onScrubEnd].
 */
@Composable
fun Timeline(
    durationUs: Long,
    keyframes: Keyframes,
    keptSegments: List<Segment>,
    markInUs: Long?,
    markOutUs: Long?,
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
        fun xOf(us: Long) = (size.width * us.toDouble() / durationUs).toFloat()
        val trackTop = size.height * TRACK_TOP
        val trackHeight = size.height - 2 * trackTop

        // Removed parts show only a thin baseline; kept parts the full track.
        drawLine(colors.outlineVariant, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), 1.dp.toPx())
        for (segment in keptSegments) {
            val left = xOf(segment.startUs)
            drawRect(
                colors.secondaryContainer,
                topLeft = Offset(left, trackTop),
                size = Size(xOf(segment.endUs) - left, trackHeight),
            )
        }
        for (i in 0 until keyframes.size) {
            val x = xOf(keyframes[i])
            drawLine(colors.outline, Offset(x, trackTop), Offset(x, size.height - trackTop), strokeWidth = 1.dp.toPx())
        }

        if (markInUs != null && markOutUs != null) {
            val left = xOf(minOf(markInUs, markOutUs))
            drawRect(
                colors.tertiary.copy(alpha = SELECTION_ALPHA),
                topLeft = Offset(left, 0f),
                size = Size(xOf(maxOf(markInUs, markOutUs)) - left, size.height),
            )
        }
        for (mark in listOfNotNull(markInUs, markOutUs)) {
            val x = xOf(mark)
            drawLine(colors.tertiary, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx())
        }

        val x = xOf(positionUs)
        drawLine(colors.primary, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx())
    }
}

private const val TRACK_TOP = 0.2f
private const val SELECTION_ALPHA = 0.25f
