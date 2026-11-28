package de.steppicrew.kerf.mp4

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.channels.WritableByteChannel

/** Samples of one output track in decode order, as growable parallel arrays (a track can hold millions). */
class SampleList {
    var size: Int = 0
        private set
    private var source = IntArray(INITIAL)
    private var offset = LongArray(INITIAL)
    private var length = IntArray(INITIAL)
    private var decode = LongArray(INITIAL)
    private var composition = IntArray(INITIAL)
    private var sync = BooleanArray(INITIAL)

    /** [decodeTime] is in the track's timescale; [compositionOffset] = presentation − decode time. */
    @Suppress("LongParameterList") // one sample's fields, appended in a hot loop without an object per sample
    fun add(
        sourceIndex: Int,
        fileOffset: Long,
        byteSize: Int,
        decodeTime: Long,
        compositionOffset: Int,
        isSync: Boolean,
    ) {
        if (size == source.size) grow()
        source[size] = sourceIndex
        offset[size] = fileOffset
        length[size] = byteSize
        decode[size] = decodeTime
        composition[size] = compositionOffset
        sync[size] = isSync
        size++
    }

    fun sourceIndex(i: Int): Int = source[i]

    fun fileOffset(i: Int): Long = offset[i]

    fun byteSize(i: Int): Int = length[i]

    fun decodeTime(i: Int): Long = decode[i]

    fun compositionOffset(i: Int): Int = composition[i]

    fun isSync(i: Int): Boolean = sync[i]

    private fun grow() {
        val n = source.size * 2
        source = source.copyOf(n)
        offset = offset.copyOf(n)
        length = length.copyOf(n)
        decode = decode.copyOf(n)
        composition = composition.copyOf(n)
        sync = sync.copyOf(n)
    }

    private companion object {
        const val INITIAL = 1024
    }
}

/**
 * A track to write. Presentation starts at [editMediaTime] (track ticks) and lasts [editDurationUs]:
 * a single edit list entry says so, the one form every player honours. [lastSampleDuration] is the
 * decode duration of the final sample, which no later sample implies.
 */
class OutputTrack(
    val boxes: TrackBoxes,
    val timescale: Long,
    val samples: SampleList,
    val lastSampleDuration: Long,
    val editMediaTime: Long,
    val editDurationUs: Long,
)

/** What the output keeps from the source besides its tracks: header boxes and all metadata. */
class MovieTemplate(
    val ftyp: ByteArray,
    val mvhd: ByteArray,
    val moovExtras: List<ByteArray>,
    val fileExtras: List<ByteArray>,
) {
    constructor(movie: Mp4Movie) : this(movie.ftyp, movie.mvhd, movie.moovExtras, movie.fileExtras)
}

class Mp4WriteCancelledException : Exception("Export cancelled")

/**
 * Writes a non-fragmented MP4: `ftyp`, `moov` (first, so playback can start before the whole file
 * is read), kept metadata, then one `mdat` with every sample copied byte for byte from [sources],
 * the tracks interleaved by decode time.
 */
