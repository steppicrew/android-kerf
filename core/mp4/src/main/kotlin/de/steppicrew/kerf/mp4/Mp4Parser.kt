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

/** A track's `stbl`: timing, sync samples and where each sample's bytes are. */
class SampleTable(
    val timeToSample: RunTable,
    /** `ctts` composition offsets, or `null` if decode order equals presentation order. */
    val compositionOffsets: RunTable?,
    /** 1-based sync sample numbers from `stss`, or `null` if every sample is a sync sample. */
    val syncSamples: IntArray?,
    val layout: SampleLayout,
) {
    val sampleCount: Int get() = timeToSample.sampleCount.toInt()
}

/** Where each sample's bytes are in the file, from `stsz`, `stsc` and `stco`/`co64`. */
class SampleLayout(
    val sizes: IntArray,
    val offsets: LongArray,
)

/**
 * Boxes a remux copies unchanged (whole boxes, header included): they carry what Kerf must not
 * lose, e.g. the codec configuration and HDR metadata in `stsd`, the rotation matrix and creation
 * time in `tkhd`, and the track's own metadata.
 */
class TrackBoxes(
    val tkhd: ByteArray,
    val mdhd: ByteArray,
    val hdlr: ByteArray,
    /** `vmhd`, `smhd` or another media header from `minf`. */
    val mediaHeader: ByteArray,
    val dinf: ByteArray,
    val stsd: ByteArray,
    /** Other `trak` children, e.g. `udta` and `meta`; not `edts` (rebuilt) or `tref` (may point at dropped tracks). */
    val extras: List<ByteArray>,
)

class Mp4Track(
    val trackId: Int,
    /** Handler type, e.g. `vide` or `soun`. */
    val handler: String,
    val timescale: Long,
    val durationUs: Long,
    val samples: SampleTable,
    val editList: EditList,
    val boxes: TrackBoxes,
) {
    val isVideo: Boolean get() = handler == "vide"
    val isAudio: Boolean get() = handler == "soun"
    val sampleCount: Int get() = samples.sampleCount
}

class Mp4Movie(
    val timescale: Long,
    val durationUs: Long,
    val tracks: List<Mp4Track>,
    /** The source's `ftyp` and `mvhd` boxes, for a remux to start from. */
    val ftyp: ByteArray,
    val mvhd: ByteArray,
    /** Movie-level metadata a remux keeps: `moov` children like `udta` and `meta` (location, camera, …). */
    val moovExtras: List<ByteArray>,
    /** Top-level boxes besides `ftyp`, `moov`, `mdat` and padding, e.g. an XMP `uuid` or a `meta`. */
    val fileExtras: List<ByteArray>,
) {
    val videoTrack: Mp4Track? get() = tracks.firstOrNull { it.isVideo }
}

/**
 * Parses the `moov` box of a non-fragmented MP4/MOV. Only box headers and sample tables are read,
 * so the cost does not depend on the size of the media data.
 */
object Mp4Parser {
    private val MOOV_REBUILT = setOf("mvhd", "trak", "mvex")
    private val FILE_REBUILT = setOf("ftyp", "moov", "mdat", "free", "skip", "wide")
    private val TRAK_REBUILT = setOf("tkhd", "edts", "mdia", "tref")

    fun parse(source: SeekableSource): Mp4Movie {
        val top = source.boxes(0, source.size)
        if (top.find("moof") != null) throw Mp4FormatException("Fragmented MP4 is not supported")
        val moov = source.children(top.require("moov"))
        if (moov.find("mvex") != null) throw Mp4FormatException("Fragmented MP4 is not supported")

        val mvhd = moov.require("mvhd")
        val (movieTimescale, movieDuration) = source.body(mvhd).timescaleAndDuration()
        val tracks = moov.filter { it.type == "trak" }.map { parseTrack(source, it, movieTimescale) }
        return Mp4Movie(
            timescale = movieTimescale,
            durationUs = ticksToUs(movieDuration, movieTimescale),
            tracks = tracks,
            ftyp = top.find("ftyp")?.let { source.whole(it) } ?: ByteArray(0),
            mvhd = source.whole(mvhd),
            moovExtras = moov.filter { it.type !in MOOV_REBUILT }.map { source.whole(it) },
            fileExtras = top.filter { it.type !in FILE_REBUILT }.map { source.whole(it) },
        )
    }

