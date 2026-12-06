package de.steppicrew.kerf.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import de.steppicrew.kerf.edit.CutEdge
import de.steppicrew.kerf.edit.Segment
import de.steppicrew.kerf.edit.Selection
import de.steppicrew.kerf.media.Thumbnails
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Timeline: kept segments on a solid track, removed parts tinted over the full height, a tick at
 * each of [ticksUs] (keyframes of a source, cuts of a result), the selection with its set [marks],
 * the [cuts] with handles at the bottom, and the playhead. The [selected] cut point is drawn larger.
 * Along the track, [thumbnails] show the video: one frame per slot, from the keyframe at the
 * slot's middle ([sourceUsOf] maps timeline time to source time, for the result). The ticks are
 * short marks in the margin below the track.
 * Solid lines at [boundariesUs] show where joined videos meet.
 * Dashed lines at [snapsUs] show where Keep and Remove would really cut: a selection end moved
 * back to a keyframe.
 *
 * What one finger does depends on the [tool]. Moving the playhead: a tap seeks ([onScrubEnd]), a
 * drag scrubs ([onScrub] while moving, [onScrubEnd] on release), and holding still, then dragging,
 * selects a range from where it was held ([onSelect]). Moving cut points: a tap selects the cut
 * point nearest to it ([onBorderSelect]), and a drag anywhere moves the selected one by as much as
 * the finger moves ([onBorderDrag]), so it need not be hit exactly. In both, two fingers zoom and
 * pan, even when the second finger comes late: what the first one started is then undone. The
 * visible part follows the playhead; while zoomed, a scrollbar below moves it without the playhead.
 */
@Composable
fun Timeline(
    durationUs: Long,
    ticksUs: LongArray,
    keptSegments: List<Segment>,
    selection: Selection?,
    marks: Map<Mark, Long>,
    positionUs: Long,
    onScrub: (Long) -> Unit,
    onScrubEnd: (Long) -> Unit,
    modifier: Modifier = Modifier,
    tool: Tool = Tool.PLAYHEAD,
    selected: Border? = null,
    onSelect: ((fromUs: Long, toUs: Long, done: Boolean) -> Unit)? = null,
    cuts: List<Pair<CutEdge, Long>> = emptyList(),
    snapsUs: List<Long> = emptyList(),
    boundariesUs: List<Long> = emptyList(),
    onBorderSelect: (Border) -> Unit = {},
    onBorderDrag: (border: Border, us: Long, done: Boolean) -> Unit = { _, _, _ -> },
    thumbnails: Thumbnails? = null,
    sourceUsOf: (Long) -> Long = { it },
) {
    val colors = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val borders =
        marks.map { (mark, us) -> Border.OfMark(mark) to us } + cuts.map { (edge, us) -> Border.OfCut(edge) to us }
    val gestures by rememberUpdatedState(
        TimelineGestures(tool, positionUs, borders, selected, onScrub, onScrubEnd, onSelect, onBorderSelect, onBorderDrag),
    )
    var window by remember(durationUs) { mutableStateOf(TimeWindow(0, durationUs)) }
    // Playing, stepping or jumping to a mark off screen brings the playhead back into view.
    LaunchedEffect(positionUs, durationUs) { window = window.showing(positionUs, durationUs) }
    var widthPx by remember { mutableIntStateOf(0) }
    val trackHeightPx = with(LocalDensity.current) { TIMELINE_HEIGHT.dp.toPx() } * (1 - 2 * TRACK_TOP)
    val slots =
        thumbnails
            ?.let { thumbs ->
                ThumbnailSlots.of(window, widthPx.toFloat(), trackHeightPx * thumbs.aspect) { thumbs.keyframeAt(sourceUsOf(it)) }
            }.orEmpty()
    // The visible slots, the one under the playhead's neighbourhood first: left to right is good enough.
    LaunchedEffect(thumbnails, slots) { thumbnails?.want(slots.map { it.keyframeUs }.distinct()) }

    Column(modifier) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(TIMELINE_HEIGHT.dp)
                .clipToBounds()
                .onSizeChanged { widthPx = it.width }
                .pointerInput(durationUs) {
                    awaitEachGesture {
                        val width = size.width.toFloat()
                        val scale = TimeScale(width, window)
                        val down = awaitFirstDown()
                        val (gesture, at) = classify(down)
                        // Read after the touch, not before it: the last gesture may have changed what is selected.
                        val handler = gestures
                        if (gesture == Gesture.HOLD) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        // A second finger at any time zooms; what the first one started is undone.
                        val zoom = gesture == Gesture.ZOOM || with(handler) { handle(gesture, scale, down, at) }
                        if (zoom) {
                            pinch { zoom, panX, focusX -> window = window.zoomed(zoom, panX / width, focusX / width, durationUs) }
                        }
                    }
                },
        ) {
            val scale = TimeScale(size.width, window)
            drawTrack(scale, keptSegments, ticksUs, colors) { top, height ->
                if (thumbnails != null) drawThumbnails(scale, slots, thumbnails, top, height)
            }
            drawCuts(scale, cuts, (selected as? Border.OfCut)?.edge, colors)
            drawGuides(scale, snapsUs, boundariesUs, colors)
            drawSelection(scale, selection, marks, (selected as? Border.OfMark)?.mark, colors)
            val x = scale.x(positionUs)
            drawMarker(colors.primary, x, colors, width = 2)
        }
        Scrollbar(window, durationUs, positionUs) { window = it }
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

    /** One of the same size centred on [us], within the video. */
    fun centredOn(
        us: Long,
        durationUs: Long,
    ): TimeWindow = TimeWindow((us - spanUs / 2).coerceIn(0, durationUs - spanUs), spanUs)

    /** Moved by [deltaUs], within the video. */
    fun movedBy(
        deltaUs: Long,
        durationUs: Long,
    ): TimeWindow = copy(startUs = (startUs + deltaUs).coerceIn(0, durationUs - spanUs))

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

