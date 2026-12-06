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
import de.steppicrew.kerf.edit.Edit
import de.steppicrew.kerf.edit.Sequence

/**
 * ExoPlayer with Kerf's seek strategy: while dragging, jump to the nearest keyframe (instant);
 * on release or a step, seek exactly. It shows either the videos being edited, one item each, or
 * the edit's result as a playlist of clipped items, one per segment. Times are µs; ExoPlayer's ms stay inside this class.
 */
class PreviewPlayer(
    context: Context,
) {
    val player: Player get() = exo
    private val exo = ExoPlayer.Builder(context).build()

    /** Playlist item playing now: the video of a sequence, or the segment of a result. */
    val itemIndex: Int get() = exo.currentMediaItemIndex

    /** Position within the current item: time since the video or segment began. */
    val positionUs: Long get() = exo.currentPosition * US_PER_MS

    /**
     * The videos of [sequence] one after another: item [index], at [itemUs] after where it begins.
     * An appended part begins at its first keyframe, so its item is clipped to start there.
     */
    fun showSequence(
        sequence: Sequence,
        index: Int,
        itemUs: Long,
    ) {
        val items =
            sequence.parts.mapIndexed { k, part ->
                val start = sequence.startOf(k)
                if (start == 0L) {
                    MediaItem.fromUri(part.uri)
                } else {
                    MediaItem
                        .Builder()
                        .setUri(part.uri)
                        .setClippingConfiguration(
                            MediaItem.ClippingConfiguration
                                .Builder()
                                .setStartPositionUs(start)
                                .setStartsAtKeyFrame(true)
                                .build(),
                        ).build()
                }
            }
        exo.setMediaItems(items, index, itemUs / US_PER_MS)
        exo.prepare()
    }

    fun showResult(
        edit: Edit,
        index: Int,
        offsetUs: Long,
    ) {
        val items =
            edit.segments.map { segment ->
                val clipping =
                    MediaItem.ClippingConfiguration
                        .Builder()
                        .setStartPositionUs(segment.startUs)
                        .setEndPositionUs(segment.endUs)
                        // At a keyframe ExoPlayer joins the clips seamlessly; a smart cut start is exact.
                        .setStartsAtKeyFrame(edit.source(segment).keyframes.isKeyframe(segment.startUs))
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

    /**
     * After the end, plays again from the very beginning and returns true. Media3's own play button
     * only rewinds the current item, i.e. the last joined video or the last kept segment; and once
     * rewound by hand, it would see a player still set to play and pause it instead.
     */
    fun replayIfEnded(): Boolean {
        if (exo.playbackState != Player.STATE_ENDED) return false
        exo.seekTo(0, 0)
        exo.play()
        return true
    }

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
