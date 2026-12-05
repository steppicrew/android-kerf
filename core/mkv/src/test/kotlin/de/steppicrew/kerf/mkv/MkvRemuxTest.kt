package de.steppicrew.kerf.mkv

import de.steppicrew.kerf.mp4.ByteArraySource
import de.steppicrew.kerf.mp4.FileChannelSource
import de.steppicrew.kerf.mp4.RemuxSegment
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.channels.Channels

private const val S = 1_000_000L

/** Cuts the fixtures and reads the result back with Kerf's own parser. */
class MkvRemuxTest {
    private fun cut(
        name: String,
        vararg ranges: Pair<Long, Long>,
    ): Pair<MkvPlan, ByteArray> =
        FileChannelSource.open(fixture(name)).use { source ->
            val movie = MkvParser.parse(source)
            val plan = MkvRemuxer.plan(listOf(movie), listOf(source), ranges.map { RemuxSegment(0, it.first, it.second) })
            val bytes = ByteArrayOutputStream()
            Channels.newChannel(bytes).use { plan.writer.write(it) }
            assertEquals(plan.writer.fileSize, bytes.size().toLong())
            plan to bytes.toByteArray()
        }

    private fun reparse(bytes: ByteArray) = MkvParser.parse(ByteArraySource(bytes))

    @Test
    fun `whole file round trip keeps every frame`() {
        val original = parse("h264_mkvmerge.mkv")
        val (_, bytes) = cut("h264_mkvmerge.mkv", 0L to original.durationUs)
        val copy = reparse(bytes)
        assertArrayEquals(original.frameTimesUs(), copy.frameTimesUs())
        assertArrayEquals(original.keyframeTimesUs(), copy.keyframeTimesUs())
        original.tracks.zip(copy.tracks).forEach { (a, b) ->
            // Audio ends with the video: a last frame starting after it is left out.
            val expected = if (a.isAudio) a.frames.sizes.copyOf(b.frames.count) else a.frames.sizes
            assertTrue(a.frames.count - b.frames.count in 0..1)
            assertArrayEquals(expected, b.frames.sizes)
        }
    }

    @Test
    fun `removing the middle joins two pieces`() {
        val (plan, bytes) = cut("h264_bframes_aac_subs.mkv", 0L to S, 3 * S to 4_021_000L)
        val copy = reparse(bytes)
        // 1 s from the start (ending clean, maybe a few frames later), then the last second.
        val frames = copy.frameTimesUs()
        assertTrue(frames.size in 50..56)
        assertEquals(frames.size, frames.distinct().size)
        assertArrayEquals(longArrayOf(0, frames[frames.indexOfFirst { it >= S }]), copy.keyframeTimesUs())
        assertTrue(plan.durationUs in 2 * S..2_200_000L)
        // Audio covers the output without gaps.
        val audio = copy.tracks.first { it.isAudio }.frames
        assertEquals(0L, audio.pts.first())
        assertTrue(copy.ticksToUs(audio.pts.last()) > plan.durationUs - 50_000)
        // Subtitle "One" (0.5–1.5 s) is clipped to the first piece, "Two" (2.2–3.2 s) to its last 0.2 s.
        val subtitles = copy.tracks.first { it.type == TrackType.SUBTITLE }.frames
        assertEquals(2, subtitles.count)
        assertEquals(500L, subtitles.pts[0])
        assertEquals(200L, subtitles.duration(1)) // ticks are ms
    }