/**
 * Follows the pointer until it is lifted, reporting each x; returns the last one, or null if a
 * second finger joined: the gesture is then a zoom, and what the first finger did is undone.
 */
private suspend fun AwaitPointerEventScope.follow(
    down: PointerInputChange,
    fromX: Float,
    onMove: (Float) -> Unit,
): Float? {
    var x = fromX
    while (true) {
        val event = awaitPointerEvent()
        if (event.changes.count { it.pressed } > 1) return null
        val change = event.changes.firstOrNull { it.id == down.id }
        if (change == null || !change.pressed) return x
        if (change.positionChanged()) {
            x = change.position.x
            onMove(x)
            change.consume()
        }
    }
}

private class TimelineGestures(
    val tool: Tool,
    /** Where the playhead is: a drag that turns into a zoom puts it back here. */
    val positionUs: Long,
    val borders: List<Pair<Border, Long>>,
    val selected: Border?,
    val onScrub: (Long) -> Unit,
    val onScrubEnd: (Long) -> Unit,
    val onSelect: ((Long, Long, Boolean) -> Unit)?,
    val onBorderSelect: (Border) -> Unit,
    val onBorderDrag: (Border, Long, Boolean) -> Unit,
) {
    /** Returns true if a second finger joined: the caller goes on with a zoom. */
    suspend fun AwaitPointerEventScope.handle(
        gesture: Gesture,
        scale: TimeScale,
        down: PointerInputChange,
        atX: Float,
    ): Boolean = if (tool == Tool.CUT_POINTS) moveCutPoint(gesture, scale, down, atX) else movePlayhead(gesture, scale, down, atX)

    private suspend fun AwaitPointerEventScope.movePlayhead(
        gesture: Gesture,
        scale: TimeScale,
        down: PointerInputChange,
        atX: Float,
    ): Boolean {
        val select = onSelect
        return when {
            gesture == Gesture.TAP -> {
                onScrubEnd(scale.us(atX))
                false
            }
            gesture == Gesture.HOLD && select != null -> {
                val from = scale.us(down.position.x)
                var lastX = atX
                select(from, from, false)
                val last =
                    follow(down, atX) {
                        lastX = it
                        select(from, scale.us(it), false)
                    }
                select(from, scale.us(last ?: lastX), true)
                last == null
            }
            else -> {
                onScrub(scale.us(atX))
                val last = follow(down, atX) { onScrub(scale.us(it)) }
                // A second finger: a zoom, so the playhead goes back to where it was.
                onScrubEnd(if (last == null) positionUs else scale.us(last))
                last == null
            }
        }
    }

    private suspend fun AwaitPointerEventScope.moveCutPoint(
        gesture: Gesture,
        scale: TimeScale,
        down: PointerInputChange,
        atX: Float,
    ): Boolean {
        val nearest = borders.minByOrNull { abs(scale.x(it.second) - down.position.x) }
        if (nearest == null || gesture == Gesture.TAP) {
            nearest?.let { onBorderSelect(it.first) }
            return false
        }
        // A drag moves the selected cut point (or, with none, the nearest) by the finger's movement.
        val (border, fromUs) = borders.firstOrNull { it.first == selected } ?: nearest
        val downUs = scale.us(down.position.x)
        onBorderDrag(border, fromUs + scale.us(atX) - downUs, false)
        val last = follow(down, atX) { onBorderDrag(border, fromUs + scale.us(it) - downUs, false) }
        // A second finger: a zoom, so the cut point goes back to where it was.
        onBorderDrag(border, if (last == null) fromUs else fromUs + scale.us(last) - downUs, true)
        return last == null
    }
}

