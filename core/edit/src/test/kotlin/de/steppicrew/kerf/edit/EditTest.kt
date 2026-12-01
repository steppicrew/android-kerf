package de.steppicrew.kerf.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private const val S = 1_000_000L

/** 10 s video with a keyframe every 2 s. */
private val clip = Source("a.mp4", 10 * S, Timestamps(longArrayOf(0, 2 * S, 4 * S, 6 * S, 8 * S)))
private val other = Source("b.mp4", 5 * S, Timestamps(longArrayOf(0)))

class TimestampsTest {
    private val k = clip.keyframes

    @Test
    fun `floor and ceil`() {
        assertEquals(2 * S, k.floor(3 * S))
        assertEquals(2 * S, k.floor(2 * S))
        assertEquals(4 * S, k.ceil(3 * S))
        assertEquals(2 * S, k.ceil(2 * S))
        assertNull(k.floor(-1))
        assertNull(k.ceil(9 * S))
    }

    @Test
    fun `nearest prefers the earlier keyframe on a tie`() {
        assertEquals(2 * S, k.nearest(3 * S))
        assertEquals(4 * S, k.nearest(3 * S + 1))
        assertEquals(8 * S, k.nearest(20 * S))
    }

    @Test
    fun `step moves strictly and clamps`() {
        assertEquals(4 * S, k.step(2 * S, 1))
        assertEquals(4 * S, k.step(3 * S, 1))
        assertEquals(0L, k.step(2 * S, -1))
        assertEquals(2 * S, k.step(3 * S, -1))
        assertEquals(8 * S, k.step(7 * S, 5))
        assertEquals(0L, k.step(1, -5))
    }
}

class EditTest {
    private val edit = Edit.of(clip)

    @Test
    fun `a new edit keeps the whole source`() {
        assertEquals(listOf(Segment("a.mp4", 0, 10 * S)), edit.segments)
        assertEquals(10 * S, edit.durationUs)
    }

    @Test
    fun `trim requires a keyframe start but allows any end`() {
        val trimmed = edit.trim(0, 2 * S, 7 * S + 123)
        assertEquals(Segment("a.mp4", 2 * S, 7 * S + 123), trimmed.segments.single())
        assertThrows(IllegalArgumentException::class.java) { edit.trim(0, 3 * S, 7 * S) }
        assertThrows(IllegalArgumentException::class.java) { edit.trim(0, 0, 11 * S) }
    }

    @Test
    fun `removing a middle range splits the segment`() {
        val cut = edit.removeRange("a.mp4", 3 * S, 6 * S)
        assertEquals(listOf(Segment("a.mp4", 0, 3 * S), Segment("a.mp4", 6 * S, 10 * S)), cut.segments)
        assertEquals(7 * S, cut.durationUs)
    }

    @Test
    fun `the tail after a removed range must start at a keyframe`() {
        assertThrows(IllegalArgumentException::class.java) { edit.removeRange("a.mp4", 3 * S, 5 * S) }
    }

    @Test
    fun `removing up to the end needs no keyframe`() {
        val cut = edit.removeRange("a.mp4", 7 * S, 10 * S)
        assertEquals(listOf(Segment("a.mp4", 0, 7 * S)), cut.segments)
    }

    @Test
    fun `removing from the start leaves a keyframe-aligned segment`() {
        val cut = edit.removeRange("a.mp4", 0, 4 * S)
        assertEquals(listOf(Segment("a.mp4", 4 * S, 10 * S)), cut.segments)
    }

    @Test
    fun `the whole video cannot be removed`() {
        assertThrows(IllegalArgumentException::class.java) { edit.removeRange("a.mp4", 0, 10 * S) }
        assertThrows(IllegalArgumentException::class.java) { edit.removeSegment(0) }
    }

    @Test
    fun `append concatenates sources`() {
        val joined = edit.append(other)
        assertEquals(listOf(Segment("a.mp4", 0, 10 * S), Segment("b.mp4", 0, 5 * S)), joined.segments)
        assertEquals(15 * S, joined.durationUs)
        assertEquals(other, joined.source(joined.segments[1]))
        assertEquals(listOf(Segment("b.mp4", 0, 5 * S)), joined.removeSegment(0).segments)
    }