    @Test
    fun `chapters move with the content and statistics tags go`() {
        val (_, bytes) = cut("h264_mkvmerge.mkv", 2 * S to 4_021_000L)
        val copy = reparse(bytes)
        val chapters =
            Element.parse(
                assertNotNull(copy.chapters).let { copy.chapters!! },
                setOf(Id.CHAPTERS, Id.EDITION_ENTRY, Id.CHAPTER_ATOM),
            )
        val atoms =
            chapters
                .single()
                .children!!
                .single { it.id == Id.EDITION_ENTRY }
                .children!!
                .filter { it.id == Id.CHAPTER_ATOM }
        // "First" (0–2 s) is gone, "Second" (2–4 s) starts at 0.
        assertEquals(1, atoms.size)
        assertEquals(0L, atoms.single().child(Id.CHAPTER_TIME_START)!!.uint)
        val tagNames = copy.tags.joinToString { String(it, Charsets.ISO_8859_1) }
        assertTrue("NUMBER_OF_FRAMES" !in tagNames)
        assertNull(copy.tracks.firstOrNull { it.type == 99 })
    }

    @Test
    fun `laced audio and WebM`() {
        for (name in listOf("vorbis_laced.mkv", "vp9_opus.webm")) {
            val (_, bytes) = cut(name, S to 2 * S)
            val copy = reparse(bytes)
            assertEquals(0L, copy.keyframeTimesUs().first())
            assertTrue(
                name,
                copy.tracks
                    .first { it.isAudio }
                    .frames.count > 10,
            )
        }
    }
}

class RunFramesTest {
    private val source =
        MkvFrames(
            pts = LongArray(10) { it * 32L },
            offsets = LongArray(10) { 1000L + it * 100 },
            sizes = IntArray(10) { 100 },
            key = java.util.BitSet().apply { set(0, 10) },
            durations = null,
        )

    @Test
    fun `runs are read through, an empty one in between too`() {
        val frames =
            RunFrames(
                listOf(
                    RunFrames.Run(0, source, from = 2, count = 3, shift = -64),
                    RunFrames.Run(1, source, from = 5, count = 0, shift = 0),
                    RunFrames.Run(1, source, from = 0, count = 2, shift = 96),
                ),
            )
        assertEquals(5, frames.count)
        assertEquals(listOf(0L, 32, 64, 96, 128), (0 until 5).map { frames[it].pts })
        assertEquals(listOf(0, 0, 0, 1, 1), (0 until 5).map { frames[it].sourceIndex })
        assertEquals(listOf(1200L, 1300, 1400, 1000, 1100), (0 until 5).map { frames[it].offset })
    }
}

class MkvStreamsTest {
    private fun export(drop: Set<Int>): MkvMovie =
        FileChannelSource.open(fixture("h264_bframes_aac_subs.mkv")).use { source ->
            val movie = MkvParser.parse(source)
            val plan = MkvRemuxer.plan(listOf(movie), listOf(source), listOf(RemuxSegment(0, 0, 4_000_000)), drop)
            val bytes = ByteArrayOutputStream()
            Channels.newChannel(bytes).use { plan.writer.write(it) }
            MkvParser.parse(ByteArraySource(bytes.toByteArray()))
        }

    @Test
    fun `audio and subtitles are listed from the header alone`() {
        val movie = FileChannelSource.open(fixture("h264_bframes_aac_subs.mkv")).use { MkvParser.parse(it, MkvParser.Frames.NONE) }
        val streams = movie.streams()
        assertEquals(listOf(de.steppicrew.kerf.mp4.StreamKind.AUDIO, de.steppicrew.kerf.mp4.StreamKind.SUBTITLE), streams.map { it.kind })
        assertEquals(listOf(1, 2), streams.map { it.track })
        assertEquals(listOf("AAC", "SRT"), streams.map { it.codec })
        assertEquals(1, streams[0].channels)
        assertEquals(0, movie.videoTrack!!.frames.count) // no cluster was read
    }

    @Test
    fun `a dropped track is left out, the others are kept`() {
        assertEquals(listOf(TrackType.VIDEO, TrackType.SUBTITLE), export(setOf(1)).tracks.map { it.type })
        assertEquals(listOf(TrackType.VIDEO, TrackType.AUDIO), export(setOf(2)).tracks.map { it.type })
        assertEquals(listOf(TrackType.VIDEO), export(setOf(0, 1, 2)).tracks.map { it.type })
    }
}
