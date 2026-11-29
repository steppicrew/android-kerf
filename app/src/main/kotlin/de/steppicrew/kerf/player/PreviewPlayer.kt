// SeekParameters is still @UnstableApi in Media3.
@file:OptIn(UnstableApi::class)

package de.steppicrew.kerf.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import de.steppicrew.kerf.edit.Segment

/**
 * ExoPlayer with Kerf's seek strategy: while dragging, jump to the nearest keyframe (instant);
 * on release or a step, seek exactly. It shows either one source file or the edit's result as a
 * playlist of clipped items, one per segment. Times are µs; ExoPlayer's ms stay inside this class.
 */
class PreviewPlayer(
    context: Context,
) {
    val player: Player get() = exo
    private val exo = ExoPlayer.Builder(context).build()

    /** Playlist item playing now: always 0 for a source, the segment index for a result. */
    val itemIndex: Int get() = exo.currentMediaItemIndex

    /** Position within the current item: source time for a source, time into the segment for a result. */
    val positionUs: Long get() = exo.currentPosition * US_PER_MS

    fun showSource(
        uri: String,
        positionUs: Long,
    ) {
        exo.setMediaItems(listOf(MediaItem.fromUri(uri)), 0, positionUs / US_PER_MS)
        exo.prepare()
    }

    fun showResult(
        segments: List<Segment>,
        index: Int,
        offsetUs: Long,
    ) {
        val items =
            segments.map { segment ->
                val clipping =
                    MediaItem.ClippingConfiguration
                        .Builder()
                        .setStartPositionUs(segment.startUs)
                        .setEndPositionUs(segment.endUs)
                        // The edit model guarantees it, which lets ExoPlayer join the clips seamlessly.
                        .setStartsAtKeyFrame(true)
                        .build()
                MediaItem
                    .Builder()
                    .setUri(segment.sourceUri)
                    .setClippingConfiguration(clipping)
                    .build()
            }
        exo.setMediaItems(items, index, offsetUs / US_PER_MS)
        exo.prepare()
    }

    fun pause() = exo.pause()

    /** Shows nothing: the video was closed. */
    fun clear() = exo.clearMediaItems()

    /** Fast, approximate seek for scrubbing. */
    fun scrubTo(
        index: Int,
        us: Long,
    ) = seek(index, us, SeekParameters.CLOSEST_SYNC)

    /** Frame-exact seek, for drag release and step buttons. */
    fun seekExact(
        index: Int,
        us: Long,
    ) = seek(index, us, SeekParameters.EXACT)

    fun release() = exo.release()

    private fun seek(
        index: Int,
        us: Long,
        parameters: SeekParameters,
    ) {
        exo.setSeekParameters(parameters)
        // Floor to ms: an exact seek shows the first frame at or after the position, so a keyframe
        // at e.g. 33 366 µs is still the frame shown when seeking to 33 ms.
        exo.seekTo(index, us / US_PER_MS)
    }

    private companion object {
        const val US_PER_MS = 1_000L
    }
}
