package de.steppicrew.kerf.mp4

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class KeyframeIndexTest {
    private fun keyframes(
        track: TestTrack,
        movieTimescale: Int = 1000,
    ): LongArray {
        val movie = Mp4Parser.parse(ByteArraySource(ftyp + moov(track, movieTimescale = movieTimescale)))
        return movie.videoTrack!!.keyframeTimesUs()
    }

    @Test
    fun `sync samples from stss`() {
        val track = TestTrack(stts = listOf(10 to 40), stss = listOf(1, 6))
        assertArrayEquals(longArrayOf(0, 200_000), keyframes(track))
    }

    @Test
    fun `without stss every sample is a sync sample`() {
        val track = TestTrack(stts = listOf(3 to 40))
        assertArrayEquals(longArrayOf(0, 40_000, 80_000), keyframes(track))
    }

    @Test
    fun `variable frame rate uses all stts runs`() {
        // 2 samples of 40 ms, then 2 of 20 ms; keyframes at samples 1 and 4.
        val track = TestTrack(stts = listOf(2 to 40, 2 to 20), stss = listOf(1, 4))
        assertArrayEquals(longArrayOf(0, 100_000), keyframes(track))
    }

    @Test
    fun `B-frames - composition offsets and an edit list hiding the initial delay`() {
        // Typical x264 output: timescale 12800, 512 ticks per frame, ctts delays I/P by 2 frames,
        // and an edit list whose media time removes that delay again.
        val track =
            TestTrack(
                timescale = 12_800,
                stts = listOf(8 to 512),
                ctts = listOf(1 to 1024, 1 to 2560, 1 to 1024, 1 to 0, 1 to 512, 1 to 1024, 1 to 2560, 1 to 1024),
                stss = listOf(1, 6),
                elst = listOf(320L to 1024L),
            )
        // Sample 1: pts 0 + 1024 → 0 after the edit; sample 6: dts 2560 + 1024 = 3584 → 2560 ticks = 200 ms.
        assertArrayEquals(longArrayOf(0, 200_000), keyframes(track))
    }

    @Test
    fun `leading empty edit delays presentation`() {
        val track = TestTrack(stts = listOf(10 to 40), stss = listOf(1, 6), elst = listOf(500L to -1L, 400L to 0L))
        assertArrayEquals(longArrayOf(500_000, 700_000), keyframes(track))
    }

    @Test
    fun `edit starting between keyframes is a valid cut start`() {
        // Source was cut losslessly before: media starts at 120 ms, previous keyframe at 0.
        val track = TestTrack(stts = listOf(20 to 40), stss = listOf(1, 11), elst = listOf(680L to 120L))
        assertArrayEquals(longArrayOf(0, 280_000), keyframes(track))
    }

    @Test
    fun `keyframes outside the edit are dropped`() {
        val track = TestTrack(stts = listOf(20 to 40), stss = listOf(1, 6, 16), elst = listOf(400L to 200L))
        // Media [200 ms, 600 ms): keyframe at 200 ms only; 0 ms is before, 600 ms is after.
        assertArrayEquals(longArrayOf(0), keyframes(track))
    }

    @Test
    fun `edit durations use the movie timescale`() {
        val track = TestTrack(timescale = 90_000, stts = listOf(10 to 3600), stss = listOf(1, 6), elst = listOf(400L to 0L))
        assertArrayEquals(longArrayOf(0, 200_000), keyframes(track, movieTimescale = 1000))
    }

    @Test
    fun `largesize boxes and moov after mdat`() {
        val mdat = largeBox("mdat", ByteArray(64))
        val movie = Mp4Parser.parse(ByteArraySource(ftyp + mdat + moov(TestTrack(stts = listOf(2 to 40)))))
        assertArrayEquals(longArrayOf(0, 40_000), movie.videoTrack!!.keyframeTimesUs())
    }

    @Test
    fun `tracks are identified by handler`() {
        val audio = TestTrack(handler = "soun", trackId = 2, timescale = 48_000, stts = listOf(10 to 1024))
        val video = TestTrack(stts = listOf(5 to 40))
        val movie = Mp4Parser.parse(ByteArraySource(ftyp + moov(audio, video)))
        assertEquals(listOf("soun", "vide"), movie.tracks.map { it.handler })
        assertEquals(1, movie.videoTrack!!.trackId)
        assertEquals(10, movie.tracks[0].sampleCount)
    }

    @Test
    fun `fragmented MP4 is rejected`() {
        val bytes = ftyp + moov(TestTrack(stts = listOf(1 to 40))) + box("moof", ByteArray(0))
        assertThrows(Mp4FormatException::class.java) { Mp4Parser.parse(ByteArraySource(bytes)) }
    }

    @Test
    fun `missing moov is rejected`() {
        assertThrows(Mp4FormatException::class.java) { Mp4Parser.parse(ByteArraySource(ftyp)) }
    }

    @Test
    fun `box overrunning its parent is rejected`() {
        val truncated = (ftyp + moov(TestTrack(stts = listOf(1 to 40)))).dropLast(4).toByteArray()
        assertThrows(Mp4FormatException::class.java) { Mp4Parser.parse(ByteArraySource(truncated)) }
    }

    @Test
    fun `ticksToUs is exact for large values`() {
        assertEquals(1_000_000L, ticksToUs(90_000, 90_000))
        assertEquals(33_366L, ticksToUs(1001, 30_000))
        // 30 days at 90 kHz: naive ticks * 1e6 would overflow.
        val ticks = 30L * 24 * 3600 * 90_000 * 1_000
        assertEquals(30L * 24 * 3600 * 1_000_000 * 1_000, ticksToUs(ticks, 90_000))
    }
}

class FrameTimesTest {
    private fun frames(track: TestTrack): LongArray = Mp4Parser.parse(ByteArraySource(ftyp + moov(track))).videoTrack!!.frameTimesUs()

    @Test
    fun `every sample is a frame, in presentation order`() {
        val track = TestTrack(stts = listOf(4 to 40), ctts = listOf(1 to 80, 1 to 0, 1 to 40, 1 to 80), stss = listOf(1))
        // pts: 80, 40, 120, 200 → sorted.
        assertArrayEquals(longArrayOf(40_000, 80_000, 120_000, 200_000), frames(track))
    }

    @Test
    fun `frames hidden by the edit list are dropped, the edit start is a frame`() {
        val track = TestTrack(stts = listOf(10 to 40), stss = listOf(1), elst = listOf(200L to 100L))
        // Media [100, 300): frame 80 is shown from the edit start, then 120..280.
        assertArrayEquals(longArrayOf(0, 20_000, 60_000, 100_000, 140_000, 180_000), frames(track))
    }
}
