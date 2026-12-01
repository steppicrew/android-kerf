package de.steppicrew.kerf.edit

import org.junit.Assert.assertEquals
import org.junit.Test

private const val S = 1_000_000L

class CutEdgesTest {
    /** 10 s at 1 fps (frames each second), keyframes every 2 s. */
    private val clip =
        Source(
            "a.mp4",
            10 * S,
            Timestamps(longArrayOf(0, 2 * S, 4 * S, 6 * S, 8 * S)),
            Timestamps(LongArray(10) { it * S }),
        )

    /** Kept: [0, 3) and [6, 10); removed: [3, 6). */
    private val edit = Edit.of(clip).removeRange("a.mp4", 3 * S, 6 * S)

    private fun seg(
        start: Long,
        end: Long,
    ) = Segment("a.mp4", start, end)

    private val endOfFirst = CutEdge(0, isStart = false)
    private val startOfSecond = CutEdge(1, isStart = true)

    @Test
    fun `only edges next to removed parts are cuts`() {
        assertEquals(listOf(endOfFirst to 3 * S, startOfSecond to 6 * S), edit.cutEdges(clip))
    }

    @Test
    fun `an end keeps the frame under the finger as its last`() {
        val move = edit.moveCut(clip, endOfFirst, 4 * S + 500_000)
        assertEquals(listOf(seg(0, 5 * S), seg(6 * S, 10 * S)), move.edit.segments)
        assertEquals(4 * S, move.shownUs)
    }

    @Test
    fun `a start moves back to a keyframe, keeping more`() {
        val move = edit.moveCut(clip, startOfSecond, 7 * S)
        assertEquals(listOf(seg(0, 3 * S), seg(6 * S, 10 * S)), move.edit.segments)
        assertEquals(listOf(seg(0, 3 * S), seg(8 * S, 10 * S)), edit.moveCut(clip, startOfSecond, 8 * S + 1).edit.segments)
    }

    @Test
    fun `moving onto the neighbour closes the gap`() {
        assertEquals(listOf(seg(0, 10 * S)), edit.moveCut(clip, startOfSecond, 2 * S).edit.segments)
        assertEquals(listOf(seg(0, 10 * S)), edit.moveCut(clip, endOfFirst, 6 * S).edit.segments)
    }

    @Test
    fun `a segment keeps at least one frame or keyframe interval`() {
        assertEquals(listOf(seg(0, 1 * S), seg(6 * S, 10 * S)), edit.moveCut(clip, endOfFirst, 0).edit.segments)
        assertEquals(listOf(seg(0, 3 * S), seg(8 * S, 10 * S)), edit.moveCut(clip, startOfSecond, 10 * S).edit.segments)
    }

    @Test
    fun `the file's own start and end are not cuts until trimmed`() {
        val trimmed = Edit.of(clip).keepRange("a.mp4", 2 * S, 7 * S)
        assertEquals(listOf(CutEdge(0, true) to 2 * S, CutEdge(0, false) to 7 * S), trimmed.cutEdges(clip))
        assertEquals(listOf(seg(0, 7 * S)), trimmed.moveCut(clip, CutEdge(0, true), 1 * S).edit.segments)
    }

    @Test
    fun `removing a cut brings the removed part back`() {
        assertEquals(listOf(seg(0, 10 * S)), edit.removeCut(clip, endOfFirst).segments)
        assertEquals(listOf(seg(0, 10 * S)), edit.removeCut(clip, startOfSecond).segments)
    }

    @Test
    fun `removing a trimmed start or end restores the file's own`() {
        val trimmed = Edit.of(clip).keepRange("a.mp4", 2 * S, 7 * S)
        assertEquals(listOf(seg(0, 7 * S)), trimmed.removeCut(clip, CutEdge(0, isStart = true)).segments)
        assertEquals(listOf(seg(2 * S, 10 * S)), trimmed.removeCut(clip, CutEdge(0, isStart = false)).segments)
    }
}
