package de.steppicrew.kerf.mp4

import java.util.BitSet

/** Decode time (track ticks) of every sample, expanded from `stts`. */
fun SampleTable.decodeTimes(): LongArray {
    val result = LongArray(sampleCount)
    var i = 0
    var time = 0L
    for (run in timeToSample.counts.indices) {
        repeat(timeToSample.counts[run]) {
            result[i++] = time
            time += timeToSample.values[run]
        }
    }
    return result
}

/** Decode duration (track ticks) of the last sample, which `stts` states explicitly. */
fun SampleTable.lastSampleDuration(): Long = timeToSample.values.lastOrNull() ?: 0L

/** Presentation − decode time (track ticks) of every sample, expanded from `ctts`; zeros without one. */
fun SampleTable.compositionOffsetsPerSample(): IntArray {
    val result = IntArray(sampleCount)
    val table = compositionOffsets ?: return result
    var i = 0
    for (run in table.counts.indices) {
        repeat(table.counts[run]) {
            if (i < result.size) result[i++] = table.values[run].toInt()
        }
    }
    return result
}

/** Which samples (0-based) are sync samples; all of them without an `stss`. */
fun SampleTable.syncSampleSet(): BitSet {
    val result = BitSet(sampleCount)
    val sync = syncSamples
    if (sync == null) result.set(0, sampleCount) else sync.forEach { if (it in 1..sampleCount) result.set(it - 1) }
    return result
}
