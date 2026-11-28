package de.steppicrew.kerf.mp4

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.channels.Channels
import java.util.concurrent.TimeUnit

class Mp4WriterTest {
    /** Every sample of every track, with its original timing: the output must play like the source. */
    private fun identityTracks(movie: Mp4Movie): List<OutputTrack> =
        movie.tracks.map { track ->
            val table = track.samples
            val decode = table.decodeTimes()
            val composition = table.compositionOffsetsPerSample()
            val sync = table.syncSampleSet()
            val samples = SampleList()
            for (i in 0 until track.sampleCount) {
                samples.add(0, table.layout.offsets[i], table.layout.sizes[i], decode[i], composition[i], sync[i])
            }
            val edit = track.editList.entries.firstOrNull { it.mediaTime >= 0 }
            // Without an edit list, presentation runs to the end of the last presented frame.
            val presentedEnd = (0 until track.sampleCount).maxOf { decode[it] + composition[it] } + table.lastSampleDuration()
            OutputTrack(
                boxes = track.boxes,
                timescale = track.timescale,
                samples = samples,
                lastSampleDuration = table.lastSampleDuration(),
                editMediaTime = edit?.mediaTime ?: 0,
                editDurationUs = edit?.let { ticksToUs(it.duration, movie.timescale) } ?: ticksToUs(presentedEnd, track.timescale),
            )
        }

    private fun remux(
        source: SeekableSource,
        movie: Mp4Movie,
    ): ByteArray {
        val writer = Mp4Writer(MovieTemplate(movie), identityTracks(movie), listOf(source))
        val out = ByteArrayOutputStream()
        writer.write(Channels.newChannel(out))
        assertEquals(writer.fileSize, out.size().toLong())
        return out.toByteArray()
    }

    @Test
    fun `remux copies sample bytes and keeps timing and metadata`() {
        val track =
            TestTrack(
                stts = listOf(4 to 40),
                ctts = listOf(1 to 40, 1 to 0, 1 to 80, 1 to 40),
                stss = listOf(1, 3),
                sizes = listOf(3, 4, 5, 6),
            )
        val source = fileWithData(track, extraMoov = box("udta", box("name", bytes { writeBytes("kerf") })))
        val movie = Mp4Parser.parse(ByteArraySource(source))
        val output = remux(ByteArraySource(source), movie)

        val copy = Mp4Parser.parse(ByteArraySource(output))
        val original = movie.tracks.single()
        val written = copy.tracks.single()
        assertArrayEquals(original.keyframeTimesUs(), written.keyframeTimesUs())
        assertArrayEquals(original.frameTimesUs(), written.frameTimesUs())
        assertArrayEquals(original.samples.layout.sizes, written.samples.layout.sizes)
        for (i in 0 until 4) {
            val from = original.samples.layout
            val to = written.samples.layout
            assertArrayEquals(
                source.copyOfRange(from.offsets[i].toInt(), from.offsets[i].toInt() + from.sizes[i]),
                output.copyOfRange(to.offsets[i].toInt(), to.offsets[i].toInt() + to.sizes[i]),
            )
        }
        assertArrayEquals(original.boxes.stsd, written.boxes.stsd)
        assertEquals(listOf("udta"), copy.moovExtras.map { String(it, 4, 4, Charsets.ISO_8859_1) })
    }

    @Test
    fun `real H264 and AAC file survives a remux`() {
        val file = File(requireNotNull(javaClass.classLoader.getResource("h264_bframes_aac.mp4")).toURI())
        val output = File.createTempFile("kerf-remux", ".mp4").apply { deleteOnExit() }
        FileChannelSource.open(file).use { source ->
            val movie = Mp4Parser.parse(source)
            val writer = Mp4Writer(MovieTemplate(movie), identityTracks(movie), listOf(source))
            output.outputStream().channel.use { writer.write(it) }
        }
        val copy = FileChannelSource.open(output).use { Mp4Parser.parse(it) }
        assertArrayEquals(longArrayOf(0, 1_000_000, 2_000_000, 3_000_000), copy.videoTrack!!.keyframeTimesUs())

        // FFmpeg must decode it without a single error, with all 100 video frames.
        assumeTrue("ffmpeg not installed", File("/usr/bin/ffmpeg").exists())
        assertEquals("", run("ffmpeg", "-v", "error", "-i", output.path, "-f", "null", "-"))
        val frames =
            run(
                "ffprobe",
                "-v",
                "error",
                "-count_frames",
                "-select_streams",
                "v:0",
                "-show_entries",
                "stream=nb_read_frames",
                "-of",
                "csv=p=0",
                output.path,
            )
        assertEquals("100", frames.trim())
    }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        process.waitFor(1, TimeUnit.MINUTES)
        return text
    }
}

/** A complete file: ftyp, moov (with [extraMoov] appended) and an mdat whose bytes are 1, 2, 3, … */
internal fun fileWithData(
    track: TestTrack,
    extraMoov: ByteArray = ByteArray(0),
): ByteArray {
    val sizes = track.sizes ?: List(track.sampleCount) { 100 }

    fun build(dataStart: Long): ByteArray {
        val moov = moov(track.copy(chunkOffsets = listOf(dataStart)))
        return box("moov", moov.copyOfRange(8, moov.size) + extraMoov)
    }
    val moovSize = build(0).size
    val dataStart = ftyp.size + moovSize + 8L
    val payload = ByteArray(sizes.sum()) { (it + 1).toByte() }
    return ftyp + build(dataStart) + box("mdat", payload)
}