private class TimeScale(
    private val width: Float,
    private val window: TimeWindow,
) {
    fun x(us: Long): Float = (width * (us - window.startUs).toDouble() / window.spanUs).toFloat()

    fun us(x: Float): Long = window.startUs + ((x.toDouble() / width).coerceIn(0.0, 1.0) * window.spanUs).toLong()
}

/**
 * Below the timeline while zoomed: the whole video as a bar, the visible part as a thumb and the
 * playhead as a tick. Dragging scrolls the view without moving the playhead; a tap elsewhere moves
 * the view there, onto the playhead if near its tick.
 */
@Composable
private fun Scrollbar(
    window: TimeWindow,
    durationUs: Long,
    positionUs: Long,
    onScroll: (TimeWindow) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val currentWindow by rememberUpdatedState(window)
    val currentPosition by rememberUpdatedState(positionUs)
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(SCROLLBAR_HEIGHT.dp)
            .pointerInput(durationUs) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val start = currentWindow
                    if (start.spanUs >= durationUs) return@awaitEachGesture
                    val usPerPx = durationUs / size.width.toDouble()
                    val x = down.position.x
                    val onThumb = x * usPerPx in start.startUs.toDouble()..(start.startUs + start.spanUs).toDouble()
                    val base =
                        if (onThumb) {
                            start
                        } else {
                            val nearPlayhead = abs(x - currentPosition / usPerPx) < viewConfiguration.touchSlop * 2
                            val target = if (nearPlayhead) currentPosition else (x * usPerPx).toLong()
                            start.centredOn(target, durationUs).also(onScroll)
                        }
                    drag(down.id) { change ->
                        onScroll(base.movedBy(((change.position.x - x) * usPerPx).toLong(), durationUs))
                        change.consume()
                    }
                }
            },
    ) {
        if (window.spanUs >= durationUs) return@Canvas
        val bar = SCROLLBAR_TRACK.dp.toPx()
        val thumb = SCROLLBAR_THUMB.dp.toPx()
        drawRect(colors.outlineVariant, Offset(0f, (size.height - bar) / 2), Size(size.width, bar))
        val left = size.width * window.startUs / durationUs
        val width = maxOf(size.width * window.spanUs / durationUs, thumb)
        drawRoundRect(
            colors.primary,
            Offset(left, (size.height - thumb) / 2),
            Size(width, thumb),
            CornerRadius(thumb / 2),
        )
        val playX = size.width * positionUs / durationUs
        drawLine(colors.onSurface, Offset(playX, 0f), Offset(playX, size.height), strokeWidth = 2.dp.toPx())
    }
}