    private fun parseTrack(
        source: SeekableSource,
        trak: Box,
        movieTimescale: Long,
    ): Mp4Track {
        val trakChildren = source.children(trak)
        val tkhd = trakChildren.require("tkhd")
        val trackId = source.body(tkhd).trackId()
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
        val minf = source.children(mdia.require("minf"))
        val stbl = source.children(minf.require("stbl"))
        val timeToSample = source.body(stbl.require("stts")).runTable(signed = false)
        val sampleCount = timeToSample.sampleCount.toInt()

        return Mp4Track(
            trackId = trackId,
            handler = handler,
            timescale = timescale,
            durationUs = ticksToUs(duration, timescale),
            samples =
                SampleTable(
                    timeToSample = timeToSample,
                    compositionOffsets = stbl.find("ctts")?.let { source.body(it).runTable(signed = true) },
                    syncSamples = stbl.find("stss")?.let { source.body(it).syncSamples() },
                    layout = sampleLayout(source, stbl, sampleCount),
                ),
            editList = editList,
            boxes =
                TrackBoxes(
                    tkhd = source.whole(tkhd),
                    mdhd = source.whole(mdia.require("mdhd")),
                    hdlr = source.whole(mdia.require("hdlr")),
                    mediaHeader = source.whole(minf.firstOrNull { it.type.endsWith("mhd") } ?: minf.require("vmhd")),
                    dinf = source.whole(minf.require("dinf")),
                    stsd = source.whole(stbl.require("stsd")),
                    extras = trakChildren.filter { it.type !in TRAK_REBUILT }.map { source.whole(it) },
                ),
        )
    }

    private fun sampleLayout(
        source: SeekableSource,
        stbl: List<Box>,
        sampleCount: Int,
    ): SampleLayout {
        val stsz = stbl.find("stsz")
        mp4Require(stsz != null) { "No stsz (stz2 is not supported)" }
        val sizes = source.body(stsz!!).sampleSizes()
        mp4Require(sizes.size == sampleCount) { "stsz has ${sizes.size} samples, stts $sampleCount" }
        val chunkOffsets =
            stbl.find("co64")?.let { source.body(it).chunkOffsets(wide = true) }
                ?: source.body(stbl.require("stco")).chunkOffsets(wide = false)
        val samplesPerChunk = source.body(stbl.require("stsc")).samplesPerChunk(chunkOffsets.size)
        val offsets = LongArray(sampleCount)
        var sample = 0
        for (chunk in chunkOffsets.indices) {
            var offset = chunkOffsets[chunk]
            repeat(samplesPerChunk[chunk]) {
                mp4Require(sample < sampleCount) { "stsc describes more samples than stsz" }
                offsets[sample] = offset
                offset += sizes[sample]
                sample++
            }
        }
        mp4Require(sample == sampleCount) { "stsc describes $sample samples, stsz $sampleCount" }
        return SampleLayout(sizes, offsets)
    }
}

/** Converts [ticks] in [timescale] to microseconds, rounding down, without overflowing for large values. */
fun ticksToUs(
    ticks: Long,
    timescale: Long,
): Long = Math.floorDiv(ticks, timescale) * US_PER_SECOND + Math.floorMod(ticks, timescale) * US_PER_SECOND / timescale

/**
 * The inverse of [ticksToUs]: the first tick at or after [us], so a time that [ticksToUs] rounded
 * down maps back to its own tick (exact while a tick is at least 1 µs, i.e. timescale ≤ 1 MHz).
 * Keyframe and frame times reach the edit as such rounded microseconds; rounding them down again
 * would land one tick before the keyframe, which then is not found.
 */
fun usToTicksUp(
    us: Long,
    timescale: Long,
): Long = Math.floorDiv(us, US_PER_SECOND) * timescale + Math.ceilDiv(Math.floorMod(us, US_PER_SECOND) * timescale, US_PER_SECOND)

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

private fun ByteBuffer.sampleSizes(): IntArray {
    fullBoxVersion()
    val uniformSize = int
    val count = int
    return if (uniformSize != 0) IntArray(count) { uniformSize } else IntArray(count) { int }
}

private fun ByteBuffer.chunkOffsets(wide: Boolean): LongArray {
    fullBoxVersion()
    return LongArray(int) { if (wide) long else uint32() }
}

/** Expands `stsc` runs to a sample count per chunk. */
private fun ByteBuffer.samplesPerChunk(chunkCount: Int): IntArray {
    fullBoxVersion()
    val entries = int
    val firstChunks = IntArray(entries)
    val counts = IntArray(entries)
    for (i in 0 until entries) {
        firstChunks[i] = int
        counts[i] = int
        int // sample_description_index; a remux keeps one stsd, which it requires to have one entry
    }
    val result = IntArray(chunkCount)
    for (i in 0 until entries) {
        val until = if (i + 1 < entries) firstChunks[i + 1] - 1 else chunkCount
        for (chunk in firstChunks[i] - 1 until until.coerceAtMost(chunkCount)) result[chunk] = counts[i]
    }
    return result
}
