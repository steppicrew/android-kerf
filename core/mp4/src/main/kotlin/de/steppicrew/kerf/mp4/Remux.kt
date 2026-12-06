package de.steppicrew.kerf.mp4

import java.util.BitSet

/**
 * A part of the output: source [sourceIndex]'s presentation range `[startUs, endUs)`. [startUs] is a
 * keyframe, or with [head] (smart cut) any frame: [head] holds the frames from it to the next keyframe.
 */
class RemuxSegment(
    val sourceIndex: Int,
    val startUs: Long,
    val endUs: Long,
    val head: ReencodedHead? = null,
)

/** The sources' streams differ (codec configuration, timescale, track layout), so they cannot be joined. */
open class IncompatibleSourcesException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** The videos are turned differently (e.g. portrait and landscape); one track has only one rotation. */
class DifferentRotationsException : IncompatibleSourcesException("Rotations differ")

/** A planned export: the writer, and the output's duration once internal cut ends are made clean. */
class RemuxPlan(
    val writer: Mp4Writer,
    val durationUs: Long,
)

/**
 * Plans a stream-copy export of [segments]. The first video track leads: each segment starts at
 * its keyframe and copies samples in decode order until the last frame shown before the cut.
 * The last segment's end is exact, since the edit list hides what follows. An inner segment ends
 * where no later sample is needed to decode it, which is any frame without B-frames and at most a
 * few frames later with them, because a single edit list (the form every player honours) cannot
 * hide frames in the middle. Audio stays contiguous and is cut at the audio frame nearest each
 * boundary, measured against the running total, so the drift never exceeds half an audio frame.
 * Other tracks whose samples are all sync samples (timed metadata) are aligned to the same times;
 * any other track is left out.
 */
object Remuxer {
    /** [drop]: indices in the first source's tracks to leave out (see [streams]); never its video. */
    fun plan(
        movies: List<Mp4Movie>,
        sources: List<SeekableSource>,
        segments: List<RemuxSegment>,
        drop: Set<Int> = emptySet(),
    ): RemuxPlan {
        require(segments.isNotEmpty()) { "Nothing to export" }
        val first = movies[segments.first().sourceIndex]
        // Hint tracks point into other tracks' bytes, which a cut moves; they cannot be kept.
        val layout =
            first.tracks
                .filterIndexed { i, track -> track.isVideo || i !in drop }
                .filter { it.isVideo || it.isAudio || (it.samples.syncSamples == null && it.handler != "hint") }
        val video = layout.firstOrNull { it.isVideo } ?: throw Mp4FormatException("No video track")
        val timelines = TimelineCache(movies)

        val extras = mutableListOf<SeekableSource>()
        val heads = HeadSources(sources, extras)
        val pieces = planVideo(segments, layout.indexOf(video), layout, timelines, heads)
        val boundariesUs = pieces.outputBoundariesUs()
        val tracks =
            layout.mapIndexedNotNull { t, template ->
                when {
                    template === video -> pieces.track
                    template.isAudio -> planAudio(segments, t, layout, timelines, boundariesUs)
                    else -> planTimed(segments, t, layout, timelines, boundariesUs)
                }
            }
        return RemuxPlan(Mp4Writer(MovieTemplate(first), tracks, sources + extras), boundariesUs.last())
    }

