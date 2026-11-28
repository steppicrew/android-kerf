package de.steppicrew.kerf.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import de.steppicrew.kerf.edit.CutEdge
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
 * The [cuts] have handles at the bottom; dragging one moves that cut ([onCutDrag]).
 * Two fingers zoom and pan; the visible part follows the playhead, and a bar at the bottom shows
 * where it lies while zoomed.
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
    cuts: List<Pair<CutEdge, Long>> = emptyList(),
    onCutDrag: (edge: CutEdge, us: Long, done: Boolean) -> Unit = { _, _, _ -> },
) {
    val colors = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val gestures by rememberUpdatedState(TimelineGestures(marks, cuts, onScrub, onScrubEnd, onMarkTap, onMarkDrag, onCutDrag, onSelect))
    var window by remember(durationUs) { mutableStateOf(TimeWindow(0, durationUs)) }
    // Playing, stepping or jumping to a mark off screen brings the playhead back into view.
    LaunchedEffect(positionUs, durationUs) { window = window.showing(positionUs, durationUs) }

    Canvas(
        modifier
            .fillMaxWidth()
            .height(56.dp)
            .clipToBounds()
            .pointerInput(durationUs) {
                awaitEachGesture {
                    val handler = gestures
                    val width = size.width.toFloat()
                    val scale = TimeScale(width, window)
                    val down = awaitFirstDown()
                    val lowerHalf = down.position.y > size.height / 2
                    val grabbed = handler.handleNear(scale, down.position.x, lowerHalf, MARK_GRAB_RADIUS.dp.toPx())
                    val (gesture, at) = classify(down)
                    when (gesture) {
                        Gesture.ZOOM ->
                            pinch {
                                zoom,
                                panX,
                                focusX,
                                ->
                                window = window.zoomed(zoom, panX / width, focusX / width, durationUs)
                            }
                        Gesture.HOLD -> haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        else -> Unit
                    }
                    if (gesture != Gesture.ZOOM) with(handler) { handle(gesture, grabbed, scale, down, at) }
                }
            },
    ) {
        val scale = TimeScale(size.width, window)
        drawTrack(scale, keptSegments, ticksUs, colors)
        drawCuts(scale, cuts, colors)
        drawSelection(scale, selection, marks, attachedMark, colors)
        val x = scale.x(positionUs)
        drawLine(colors.primary, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx())
        if (window.spanUs < durationUs) drawOverview(window, durationUs, colors)
    }
}

/** The part of the timeline on screen: [spanUs] from [startUs]. */
private data class TimeWindow(
    val startUs: Long,
    val spanUs: Long,
) {
    /**
     * Scaled by [zoom] around the time under [focus] and moved by [pan] (fractions of the width),
     * so the frame between the fingers stays between them.
     */
    fun zoomed(
        zoom: Float,
        pan: Float,
        focus: Float,
        durationUs: Long,
    ): TimeWindow {
        val focusUs = startUs + focus * spanUs.toDouble()
        val span = (spanUs / zoom.toDouble()).toLong().coerceIn(minOf(MIN_SPAN_US, durationUs), durationUs)
        val start = (focusUs - (focus + pan) * span).toLong()
        return TimeWindow(start.coerceIn(0, durationUs - span), span)
    }

    /** This window if it shows [us], else one of the same size centred on it. */
    fun showing(
        us: Long,
        durationUs: Long,
    ): TimeWindow =
        if (us in startUs..startUs + spanUs) {
            this
        } else {
            TimeWindow((us - spanUs / 2).coerceIn(0, durationUs - spanUs), spanUs)
        }
}

private enum class Gesture { TAP, DRAG, HOLD, ZOOM }

/** Follows two fingers until all are lifted, reporting each change of zoom, pan and focus (x). */
private suspend fun AwaitPointerEventScope.pinch(onChange: (zoom: Float, panX: Float, focusX: Float) -> Unit) {
    do {
        val event = awaitPointerEvent()
        if (event.changes.count { it.pressed } > 1) {
            onChange(event.calculateZoom(), event.calculatePan().x, event.calculateCentroid().x)
            event.changes.filter { it.positionChanged() }.forEach { it.consume() }
        }
    } while (event.changes.any { it.pressed })
}

/**
 * Lifted (tap), moved past the touch slop (drag), held still for a long press (hold) or joined by
 * a second finger (zoom), and where.
 */
