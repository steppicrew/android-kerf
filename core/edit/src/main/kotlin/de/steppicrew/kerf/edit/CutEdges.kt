package de.steppicrew.kerf.edit

/** The start or end of kept segment [segmentIndex], where it borders a removed part. */
data class CutEdge(
    val segmentIndex: Int,
    val isStart: Boolean,
)

/** An edit with one cut moved, and the frame to show for it. */
data class CutMove(
    val edit: Edit,
    val shownUs: Long,
)

/** The cuts in [source]: segment starts after its first keyframe, ends before its end; with their times. */
fun Edit.cutEdges(source: Source): List<Pair<CutEdge, Long>> =
    segments.flatMapIndexed { index, segment ->
        if (segment.sourceUri != source.uri) return@flatMapIndexed emptyList()
        listOfNotNull(
            (CutEdge(index, isStart = true) to segment.startUs).takeIf { segment.startUs > source.keyframes.first },
            (CutEdge(index, isStart = false) to segment.endUs).takeIf { segment.endUs < source.durationUs },
        )
    }

/**
 * Moves [edge] to the frame at [toUs], the way Keep and Remove would cut there: a start moves back
 * to the keyframe at or before it, an end keeps the frame at [toUs] as its last. A segment never
 * shrinks below one frame or keyframe interval; moved onto its neighbour, the gap closes and the
 * two segments become one.
 */
fun Edit.moveCut(
    source: Source,
    edge: CutEdge,
    toUs: Long,
): CutMove {
    val segment = segments[edge.segmentIndex]
    return if (edge.isStart) moveStart(source, edge.segmentIndex, segment, toUs) else moveEnd(source, edge.segmentIndex, segment, toUs)
}

private fun Edit.moveStart(
    source: Source,
    index: Int,
    segment: Segment,
    toUs: Long,
): CutMove {
    val start = source.keyframes.floor(minOf(toUs, segment.endUs - 1)) ?: source.keyframes.first
    val previous = neighbour(index, -1)?.takeIf { start <= it.endUs }
    return if (previous != null) {
        CutMove(trim(index - 1, previous.startUs, segment.endUs).removeSegment(index), previous.endUs)
    } else {
        CutMove(trim(index, start, segment.endUs), start)
    }
}

private fun Edit.moveEnd(
    source: Source,
    index: Int,
    segment: Segment,
    toUs: Long,
): CutMove {
    val last = source.frames.floor(maxOf(toUs, segment.startUs)) ?: segment.startUs
    val end = source.frames.ceil(last + 1) ?: source.durationUs
    val next = neighbour(index, 1)?.takeIf { end >= it.startUs }
    return if (next != null) {
        CutMove(trim(index, segment.startUs, next.endUs).removeSegment(index + 1), next.startUs)
    } else {
        CutMove(trim(index, segment.startUs, end), last)
    }
}

/**
 * Takes [edge] out: the removed part on that side comes back. Between two segments they become one;
 * a trimmed start or end goes back to the start or end of [source].
 */
fun Edit.removeCut(
    source: Source,
    edge: CutEdge,
): Edit {
    val index = edge.segmentIndex
    val segment = segments[index]
    return if (edge.isStart) {
        val previous = neighbour(index, -1)
        if (previous != null) {
            trim(index - 1, previous.startUs, segment.endUs).removeSegment(index)
        } else {
            trim(index, source.keyframes.first, segment.endUs)
        }
    } else {
        val next = neighbour(index, 1)
        if (next != null) {
            trim(index, segment.startUs, next.endUs).removeSegment(index + 1)
        } else {
            trim(index, segment.startUs, source.durationUs)
        }
    }
}

/** The segment [direction] steps from [index] if it continues the same source in time order. */
private fun Edit.neighbour(
    index: Int,
    direction: Int,
): Segment? {
    val segment = segments[index]
    val other = segments.getOrNull(index + direction) ?: return null
    val inOrder = if (direction < 0) other.endUs <= segment.startUs else other.startUs >= segment.endUs
    return other.takeIf { it.sourceUri == segment.sourceUri && inOrder }
}
