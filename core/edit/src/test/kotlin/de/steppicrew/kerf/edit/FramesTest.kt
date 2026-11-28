package de.steppicrew.kerf.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FramesTest {
    // 30 fps-ish: frames at 0, 33 366, 66 733, 100 100 µs; video ends at 133 466 µs.
    private val frames = longArrayOf(0, 33_366, 66_733, 100_100)
    private val source = Source("a.mp4", 133_466, Timestamps(longArrayOf(0)), Timestamps(frames))

    private fun Selection?.range() = this?.let { it.startUs to it.endUs }

    @Test
    fun `frameAt accounts for the player's ms positions`() {
        assertEquals(33_366L, source.frameAt(33_000)) // after an exact seek to that frame
        assertEquals(33_366L, source.frameAt(50_000)) // while it is shown during playback
        assertEquals(0L, source.frameAt(0))
    }

    @Test
    fun `no marks, no selection`() {
        assertNull(source.selection(null, null))
    }

    @Test
    fun `missing marks mean the start and end of the file`() {
        assertEquals(33_366L to 133_466L, source.selection(33_366, null).range())
        assertEquals(0L to 100_100L, source.selection(null, 66_733).range())
    }

    @Test
    fun `the Out frame is included`() {
        assertEquals(33_366L to 100_100L, source.selection(33_366, 66_733).range())
        assertEquals(33_366L to 133_466L, source.selection(33_366, 100_100).range()) // last frame: to the end
    }

    @Test
    fun `marks in either order`() {
        assertEquals(33_366L to 100_100L, source.selection(66_733, 33_366).range())
    }

    @Test
    fun `In and Out on the same frame select that frame`() {
        assertEquals(33_366L to 66_733L, source.selection(33_366, 33_366).range())
    }
}
