package de.steppicrew.kerf.mkv

import de.steppicrew.kerf.mp4.FileChannelSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

internal fun fixture(name: String): File = File(requireNotNull(MkvParserTest::class.java.classLoader.getResource(name)).toURI())

internal fun parse(name: String): MkvMovie = FileChannelSource.open(fixture(name)).use { MkvParser.parse(it) }

/** Files encoded with FFmpeg and mkvmerge (see `src/test/resources/README.md`); expected values from ffprobe. */
class MkvParserTest {
    @Test
    fun `H264 with B-frames, AAC and subtitles`() {
        for (name in listOf("h264_bframes_aac_subs.mkv", "h264_mkvmerge.mkv")) {
            val movie = parse(name)
            assertEquals("matroska", movie.docType)
            assertEquals(listOf(TrackType.VIDEO, TrackType.AUDIO, TrackType.SUBTITLE), movie.tracks.map { it.type })
            assertArrayEquals(name, longArrayOf(0, 1_000_000, 2_000_000, 3_000_000), movie.keyframeTimesUs())
            assertArrayEquals(name, LongArray(100) { it * 40_000L }, movie.frameTimesUs())
            assertEquals(name, 4_021_000L, movie.durationUs)
            // B-frames: decode order differs from presentation order.
            val pts = movie.videoTrack!!.frames.pts
            assertTrue(name, (1 until pts.size).any { pts[it] < pts[it - 1] })
            assertEquals(2, movie.tracks[2].frames.count)
            assertNotNull(movie.chapters)
        }
    }

    @Test
    fun `laced Vorbis frames get their own times`() {
        val movie = parse("vorbis_laced.mkv")
        assertArrayEquals(longArrayOf(0, 1_000_000, 2_000_000), movie.keyframeTimesUs())
        val audio = movie.tracks.first { it.isAudio }.frames
        // More frames than blocks, strictly increasing times, data inside the file.
        assertTrue(audio.count > 100)
        assertTrue((1 until audio.count).all { audio.pts[it] >= audio.pts[it - 1] })
        val size = fixture("vorbis_laced.mkv").length()
        assertTrue((0 until audio.count).all { audio.offsets[it] + audio.sizes[it] <= size && audio.sizes[it] > 0 })
    }

    @Test
    fun `opening reads only the video`() {
        val all = parse("h264_bframes_aac_subs.mkv")
        val video = FileChannelSource.open(fixture("h264_bframes_aac_subs.mkv")).use { MkvParser.parse(it, MkvParser.Frames.VIDEO) }
        assertArrayEquals(all.frameTimesUs(), video.frameTimesUs())
        assertArrayEquals(all.keyframeTimesUs(), video.keyframeTimesUs())
        assertEquals(listOf(0, 0), video.tracks.drop(1).map { it.frames.count })
        // 100 frames of 40 ms: the picture ends at 4 s, while the segment's Duration counts the audio too.
        assertEquals(4_000_000L, video.videoEndUs())
    }

    @Test
    fun `WebM with VP9 and Opus`() {
        val movie = parse("vp9_opus.webm")
        assertEquals("webm", movie.docType)
        assertArrayEquals(longArrayOf(0, 1_000_000, 2_000_000), movie.keyframeTimesUs())
        assertEquals(90, movie.frameTimesUs().size)
    }
}
