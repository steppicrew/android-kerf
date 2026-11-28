package de.steppicrew.kerf.mp4

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SampleLayoutTest {
    private fun layout(track: TestTrack) =
        Mp4Parser
            .parse(ByteArraySource(ftyp + moov(track)))
            .tracks
            .single()
            .samples.layout

    @Test
    fun `stsc runs spread samples over chunks`() {
        // 5 samples: chunks 1-2 hold 2 samples each, chunk 3 holds 1.
        val track =
            TestTrack(
                stts = listOf(5 to 40),
                sizes = listOf(10, 20, 30, 40, 50),
                stsc = listOf(1 to 2, 3 to 1),
                chunkOffsets = listOf(100L, 500L, 900L),
            )
        val layout = layout(track)
        assertArrayEquals(intArrayOf(10, 20, 30, 40, 50), layout.sizes)
        assertArrayEquals(longArrayOf(100, 110, 500, 530, 900), layout.offsets)
    }

    @Test
    fun `co64 offsets beyond 4 GB`() {
        val big = 5L * 1024 * 1024 * 1024
        val track = TestTrack(stts = listOf(2 to 40), sizes = listOf(7, 9), chunkOffsets = listOf(big), co64 = true)
        assertArrayEquals(longArrayOf(big, big + 7), layout(track).offsets)
    }

    @Test
    fun `boxes for the remux are kept whole`() {
        val movie = Mp4Parser.parse(ByteArraySource(ftyp + moov(TestTrack(stts = listOf(2 to 40)))))
        val boxes = movie.tracks.single().boxes
        assertArrayEquals(testStsd, boxes.stsd)
        assertEquals("tkhd", String(boxes.tkhd, 4, 4, Charsets.ISO_8859_1))
        assertEquals("vmhd", String(boxes.mediaHeader, 4, 4, Charsets.ISO_8859_1))
        assertArrayEquals(ftyp, movie.ftyp)
    }

    @Test
    fun `metadata boxes are kept for the remux`() {
        val udta = box("udta", box("\u00A9xyz", bytes { writeBytes("+52.5+013.4/") }))
        val xmp = box("uuid", ByteArray(16))
        val movieBytes = ftyp + moov(TestTrack(stts = listOf(1 to 40))).let { insertIntoMoov(it, udta) } + xmp
        val movie = Mp4Parser.parse(ByteArraySource(movieBytes))
        assertEquals(listOf("udta"), movie.moovExtras.map { String(it, 4, 4, Charsets.ISO_8859_1) })
        assertEquals(listOf("uuid"), movie.fileExtras.map { String(it, 4, 4, Charsets.ISO_8859_1) })
    }

    /** Appends [child] to a `moov` box, fixing its size. */
    private fun insertIntoMoov(
        moov: ByteArray,
        child: ByteArray,
    ): ByteArray = box("moov", moov.copyOfRange(8, moov.size) + child)

    @Test
    fun `stsc describing fewer samples than stsz is rejected`() {
        val track = TestTrack(stts = listOf(3 to 40), stsc = listOf(1 to 2), chunkOffsets = listOf(0L))
        assertThrows(Mp4FormatException::class.java) { layout(track) }
    }
}
