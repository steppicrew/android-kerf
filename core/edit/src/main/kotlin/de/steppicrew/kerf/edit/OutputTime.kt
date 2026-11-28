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

/**
 * Output time of a source position, for switching from the source view to the result. A position
 * inside a removed part maps to the next kept frame; past the last kept part, to the end.
 */
fun Edit.outputUsOf(
    sourceUri: String,
    sourceUs: Long,
): Long {
    var segmentStart = 0L
    for (segment in segments) {
        if (segment.sourceUri == sourceUri && sourceUs < segment.endUs) {
            return segmentStart + (sourceUs - segment.startUs).coerceAtLeast(0)
        }
        segmentStart += segment.durationUs
    }
    return durationUs
}

/** Output times where one segment ends and the next begins: the cuts the result plays across. */
fun Edit.cutPointsUs(): LongArray = LongArray(segments.size - 1) { outputStartUs(it + 1) }
