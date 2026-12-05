package de.steppicrew.kerf.mp4

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File

/**
 * Files encoded with FFmpeg (see `src/test/resources/README.md`). Expected keyframe times are what
 * `ffprobe -show_frames` reports, i.e. after the edit list.
 */
class RealFileTest {
    private fun parse(name: String): Mp4Movie {
        val file = File(requireNotNull(javaClass.classLoader.getResource(name)).toURI())
        return FileChannelSource.open(file).use { Mp4Parser.parse(it) }
    }

    @Test
    fun `H264 with B-frames and AAC`() {
        val movie = parse("h264_bframes_aac.mp4")
        val video = movie.videoTrack!!
        // The B-frame path is actually exercised: composition offsets and an edit list hiding them.
        assertNotNull(video.samples.compositionOffsets)
        assertEquals(1, video.editList.entries.size)
        assertEquals(100, video.sampleCount)
        assertArrayEquals(longArrayOf(0, 1_000_000, 2_000_000, 3_000_000), video.keyframeTimesUs())
        // 25 fps for 4 s: 100 frames, 40 ms apart, starting at 0 after the edit list.
        assertArrayEquals(LongArray(100) { it * 40_000L }, video.frameTimesUs())
        assertEquals(listOf("vide", "soun"), movie.tracks.map { it.handler })
        // Every sample lies inside the file, after the moov/ftyp of a faststart-less FFmpeg file.
        val file = File(requireNotNull(javaClass.classLoader.getResource("h264_bframes_aac.mp4")).toURI())
        for (track in movie.tracks) {
            for (i in 0 until track.sampleCount) {
                assert(track.samples.layout.offsets[i] + track.samples.layout.sizes[i] <= file.length())
            }
        }
    }

    @Test
    fun `HEVC with B-frames`() {
        val video = parse("hevc_bframes.mp4").videoTrack!!
        assertNotNull(video.samples.compositionOffsets)
        assertArrayEquals(longArrayOf(0, 1_000_000, 2_000_000), video.keyframeTimesUs())
    }
}

class StreamsTest {
    private val file = File(requireNotNull(javaClass.classLoader.getResource("h264_bframes_aac.mp4")).toURI())

    @Test
    fun `the audio track is listed and can be left out`() {
        FileChannelSource.open(file).use { source ->
            val movie = Mp4Parser.parse(source)
            val streams = movie.streams()
            assertEquals(1, streams.size)
            val audio = streams.single()
            assertEquals(StreamKind.AUDIO, audio.kind)
            assertEquals(1, audio.track)
            assertEquals("AAC", audio.codec)
            assertEquals(1, audio.channels)
            assertEquals(null, audio.language) // "und"
            val plan = Remuxer.plan(listOf(movie), listOf(source), listOf(RemuxSegment(0, 0, 4_000_000)), drop = setOf(audio.track))
            val bytes = java.io.ByteArrayOutputStream()
            java.nio.channels.Channels
                .newChannel(bytes)
                .use { plan.writer.write(it) }
            assertEquals(listOf("vide"), Mp4Parser.parse(ByteArraySource(bytes.toByteArray())).tracks.map { it.handler })
        }
    }

    @Test
    fun `the video is never dropped`() {
        FileChannelSource.open(file).use { source ->
            val movie = Mp4Parser.parse(source)
            val plan = Remuxer.plan(listOf(movie), listOf(source), listOf(RemuxSegment(0, 0, 4_000_000)), drop = setOf(0))
            val bytes = java.io.ByteArrayOutputStream()
            java.nio.channels.Channels
                .newChannel(bytes)
                .use { plan.writer.write(it) }
            assertEquals(listOf("vide", "soun"), Mp4Parser.parse(ByteArraySource(bytes.toByteArray())).tracks.map { it.handler })
        }
    }
}
