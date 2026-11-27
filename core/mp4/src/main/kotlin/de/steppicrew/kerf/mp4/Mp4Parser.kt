package de.steppicrew.kerf.mp4

import java.nio.ByteBuffer

/** Run-length table as stored in `stts` / `ctts`: [counts]`[i]` consecutive samples share [values]`[i]`. */
class RunTable(
    val counts: IntArray,
    val values: LongArray,
) {
    val sampleCount: Long get() = counts.sumOf { it.toLong() }
}

/** A track's `elst`. Entry durations are in [movieTimescale] (from `mvhd`), media times in the track's. */
class EditList(
    val movieTimescale: Long,
    val entries: List<EditListEntry>,
)

/** One `elst` entry. [mediaTime] is in media timescale, -1 for an empty edit; [duration] in movie timescale. */
data class EditListEntry(
    val duration: Long,
    val mediaTime: Long,
)

/** The timing parts of a track's `stbl`. */
class SampleTable(
    val timeToSample: RunTable,
    /** `ctts` composition offsets, or `null` if decode order equals presentation order. */
    val compositionOffsets: RunTable?,
    /** 1-based sync sample numbers from `stss`, or `null` if every sample is a sync sample. */
    val syncSamples: IntArray?,
) {
    val sampleCount: Int get() = timeToSample.sampleCount.toInt()
}

class Mp4Track(
    val trackId: Int,
    /** Handler type, e.g. `vide` or `soun`. */
    val handler: String,
    val timescale: Long,
    val durationUs: Long,
    val samples: SampleTable,
    val editList: EditList,
) {
    val isVideo: Boolean get() = handler == "vide"
    val isAudio: Boolean get() = handler == "soun"
    val sampleCount: Int get() = samples.sampleCount
}

class Mp4Movie(
    val timescale: Long,
    val durationUs: Long,
    val tracks: List<Mp4Track>,
) {
    val videoTrack: Mp4Track? get() = tracks.firstOrNull { it.isVideo }
}

/**
 * Parses the `moov` box of a non-fragmented MP4/MOV. Only box headers and sample tables are read,
 * so the cost does not depend on the size of the media data.
 */
object Mp4Parser {
    fun parse(source: SeekableSource): Mp4Movie {
        val top = source.boxes(0, source.size)
        if (top.find("moof") != null) throw Mp4FormatException("Fragmented MP4 is not supported")
        val moov = source.children(top.require("moov"))
        if (moov.find("mvex") != null) throw Mp4FormatException("Fragmented MP4 is not supported")

        val (movieTimescale, movieDuration) = source.body(moov.require("mvhd")).timescaleAndDuration()
        val tracks = moov.filter { it.type == "trak" }.map { parseTrack(source, it, movieTimescale) }
        return Mp4Movie(movieTimescale, ticksToUs(movieDuration, movieTimescale), tracks)
    }

    private fun parseTrack(
        source: SeekableSource,
        trak: Box,
        movieTimescale: Long,
    ): Mp4Track {
        val trakChildren = source.children(trak)
        val trackId = source.body(trakChildren.require("tkhd")).trackId()
        val editList =
            trakChildren
                .find("edts")
                ?.let { source.children(it).find("elst") }
                ?.let { source.body(it).editList() }
                .orEmpty()
                .let { EditList(movieTimescale, it) }

        val mdia = source.children(trakChildren.require("mdia"))
        val (timescale, duration) = source.body(mdia.require("mdhd")).timescaleAndDuration()
        val handler = source.body(mdia.require("hdlr")).handlerType()
        val stbl = source.children(source.children(mdia.require("minf")).require("stbl"))

        return Mp4Track(
            trackId = trackId,
            handler = handler,
            timescale = timescale,
            durationUs = ticksToUs(duration, timescale),
            samples =
                SampleTable(
                    timeToSample = source.body(stbl.require("stts")).runTable(signed = false),
                    compositionOffsets = stbl.find("ctts")?.let { source.body(it).runTable(signed = true) },
                    syncSamples = stbl.find("stss")?.let { source.body(it).syncSamples() },
                ),
            editList = editList,
        )
    }
}

/** Converts [ticks] in [timescale] to microseconds, rounding down, without overflowing for large values. */
fun ticksToUs(
    ticks: Long,
    timescale: Long,
): Long = Math.floorDiv(ticks, timescale) * US_PER_SECOND + Math.floorMod(ticks, timescale) * US_PER_SECOND / timescale

private const val US_PER_SECOND = 1_000_000L

// Creation + modification time in mvhd/mdhd/tkhd: two 32-bit fields in version 0, two 64-bit in version 1.
private const val TIMES_SIZE_V0 = 8
private const val TIMES_SIZE_V1 = 16
private const val UNKNOWN_DURATION_V0 = 0xFFFF_FFFFL

private fun ByteBuffer.skipCreationAndModificationTime(version: Int) = skip(if (version == 1) TIMES_SIZE_V1 else TIMES_SIZE_V0)

private fun ByteBuffer.timescaleAndDuration(): Pair<Long, Long> {
    val version = fullBoxVersion()
    skipCreationAndModificationTime(version)
    val timescale = uint32()
    val duration = if (version == 1) long else uint32().takeIf { it != UNKNOWN_DURATION_V0 } ?: -1L
    return Pair(timescale, duration)
}

private fun ByteBuffer.trackId(): Int {
    skipCreationAndModificationTime(fullBoxVersion())
    return int
}

private fun ByteBuffer.handlerType(): String {
    fullBoxVersion()
    int // pre_defined
    val bytes = ByteArray(FOURCC_SIZE).also { get(it) }
    return String(bytes, Charsets.ISO_8859_1)
}

private fun ByteBuffer.runTable(signed: Boolean): RunTable {
    fullBoxVersion()
    val entryCount = int
    val counts = IntArray(entryCount)
    val values = LongArray(entryCount)
    for (i in 0 until entryCount) {
        counts[i] = int
        // ctts offsets are signed in practice even in version 0 (ExoPlayer and FFmpeg read them that way).
        values[i] = if (signed) int.toLong() else uint32()
    }
    return RunTable(counts, values)
}

private fun ByteBuffer.syncSamples(): IntArray {
    fullBoxVersion()
    return IntArray(int) { int }
}

private fun ByteBuffer.editList(): List<EditListEntry> {
    val version = fullBoxVersion()
    return List(int) {
        val entry =
            if (version == 1) {
                EditListEntry(duration = long, mediaTime = long)
            } else {
                EditListEntry(duration = uint32(), mediaTime = int.toLong())
            }
        int // media_rate
        entry
    }
}
