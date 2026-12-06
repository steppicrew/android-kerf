package de.steppicrew.kerf.edit

/**
 * Videos appended one after another, edited as one: [source] is a single virtual video whose
 * timeline runs through all [parts], so marks, cuts, keyframe snapping and undo work on it as on
 * any video. Only playback, thumbnails and export need the real files; [real] and [toPart] map
 * back to them.
 *
 * Each appended part joins at its first keyframe: frames before it cannot be decoded on their
 * own, so they are not on the timeline, and every boundary between parts is a valid segment
 * start. A sequence of one video is that video, unchanged ([source] is the part itself).
 */
class Sequence(
    val parts: List<Source>,
) {
    init {
        require(parts.isNotEmpty()) { "A sequence needs a video" }
    }

    /** Where each part's timeline begins in its own source time: 0 for the first, else its first keyframe. */
    private val shifts = LongArray(parts.size) { if (it == 0) 0 else parts[it].keyframes.first }

    /** Where each part begins on the combined timeline. */
    private val offsets =
        LongArray(parts.size).also { offsets ->
            for (k in 1 until parts.size) offsets[k] = offsets[k - 1] + length(k - 1)
        }

    val source: Source =
        if (parts.size == 1) {
            parts.single()
        } else {
            Source(
                uri = "$URI_PREFIX${parts.size}:${parts.first().uri}",
                durationUs = offsets.last() + length(parts.lastIndex),
                keyframes = combined { it.keyframes },
                frames = combined { it.frames },
                smartCut = parts.first().smartCut,
            )
        }

    /** Combined times where one part ends and the next begins. */
    val boundariesUs: List<Long> get() = offsets.drop(1)

    /** The part showing combined time [us], and the time in that part's source. */
    fun toPart(us: Long): Pair<Int, Long> {
        val k = partAt(us)
        return k to us - offsets[k] + shifts[k]
    }

    /** Combined time [us] as a part index and the time since the part began on the combined timeline. */
    fun toItem(us: Long): Pair<Int, Long> {
        val k = partAt(us)
        return k to us - offsets[k]
    }

    /** The inverse of [toItem]. */
    fun fromItem(
        index: Int,
        itemUs: Long,
    ): Long = offsets[index.coerceIn(0, parts.lastIndex)] + itemUs

    /** Where part [index] starts playing in its own source: 0 for the first, else its first keyframe. */
    fun startOf(index: Int): Long = shifts[index]

    /** The edit as the real files: segments of [source] split where they cross from one part to the next. */
    fun real(edit: Edit): Edit {
        if (parts.size == 1) return edit
        val segments =
            edit.segments.flatMap { segment ->
                parts.indices.mapNotNull { k ->
                    val start = maxOf(segment.startUs, offsets[k])
                    val end = minOf(segment.endUs, offsets[k] + length(k))
                    if (start < end) Segment(parts[k].uri, start - offsets[k] + shifts[k], end - offsets[k] + shifts[k]) else null
                }
            }
        return Edit.of(parts, segments)
    }

    /** This sequence with [next] appended. */
    fun append(next: Source): Sequence = Sequence(parts + next.withSmartCut(parts.first().smartCut))

    /** Whether segments may start at any frame (smart cut) or at keyframes only. */
    val smartCut: Boolean get() = parts.first().smartCut

    /** This sequence with smart cut switched [on] or off in every part. */
    fun withSmartCut(on: Boolean): Sequence = if (on == smartCut) this else Sequence(parts.map { it.withSmartCut(on) })

    /**
     * [edit] of this sequence on [longer], which begins with the same parts: the times stay. Throws
     * [IllegalArgumentException] if [longer] does not continue this sequence.
     */
    fun moveTo(
        edit: Edit,
        longer: Sequence,
    ): Edit {
        require(longer.parts.take(parts.size).map { it.uri } == parts.map { it.uri }) { "Not a continuation of this sequence" }
        return Edit.of(longer.source, edit.segments.map { it.startUs to it.endUs })
    }

    private fun length(k: Int): Long = parts[k].durationUs - shifts[k]

    private fun partAt(us: Long): Int = (offsets.indexOfLast { it <= us }).coerceAtLeast(0)

    private fun combined(times: (Source) -> Timestamps): Timestamps =
        Timestamps(
            parts.indices
                .flatMap { k -> times(parts[k]).toLongArray().filter { it >= shifts[k] }.map { it - shifts[k] + offsets[k] } }
                .toLongArray(),
        )

    private companion object {
        const val URI_PREFIX = "kerf-sequence:"
    }
}
