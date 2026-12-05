package de.steppicrew.kerf.mkv

import de.steppicrew.kerf.mp4.IncompatibleSourcesException
import de.steppicrew.kerf.mp4.RemuxSegment
import de.steppicrew.kerf.mp4.SeekableSource

/** A planned export: the writer, and the output's duration once segment ends are made clean. */
class MkvPlan(
    val writer: MkvWriter,
    val durationUs: Long,
)

/** One output frame: [size] bytes at [offset] of source [sourceIndex], shown at [pts] (output ticks). */
internal class OutFrame(
    val sourceIndex: Int,
    val offset: Long,
    val size: Int,
    val pts: Long,
    val key: Boolean,
    /** Written as BlockDuration if not negative. */
    val duration: Long,
    /** Interleaving order: a decode time, never decreasing within a track. */
    val order: Long,
)

/** A track's output frames, in interleaving order. */
internal interface OutFrames {
    val count: Int

    operator fun get(i: Int): OutFrame
}

/** Frames planned one by one: video, subtitles and metadata, which have few. */
internal class ListedFrames(
    private val frames: List<OutFrame>,
) : OutFrames {
    override val count: Int get() = frames.size

    override fun get(i: Int): OutFrame = frames[i]
}

/**
 * Audio as runs of consecutive source frames, each shifted by a constant: no object per frame
 * until the writer asks for one, since audio such as TrueHD has 1200 frames a second.
 */
internal class RunFrames(
    private val runs: List<Run>,
) : OutFrames {
    /** Source frames `[from, from + count)` of [frames], shown at their time plus [shift]. */
    class Run(
        val sourceIndex: Int,
        val frames: MkvFrames,
        val from: Int,
        val count: Int,
        val shift: Long,
    )

    /** Output index of each run's first frame, plus the total at the end. */
    private val starts = IntArray(runs.size + 1).also { for (r in runs.indices) it[r + 1] = it[r] + runs[r].count }

    override val count: Int get() = starts.last()

    override fun get(i: Int): OutFrame {
        val found = starts.binarySearch(i, 0, runs.size)
        // An exact hit can be an empty run's start too; take the last run starting there.
        var r = if (found >= 0) found else -found - 2
        while (r + 1 < runs.size && starts[r + 1] <= i) r++
        val run = runs[r]
        val s = run.from + i - starts[r]
        val pts = run.frames.pts[s] + run.shift
        return OutFrame(run.sourceIndex, run.frames.offsets[s], run.frames.sizes[s], pts, run.frames.key[s], -1, pts)
    }
}

internal class OutTrack(
    val number: Long,
    val entry: ByteArray,
    val isVideo: Boolean,
    val frames: OutFrames,
)

/**
 * Plans a stream-copy export of [segments] into Matroska, keeping every audio and subtitle track.
 * The first video track leads: each segment starts at its keyframe and copies frames in decode
 * order. Matroska has no edit list to hide frames, so every segment, the last one too, ends at a
 * clean point: exact without B-frames, at most a few frames later with them. Leading frames of
 * an open GOP, which need the previous GOP, are dropped. Audio stays contiguous and is cut at the
 * audio frame nearest each boundary against the running total; subtitles and metadata keep the
 * part of each entry that overlaps a segment. Further video tracks are left out. Chapters are
 * moved to where their content lands, and statistics tags, which would be stale, are dropped.
 */
object MkvRemuxer {
    /** [drop]: indices in the first source's tracks to leave out (see [streams]); never its video. */
    fun plan(
        movies: List<MkvMovie>,
        sources: List<SeekableSource>,
        segments: List<RemuxSegment>,
        drop: Set<Int> = emptySet(),
    ): MkvPlan {
        require(segments.isNotEmpty()) { "Nothing to export" }
        val first = movies[segments.first().sourceIndex]
        val video = first.videoTrack ?: throw MkvFormatException("No video track")
        val layout =
            first.tracks
                .filterIndexed { i, track -> track === video || i !in drop }
                .filter { it === video || it.isAudio || it.type == TrackType.SUBTITLE || it.type == TrackType.METADATA }
        val tracksOf = movies.map { movie -> matchTracks(first, movie, layout) }

        val pieces = planVideo(segments, movies, tracksOf, layout.indexOf(video))
        val tracks =
            layout
                .mapIndexed { t, template ->
                    val frames =
                        when {
                            template === video -> ListedFrames(pieces.frames)
                            template.isAudio -> planAudio(segments, movies, tracksOf, t, pieces)
                            else -> ListedFrames(planTimed(segments, tracksOf, t, pieces))
                        }
                    OutTrack(template.number, template.entry, template === video, frames)
                }.filter { it.frames.count > 0 || it.isVideo }
        val durationTicks = pieces.outStarts.last()
        val chapters =
            first.chapters?.let {
                Chapters.retime(
                    it,
                    first.timestampScale,
                    pieces.ranges(segments, segments.first().sourceIndex),
                )
            }
        val header = MkvHeader(first, durationTicks, chapters, Tags.withoutStatistics(first.tags))
        return MkvPlan(MkvWriter(header, tracks, sources), first.ticksToUs(durationTicks))
    }