/** Removed parts tinted over the full height, kept segments as a solid track, then the ticks. */
private fun DrawScope.drawTrack(
    scale: TimeScale,
    keptSegments: List<Segment>,
    ticksUs: LongArray,
    colors: ColorScheme,
    drawImages: DrawScope.(top: Float, height: Float) -> Unit,
) {
    val trackTop = size.height * TRACK_TOP
    val trackHeight = size.height - 2 * trackTop
    val trackBottom = size.height - trackTop
    drawRect(colors.surface)
    drawRect(colors.secondaryContainer, Offset(0f, trackTop), Size(size.width, trackHeight))
    drawImages(trackTop, trackHeight)
    // Removed parts: tinted over the full height; their frames still show through, dimmed.
    var removedFrom = 0f
    for (segment in keptSegments + null) {
        val until = segment?.let { scale.x(it.startUs) } ?: size.width
        if (until >
            removedFrom
        ) {
            drawRect(colors.errorContainer.copy(alpha = REMOVED_ALPHA), Offset(removedFrom, 0f), Size(until - removedFrom, size.height))
        }
        removedFrom = segment?.let { scale.x(it.endUs) } ?: size.width
    }
    // Below the pictures, on the plain background, where they can't get lost in a frame.
    val tickBottom = trackBottom + trackTop * TICK_LENGTH
    for (tick in ticksUs) {
        val x = scale.x(tick)
        drawLine(colors.onSurfaceVariant, Offset(x, trackBottom), Offset(x, tickBottom), strokeWidth = TICK_WIDTH.dp.toPx())
    }
}

/** Thumbnail slots in a fixed grid of time, so panning keeps each slot's image; zooming changes the grid. */
private class ThumbnailSlots(
    val startUs: Long,
    val endUs: Long,
    val keyframeUs: Long,
) {
    companion object {
        fun of(
            window: TimeWindow,
            widthPx: Float,
            slotWidthPx: Float,
            keyframeAt: (Long) -> Long,
        ): List<ThumbnailSlots> {
            if (widthPx <= 0f || slotWidthPx <= 0f) return emptyList()
            val slotUs = maxOf(1L, (window.spanUs * slotWidthPx / widthPx).toLong())
            val first = window.startUs / slotUs
            val last = (window.startUs + window.spanUs) / slotUs
            return (first..last).map { k ->
                val start = k * slotUs
                ThumbnailSlots(start, start + slotUs, keyframeAt(start + slotUs / 2))
            }
        }
    }
}

/** Each slot's image, or nothing until it is decoded; the track colour shows through meanwhile. */
private fun DrawScope.drawThumbnails(
    scale: TimeScale,
    slots: List<ThumbnailSlots>,
    thumbnails: Thumbnails,
    top: Float,
    height: Float,
) {
    for (slot in slots) {
        val image = thumbnails[slot.keyframeUs] ?: continue
        val left = scale.x(slot.startUs)
        val width = scale.x(slot.endUs) - left
        drawImage(
            image,
            dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
            dstSize = IntSize(width.roundToInt(), height.roundToInt()),
        )
    }
}

/** A small upward triangle at the bottom of each cut; the [selected] one larger, with a line across. */
private fun DrawScope.drawCuts(
    scale: TimeScale,
    cuts: List<Pair<CutEdge, Long>>,
    selected: CutEdge?,
    colors: ColorScheme,
) {
    for ((edge, us) in cuts) {
        val x = scale.x(us)
        val isSelected = edge == selected
        val half = (if (isSelected) HANDLE_HALF_WIDTH_LARGE else HANDLE_HALF_WIDTH).dp.toPx()
        if (isSelected) drawMarker(colors.error, x, colors, width = 3)
        val handle =
            Path().apply {
                moveTo(x - half, size.height)
                lineTo(x + half, size.height)
                lineTo(x, size.height - half * HANDLE_ASPECT)
                close()
            }
        drawHandle(handle, colors.error, colors)
    }
}

/**
 * A vertical line over the full height with a halo in the background colour: dark lines get a light
 * edge, light ones a dark edge, so they stay visible on any thumbnail.
 */
private fun DrawScope.drawMarker(
    color: Color,
    x: Float,
    colors: ColorScheme,
    width: Int,
    pathEffect: PathEffect? = null,
) {
    val top = Offset(x, 0f)
    val bottom = Offset(x, size.height)
    drawLine(
        colors.surface.copy(alpha = HALO_ALPHA),
        top,
        bottom,
        strokeWidth = (width + 2 * HALO_WIDTH).dp.toPx(),
        pathEffect = pathEffect,
    )
    drawLine(color, top, bottom, strokeWidth = width.dp.toPx(), pathEffect = pathEffect)
}