    private class VideoPlan(
        val track: OutputTrack,
        /** Each segment's presentation length in the output, in video ticks. */
        val lengths: LongArray,
        val timescale: Long,
    ) {
        fun outputBoundariesUs(): LongArray {
            var ticks = 0L
            return LongArray(lengths.size + 1) { i -> ticksToUs(ticks, timescale).also { if (i < lengths.size) ticks += lengths[i] } }
        }
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod") // spike: smart cut heads inline
    private fun planVideo(
        segments: List<RemuxSegment>,
        t: Int,
        layout: List<Mp4Track>,
        timelines: TimelineCache,
        heads: HeadSources,
    ): VideoPlan {
        val samples = SampleList()
        val lengths = LongArray(segments.size)
        var editMediaTime = 0L
        var nextShowAt = 0L // output presentation ticks where the next segment's first frame must appear
        var lastDts = Long.MIN_VALUE
        var lastDuration = 0L
        var timescale = 0L
        // After a segment that is all new frames, the decoder holds the encoder's parameter sets.
        var afterNewFrames = false
        segments.forEachIndexed { i, segment ->
            val tl = timelines.get(segment.sourceIndex, t, layout[t])
            timescale = tl.track.timescale
            val isLast = i == segments.lastIndex
            val head = segment.head?.let { tl.headFor(it, segment, isLast, heads) }
            // A segment ending before its next keyframe is all head: nothing is copied.
            val piece = if (head == null) tl.videoPiece(segment.startUs, segment.endUs, isLast) else head.copied?.piece
            val showStart = head?.showStart ?: piece?.showStart ?: 0
            val base = head?.decode?.first() ?: piece?.let { tl.decode[it.firstSample] } ?: 0
            // The copied part's first keyframe, with the source's parameter sets in front if needed.
            val firstKeyframe =
                head?.copied?.keyframe?.let { head.source to it }
                    ?: if (afterNewFrames && piece != null) tl.withParameterSets(piece.firstSample, segment.sourceIndex, heads) else null
            afterNewFrames = head != null && head.copied == null
            if (i == 0) editMediaTime = showStart - base
            // Place the segment so its first shown frame continues the previous one. If that would
            // reorder decode times (its keyframe has a longer decode delay), decode later and lower
            // the composition offsets by as much, so presentation still lines up exactly.
            val wanted = if (i == 0) 0L else nextShowAt - (showStart - base) + editMediaTime
            val cursor = if (i == 0) 0L else maxOf(wanted, lastDts + 1)
            val ctsShift = (cursor - wanted).toInt()
            if (head != null) {
                // The new frames decode in presentation order, with the keyframe's decode delay.
                for (h in head.decode.indices) {
                    lastDts = head.decode[h] - base + cursor
                    samples.add(head.source, head.offsets[h], head.sizes[h], lastDts, head.cts - ctsShift, h == 0)
                }
                lastDuration = head.lastDuration
            }
            if (piece != null) {
                for (s in piece.firstSample..piece.lastSample) {
                    // Leading frames shown before the segment start (open GOP) can't be hidden mid-file; they
                    // reference the previous GOP, so drop them. In the first segment the edit list hides them.
                    if (i > 0 && tl.isOpenGopLeading(s, piece)) continue
                    lastDts = tl.decode[s] - base + cursor
                    if (firstKeyframe != null && s == piece.firstSample) {
                        val (source, at) = firstKeyframe
                        samples.add(source, at.first, at.second, lastDts, tl.cts[s] - ctsShift, true)
                    } else {
                        samples.add(segment.sourceIndex, tl.offset(s), tl.size(s), lastDts, tl.cts[s] - ctsShift, tl.sync[s])
                    }
                    lastDuration = tl.duration(s)
                }
            }
            lengths[i] = (piece?.showEnd ?: head?.showEnd ?: showStart) - showStart
            nextShowAt += lengths[i]
        }
        val template = layout[t]
        return VideoPlan(
            OutputTrack(template.boxes, timescale, samples, lastDuration, editMediaTime, ticksToUs(nextShowAt, timescale)),
            lengths,
            timescale,
        )
    }

    private fun planAudio(
        segments: List<RemuxSegment>,
        t: Int,
        layout: List<Mp4Track>,
        timelines: TimelineCache,
        boundariesUs: LongArray,
    ): OutputTrack? {
        val samples = SampleList()
        var editMediaTime = 0L
        var cursor = 0L
        var lastDuration = 0L
        val timescale = layout[t].timescale
        segments.forEachIndexed { i, segment ->
            val tl = timelines.get(segment.sourceIndex, t, layout[t])
            val start = tl.mediaTicks(segment.startUs)
            var s =
                if (i == 0) {
                    tl.sampleAt(start).also { editMediaTime = (start - tl.decode[it]).coerceAtLeast(0) }
                } else {
                    tl.sampleNearest(start)
                }
            val target = usToTicks(boundariesUs[i + 1], timescale) + editMediaTime
            val isLast = i == segments.lastIndex
            // Inner segments: stop at the frame boundary nearest the target; the last one covers it fully.
            while (s < tl.n && (if (isLast) cursor < target else cursor + tl.duration(s) / 2 < target)) {
                samples.add(segment.sourceIndex, tl.offset(s), tl.size(s), cursor, tl.cts[s], tl.sync[s])
                lastDuration = tl.duration(s)
                cursor += lastDuration
                s++
            }
        }
        if (samples.size == 0) return null
        val durationUs = minOf(boundariesUs.last(), ticksToUs(cursor - editMediaTime, timescale))
        return OutputTrack(layout[t].boxes, timescale, samples, lastDuration, editMediaTime, durationUs)
    }

    /** Timed metadata: every sample overlapping a segment, moved to the segment's output time. */
    private fun planTimed(
        segments: List<RemuxSegment>,
        t: Int,
        layout: List<Mp4Track>,
        timelines: TimelineCache,
        boundariesUs: LongArray,
    ): OutputTrack? {
        val samples = SampleList()
        val timescale = layout[t].timescale
        var lastDts = -1L
        var lastDuration = 0L
        segments.forEachIndexed { i, segment ->
            val tl = timelines.get(segment.sourceIndex, t, layout[t])
            val from = tl.mediaTicks(segment.startUs)
            val until = tl.mediaTicks(segment.endUs)
            val outStart = usToTicks(boundariesUs[i], timescale)
            val outEnd = usToTicks(boundariesUs[i + 1], timescale)
            val overlapping = (0 until tl.n).filter { tl.decode[it] < until && tl.decode[it] + tl.duration(it) > from }
            // Only the first can start before the segment; it is clamped to the start, or dropped
            // if the next sample starts right there.
            val kept = if (overlapping.size > 1 && tl.decode[overlapping[1]] <= from) overlapping.drop(1) else overlapping
            for (s in kept) {
                val dts = maxOf(outStart + (tl.decode[s] - from).coerceAtLeast(0), lastDts + 1)
                samples.add(segment.sourceIndex, tl.offset(s), tl.size(s), dts, 0, true)
                lastDts = dts
                lastDuration = minOf(tl.duration(s), outEnd - dts)
            }
        }
        if (samples.size == 0) return null
        return OutputTrack(layout[t].boxes, timescale, samples, lastDuration, 0, boundariesUs.last())
    }
}

/**
 * Where re-encoded heads go: each head's samples, and the keyframe after it with the source's
 * parameter sets in front, as one in-memory source after the real ones.
 */
private class HeadSources(
    val sources: List<SeekableSource>,
    val extras: MutableList<SeekableSource>,
) {
    fun read(
        sourceIndex: Int,
        position: Long,
        length: Int,
    ): ByteArray {
        val buffer = sources[sourceIndex].read(position, length)
        return ByteArray(buffer.remaining()).also { buffer.get(it) }
    }

    /** Adds [samples] back to back as a new source; returns its index and each sample's offset. */
    fun addSamples(samples: List<ByteArray>): Pair<Int, LongArray> {
        val offsets = LongArray(samples.size)
        var at = 0
        samples.forEachIndexed { i, sample ->
            offsets[i] = at.toLong()
            at += sample.size
        }
        val bytes = ByteArray(at)
        samples.forEachIndexed { i, sample -> sample.copyInto(bytes, offsets[i].toInt()) }
        extras += ByteArraySource(bytes)
        return sources.size + extras.size - 1 to offsets
    }
}

/** Per-sample timing of each (source, track) pair, built once; also checks that sources can be joined. */
private class TimelineCache(
    private val movies: List<Mp4Movie>,
) {
    private val cache = HashMap<Pair<Int, Int>, TrackTimeline>()

    fun get(
        sourceIndex: Int,
        t: Int,
        template: Mp4Track,
    ): TrackTimeline =
        cache.getOrPut(sourceIndex to t) {
            val movie = movies[sourceIndex]
            val ordinal =
                movies
                    .first()
                    .tracks
                    .filter { it.handler == template.handler }
                    .indexOf(template)
            val track =
                movie.tracks.filter { it.handler == template.handler }.getOrNull(ordinal.coerceAtLeast(0))
                    ?: throw IncompatibleSourcesException("Source $sourceIndex has no '${template.handler}' track")
            if (track !== template) {
                if (track.timescale != template.timescale) throw IncompatibleSourcesException("Timescales differ")
                if (!track.boxes.stsd.contentEquals(template.boxes.stsd)) {
                    throw IncompatibleSourcesException("Codec configurations differ")
                }
                // One track has one matrix: a portrait video joined to a landscape one would turn too.
                if (!track.boxes.matrix().contentEquals(template.boxes.matrix())) {
                    throw DifferentRotationsException()
                }
            }
            TrackTimeline(track, movie.timescale)
        }
}

/** One source track's samples in decode order, and how presentation time maps to its media time. */
private class TrackTimeline(
    val track: Mp4Track,
    movieTimescale: Long,
) {
    val decode: LongArray = track.samples.decodeTimes()
    val cts: IntArray = track.samples.compositionOffsetsPerSample()
    val sync: BitSet = track.samples.syncSampleSet()
    val n: Int = decode.size
    private val lastDuration = track.samples.lastSampleDuration()

    // Presentation = emptyUs + (media − mediaTime): leading empty edits, then one media edit.
    private val emptyUs: Long
    private val mediaTime: Long

    init {
        val entries = track.editList.entries
        val empty = entries.takeWhile { it.mediaTime < 0 }
        val media = entries.drop(empty.size)
        mp4Require(media.size <= 1) { "Track ${track.trackId} has an edit list with ${media.size} parts" }
        emptyUs = ticksToUs(empty.sumOf { it.duration }, movieTimescale)
        mediaTime = media.firstOrNull()?.mediaTime ?: 0L
    }

    /** Lowest presentation time from sample i on, for finding clean ends; index n holds MAX. */
    private val suffixMinPts: LongArray by lazy {
        LongArray(n + 1).also {
            it[n] = Long.MAX_VALUE
            for (i in n - 1 downTo 0) it[i] = minOf(pts(i), it[i + 1])
        }
    }

    fun pts(i: Int): Long = decode[i] + cts[i]

    fun duration(i: Int): Long = if (i + 1 < n) decode[i + 1] - decode[i] else lastDuration

    fun offset(i: Int): Long = track.samples.layout.offsets[i]

    fun size(i: Int): Int = track.samples.layout.sizes[i]

    fun mediaTicks(presentationUs: Long): Long = mediaTime + usToTicksUp((presentationUs - emptyUs).coerceAtLeast(0), track.timescale)

    /** The last sample starting at or before [ticks] (decode time), or 0. */
    fun sampleAt(ticks: Long): Int = (decode.binarySearch(ticks).let { if (it >= 0) it else -it - 2 }).coerceIn(0, n - 1)

    /** The sample whose start is nearest to [ticks]. */
    fun sampleNearest(ticks: Long): Int {
        val at = sampleAt(ticks)
        return if (at + 1 < n && decode[at + 1] - ticks < ticks - decode[at]) at + 1 else at
    }

    /** A segment's re-encoded head placed in this track: see [headFor]. */
    class HeadPlacement(
        val source: Int,
        val offsets: LongArray,
        val sizes: IntArray,
        /** Decode times (media ticks) of the new frames: their presentation minus [cts]. */
        val decode: LongArray,
        val cts: Int,
        val lastDuration: Long,
        val showStart: Long,
        /** After the last new frame: where the copied part starts, or the segment's end if it is all head. */
        val showEnd: Long,
        /** What follows the head; null if the segment ends before its next keyframe. */
        val copied: Copied?,
    )

    class Copied(
        /** Offset and size of the keyframe after the head, parameter sets in front, in the head's source. */
        val keyframe: Pair<Long, Int>,
        /** From that keyframe on, copied as usual. */
        val piece: VideoPiece,
    )

    /**
     * Places [head]: it replaces the source frames shown from the segment start up to the next
     * keyframe, or to the segment end if that comes first; they must be as many. They take those
     * frames' exact times and the keyframe's decode delay, so decode times keep rising into the
     * copied part.
     */
    fun headFor(
        head: ReencodedHead,
        segment: RemuxSegment,
        isLast: Boolean,
        heads: HeadSources,
    ): HeadPlacement {
        val showStart = mediaTicks(segment.startUs)
        val cut = mediaTicks(segment.endUs)
        val keyframe = (0 until n).filter { sync[it] && pts(it) >= showStart && pts(it) < cut }.minByOrNull { pts(it) }
        val (shown, after) = shownFrames(showStart, keyframe?.let { pts(it) } ?: cut)
        mp4Require(shown.isNotEmpty() && shown.size == head.frames.size) {
            "Re-encoded ${head.frames.size} frames, the source shows ${shown.size}"
        }
        val config = codecConfig(track.boxes.stsd) ?: throw Mp4FormatException("Smart cut needs an avcC or hvcC sample entry")
        val samples = config.samples(head)
        val keyframeBytes = keyframe?.let { config.withParameterSets(heads.read(segment.sourceIndex, offset(it), size(it))) }

        val (source, offsets) = heads.addSamples(samples + listOfNotNull(keyframeBytes))
        val cts = keyframe?.let { cts[it] } ?: 0
        // All head: it ends at the cut if last (the edit list hides the rest), else where the next frame starts.
        val showEnd = keyframe?.let { pts(it) } ?: if (isLast) cut else after
        return HeadPlacement(
            source = source,
            offsets = offsets.copyOf(samples.size),
            sizes = IntArray(samples.size) { samples[it].size },
            decode = LongArray(shown.size) { shown[it] - cts },
            cts = cts,
            lastDuration = after - shown.last(),
            showStart = shown.first(),
            showEnd = showEnd,
            copied = keyframe?.let { Copied(offsets.last() to keyframeBytes!!.size, videoPieceFrom(it, cut, isLast)) },
        )
    }

    /** Sample [s] of source [sourceIndex] with the track's parameter sets in front, as a new in-memory source. */
    fun withParameterSets(
        s: Int,
        sourceIndex: Int,
        heads: HeadSources,
    ): Pair<Int, Pair<Long, Int>> {
        val config = codecConfig(track.boxes.stsd) ?: throw Mp4FormatException("Smart cut needs an avcC or hvcC sample entry")
        val bytes = config.withParameterSets(heads.read(sourceIndex, offset(s), size(s)))
        return heads.addSamples(listOf(bytes)).first to (0L to bytes.size)
    }

    /** Presentation times shown in `[from, until)`, sorted, and where the frame after the last starts. */
    private fun shownFrames(
        from: Long,
        until: Long,
    ): Pair<List<Long>, Long> {
        val all = (0 until n).map { pts(it) }.sorted()
        val shown = all.filter { it >= from && it < until }
        val after = all.firstOrNull { it > (shown.lastOrNull() ?: until) } ?: ((shown.lastOrNull() ?: until) + lastDuration)
        return shown to after
    }

    private fun videoPieceFrom(
        first: Int,
        cut: Long,
        isLast: Boolean,
    ): VideoPiece {
        val last = lastShownBefore(first, cut)
        if (isLast) return VideoPiece(first, last, pts(first), cut)
        return extendToCleanEnd(first, last, pts(first))
    }

    class VideoPiece(
        val firstSample: Int,
        val lastSample: Int,
        /** Presentation (media ticks) of the first and after the last shown frame. */
        val showStart: Long,
        val showEnd: Long,
    )

    /** A frame decoded after [piece]'s keyframe but shown before it: an open-GOP leading picture. */
    fun isOpenGopLeading(
        s: Int,
        piece: VideoPiece,
    ): Boolean = s != piece.firstSample && !sync[s] && pts(s) < piece.showStart

    fun videoPiece(
        startUs: Long,
        endUs: Long,
        isLast: Boolean,
    ): VideoPiece {
        val showStart = mediaTicks(startUs)
        val cut = mediaTicks(endUs)
        val first = keyframeAtOrBefore(showStart)
        mp4Require(first >= 0) { "No keyframe at or before $startUs µs" }
        val last = lastShownBefore(first, cut)
        if (isLast) return VideoPiece(first, last, showStart, cut)
        return extendToCleanEnd(first, last, showStart)
    }

    /** The sync sample shown latest at or before [ticks], or -1. */
    private fun keyframeAtOrBefore(ticks: Long): Int {
        var best = -1
        for (i in 0 until n) {
            val better = best < 0 || pts(i) > pts(best)
            if (sync[i] && pts(i) <= ticks && better) best = i
        }
        return best
    }

    /** In decode order from [first], the last sample shown before [cut]. */
    private fun lastShownBefore(
        first: Int,
        cut: Long,
    ): Int {
        val minCts = cts.minOrNull() ?: 0
        var last = first
        var i = first
        // Past decode time cut − minCts every sample is shown at or after the cut.
        while (i < n && decode[i] + minCts < cut) {
            if (pts(i) < cut) last = i
            i++
        }
        return last
    }

    /** Extends [last] until no later sample is shown before one already taken: a clean end mid-file. */
    private fun extendToCleanEnd(
        first: Int,
        last: Int,
        showStart: Long,
    ): VideoPiece {
        var end = last
        var maxPts = (first..end).maxOf { pts(it) }
        while (end + 1 < n && maxPts >= suffixMinPts[end + 1]) {
            end++
            maxPts = maxOf(maxPts, pts(end))
        }
        val showEnd = if (end + 1 < n) suffixMinPts[end + 1] else maxPts + duration(end)
        return VideoPiece(first, end, showStart, showEnd)
    }
}

/** The `tkhd` transformation matrix (rotation and mirroring), 36 bytes after a 32- or 64-bit time block. */
private fun TrackBoxes.matrix(): ByteArray {
    val version = tkhd[TKHD_VERSION].toInt()
    val start = if (version == 1) TKHD_MATRIX_V1 else TKHD_MATRIX_V0
    return tkhd.copyOfRange(start, start + TKHD_MATRIX_SIZE)
}

// Offsets in the whole tkhd box: header 8, version/flags 4, times/id/duration 20 (v0) or 32 (v1), then 16.
private const val TKHD_VERSION = 8
private const val TKHD_MATRIX_V0 = 48
private const val TKHD_MATRIX_V1 = 60
private const val TKHD_MATRIX_SIZE = 36