    /** [movie]'s tracks in [layout]'s order: the same type by ordinal, with the same codec. */
    private fun matchTracks(
        first: MkvMovie,
        movie: MkvMovie,
        layout: List<MkvTrack>,
    ): List<MkvTrack> {
        if (movie === first) return layout
        compatible(movie.timestampScale == first.timestampScale) { "Timestamp scales differ" }
        return layout.map { template ->
            val ordinal = first.tracks.filter { it.type == template.type }.indexOf(template)
            val track = movie.tracks.filter { it.type == template.type }.getOrNull(ordinal)
            compatible(track != null) { "A source lacks track type ${template.type}" }
            compatible(track!!.codecId == template.codecId && track.codecPrivate.contentEquals(template.codecPrivate)) {
                "Codec configurations differ"
            }
            track
        }
    }

    private inline fun compatible(
        value: Boolean,
        message: () -> String,
    ) {
        if (!value) throw IncompatibleSourcesException(message())
    }

    /** Where each segment's video lands: its source range `[showStart, showEnd)` and output start, in ticks. */
    private class VideoPieces(
        val frames: List<OutFrame>,
        val showStarts: LongArray,
        val showEnds: LongArray,
        /** Output start of each segment, plus the total at the end. */
        val outStarts: LongArray,
    ) {
        /** The pieces taken from source [sourceIndex], for moving its chapters. */
        fun ranges(
            segments: List<RemuxSegment>,
            sourceIndex: Int,
        ): List<Chapters.Range> =
            segments.indices
                .filter { segments[it].sourceIndex == sourceIndex }
                .map { Chapters.Range(showStarts[it], showEnds[it], outStarts[it]) }
    }

    private fun planVideo(
        segments: List<RemuxSegment>,
        movies: List<MkvMovie>,
        tracksOf: List<List<MkvTrack>>,
        t: Int,
    ): VideoPieces {
        val frames = mutableListOf<OutFrame>()
        val showStarts = LongArray(segments.size)
        val showEnds = LongArray(segments.size)
        val outStarts = LongArray(segments.size + 1)
        var lastOrder = Long.MIN_VALUE
        segments.forEachIndexed { i, segment ->
            val movie = movies[segment.sourceIndex]
            val timeline = VideoTimeline(tracksOf[segment.sourceIndex][t].frames)
            val piece = timeline.piece(movie.usToTicks(segment.startUs), movie.usToTicks(segment.endUs))
            val outStart = outStarts[i]
            val src = timeline.frames
            for (s in piece.first..piece.last) {
                // An open GOP's leading frames are shown before the keyframe and need the GOP before it.
                if (s != piece.first && !src.key[s] && src.pts[s] < piece.showStart) continue
                val order = maxOf(outStart + timeline.suffixMin(s) - piece.showStart, lastOrder)
                lastOrder = order
                frames +=
                    OutFrame(
                        segment.sourceIndex,
                        src.offsets[s],
                        src.sizes[s],
                        outStart + src.pts[s] - piece.showStart,
                        src.key[s],
                        -1,
                        order,
                    )
            }
            showStarts[i] = piece.showStart
            showEnds[i] = piece.showEnd
            outStarts[i + 1] = outStart + piece.showEnd - piece.showStart
        }
        return VideoPieces(frames, showStarts, showEnds, outStarts)
    }

    private fun planAudio(
        segments: List<RemuxSegment>,
        movies: List<MkvMovie>,
        tracksOf: List<List<MkvTrack>>,
        t: Int,
        pieces: VideoPieces,
    ): OutFrames {
        val runs = mutableListOf<RunFrames.Run>()
        var cursor = 0L
        segments.forEachIndexed { i, segment ->
            val src = tracksOf[segment.sourceIndex][t].frames
            if (src.count == 0) return@forEachIndexed
            val start = movies[segment.sourceIndex].usToTicks(segment.startUs)
            val from = nearest(src.pts, start)
            // Each frame lasts until the next one, so within the run a frame lands at its own time plus a constant.
            val shift = cursor - src.pts[from]
            var s = from
            val target = pieces.outStarts[i + 1]
            val isLast = i == segments.lastIndex
            // Inner segments stop at the frame boundary nearest the target; the last one covers it fully.
            while (s < src.count) {
                val duration = duration(src, s)
                if (if (isLast) cursor >= target else cursor + duration / 2 >= target) break
                cursor += duration
                s++
            }
            runs += RunFrames.Run(segment.sourceIndex, src, from, s - from, shift)
        }
        return RunFrames(runs)
    }

