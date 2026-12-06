package de.steppicrew.kerf.ui

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** A button's [interactionSource] and [onClick] that repeat an action while it is held. */
class RepeatingClick(
    val interactionSource: MutableInteractionSource,
    val onClick: () -> Unit,
)

/**
 * Repeats [action] while the button stays pressed, like fast forward: once for a tap, and after a
 * short hold again and again, ever faster. Give the button both [RepeatingClick] fields.
 */
@Composable
fun rememberRepeatingClick(action: () -> Unit): RepeatingClick {
    val source = remember { MutableInteractionSource() }
    val current by rememberUpdatedState(action)
    var repeated by remember { mutableStateOf(false) }
    LaunchedEffect(source) {
        // Each new interaction (release, cancel) stops the repeating started by a press.
        source.interactions.collectLatest { interaction ->
            if (interaction is PressInteraction.Press) {
                repeated = false
                delay(REPEAT_AFTER_MS)
                var pause = REPEAT_FIRST_MS
                while (true) {
                    repeated = true
                    current()
                    delay(pause)
                    pause = maxOf(REPEAT_FASTEST_MS, (pause * REPEAT_SPEEDUP).toLong())
                }
            }
        }
    }
    // The click on release counts only if nothing repeated: a hold has already acted.
    return remember(source) { RepeatingClick(source) { if (repeated) repeated = false else current() } }
}

private const val REPEAT_AFTER_MS = 400L
private const val REPEAT_FIRST_MS = 200L
private const val REPEAT_FASTEST_MS = 60L

/** Each repeat comes this much sooner than the one before. */
private const val REPEAT_SPEEDUP = 0.85
