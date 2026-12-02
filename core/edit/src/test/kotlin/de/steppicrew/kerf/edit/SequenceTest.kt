package de.steppicrew.kerf.edit

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

private const val S = 1_000_000L

class SequenceTest {
    /** 10 s, keyframes every 2 s from 0. */
    private val first = Source("a.mp4", 10 * S, Timestamps(longArrayOf(0, 2 * S, 4 * S, 6 * S, 8 * S)))

    /** 5 s whose first keyframe is at 0.5 s (an edit list), the next at 2.5 s. */
    private val second = Source("b.mp4", 5 * S, Timestamps(longArrayOf(S / 2, 5 * S / 2)))

    private val both = Sequence(listOf(first, second))

    @Test
    fun `a single video is itself`() {
        val single = Sequence(listOf(first))
        assertSame(first, single.source)
        val edit = Edit.of(first).remove(first, Selection(2 * S, 4 * S)).let { (it as CutResult.Done).edit }
        assertSame(edit, single.real(edit))
        assertEquals(emptyList<Long>(), single.boundariesUs)
    }

    @Test
    fun `an appended video joins at its first keyframe`() {
        // 10 s of the first, then the second from 0.5 s: 4.5 s more.
        assertEquals(14_500_000L, both.source.durationUs)
        assertEquals(listOf(10 * S), both.boundariesUs)
        assertArrayEquals(longArrayOf(0, 2 * S, 4 * S, 6 * S, 8 * S, 10 * S, 12 * S), both.source.keyframes.toLongArray())
        assertEquals(1 to S / 2, both.toPart(10 * S))
        assertEquals(1 to 3 * S, both.toPart(25 * S / 2))
        assertEquals(0 to 9 * S, both.toPart(9 * S))
    }

    @Test
    fun `player items count from where each part begins`() {
        assertEquals(1 to 2 * S, both.toItem(12 * S))
        assertEquals(12 * S, both.fromItem(1, 2 * S))
        assertEquals(S / 2, both.startOf(1))
    }

    @Test
    fun `a segment across the boundary becomes one per file`() {
        val edit = Edit.of(both.source, listOf(8 * S to 12 * S))
        val real = both.real(edit)
        assertEquals(
            listOf(Segment("a.mp4", 8 * S, 10 * S), Segment("b.mp4", S / 2, 5 * S / 2)),
            real.segments,
        )
        assertEquals(edit.durationUs, real.durationUs)
    }

    @Test
    fun `the whole sequence is both files entire`() {
        val real = both.real(Edit.of(both.source))
        assertEquals(listOf(Segment("a.mp4", 0, 10 * S), Segment("b.mp4", S / 2, 5 * S)), real.segments)
    }

    @Test
    fun `an edit moves to a longer sequence unchanged`() {
        val single = Sequence(listOf(first))
        val edit = Edit.of(first, listOf(2 * S to 6 * S))
        val moved = single.moveTo(edit, single.append(second))
        assertEquals(listOf(2 * S to 6 * S), moved.segments.map { it.startUs to it.endUs })
        assertThrows(IllegalArgumentException::class.java) { both.moveTo(edit, single) }
    }
}