    /** Subtitles and metadata: the part of each entry overlapping a segment, at its output time. */
    private fun planTimed(
        segments: List<RemuxSegment>,
        tracksOf: List<List<MkvTrack>>,
        t: Int,
        pieces: VideoPieces,
    ): List<OutFrame> {
        val frames = mutableListOf<OutFrame>()
        segments.forEachIndexed { i, segment ->
            val src = tracksOf[segment.sourceIndex][t].frames
            val from = pieces.showStarts[i]
            val until = pieces.showEnds[i]
            val outStart = pieces.outStarts[i]
            for (s in (0 until src.count).sortedBy { src.pts[it] }) {
                val pts = src.pts[s]
                val end = if (src.duration(s) >= 0) pts + src.duration(s) else pts + 1
                if (pts >= until || end <= from) continue
                val shown = maxOf(pts, from)
                val duration = if (src.duration(s) >= 0) minOf(end, until) - shown else -1
                val out = outStart + shown - from
                frames += OutFrame(segment.sourceIndex, src.offsets[s], src.sizes[s], out, true, duration, out)
            }
        }
        return frames
    }

    /** A frame's duration: up to the next frame, or its own BlockDuration, or the one before it. */
    private fun duration(
        frames: MkvFrames,
        i: Int,
    ): Long =
        when {
            i + 1 < frames.count -> frames.pts[i + 1] - frames.pts[i]
            frames.duration(i) >= 0 -> frames.duration(i)
            i > 0 -> frames.pts[i] - frames.pts[i - 1]
            else -> 0
        }

    /** The index of the time in ascending [times] nearest to [target]. */
    private fun nearest(
        times: LongArray,
        target: Long,
    ): Int {
        val found = times.binarySearch(target)
        if (found >= 0) return found
        val after = -found - 1
        return when {
            after == 0 -> 0
            after == times.size -> times.size - 1
            target - times[after - 1] <= times[after] - target -> after - 1
            else -> after
        }
    }
}

/** A video track in decode order, with what is needed to find clean segment ends. */
private class VideoTimeline(
    val frames: MkvFrames,
) {
    private val n = frames.count

    // Lowest presentation time from frame i on; index n holds MAX.
    private val suffixMin =
        LongArray(n + 1).also {
            it[n] = Long.MAX_VALUE
            for (i in n - 1 downTo 0) it[i] = minOf(frames.pts[i], it[i + 1])
        }

    private val frameDuration: Long =
        frames.pts.sorted().let { sorted -> if (sorted.size > 1) (sorted.last() - sorted.first()) / (sorted.size - 1) else 1 }

    fun suffixMin(i: Int): Long = suffixMin[i]

    private fun isKeyframeFrom(
        i: Int,
        time: Long,
    ) = frames.key[i] && frames.pts[i] >= time

    class Piece(
        val first: Int,
        val last: Int,
        val showStart: Long,
        val showEnd: Long,
    )

    /** The frames that show `[showStart, cut)`, from its keyframe to the first clean end at or after the cut. */
    fun piece(
        showStart: Long,
        cut: Long,
    ): Piece {
        val first = (0 until n).filter { frames.key[it] && frames.pts[it] <= showStart }.maxByOrNull { frames.pts[it] } ?: -1
        mkvRequire(first >= 0) { "No keyframe at or before $showStart" }
        var last = first
        var i = first
        // After a later keyframe shown at or after the cut, nothing else is shown before it.
        while (i < n && !(i > first && isKeyframeFrom(i, cut))) {
            if (frames.pts[i] < cut) last = i
            i++
        }
        // Extend until no later frame is shown before one already taken: a clean end.
        var end = last
        var maxPts = (first..end).maxOf { frames.pts[it] }
        while (end + 1 < n && maxPts >= suffixMin[end + 1]) {
            end++
            maxPts = maxOf(maxPts, frames.pts[end])
        }
        val showEnd = if (end + 1 < n) suffixMin[end + 1] else maxPts + frameDuration
        return Piece(first, end, frames.pts[first], showEnd)
    }
}
