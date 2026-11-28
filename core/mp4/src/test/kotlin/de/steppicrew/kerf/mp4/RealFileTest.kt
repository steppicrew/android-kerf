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
