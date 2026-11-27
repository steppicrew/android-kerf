package de.steppicrew.kerf.mp4

/**
 * Presentation timestamps (µs, ascending, distinct) at which a stream-copy cut can start.
 *
 * These are the sync samples of the track mapped through its edit list, i.e. the times a player
 * shows. If an edit starts between two keyframes (the source was itself cut losslessly), the
 * edit's start is included too: decoding begins at the earlier keyframe and the edit list hides
 * the frames before it.
 */
fun Mp4Track.keyframeTimesUs(): LongArray {
    val ptsTicks = syncPresentationTicks()
    val times =
        if (editList.entries.isEmpty()) {
            ptsTicks.map { ticksToUs(it, timescale) }
        } else {
            mapThroughEditList(ptsTicks.sorted())
        }
    return times.distinct().sorted().toLongArray()
}

/** Presentation time (track timescale, before the edit list) of every sync sample. */
private fun Mp4Track.syncPresentationTicks(): LongArray {
    val sync = samples.syncSamples?.let { numbers -> IntArray(numbers.size) { numbers[it] - 1 }.apply { sort() } }
    val indices = sync ?: IntArray(sampleCount) { it }
    val decode = RunCursor(samples.timeToSample, accumulate = true)
    val composition = samples.compositionOffsets?.let { RunCursor(it, accumulate = false) }
    return LongArray(indices.size) { i ->
        val sample = indices[i]
        decode.valueAt(sample) + (composition?.valueAt(sample) ?: 0L)
    }
}

private fun Mp4Track.mapThroughEditList(sortedPtsTicks: List<Long>): List<Long> {
    val result = mutableListOf<Long>()
    var presentationStart = 0L // movie timescale
    for (edit in editList.entries) {
        if (edit.mediaTime >= 0) {
            val mediaEnd =
                if (edit.duration == 0L) {
                    Long.MAX_VALUE // duration 0 in a non-empty edit: "until the end of the media"
                } else {
                    edit.mediaTime + edit.duration * timescale / editList.movieTimescale
                }
            val startUs = ticksToUs(presentationStart, editList.movieTimescale)
            val inEdit = sortedPtsTicks.filter { it >= edit.mediaTime && it < mediaEnd }
            val hasEarlierKeyframe = sortedPtsTicks.any { it < edit.mediaTime }
            if (inEdit.firstOrNull() != edit.mediaTime && hasEarlierKeyframe) result += startUs
            inEdit.mapTo(result) { startUs + ticksToUs(it - edit.mediaTime, timescale) }
        }
        presentationStart += edit.duration
    }
    return result
}

/**
 * Walks a [RunTable] forwards. With [accumulate] it yields the running sum of the values before a
 * sample (decode time from `stts`); without, the value of the sample's run (`ctts` offset).
 * Sample indices passed to [valueAt] must not decrease.
 */
private class RunCursor(
    private val table: RunTable,
    private val accumulate: Boolean,
) {
    private var run = 0
    private var runStartSample = 0L
    private var runStartSum = 0L

    fun valueAt(sample: Int): Long {
        while (run < table.counts.size && sample >= runStartSample + table.counts[run]) {
            runStartSum += table.counts[run] * table.values[run]
            runStartSample += table.counts[run]
            run++
        }
        if (run >= table.counts.size) throw Mp4FormatException("Sample $sample is beyond the sample table")
        return if (accumulate) runStartSum + (sample - runStartSample) * table.values[run] else table.values[run]
    }
}
