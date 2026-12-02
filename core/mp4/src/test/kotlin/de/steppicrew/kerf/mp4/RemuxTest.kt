package de.steppicrew.kerf.mp4

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.channels.Channels
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class RemuxTest {
    private fun export(
        bytes: ByteArray,
        vararg segments: Pair<Long, Long>,
    ): Pair<Mp4Movie, Long> {
        val source = ByteArraySource(bytes)
        val movie = Mp4Parser.parse(source)
        val plan = Remuxer.plan(listOf(movie), listOf(source), segments.map { RemuxSegment(0, it.first, it.second) })
        val out = ByteArrayOutputStream()
        plan.writer.write(Channels.newChannel(out))
        return Mp4Parser.parse(ByteArraySource(out.toByteArray())) to plan.durationUs
    }

    // 25 fps without B-frames, keyframes every 5 frames (0, 200, 400, 600, 800 ms).
    private val video = TestTrack(stts = listOf(25 to 40), stss = listOf(1, 6, 11, 16, 21), elst = listOf(1000L to 0L))

    @Test
    fun `single segment without B-frames is exact at both ends`() {
        val (out, durationUs) = export(fileWithData(video), 200_000L to 530_000L)
        assertEquals(330_000L, durationUs)
        val track = out.videoTrack!!
        // Frames 200..520 ms: 9 frames; the one at 520 is shown until the cut at 530.
        assertEquals(9, track.sampleCount)
        assertArrayEquals(longArrayOf(0, 200_000), track.keyframeTimesUs())
        assertArrayEquals(LongArray(9) { it * 40_000L }, track.frameTimesUs())
    }

    @Test
    fun `a segment starts at a keyframe whose time is not a whole microsecond`() {
        // 29.97 fps (1001 / 30000 s), keyframes every 10 frames: frame 10 is at 333 666.67 µs, which
        // the index reports rounded down. Rounding down again found no keyframe at or before it.
        val ntsc = TestTrack(timescale = 30_000, stts = listOf(30 to 1001), stss = listOf(1, 11, 21), elst = listOf(1001L to 0L))
        val keyframeUs = Mp4Parser.parse(ByteArraySource(fileWithData(ntsc))).videoTrack!!.keyframeTimesUs()[1]
        assertEquals(333_666L, keyframeUs)
        val (out, _) = export(fileWithData(ntsc), keyframeUs to 900_000L)
        assertEquals(17, out.videoTrack!!.sampleCount)
    }

    @Test
    fun `segments are joined back to back`() {
        val (out, durationUs) = export(fileWithData(video), 0L to 120_000L, 400_000L to 600_000L)
        // Inner end at 120 ms is a frame boundary without B-frames: exact.
        assertEquals(320_000L, durationUs)
        val track = out.videoTrack!!
        assertArrayEquals(longArrayOf(0, 120_000), track.keyframeTimesUs())
        assertEquals(3 + 5, track.sampleCount)
    }

    @Test
    fun `inner segment end moves to a clean point with B-frames`() {
        // Decode order I P B B P B B …: sample 0 shown at 40 ticks, then each P before its two B-frames.
        // The edit list starts presentation at 40, so keyframes are at 0 and 360 ms.
        val bframes =
            TestTrack(
                stts = listOf(16 to 40),
                ctts = listOf(1 to 40) + List(5) { listOf(1 to 120, 1 to 0, 1 to 0) }.flatten(),
                stss = listOf(1, 8),
                elst = listOf(600L to 40L),
            )
        val (out, durationUs) = export(fileWithData(bframes), 0L to 60_000L, 360_000L to 480_000L)
        // Cutting at 60 ms needs the frame shown at 120 ms to decode the one at 40; hiding it mid-file is
        // impossible, so the first part runs to 160 ms (the next clean point). The last part ends exactly.
        assertEquals(160_000L + 120_000L, durationUs)
        val frames = out.videoTrack!!.frameTimesUs()
        assertEquals(frames.size, frames.distinct().size)
        assertArrayEquals(longArrayOf(0, 160_000), out.videoTrack!!.keyframeTimesUs())
    }

    @Test
    fun `audio follows the video within half an audio frame`() {
        val audio = TestTrack(handler = "soun", trackId = 2, timescale = 48_000, stts = listOf(47 to 1024))
        val (out, durationUs) = export(fileWithData2(video, audio), 0L to 120_000L, 400_000L to 600_000L)
        val track = out.tracks.single { it.isAudio }
        val audioUs = ticksToUs(track.samples.decodeTimes().last() + 1024, 48_000)
        assertTrue("audio $audioUs vs video $durationUs", abs(audioUs - durationUs) <= 11_000)
    }

    @Test
    fun `videos with different rotations are not joined`() {
        val landscape = fileWithData(video.copy(matrix = listOf(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000)))
        val portrait = fileWithData(video.copy(matrix = listOf(0, 0x10000, 0, -0x10000, 0, 0, 0, 0, 0x40000000)))
        val sources = listOf(ByteArraySource(landscape), ByteArraySource(portrait))
        val segments = listOf(RemuxSegment(0, 0, 1_000_000), RemuxSegment(1, 0, 1_000_000))
        assertThrows(DifferentRotationsException::class.java) {
            Remuxer.plan(sources.map { Mp4Parser.parse(it) }, sources, segments)
        }
        val same = listOf(ByteArraySource(landscape), ByteArraySource(landscape))
        Remuxer.plan(same.map { Mp4Parser.parse(it) }, same, segments)
    }

    @Test
    fun `sources with complex edit lists are rejected`() {
        val twoEdits = video.copy(elst = listOf(400L to 0L, 400L to 600L))
        assertThrows(Mp4FormatException::class.java) { export(fileWithData(twoEdits), 0L to 100_000L) }
    }

    @Test
    fun `real H264 file with B-frames and AAC cuts cleanly`() {
        val file = File(requireNotNull(javaClass.classLoader.getResource("h264_bframes_aac.mp4")).toURI())
        val output = File.createTempFile("kerf-cut", ".mp4").apply { deleteOnExit() }
        FileChannelSource.open(file).use { source ->
            val movie = Mp4Parser.parse(source)
            val segments = listOf(RemuxSegment(0, 1_000_000, 1_500_000), RemuxSegment(0, 3_000_000, 3_520_000))
            val plan = Remuxer.plan(listOf(movie), listOf(source), segments)
            output.outputStream().channel.use { plan.writer.write(it) }
        }
        assumeTrue("ffmpeg not installed", File("/usr/bin/ffmpeg").exists())
        assertEquals("", run("ffmpeg", "-v", "error", "-i", output.path, "-f", "null", "-"))
        val streams = run("ffprobe", "-v", "error", "-show_entries", "stream=codec_type,duration", "-of", "csv=p=0", output.path)
        val durations = streams.lines().filter { it.isNotBlank() }.associate { it.split(",").let { (type, d) -> type to d.toDouble() } }
        // 0.5 s + 0.52 s, the first part possibly a few frames longer for a clean end.
        assertTrue("video ${durations["video"]}", durations.getValue("video") in 1.0..1.2)
        assertTrue("audio ${durations["audio"]}", abs(durations.getValue("audio") - durations.getValue("video")) < 0.03)
    }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        process.waitFor(1, TimeUnit.MINUTES)
        return text
    }
}

/** Like [fileWithData] with two tracks; both chunks point into one mdat. */
internal fun fileWithData2(
    first: TestTrack,
    second: TestTrack,
): ByteArray {
    val firstBytes = (first.sizes ?: List(first.sampleCount) { 100 }).sum()
    val secondBytes = (second.sizes ?: List(second.sampleCount) { 100 }).sum()

    fun build(dataStart: Long) =
        moov(first.copy(chunkOffsets = listOf(dataStart)), second.copy(chunkOffsets = listOf(dataStart + firstBytes)))
    val dataStart = ftyp.size + build(0).size + 8L
    return ftyp + build(dataStart) + box("mdat", ByteArray(firstBytes + secondBytes) { it.toByte() })
}
