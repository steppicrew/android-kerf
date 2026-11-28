package de.steppicrew.kerf.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import de.steppicrew.kerf.edit.Segment
import de.steppicrew.kerf.edit.Selection
import kotlin.math.abs

/**
 * Timeline: kept segments on a solid track, removed parts tinted over the full height, a tick at
 * each of [ticksUs] (keyframes of a source, cuts of a result), the selection with its set [marks]
 * (the [attachedMark] drawn larger) and the playhead.
 *
 * Gestures: a tap seeks ([onScrubEnd]); a drag scrubs ([onScrub] while moving, [onScrubEnd] on
 * release). On a mark, a tap selects it ([onMarkTap]) and a drag moves it ([onMarkDrag]). Holding
 * still, then dragging, selects a range from where it was held ([onSelect]; without it, it scrubs).
 */
@Composable
fun Timeline(
    durationUs: Long,
    ticksUs: LongArray,
    keptSegments: List<Segment>,
    selection: Selection?,
    marks: Map<Mark, Long>,
    attachedMark: Mark?,
    positionUs: Long,
    onScrub: (Long) -> Unit,
    onScrubEnd: (Long) -> Unit,
    modifier: Modifier = Modifier,
    onMarkTap: (Mark) -> Unit = {},
    onMarkDrag: (mark: Mark, us: Long, done: Boolean) -> Unit = { _, _, _ -> },
    onSelect: ((fromUs: Long, toUs: Long, done: Boolean) -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val gestures by rememberUpdatedState(TimelineGestures(marks, onScrub, onScrubEnd, onMarkTap, onMarkDrag, onSelect))

    Canvas(
        modifier
            .fillMaxWidth()
            .height(56.dp)
            .pointerInput(durationUs) {
                awaitEachGesture {
                    val handler = gestures
                    val scale = TimeScale(size.width.toFloat(), durationUs)
                    val down = awaitFirstDown()
                    val grabbed = handler.markNear(scale, down.position.x, MARK_GRAB_RADIUS.dp.toPx())
                    val (gesture, at) = classify(down)
                    if (gesture == Gesture.HOLD) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    with(handler) { handle(gesture, grabbed, scale, down, at) }
                }
            },
    ) {
        val scale = TimeScale(size.width, durationUs)
        drawTrack(scale, keptSegments, ticksUs, colors)
        drawSelection(scale, selection, marks, attachedMark, colors)
        val x = scale.x(positionUs)
        drawLine(colors.primary, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx())
    }
}

private enum class Gesture { TAP, DRAG, HOLD }

/** Lifted (tap), moved past the touch slop (drag) or held still for a long press (hold), and where. */
private suspend fun AwaitPointerEventScope.classify(down: PointerInputChange): Pair<Gesture, Float> {
    var result: Pair<Gesture, Float>? = null
    withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        while (result == null) {
            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
            result =
                when {
                    change == null || !change.pressed -> Gesture.TAP to (change?.position ?: down.position).x
                    abs(change.position.x - down.position.x) > viewConfiguration.touchSlop -> Gesture.DRAG to change.position.x
                    else -> null
                }
        }
    }
    return result ?: (Gesture.HOLD to down.position.x)
}

/** Follows the pointer until it is lifted, reporting each x; returns the last one. */
private suspend fun AwaitPointerEventScope.follow(
    down: PointerInputChange,
    fromX: Float,
    onMove: (Float) -> Unit,
): Float {
    var x = fromX
    drag(down.id) { change ->
        x = change.position.x
        onMove(x)
        change.consume()
    }
    return x
}

private class TimelineGestures(
    val marks: Map<Mark, Long>,
    val onScrub: (Long) -> Unit,
    val onScrubEnd: (Long) -> Unit,
    val onMarkTap: (Mark) -> Unit,
    val onMarkDrag: (Mark, Long, Boolean) -> Unit,
    val onSelect: ((Long, Long, Boolean) -> Unit)?,
) {
    fun markNear(
        scale: TimeScale,
        x: Float,
        radius: Float,
    ): Mark? =
        marks.entries
            .minByOrNull { abs(scale.x(it.value) - x) }
            ?.takeIf { abs(scale.x(it.value) - x) <= radius }
            ?.key

    suspend fun AwaitPointerEventScope.handle(
        gesture: Gesture,
        grabbed: Mark?,
        scale: TimeScale,
        down: PointerInputChange,
        atX: Float,
    ) {
        val select = onSelect
        when {
            gesture == Gesture.TAP -> if (grabbed != null) onMarkTap(grabbed) else onScrubEnd(scale.us(atX))
            grabbed != null -> {
                onMarkDrag(grabbed, scale.us(atX), false)
                val last = follow(down, atX) { onMarkDrag(grabbed, scale.us(it), false) }
                onMarkDrag(grabbed, scale.us(last), true)
            }
            gesture == Gesture.HOLD && select != null -> {
                val from = scale.us(down.position.x)
                select(from, from, false)
                val last = follow(down, atX) { select(from, scale.us(it), false) }
                select(from, scale.us(last), true)
            }
            else -> {
                onScrub(scale.us(atX))
                onScrubEnd(scale.us(follow(down, atX) { onScrub(scale.us(it)) }))
            }
        }
    }
}

private class TimeScale(
    private val width: Float,
    private val durationUs: Long,
) {
    fun x(us: Long): Float = (width * us.toDouble() / durationUs).toFloat()

    fun us(x: Float): Long = ((x.toDouble() / width).coerceIn(0.0, 1.0) * durationUs).toLong()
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
    marks: Map<Mark, Long>,
    attachedMark: Mark?,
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
    for ((mark, us) in marks) {
        val x = scale.x(us)
        val attached = mark == attachedMark
        drawLine(colors.tertiary, Offset(x, 0f), Offset(x, size.height), strokeWidth = (if (attached) 3 else 2).dp.toPx())
        // A handle on top shows marks can be grabbed; the selected one, which the steps move, is larger.
        val half = (if (attached) HANDLE_HALF_WIDTH else HANDLE_HALF_WIDTH_SMALL).dp.toPx()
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

private const val TRACK_TOP = 0.2f
private const val SELECTION_ALPHA = 0.25f
private const val HANDLE_HALF_WIDTH = 7
private const val HANDLE_HALF_WIDTH_SMALL = 4

// Half a fingertip: within this a touch grabs a mark instead of scrubbing.
private const val MARK_GRAB_RADIUS = 20
private const val HANDLE_ASPECT = 1.5f