/** A handle triangle, outlined like [drawMarker]. */
private fun DrawScope.drawHandle(
    handle: Path,
    color: Color,
    colors: ColorScheme,
) {
    drawPath(handle, colors.surface.copy(alpha = HALO_ALPHA), style = Stroke(2 * HALO_WIDTH.dp.toPx(), join = StrokeJoin.Round))
    drawPath(handle, color)
}

/** Where Keep and Remove would really cut (dashed), and where joined videos meet (solid). */
private fun DrawScope.drawGuides(
    scale: TimeScale,
    snapsUs: List<Long>,
    boundariesUs: List<Long>,
    colors: ColorScheme,
) {
    drawSnaps(scale, snapsUs, colors)
    for (boundary in boundariesUs) drawMarker(colors.onSurface, scale.x(boundary), colors, width = 2)
}

/** A dashed line over the full height at each of [snapsUs]. */
private fun DrawScope.drawSnaps(
    scale: TimeScale,
    snapsUs: List<Long>,
    colors: ColorScheme,
) {
    val dash = PathEffect.dashPathEffect(floatArrayOf(SNAP_DASH.dp.toPx(), SNAP_DASH.dp.toPx()))
    for (us in snapsUs) {
        val x = scale.x(us)
        drawMarker(colors.tertiary, x, colors, width = 2, pathEffect = dash)
    }
}

private fun DrawScope.drawSelection(
    scale: TimeScale,
    selection: Selection?,
    marks: Map<Mark, Long>,
    selectedMark: Mark?,
    colors: ColorScheme,
) {
    if (selection != null) {
        val left = scale.x(selection.startUs)
        val selected = Size(scale.x(selection.endUs) - left, size.height)
        // With one of its marks selected, the selection is the block being worked on: stronger, framed.
        val active = selectedMark != null
        drawRect(colors.tertiary.copy(alpha = if (active) SELECTION_ALPHA_ACTIVE else SELECTION_ALPHA), Offset(left, 0f), selected)
        if (active) {
            val halo = Stroke((SELECTION_FRAME + 2 * HALO_WIDTH).dp.toPx())
            drawRect(colors.surface.copy(alpha = HALO_ALPHA), Offset(left, 0f), selected, style = halo)
            drawRect(colors.tertiary, Offset(left, 0f), selected, style = Stroke(SELECTION_FRAME.dp.toPx()))
        }
    }
    for ((mark, us) in marks) {
        val x = scale.x(us)
        val attached = mark == selectedMark
        drawMarker(colors.tertiary, x, colors, width = if (attached) 3 else 2)
        // A flag on top pointing into the block tells start (▶) from end (◀) even when unzoomed;
        // the selected mark, which the steps move, has a larger one.
        val reach = (if (attached) FLAG_LENGTH_LARGE else FLAG_LENGTH).dp.toPx() * if (mark == Mark.IN) 1 else -1
        val height = abs(reach) * FLAG_ASPECT
        val flag =
            Path().apply {
                moveTo(x, 0f)
                lineTo(x + reach, height / 2)
                lineTo(x, height)
                close()
            }
        drawHandle(flag, colors.tertiary, colors)
    }
}

private const val TIMELINE_HEIGHT = 64
private const val HALO_WIDTH = 1.5f
private const val HALO_ALPHA = 0.85f
private const val TRACK_TOP = 0.2f
private const val REMOVED_ALPHA = 0.85f
private const val TICK_LENGTH = 0.6f // of the margin below the track
private const val TICK_WIDTH = 1.5f
private const val SELECTION_ALPHA = 0.2f
private const val SELECTION_ALPHA_ACTIVE = 0.4f
private const val SELECTION_FRAME = 2
private const val HANDLE_HALF_WIDTH = 7
private const val HANDLE_HALF_WIDTH_LARGE = 10
private const val SNAP_DASH = 3

// Zooming in stops at half a second across the timeline, a dozen or so frames.
private const val MIN_SPAN_US = 500_000L
private const val SCROLLBAR_HEIGHT = 24
private const val SCROLLBAR_TRACK = 4
private const val SCROLLBAR_THUMB = 12

private const val HANDLE_ASPECT = 1.5f
private const val FLAG_LENGTH = 10
private const val FLAG_LENGTH_LARGE = 14
private const val FLAG_ASPECT = 1.4f
