package de.steppicrew.kerf.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import de.steppicrew.kerf.R
import de.steppicrew.kerf.settings.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Parts of the editor the tour points at. */
enum class TourTarget { TIMELINE, MARK_IN, MARK_OUT, KEEP, REMOVE, NEXT_MARK, TOOL, STEPS, MODE, SAVE, MENU }

/** One step of the tour: what it says and what it lights up (all of [targets]; none: the middle). */
class TourStep(
    @param:StringRes val text: Int,
    val targets: List<TourTarget> = emptyList(),
)

/** A simple cut, zooming, jumping between marks, stepping, saving, and what Kerf Pro adds. */
val TOUR =
    listOf(
        TourStep(R.string.tour_welcome),
        TourStep(R.string.tour_timeline, listOf(TourTarget.TIMELINE)),
        TourStep(R.string.tour_marks, listOf(TourTarget.MARK_IN, TourTarget.MARK_OUT)),
        TourStep(R.string.tour_cut, listOf(TourTarget.KEEP, TourTarget.REMOVE)),
        TourStep(R.string.tour_jump, listOf(TourTarget.NEXT_MARK, TourTarget.TOOL)),
        TourStep(R.string.tour_steps, listOf(TourTarget.STEPS)),
        TourStep(R.string.tour_save, listOf(TourTarget.MODE, TourTarget.SAVE)),
        TourStep(R.string.tour_pro, listOf(TourTarget.MENU)),
    )

/** Which step of the tour shows, if any; skipping or finishing it is remembered in [settings]. */
class Tour(
    private val settings: Settings,
) {
    private val _step = MutableStateFlow<Int?>(null)
    val step: StateFlow<Int?> = _step.asStateFlow()

    /** Shows the tour from its start, e.g. from the menu. */
    fun start() {
        _step.value = 0
    }

    /** Starts it unless it was seen before. */
    suspend fun startIfNew() {
        if (!settings.tourDoneNow()) start()
    }

    fun next() {
        val next = (_step.value ?: return) + 1
        if (next < TOUR.size) _step.value = next else end()
    }

    /** Skipped or finished: it does not start by itself again. */
    fun end() {
        _step.value = null
        settings.setTourDone()
    }

    /** Debug runs drive the editor with intents: no tour in the way, and it may still start later. */
    fun hide() {
        _step.value = null
    }
}

/** Where the tour's targets are on screen, in window coordinates; filled by [tourTarget]. */
class TourTargets {
    internal val bounds = mutableStateMapOf<TourTarget, Rect>()
}

val LocalTourTargets = staticCompositionLocalOf { TourTargets() }

/** Marks this element as [target], so the tour can light it up. */
@Composable
fun Modifier.tourTarget(target: TourTarget): Modifier {
    val targets = LocalTourTargets.current
    return onGloballyPositioned { targets.bounds[target] = it.boundsInWindow() }
}

/** Provides the [TourTargets] that [tourTarget] fills and [TourOverlay] reads. */
@Composable
fun TourHost(
    targets: TourTargets,
    content: @Composable () -> Unit,
) = CompositionLocalProvider(LocalTourTargets provides targets, content = content)

/**
 * Dims everything but step [index]'s targets and explains them in a card next to them. Touches
 * do not reach the editor while it shows; [onNext] goes on, [onEnd] skips or finishes.
 */
@Composable
fun TourOverlay(
    targets: TourTargets,
    index: Int,
    onNext: () -> Unit,
    onEnd: () -> Unit,
) {
    val step = TOUR[index]
    var origin by remember { mutableStateOf(Offset.Zero) }
    val lights = step.targets.mapNotNull { targets.bounds[it]?.translate(-origin) }
    // The card goes next to all of them.
    val light =
        lights.reduceOrNull {
            a,
            b,
            ->
            Rect(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom))
        }
    val scrim = MaterialTheme.colorScheme.scrim.copy(alpha = SCRIM_ALPHA)
    val outline = MaterialTheme.colorScheme.primary
    Box(
        Modifier
            .fillMaxSize()
            .onGloballyPositioned { origin = it.positionInWindow() }
            // Swallows every touch: the editor below waits until the tour is done.
            .pointerInput(Unit) { awaitEachGesture { awaitPointerEvent().changes.forEach { it.consume() } } },
    ) {
        Canvas(Modifier.fillMaxSize().graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)) {
            drawRect(scrim)
            val corner = CornerRadius(CORNER.dp.toPx())
            for (hole in lights.map { it.inflate(HALO.dp.toPx()) }) {
                drawRoundRect(Color.Transparent, hole.topLeft, hole.size, corner, blendMode = BlendMode.Clear)
                drawRoundRect(outline, hole.topLeft, hole.size, corner, style = Stroke(2.dp.toPx()))
            }
        }
        TourCard(light, index, onNext, onEnd)
    }
}

/** The card: above the lit part if that is in the lower half, else below it; centred without one. */
@Composable
private fun TourCard(
    light: Rect?,
    index: Int,
    onNext: () -> Unit,
    onEnd: () -> Unit,
) {
    val last = index == TOUR.lastIndex
    Layout(
        content = {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(TOUR[index].text), style = MaterialTheme.typography.bodyLarge)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (!last) TextButton(onClick = onEnd) { Text(stringResource(R.string.tour_skip)) }
                        Spacer(Modifier.weight(1f))
                        Text("${index + 1}/${TOUR.size}", style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.width(12.dp))
                        Button(onClick = if (last) onEnd else onNext) {
                            Text(stringResource(if (last) R.string.tour_done else R.string.tour_next))
                        }
                    }
                }
            }
        },
        modifier = Modifier.fillMaxSize(),
    ) { measurables, constraints ->
        val margin = MARGIN.dp.roundToPx()
        val width = constraints.maxWidth - 2 * margin
        val card = measurables.single().measure(Constraints(minWidth = width, maxWidth = width))
        val gap = (HALO + MARGIN).dp.roundToPx()
        val maxY = constraints.maxHeight - card.height - margin
        val y =
            when {
                light == null -> (constraints.maxHeight - card.height) / 2
                light.center.y > constraints.maxHeight / 2 -> (light.top.toInt() - gap - card.height).coerceIn(margin, maxY)
                else -> (light.bottom.toInt() + gap).coerceIn(margin, maxY)
            }
        layout(constraints.maxWidth, constraints.maxHeight) { card.place(margin, y) }
    }
}

private const val SCRIM_ALPHA = 0.6f
private const val HALO = 6
private const val CORNER = 12
private const val MARGIN = 16
