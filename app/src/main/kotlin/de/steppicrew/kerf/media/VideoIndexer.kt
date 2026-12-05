package de.steppicrew.kerf.media

import android.content.Context
import android.net.Uri
import android.util.Log
import de.steppicrew.kerf.edit.Source
import de.steppicrew.kerf.edit.Timestamps
import de.steppicrew.kerf.mkv.MkvFormatException
import de.steppicrew.kerf.mkv.MkvParser
import de.steppicrew.kerf.mp4.FileChannelSource
import de.steppicrew.kerf.mp4.Mp4FormatException
import de.steppicrew.kerf.mp4.Mp4Parser
import de.steppicrew.kerf.mp4.frameTimesUs
import de.steppicrew.kerf.mp4.keyframeTimesUs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.io.FileNotFoundException

/** Reads a video's keyframe and frame times straight from its MP4 boxes or Matroska blocks, without decoding anything. */
object VideoIndexer {
    suspend fun index(
        context: Context,
        uri: Uri,
    ): Source =
        withContext(Dispatchers.IO) {
            val pfd =
                context.contentResolver.openFileDescriptor(uri, "r")
                    ?: throw FileNotFoundException("Cannot open $uri")
            val started = System.nanoTime()
            pfd
                .use {
                    FileChannelSource(FileInputStream(it.fileDescriptor).channel).use { source ->
                        if (MkvParser.isMatroska(source)) {
                            val movie = MkvParser.parse(source, MkvParser.Frames.VIDEO)
                            movie.videoTrack ?: throw MkvFormatException("No video track")
                            // An export ends with the picture, not with audio that runs on after it.
                            val endUs = movie.videoEndUs()
                            Source(uri.toString(), endUs, Timestamps(movie.keyframeTimesUs()), Timestamps(movie.frameTimesUs()))
                        } else {
                            val movie = Mp4Parser.parse(source)
                            val video = movie.videoTrack ?: throw Mp4FormatException("No video track")
                            // mvhd's duration already accounts for edit lists; fall back to the track's.
                            val durationUs = movie.durationUs.takeIf { d -> d > 0 } ?: video.durationUs
                            Source(uri.toString(), durationUs, Timestamps(video.keyframeTimesUs()), Timestamps(video.frameTimesUs()))
                        }
                    }
                }.also { Log.i("Kerf", "Indexed in ${(System.nanoTime() - started) / NS_PER_MS} ms") }
        }

    private const val NS_PER_MS = 1_000_000L
}
