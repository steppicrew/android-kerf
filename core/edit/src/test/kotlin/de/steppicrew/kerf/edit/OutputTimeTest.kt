package de.steppicrew.kerf.edit

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

private const val S = 1_000_000L

class OutputTimeTest {
    private val clip = Source("a.mp4", 10 * S, Timestamps(longArrayOf(0, 2 * S, 4 * S, 6 * S, 8 * S)))

    // [0,3) + [6,8): output 0..3 s is source 0..3 s, output 3..5 s is source 6..8 s.
    private val edit = Edit.of(clip).removeRange("a.mp4", 3 * S, 6 * S).removeRange("a.mp4", 8 * S, 10 * S)

    @Test
    fun `source positions map into the output`() {
        assertEquals(1 * S, edit.outputUsOf("a.mp4", 1 * S))
        assertEquals(4 * S, edit.outputUsOf("a.mp4", 7 * S))
    }

    @Test
    fun `positions in a removed part map to the next kept frame`() {
        assertEquals(3 * S, edit.outputUsOf("a.mp4", 4 * S))
        assertEquals(5 * S, edit.outputUsOf("a.mp4", 9 * S))
    }

    @Test
    fun `output and source mapping round-trip for kept frames`() {
        for (us in listOf(0L, 2 * S + 5, 6 * S, 7 * S + 999)) {
            val out = edit.outputUsOf("a.mp4", us)
            assertEquals(us, edit.locate(out).sourceUs)
        }
    }

    @Test
    fun `cut points lie between segments`() {
        assertArrayEquals(longArrayOf(3 * S), edit.cutPointsUs())
        assertArrayEquals(longArrayOf(), Edit.of(clip).cutPointsUs())
    }
}
