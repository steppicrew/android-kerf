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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import de.steppicrew.kerf.edit.Keyframes

/**
 * Source timeline with a tick per keyframe and the playhead. Dragging calls [onScrub] continuously
 * and [onScrubEnd] on release; a tap seeks directly with [onScrubEnd].
 */
@Composable
fun Timeline(
    durationUs: Long,
    keyframes: Keyframes,
    positionUs: Long,
    onScrub: (Long) -> Unit,
    onScrubEnd: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tickColor = MaterialTheme.colorScheme.outline
    val trackColor = MaterialTheme.colorScheme.surfaceVariant
    val playheadColor = MaterialTheme.colorScheme.primary
    val scrub by rememberUpdatedState(onScrub)
    val scrubEnd by rememberUpdatedState(onScrubEnd)

    fun usAt(
        x: Float,
        width: Int,
    ): Long = (x.toDouble() / width).coerceIn(0.0, 1.0).let { (it * durationUs).toLong() }

    Canvas(
        modifier
            .fillMaxWidth()
            .height(48.dp)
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
        drawRect(trackColor, topLeft = Offset(0f, trackTop), size = size.copy(height = size.height - 2 * trackTop))
        for (i in 0 until keyframes.size) {
            val x = xOf(keyframes[i])
            drawLine(tickColor, Offset(x, trackTop), Offset(x, size.height - trackTop), strokeWidth = 1.dp.toPx())
        }
        val x = xOf(positionUs)
        drawLine(playheadColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx())
    }
}

private const val TRACK_TOP = 0.25f
