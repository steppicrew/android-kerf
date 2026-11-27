// SeekParameters is still @UnstableApi in Media3.
@file:OptIn(UnstableApi::class)

package de.steppicrew.kerf.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters

/**
 * ExoPlayer with Kerf's seek strategy: while dragging, jump to the nearest keyframe (instant);
 * on release or a step, seek exactly. Times are µs; ExoPlayer's ms only appear inside this class.
 */
class PreviewPlayer(
    context: Context,
) {
    val player: Player get() = exo
    private val exo = ExoPlayer.Builder(context).build()

    val positionUs: Long get() = exo.currentPosition * US_PER_MS

    fun open(uri: Uri) {
        exo.setMediaItem(MediaItem.fromUri(uri))
        exo.prepare()
    }

    /** Fast, approximate seek for scrubbing. */
    fun scrubTo(us: Long) = seek(us, SeekParameters.CLOSEST_SYNC)

    /** Frame-exact seek, for drag release and step buttons. */
    fun seekExact(us: Long) = seek(us, SeekParameters.EXACT)

    fun release() = exo.release()

    private fun seek(
        us: Long,
        parameters: SeekParameters,
    ) {
        exo.setSeekParameters(parameters)
        // Floor to ms: an exact seek shows the first frame at or after the position, so a keyframe
        // at e.g. 33 366 µs is still the frame shown when seeking to 33 ms.
        exo.seekTo(us / US_PER_MS)
    }

    private companion object {
        const val US_PER_MS = 1_000L
    }
}