private suspend fun AwaitPointerEventScope.classify(down: PointerInputChange): Pair<Gesture, Float> {
    var result: Pair<Gesture, Float>? = null
    withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        while (result == null) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == down.id }
            result =
                when {
                    event.changes.count { it.pressed } > 1 -> Gesture.ZOOM to down.position.x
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

/** Something on the timeline a finger can grab: a selection mark or a cut. */
private sealed interface Handle {
    data class OfMark(
        val mark: Mark,
    ) : Handle

    data class OfCut(
        val edge: CutEdge,
        val us: Long,
    ) : Handle
}

private class TimelineGestures(
    val marks: Map<Mark, Long>,
    val cuts: List<Pair<CutEdge, Long>>,
    val onScrub: (Long) -> Unit,
    val onScrubEnd: (Long) -> Unit,
    val onMarkTap: (Mark) -> Unit,
    val onMarkDrag: (Mark, Long, Boolean) -> Unit,
    val onCutDrag: (CutEdge, Long, Boolean) -> Unit,
    val onSelect: ((Long, Long, Boolean) -> Unit)?,
) {
    /**
     * The handle within [radius] of [x]. Marks have their handles on top and cuts at the bottom, so
     * where both are in reach, the half of the timeline that was touched decides.
     */
    fun handleNear(
        scale: TimeScale,
        x: Float,
        lowerHalf: Boolean,
        radius: Float,
    ): Handle? {
        fun inReach(us: Long) = abs(scale.x(us) - x) <= radius

        val mark =
            marks.entries
                .filter { inReach(it.value) }
                .minByOrNull { abs(scale.x(it.value) - x) }
                ?.let { Handle.OfMark(it.key) }
        val cut = cuts.filter { inReach(it.second) }.minByOrNull { abs(scale.x(it.second) - x) }?.let { Handle.OfCut(it.first, it.second) }
        return if (lowerHalf) cut ?: mark else mark ?: cut
    }

    suspend fun AwaitPointerEventScope.handle(
        gesture: Gesture,
        grabbed: Handle?,
        scale: TimeScale,
        down: PointerInputChange,
        atX: Float,
    ) {
        val select = onSelect
        when {
            gesture == Gesture.TAP ->
                when (grabbed) {
                    is Handle.OfMark -> onMarkTap(grabbed.mark)
                    is Handle.OfCut -> onScrubEnd(grabbed.us)
                    null -> onScrubEnd(scale.us(atX))
                }
            grabbed != null -> {
                val move: (Long, Boolean) -> Unit =
                    when (grabbed) {
                        is Handle.OfMark -> { us, done -> onMarkDrag(grabbed.mark, us, done) }
                        is Handle.OfCut -> { us, done -> onCutDrag(grabbed.edge, us, done) }
                    }
                move(scale.us(atX), false)
                move(scale.us(follow(down, atX) { move(scale.us(it), false) }), true)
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
    private val window: TimeWindow,
) {
    fun x(us: Long): Float = (width * (us - window.startUs).toDouble() / window.spanUs).toFloat()

    fun us(x: Float): Long = window.startUs + ((x.toDouble() / width).coerceIn(0.0, 1.0) * window.spanUs).toLong()
}

/** While zoomed: a thin bar along the bottom, the visible part highlighted. */
private fun DrawScope.drawOverview(
    window: TimeWindow,
    durationUs: Long,
    colors: ColorScheme,
) {
    val height = OVERVIEW_HEIGHT.dp.toPx()
    val top = size.height - height
    drawRect(colors.outlineVariant, Offset(0f, top), Size(size.width, height))
    val left = size.width * window.startUs / durationUs
    drawRect(colors.primary, Offset(left, top), Size(maxOf(size.width * window.spanUs / durationUs, height), height))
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

/** A small upward triangle at the bottom of each cut: it can be grabbed and moved. */
private fun DrawScope.drawCuts(
    scale: TimeScale,
    cuts: List<Pair<CutEdge, Long>>,
    colors: ColorScheme,
) {
    val half = HANDLE_HALF_WIDTH.dp.toPx()
    for ((_, us) in cuts) {
        val x = scale.x(us)
        val handle =
            Path().apply {
                moveTo(x - half, size.height)
                lineTo(x + half, size.height)
                lineTo(x, size.height - half * HANDLE_ASPECT)
                close()
            }
        drawPath(handle, colors.error)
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
        val selected = Size(scale.x(selection.endUs) - left, size.height)
        // With one of its marks selected, the selection is the block being worked on: stronger, framed.
        val active = attachedMark != null
        drawRect(colors.tertiary.copy(alpha = if (active) SELECTION_ALPHA_ACTIVE else SELECTION_ALPHA), Offset(left, 0f), selected)
        if (active) drawRect(colors.tertiary, Offset(left, 0f), selected, style = Stroke(SELECTION_FRAME.dp.toPx()))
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
private const val SELECTION_ALPHA = 0.2f
private const val SELECTION_ALPHA_ACTIVE = 0.4f
private const val SELECTION_FRAME = 2
private const val HANDLE_HALF_WIDTH = 7
private const val HANDLE_HALF_WIDTH_SMALL = 4

// Zooming in stops at half a second across the timeline, a dozen or so frames.
private const val MIN_SPAN_US = 500_000L
private const val OVERVIEW_HEIGHT = 3

// Half a fingertip: within this a touch grabs a mark instead of scrubbing.
private const val MARK_GRAB_RADIUS = 20
private const val HANDLE_ASPECT = 1.5f