    @Test
    fun `locate maps output time to source time`() {
        val cut = edit.removeRange("a.mp4", 3 * S, 6 * S) // [0,3) + [6,10)
        assertEquals(Position(0, 1 * S), cut.locate(1 * S))
        assertEquals(Position(1, 6 * S), cut.locate(3 * S))
        assertEquals(Position(1, 8 * S), cut.locate(5 * S))
        assertEquals(Position(1, 10 * S), cut.locate(99 * S))
        assertEquals(3 * S, cut.outputStartUs(1))
    }

    @Test
    fun `removeRange spans several segments`() {
        val cut = edit.removeRange("a.mp4", 3 * S, 4 * S) // [0,3) + [4,10)
        val again = cut.removeRange("a.mp4", 1 * S, 6 * S) // across the gap
        assertEquals(listOf(Segment("a.mp4", 0, 1 * S), Segment("a.mp4", 6 * S, 10 * S)), again.segments)
    }

    @Test
    fun `removeRange inside a removed gap changes nothing`() {
        val cut = edit.removeRange("a.mp4", 3 * S, 6 * S)
        assertSame(cut, cut.removeRange("a.mp4", 4 * S, 5 * S))
    }

    @Test
    fun `removeRange leaves other sources alone`() {
        val joined = edit.append(other).removeRange("a.mp4", 0, 10 * S)
        assertEquals(listOf(Segment("b.mp4", 0, 5 * S)), joined.segments)
    }

    @Test
    fun `keepRange clips every segment of the source`() {
        val cut = edit.removeRange("a.mp4", 3 * S, 6 * S) // [0,3) + [6,10)
        val kept = cut.keepRange("a.mp4", 2 * S, 7 * S)
        assertEquals(listOf(Segment("a.mp4", 2 * S, 3 * S), Segment("a.mp4", 6 * S, 7 * S)), kept.segments)
    }

    @Test
    fun `keepRange needs a keyframe where it clips a start`() {
        assertThrows(IllegalArgumentException::class.java) { edit.keepRange("a.mp4", 1 * S, 5 * S) }
        // Starting inside a removed gap: the next segment keeps its own keyframe start.
        val cut = edit.removeRange("a.mp4", 3 * S, 6 * S)
        assertEquals(listOf(Segment("a.mp4", 6 * S, 9 * S)), cut.keepRange("a.mp4", 5 * S, 9 * S).segments)
    }

    @Test
    fun `keepRange of a removed part is rejected`() {
        val cut = edit.removeRange("a.mp4", 3 * S, 6 * S)
        assertThrows(IllegalArgumentException::class.java) { cut.keepRange("a.mp4", 4 * S, 5 * S) }
    }
}

class HistoryReplaceTest {
    @Test
    fun `replace changes the present without an undo step`() {
        val history = History("a").push("b").replace("c")
        assertEquals("c", history.present)
        assertEquals("a", history.undo().present)
        assertEquals("c", history.undo().redo().present)
    }
}

class HistoryTest {
    @Test
    fun `undo and redo walk the snapshots`() {
        var h = History("a").push("b").push("c")
        h = h.undo()
        assertEquals("b", h.present)
        h = h.undo()
        assertEquals("a", h.present)
        assertFalse(h.canUndo)
        h = h.redo()
        assertEquals("b", h.present)
        assertTrue(h.canRedo)
    }

    @Test
    fun `push after undo drops the redo branch`() {
        val h = History("a").push("b").undo().push("x")
        assertEquals("x", h.present)
        assertFalse(h.canRedo)
        assertEquals("a", h.undo().present)
    }

    @Test
    fun `history is bounded`() {
        var h = History(0, limit = 3)
        for (i in 1..10) h = h.push(i)
        repeat(10) { h = h.undo() }
        assertEquals(7, h.present)
    }
}

class SavedEditTest {
    @Test
    fun `restores the saved segments`() {
        val edit = Edit.of(clip, listOf(0L to 3 * S, 6 * S to 9 * S))
        assertEquals(listOf(Segment("a.mp4", 0, 3 * S), Segment("a.mp4", 6 * S, 9 * S)), edit.segments)
    }

    @Test
    fun `rejects segments that no longer fit the file`() {
        assertThrows(IllegalArgumentException::class.java) { Edit.of(clip, listOf(S to 3 * S)) }
        assertThrows(IllegalArgumentException::class.java) { Edit.of(clip, listOf(0L to 11 * S)) }
        assertThrows(IllegalArgumentException::class.java) { Edit.of(clip, emptyList()) }
    }
}
