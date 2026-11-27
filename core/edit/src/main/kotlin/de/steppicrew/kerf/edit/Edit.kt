package de.steppicrew.kerf.edit

/** An opened video. [keyframes] decide where segments of it may start. */
class Source(
    val uri: String,
    val durationUs: Long,
    val keyframes: Keyframes,
) {
    init {
        require(durationUs > 0) { "Source $uri has no duration" }
    }
}

/** A range `[startUs, endUs)` of one source, in source presentation time. */
data class Segment(
    val sourceUri: String,
    val startUs: Long,
    val endUs: Long,
) {
    init {
        require(startUs < endUs) { "Empty segment [$startUs, $endUs)" }
    }

    val durationUs: Long get() = endUs - startUs
}

/** A point in the edit's output timeline, resolved to a segment and a time in its source. */
data class Position(
    val segmentIndex: Int,
    val sourceUs: Long,
)

/**
 * The edit: an ordered, non-empty list of segments. Immutable; every operation returns a new edit,
 * which is what undo/redo stores. Every segment start is a keyframe of its source, so whatever the
 * edit describes can be exported by stream copy.
 */
class Edit private constructor(
    val segments: List<Segment>,
    private val sources: Map<String, Source>,
) {
    val durationUs: Long get() = segments.sumOf { it.durationUs }

    fun source(segment: Segment): Source = sources.getValue(segment.sourceUri)

    /** Sets a segment's bounds. [startUs] must be a keyframe; [endUs] may be any time within the source. */
    fun trim(
        index: Int,
        startUs: Long,
        endUs: Long,
    ): Edit = replace(index, listOf(validSegment(segments[index].sourceUri, startUs, endUs)))

    /**
     * Removes the source range `[fromUs, toUs)` from segment [index], splitting it if the range lies
     * inside. [toUs] becomes the start of the remaining tail, so it must be a keyframe unless the
     * range reaches the segment's end.
     */
    fun remove(
        index: Int,
        fromUs: Long,
        toUs: Long,
    ): Edit {
        val segment = segments[index]
        val from = fromUs.coerceAtLeast(segment.startUs)
        val to = toUs.coerceAtMost(segment.endUs)
        require(from < to) { "Nothing to remove in [$fromUs, $toUs)" }
        val pieces =
            listOfNotNull(
                if (from > segment.startUs) segment.copy(endUs = from) else null,
                if (to < segment.endUs) validSegment(segment.sourceUri, to, segment.endUs) else null,
            )
        require(segments.size > 1 || pieces.isNotEmpty()) { "Cannot remove the whole video" }
        return replace(index, pieces)
    }

    /** Removes segment [index] completely. */
    fun removeSegment(index: Int): Edit {
        require(segments.size > 1) { "Cannot remove the only segment" }
        return replace(index, emptyList())
    }

    /** Appends all of [source]. Whether the streams can be joined is checked by the exporter, not here. */
    fun append(source: Source): Edit = Edit(segments + wholeSource(source), sources + (source.uri to source))

    /** Resolves an output time; times at or beyond the end resolve to the end of the last segment. */
    fun locate(outputUs: Long): Position {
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
    fun outputStartUs(index: Int): Long = segments.take(index).sumOf { it.durationUs }

    private fun replace(
        index: Int,
        with: List<Segment>,
    ): Edit = Edit(segments.subList(0, index) + with + segments.subList(index + 1, segments.size), sources)

    private fun validSegment(
        uri: String,
        startUs: Long,
        endUs: Long,
    ): Segment {
        val source = sources.getValue(uri)
        require(source.keyframes.isKeyframe(startUs)) { "Segment start $startUs is not a keyframe" }
        require(endUs <= source.durationUs) { "Segment end $endUs is beyond the source (${source.durationUs})" }
        return Segment(uri, startUs, endUs)
    }

    companion object {
        /** An edit that keeps all of [source]. */
        fun of(source: Source): Edit = Edit(listOf(wholeSource(source)), mapOf(source.uri to source))

        private fun wholeSource(source: Source): Segment = Segment(source.uri, source.keyframes.first, source.durationUs)
    }
}
