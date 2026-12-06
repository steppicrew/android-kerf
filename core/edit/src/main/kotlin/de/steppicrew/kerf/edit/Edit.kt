package de.steppicrew.kerf.edit

/**
 * An opened video. [starts] decide where segments of it may start: its [keyframes], or with smart
 * cut ([withSmartCut]) every frame from the first keyframe on. [frames] are what stepping visits.
 */
class Source(
    val uri: String,
    val durationUs: Long,
    val keyframes: Timestamps,
    val frames: Timestamps = keyframes,
    /** Whether segments may start at any frame: smart cut re-encodes up to the next keyframe. */
    val smartCut: Boolean = false,
) {
    init {
        require(durationUs > 0) { "Source $uri has no duration" }
    }

    val starts: Timestamps by lazy {
        if (smartCut) Timestamps(frames.toLongArray().filter { it >= keyframes.first }.toLongArray()) else keyframes
    }

    /** This video with segments starting at keyframes only, or with [on] at any frame. */
    fun withSmartCut(on: Boolean): Source = if (on == smartCut) this else Source(uri, durationUs, keyframes, frames, on)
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
     * This edit on [source] (the same video, e.g. with smart cut switched): each segment starts where
     * [source] allows, at or before where it did; a segment that then reaches its predecessor joins it.
     */
    fun on(source: Source): Edit {
        val snapped = mutableListOf<Segment>()
        for (segment in segments) {
            if (segment.sourceUri != source.uri) {
                snapped += segment
                continue
            }
            val start = source.starts.floor(segment.startUs) ?: source.starts.first
            val previous = snapped.lastOrNull()?.takeIf { it.sourceUri == source.uri && start <= it.endUs }
            if (previous != null) {
                snapped[snapped.lastIndex] = Segment(source.uri, previous.startUs, maxOf(previous.endUs, segment.endUs))
            } else {
                snapped += Segment(source.uri, start, segment.endUs)
            }
        }
        return Edit(snapped, sources + (source.uri to source))
    }

    /** Removes segment [index] completely. */
    fun removeSegment(index: Int): Edit {
        require(segments.size > 1) { "Cannot remove the only segment" }
        return replace(index, emptyList())
    }

    /**
     * Removes the source range `[fromUs, toUs)` of [sourceUri] from every segment it overlaps.
     * Where a segment continues after the range, [toUs] becomes a segment start and must be a keyframe.
     * Returns this edit unchanged if the range only covers already removed parts.
     */
    fun removeRange(
        sourceUri: String,
        fromUs: Long,
        toUs: Long,
    ): Edit {
        require(fromUs < toUs) { "Empty range [$fromUs, $toUs)" }
        val result = segments.flatMap { if (it.sourceUri == sourceUri) cut(it, fromUs, toUs) else listOf(it) }
        require(result.isNotEmpty()) { "Cannot remove the whole video" }
        return if (result == segments) this else Edit(result, sources)
    }

    /**
     * Keeps only the source range `[fromUs, toUs)` of [sourceUri]; segments of other sources stay.
     * Where the range clips a segment's start, [fromUs] becomes a segment start and must be a keyframe.
     */
    fun keepRange(
        sourceUri: String,
        fromUs: Long,
        toUs: Long,
    ): Edit {
        require(fromUs < toUs) { "Empty range [$fromUs, $toUs)" }
        val result =
            segments.flatMap { segment ->
                val start = maxOf(segment.startUs, fromUs)
                val end = minOf(segment.endUs, toUs)
                when {
                    segment.sourceUri != sourceUri -> listOf(segment)
                    start < end -> listOf(validSegment(sourceUri, start, end))
                    else -> emptyList()
                }
            }
        require(result.isNotEmpty()) { "Nothing left to keep" }
        return if (result == segments) this else Edit(result, sources)
    }

    /** What remains of [segment] after removing `[fromUs, toUs)`: zero, one or two pieces. */
    private fun cut(
        segment: Segment,
        fromUs: Long,
        toUs: Long,
    ): List<Segment> {
        if (toUs <= segment.startUs || fromUs >= segment.endUs) return listOf(segment)
        return listOfNotNull(
            if (fromUs > segment.startUs) segment.copy(endUs = fromUs) else null,
            if (toUs < segment.endUs) validSegment(segment.sourceUri, toUs, segment.endUs) else null,
        )
    }

    /** Appends all of [source]. Whether the streams can be joined is checked by the exporter, not here. */
    fun append(source: Source): Edit = Edit(segments + wholeSource(source), sources + (source.uri to source))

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
        require(source.starts.isKeyframe(startUs)) { "Segment start $startUs is not a keyframe" }
        require(endUs <= source.durationUs) { "Segment end $endUs is beyond the source (${source.durationUs})" }
        return Segment(uri, startUs, endUs)
    }

    companion object {
        /** An edit that keeps all of [source]. */
        fun of(source: Source): Edit = Edit(listOf(wholeSource(source)), mapOf(source.uri to source))

        /**
         * A saved edit of [source], given as its segments' `[startUs, endUs)` ranges. Throws
         * [IllegalArgumentException] if they no longer fit the source, e.g. because the file changed.
         */
        fun of(
            source: Source,
            ranges: List<Pair<Long, Long>>,
        ): Edit {
            require(ranges.isNotEmpty()) { "An edit needs a segment" }
            val edit = of(source)
            return Edit(ranges.map { (start, end) -> edit.validSegment(source.uri, start, end) }, edit.sources)
        }

        /**
         * An edit of several [sources], e.g. videos joined one after another. Every segment must lie in
         * its source and start at a keyframe, as always.
         */
        fun of(
            sources: List<Source>,
            segments: List<Segment>,
        ): Edit {
            require(segments.isNotEmpty()) { "An edit needs a segment" }
            val edit = Edit(segments, sources.associateBy { it.uri })
            return Edit(segments.map { edit.validSegment(it.sourceUri, it.startUs, it.endUs) }, edit.sources)
        }

        private fun wholeSource(source: Source): Segment = Segment(source.uri, source.keyframes.first, source.durationUs)
    }
}
