package de.steppicrew.kerf.edit

// Mapping between the edit's output timeline and source times.

/** Resolves an output time; times at or beyond the end resolve to the end of the last segment. */
fun Edit.locate(outputUs: Long): Position {
    var segmentStart = 0L
    segments.forEachIndexed { i, segment ->
        if (outputUs < segmentStart + segment.durationUs) {
            return Position(i, segment.startUs + (outputUs - segmentStart).coerceAtLeast(0))
        }
        segmentStart += segment.durationUs
    }
    return Position(segments.lastIndex, segments.last().endUs)
}

/** Output time at which segment [index] starts. */
fun Edit.outputStartUs(index: Int): Long = segments.take(index).sumOf { it.durationUs }
