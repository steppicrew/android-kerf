// PlayerSurface and PresentationState are still @UnstableApi in Media3.
@file:OptIn(UnstableApi::class)

package de.steppicrew.kerf.ui

import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.compose.PlayerSurface
import androidx.media3.ui.compose.SURFACE_TYPE_TEXTURE_VIEW
import androidx.media3.ui.compose.state.rememberPresentationState

/**
 * The video, letterboxed into whatever space [modifier] gives it. A TextureView, not a SurfaceView:
 * it is drawn in normal Compose order, so it can never cover the timeline and controls.
 * (Media3's ContentFrame took the whole screen height here and pushed the controls off-screen.)
 */
@Composable
fun VideoView(
    player: Player,
    modifier: Modifier = Modifier,
) {
    val presentation = rememberPresentationState(player)
    val size = presentation.videoSizeDp
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        // The surface must exist before the size is known: the player only reports a size once it
        // has rendered a frame, which needs the surface. Until then it simply fills the box.
        val surfaceModifier =
            if (size != null && size.width > 0f && size.height > 0f) {
                Modifier.aspectRatio(size.width / size.height)
            } else {
                Modifier.fillMaxSize()
            }
        PlayerSurface(player = player, surfaceType = SURFACE_TYPE_TEXTURE_VIEW, modifier = surfaceModifier)
    }
}
