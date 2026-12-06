package de.steppicrew.kerf.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val S = 1_000_000L

class SmartCutTest {
    /** 10 s at 4 frames a second, keyframes every 2 s. */
    private val frames = Timestamps(LongArray(40) { it * S / 4 })
    private val clip = Source("a.mp4", 10 * S, Timestamps(longArrayOf(0, 2 * S, 4 * S, 6 * S, 8 * S)), frames)
    private val smart = clip.withSmartCut(true)

    private fun CutResult.segments() = (this as CutResult.Done).edit.segments

    private fun seg(
        start: Long,
        end: Long,
    ) = Segment("a.mp4", start, end)

    @Test
    fun `smart cut keeps from the selected frame`() {
        assertEquals(listOf(seg(3 * S, 7 * S)), Edit.of(smart).keep(smart, Selection(3 * S, 7 * S)).segments())
    }

    @Test
    fun `smart cut resumes right after the removed part`() {
        assertEquals(listOf(seg(0, 3 * S), seg(7 * S, 10 * S)), Edit.of(smart).remove(smart, Selection(3 * S, 7 * S)).segments())
    }

    @Test
    fun `a start moves frame by frame`() {
        val edit =
            Edit.of(smart).keep(smart, Selection(3 * S, 7 * S)).segments().let {
                Edit.of(
                    smart,
                    it.map { s ->
                        s.startUs to s.endUs
                    },
                )
            }
        assertEquals(
            seg(3 * S + S / 4, 7 * S),
            edit
                .moveCut(smart, CutEdge(0, isStart = true), 3 * S + S / 4)
                .edit.segments
                .single(),
        )
    }

    @Test
    fun `starts are frames from the first keyframe on`() {
        assertTrue(smart.starts.isKeyframe(S / 4))
        assertFalse(clip.starts.isKeyframe(S / 4))
        assertTrue(smart.smartCut)
        assertFalse(smart.withSmartCut(false).smartCut)
    }

    @Test
    fun `switched off, starts go back to keyframes and segments that meet join`() {
        val edit = Edit.of(smart, listOf(3 * S to 5 * S, 5 * S + S / 2 to 7 * S, 9 * S to 10 * S))
        assertEquals(listOf(seg(2 * S, 7 * S), seg(8 * S, 10 * S)), edit.on(clip).segments)
    }

    @Test
    fun `a sequence switches all its parts`() {
        val sequence = Sequence(listOf(clip, Source("b.mp4", 10 * S, Timestamps(longArrayOf(0, 5 * S)), frames))).withSmartCut(true)
        assertTrue(sequence.smartCut)
        assertTrue(sequence.parts.all { it.smartCut })
        assertTrue(sequence.source.smartCut)
    }
}
