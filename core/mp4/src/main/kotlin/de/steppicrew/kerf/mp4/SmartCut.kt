package de.steppicrew.kerf.mp4

import java.io.ByteArrayOutputStream

/**
 * The frames shown from a segment's start up to its next keyframe, encoded anew (smart cut), so the
 * segment need not start at a keyframe. [frames] are in presentation order, which is their decode
 * order (no B-frames), as Annex B NAL units; [parameterSets] are the encoder's SPS/PPS (and VPS),
 * Annex B too. The output carries them in-band: the encoder's in front of the first new frame, the
 * source's own again in front of the keyframe after the last, so the sample entry stays the source's.
 */
class ReencodedHead(
    val frames: List<ByteArray>,
    val parameterSets: List<ByteArray>,
)

/**
 * An H.264 or HEVC stream's NAL unit length size and its parameter sets (raw NAL units), from an
 * `avcC` / `hvcC` record: in MP4 inside the sample entry, in Matroska the track's CodecPrivate.
 */
class CodecConfig(
    val nalLengthSize: Int,
    val parameterSets: List<ByteArray>,
) {
    /** [head]'s frames as samples: length-prefixed, the encoder's parameter sets in front of the first. */
    fun samples(head: ReencodedHead): List<ByteArray> {
        val encoderSets = head.parameterSets.flatMap { annexBNals(it) }
        return head.frames.mapIndexed { i, frame ->
            val nals = annexBNals(frame)
            lengthPrefixed(if (i == 0) encoderSets + nals else nals, nalLengthSize)
        }
    }

    /** [sample] (length-prefixed) with this stream's own parameter sets in front: the keyframe after a head. */
    fun withParameterSets(sample: ByteArray): ByteArray = lengthPrefixed(parameterSets, nalLengthSize) + sample

    companion object {
        /** From an `avcC` record's payload (no box header), e.g. a Matroska `V_MPEG4/ISO/AVC` CodecPrivate. */
        fun fromAvcC(record: ByteArray): CodecConfig = avcConfig(record, 0, record.size)

        /** From an `hvcC` record's payload, e.g. a Matroska `V_MPEGH/ISO/HEVC` CodecPrivate. */
        fun fromHvcC(record: ByteArray): CodecConfig = hevcConfig(record, 0, record.size)
    }
}

/** The `avcC` or `hvcC` inside the first sample entry of [stsd] (a whole `stsd` box), or null. */
internal fun codecConfig(stsd: ByteArray): CodecConfig? {
    val entryEnd = if (stsd.size < STSD_ENTRY + BOX_HEADER) 0 else minOf(stsd.size, STSD_ENTRY + stsd.u32(STSD_ENTRY))
    var at = STSD_ENTRY + BOX_HEADER + VISUAL_ENTRY_FIELDS
    var config: CodecConfig? = null
    while (config == null && at + BOX_HEADER <= entryEnd) {
        val size = stsd.u32(at)
        if (size < BOX_HEADER || at + size > entryEnd) break
        config =
            when (String(stsd, at + Int.SIZE_BYTES, Int.SIZE_BYTES, Charsets.ISO_8859_1)) {
                "avcC" -> avcConfig(stsd, at + BOX_HEADER, at + size)
                "hvcC" -> hevcConfig(stsd, at + BOX_HEADER, at + size)
                else -> null
            }
        at += size
    }
    return config
}

private fun avcConfig(
    b: ByteArray,
    start: Int,
    end: Int,
): CodecConfig {
    val lengthSize = (b[start + AVCC_LENGTH_SIZE].toInt() and LENGTH_SIZE_MASK) + 1
    val sets = mutableListOf<ByteArray>()
    var at = start + AVCC_SPS_COUNT
    val spsCount = b[at++].toInt() and AVCC_SPS_COUNT_MASK
    repeat(spsCount) { at = readNal(b, at, end, sets) }
    val ppsCount = b[at++].toInt() and BYTE_MASK
    repeat(ppsCount) { at = readNal(b, at, end, sets) }
    return CodecConfig(lengthSize, sets)
}

private fun hevcConfig(
    b: ByteArray,
    start: Int,
    end: Int,
): CodecConfig {
    val lengthSize = (b[start + HVCC_LENGTH_SIZE].toInt() and LENGTH_SIZE_MASK) + 1
    val sets = mutableListOf<ByteArray>()
    var at = start + HVCC_ARRAYS
    val arrays = b[at++].toInt() and BYTE_MASK
    repeat(arrays) {
        at++ // array_completeness, NAL unit type
        val count = b.u16(at)
        at += 2
        repeat(count) { at = readNal(b, at, end, sets) }
    }
    return CodecConfig(lengthSize, sets)
}

private fun readNal(
    b: ByteArray,
    at: Int,
    end: Int,
    into: MutableList<ByteArray>,
): Int {
    val length = b.u16(at)
    mp4Require(at + 2 + length <= end) { "Parameter set runs past its box" }
    into += b.copyOfRange(at + 2, at + 2 + length)
    return at + 2 + length
}

/** The NAL units of an Annex B stream (start codes `00 00 01` or `00 00 00 01`), without them. */
internal fun annexBNals(data: ByteArray): List<ByteArray> {
    val starts = mutableListOf<Pair<Int, Int>>() // (start code position, payload position)
    var i = 0
    while (i + 2 < data.size) {
        if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
            val codeAt = if (i > 0 && data[i - 1].toInt() == 0) i - 1 else i
            starts += codeAt to i + START_CODE
            i += START_CODE
        } else {
            i++
        }
    }
    return starts
        .mapIndexed { n, (_, payload) ->
            val end = if (n + 1 < starts.size) starts[n + 1].first else data.size
            data.copyOfRange(payload, end)
        }.filter { it.isNotEmpty() }
}

/** [nals] as one MP4 sample: each prefixed with its length in [lengthSize] bytes. */
internal fun lengthPrefixed(
    nals: List<ByteArray>,
    lengthSize: Int,
): ByteArray {
    val out = ByteArrayOutputStream(nals.sumOf { it.size + lengthSize })
    for (nal in nals) {
        for (shift in (lengthSize - 1) downTo 0) out.write(nal.size ushr (shift * Byte.SIZE_BITS))
        out.write(nal)
    }
    return out.toByteArray()
}

// stsd: header 8, version/flags 4, entry count 4; then the entry's header 8 and 78 bytes of visual fields.
private const val STSD_ENTRY = 16
private const val BOX_HEADER = 8
private const val VISUAL_ENTRY_FIELDS = 78
private const val AVCC_LENGTH_SIZE = 4
private const val AVCC_SPS_COUNT = 5
private const val AVCC_SPS_COUNT_MASK = 0x1F
private const val HVCC_LENGTH_SIZE = 21
private const val HVCC_ARRAYS = 22
private const val LENGTH_SIZE_MASK = 0x03
private const val START_CODE = 3
private const val BYTE_MASK = 0xFF

private fun ByteArray.u16(at: Int): Int = (this[at].toInt() and BYTE_MASK shl Byte.SIZE_BITS) or (this[at + 1].toInt() and BYTE_MASK)

private fun ByteArray.u32(at: Int): Int = (u16(at) shl Short.SIZE_BITS) or u16(at + 2)
