package de.steppicrew.kerf.media

import android.content.Context
import android.net.Uri
import de.steppicrew.kerf.edit.Source
import de.steppicrew.kerf.edit.Timestamps
import de.steppicrew.kerf.mp4.FileChannelSource
import de.steppicrew.kerf.mp4.Mp4FormatException
import de.steppicrew.kerf.mp4.Mp4Parser
import de.steppicrew.kerf.mp4.frameTimesUs
import de.steppicrew.kerf.mp4.keyframeTimesUs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.io.FileNotFoundException

/** Reads a video's keyframe and frame times straight from its MP4 boxes, without decoding anything. */
object VideoIndexer {
    suspend fun index(
        context: Context,
        uri: Uri,
    ): Source =
        withContext(Dispatchers.IO) {
            val pfd =
                context.contentResolver.openFileDescriptor(uri, "r")
                    ?: throw FileNotFoundException("Cannot open $uri")
            pfd.use {
                FileChannelSource(FileInputStream(it.fileDescriptor).channel).use { source ->
                    val movie = Mp4Parser.parse(source)
                    val video = movie.videoTrack ?: throw Mp4FormatException("No video track")
                    // mvhd's duration already accounts for edit lists; fall back to the track's.
                    val durationUs = movie.durationUs.takeIf { d -> d > 0 } ?: video.durationUs
                    Source(uri.toString(), durationUs, Timestamps(video.keyframeTimesUs()), Timestamps(video.frameTimesUs()))
                }
            }
        }
}