class Mp4Writer(
    private val template: MovieTemplate,
    private val tracks: List<OutputTrack>,
    private val sources: List<SeekableSource>,
) {
    private val movieTimescale: Long = template.mvhd.mvhdTimescale()

    // Write order across tracks: entry n is sample orderSample[n] of track orderTrack[n].
    private val orderTrack: IntArray
    private val orderSample: IntArray

    // Each sample's byte offset within the mdat payload, per track.
    private val payloadOffsets: List<LongArray>
    private val dataSize: Long
    private val moov: ByteArray

    /** Total bytes [write] produces. */
    val fileSize: Long

    init {
        val total = tracks.sumOf { it.samples.size }
        orderTrack = IntArray(total)
        orderSample = IntArray(total)
        payloadOffsets = tracks.map { LongArray(it.samples.size) }
        var payload = 0L
        val next = IntArray(tracks.size)
        for (n in 0 until total) {
            val t = earliestTrack(next)
            val i = next[t]++
            orderTrack[n] = t
            orderSample[n] = i
            payloadOffsets[t][i] = payload
            payload += tracks[t].samples.byteSize(i)
        }
        dataSize = payload

        val head = template.ftyp.size + template.fileExtras.sumOf { it.size } + MDAT_HEADER
        // Box sizes don't depend on offset values, only on stco vs co64: measure, then build for real.
        val wide = head + buildMoov(0, wide = false).size + dataSize > UINT32_MAX
        val moovSize = buildMoov(0, wide).size
        moov = buildMoov(dataStart = head + moovSize.toLong(), wide = wide)
        fileSize = head + moov.size + dataSize
    }

    /**
     * Writes the file to [out]. [onProgress] gets the bytes written so far and returns false to
     * cancel, which throws [Mp4WriteCancelledException]; the caller deletes the partial file.
     */
    fun write(
        out: WritableByteChannel,
        onProgress: (written: Long, total: Long) -> Boolean = { _, _ -> true },
    ) {
        out.writeFully(template.ftyp)
        out.writeFully(moov)
        template.fileExtras.forEach { out.writeFully(it) }
        val mdatHeader =
            ByteBuffer
                .allocate(MDAT_HEADER)
                .putInt(1) // size 1: a 64-bit size follows, so the payload may exceed 4 GB
                .put("mdat".toByteArray(Charsets.ISO_8859_1))
                .putLong(MDAT_HEADER + dataSize)
        out.writeFully(mdatHeader.array())
        var written = fileSize - dataSize
        for (n in orderTrack.indices) {
            val samples = tracks[orderTrack[n]].samples
            val i = orderSample[n]
            sources[samples.sourceIndex(i)].copyTo(samples.fileOffset(i), samples.byteSize(i), out)
            written += samples.byteSize(i)
            if (!onProgress(written, fileSize)) throw Mp4WriteCancelledException()
        }
    }

    /** The track whose next sample has the earliest decode time, compared in µs across timescales. */
    private fun earliestTrack(next: IntArray): Int {
        var best = -1
        var bestUs = Long.MAX_VALUE
        tracks.forEachIndexed { t, track ->
            if (next[t] < track.samples.size) {
                val us = ticksToUs(track.samples.decodeTime(next[t]), track.timescale)
                if (us < bestUs) {
                    best = t
                    bestUs = us
                }
            }
        }
        return best
    }

    private fun buildMoov(
        dataStart: Long,
        wide: Boolean,
    ): ByteArray =
        BoxBuilder()
            .apply {
                box("moov") {
                    raw(template.mvhd.withDuration(movieDurationTicks(), MVHD_DURATION))
                    tracks.forEachIndexed { t, track -> trak(track, payloadOffsets[t], dataStart, wide) }
                    template.moovExtras.forEach { raw(it) }
                }
            }.toByteArray()

    private fun movieDurationTicks(): Long = tracks.maxOf { usToTicks(it.editDurationUs, movieTimescale) }

    private fun BoxBuilder.trak(
        track: OutputTrack,
        payloadOffsets: LongArray,
        dataStart: Long,
        wide: Boolean,
    ) = box("trak") {
        val boxes = track.boxes
        raw(boxes.tkhd.withDuration(usToTicks(track.editDurationUs, movieTimescale), TKHD_DURATION))
        box("edts") {
            fullBox("elst", 1) {
                out.writeInt(1)
                out.writeLong(usToTicks(track.editDurationUs, movieTimescale))
                out.writeLong(track.editMediaTime)
                out.writeInt(1 shl RATE_FRACTION_BITS) // media rate 1.0
            }
        }
        box("mdia") {
            raw(boxes.mdhd.withDuration(track.mediaDuration(), MDHD_DURATION))
            raw(boxes.hdlr)
            box("minf") {
                raw(boxes.mediaHeader)
                raw(boxes.dinf)
                box("stbl") { sampleTables(track, payloadOffsets, dataStart, wide) }
            }
        }
        boxes.extras.forEach { raw(it) }
    }

    private fun BoxBuilder.sampleTables(
        track: OutputTrack,
        payloadOffsets: LongArray,
        dataStart: Long,
        wide: Boolean,
    ) {
        val samples = track.samples
        val n = samples.size
        raw(track.boxes.stsd)
        runs("stts", 0, n) { i -> if (i + 1 < n) samples.decodeTime(i + 1) - samples.decodeTime(i) else track.lastSampleDuration }
        if ((0 until n).any { samples.compositionOffset(it) != 0 }) {
            val version = if ((0 until n).any { samples.compositionOffset(it) < 0 }) 1 else 0
            runs("ctts", version, n) { samples.compositionOffset(it).toLong() }
        }
        if ((0 until n).any { !samples.isSync(it) }) {
            val sync = (0 until n).filter { samples.isSync(it) }
            fullBox("stss", 0) {
                out.writeInt(sync.size)
                sync.forEach { out.writeInt(it + 1) }
            }
        }
        // One sample per chunk: the interleaved mdat needs an offset per sample anyway.
        fullBox("stsc", 0) {
            out.writeInt(1)
            out.writeInt(1) // first chunk
            out.writeInt(1) // samples per chunk
            out.writeInt(1) // sample description index
        }
        fullBox("stsz", 0) {
            out.writeInt(0)
            out.writeInt(n)
            for (i in 0 until n) out.writeInt(samples.byteSize(i))
        }
        fullBox(if (wide) "co64" else "stco", 0) {
            out.writeInt(n)
            for (i in 0 until n) {
                val offset = dataStart + payloadOffsets[i]
                if (wide) out.writeLong(offset) else out.writeInt(offset.toInt())
            }
        }
    }

    private fun OutputTrack.mediaDuration(): Long =
        if (samples.size == 0) 0 else samples.decodeTime(samples.size - 1) + lastSampleDuration - samples.decodeTime(0)

    private companion object {
        const val MDAT_HEADER = 16
        const val UINT32_MAX = 0xFFFF_FFFFL
        const val RATE_FRACTION_BITS = 16

        // Where the duration sits in each header box, after the 8-byte box header and 4-byte
        // version/flags, for version 0 / version 1.
        val MVHD_DURATION = DurationField(v0 = 24, v1 = 32)
        val TKHD_DURATION = DurationField(v0 = 28, v1 = 36)
        val MDHD_DURATION = DurationField(v0 = 24, v1 = 32)
    }
}

/** Byte position of a header box's duration field, which is 32 bits in version 0 and 64 in version 1. */
private class DurationField(
    val v0: Int,
    val v1: Int,
)

/** A copy of a header box with its duration replaced; a version-0 field saturates instead of overflowing. */
private fun ByteArray.withDuration(
    duration: Long,
    field: DurationField,
): ByteArray {
    val copy = copyOf()
    val buffer = ByteBuffer.wrap(copy)
    if (copy[BOX_HEADER].toInt() == 1) {
        buffer.putLong(field.v1, duration)
    } else {
        buffer.putInt(field.v0, duration.coerceAtMost(UINT32_MAX_VALUE).toInt())
    }
    return copy
}

/** Writes a run-length table (`stts`, `ctts`) of [count] per-sample values. */
private fun BoxBuilder.runs(
    type: String,
    version: Int,
    count: Int,
    value: (Int) -> Long,
) {
    val counts = mutableListOf<Int>()
    val values = mutableListOf<Long>()
    for (i in 0 until count) {
        val v = value(i)
        if (values.isNotEmpty() && values.last() == v) {
            counts[counts.lastIndex]++
        } else {
            counts += 1
            values += v
        }
    }
    fullBox(type, version) {
        out.writeInt(counts.size)
        counts.indices.forEach {
            out.writeInt(counts[it])
            out.writeInt(values[it].toInt())
        }
    }
}

fun usToTicks(
    us: Long,
    timescale: Long,
): Long = Math.floorDiv(us, US_PER_S) * timescale + Math.floorMod(us, US_PER_S) * timescale / US_PER_S

private const val US_PER_S = 1_000_000L
private const val UINT32_MAX_VALUE = 0xFFFF_FFFFL

private fun WritableByteChannel.writeFully(bytes: ByteArray) {
    val buffer = ByteBuffer.wrap(bytes)
    while (buffer.hasRemaining()) write(buffer)
}

private fun ByteArray.mvhdTimescale(): Long {
    val buffer = ByteBuffer.wrap(this, BOX_HEADER, size - BOX_HEADER)
    val version = buffer.fullBoxVersion()
    buffer.skip(if (version == 1) MVHD_TIMES_V1 else MVHD_TIMES_V0)
    return buffer.uint32()
}

private const val BOX_HEADER = 8
private const val MVHD_TIMES_V0 = 8
private const val MVHD_TIMES_V1 = 16

/** Builds boxes in memory: `box("moov") { … }` writes the body, then the header with its size. */
internal class BoxBuilder {
    private val bytes = ByteArrayOutputStream()
    val out = DataOutputStream(bytes)

    fun box(
        type: String,
        body: BoxBuilder.() -> Unit,
    ) {
        val inner = BoxBuilder().apply(body).toByteArray()
        out.writeInt(BOX_HEADER + inner.size)
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        out.write(inner)
    }

    fun fullBox(
        type: String,
        version: Int,
        body: BoxBuilder.() -> Unit,
    ) = box(type) {
        out.writeInt(version shl FLAG_BITS)
        body()
    }

    fun raw(bytes: ByteArray) = out.write(bytes)

    fun toByteArray(): ByteArray = bytes.toByteArray()

    private companion object {
        const val FLAG_BITS = 24
    }
}
