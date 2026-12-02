package de.steppicrew.kerf.mp4

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** Builds minimal MP4 byte layouts for parser tests: just enough boxes, no real media. */
internal fun box(
    type: String,
    vararg children: ByteArray,
): ByteArray = box(type, children.fold(ByteArray(0)) { acc, b -> acc + b })

internal fun box(
    type: String,
    body: ByteArray,
): ByteArray =
    bytes {
        writeInt(8 + body.size)
        writeBytes(type)
        write(body)
    }

/** A box with a 64-bit `largesize` header. */
internal fun largeBox(
    type: String,
    body: ByteArray,
): ByteArray =
    bytes {
        writeInt(1)
        writeBytes(type)
        writeLong(16L + body.size)
        write(body)
    }

internal fun fullBox(
    type: String,
    version: Int,
    body: DataOutputStream.() -> Unit,
): ByteArray = box(type, bytes { writeInt(version shl 24) }.plus(bytes(body)))

internal fun bytes(block: DataOutputStream.() -> Unit): ByteArray =
    ByteArrayOutputStream().also { DataOutputStream(it).block() }.toByteArray()

internal data class TestTrack(
    val handler: String = "vide",
    val timescale: Int = 1000,
    val trackId: Int = 1,
    /** (count, delta) runs. */
    val stts: List<Pair<Int, Int>>,
    /** (count, offset) runs, or null for no `ctts`. */
    val ctts: List<Pair<Int, Int>>? = null,
    /** 1-based sync sample numbers, or null for no `stss`. */
    val stss: List<Int>? = null,
    /** (duration in movie timescale, media time) entries, or null for no `edts`. */
    val elst: List<Pair<Long, Long>>? = null,
    /** Per-sample sizes; null: 100 bytes each. */
    val sizes: List<Int>? = null,
    /** `stsc` as (first chunk, samples per chunk); null: one chunk with all samples. */
    val stsc: List<Pair<Int, Int>>? = null,
    /** Chunk offsets; null: one chunk at 1000. */
    val chunkOffsets: List<Long>? = null,
    /** Write `co64` instead of `stco`. */
    val co64: Boolean = false,
    /** The `tkhd` transformation matrix (rotation): 9 values. */
    val matrix: List<Int> = List(9) { 0 },
)

internal val TestTrack.sampleCount: Int get() = stts.sumOf { it.first }

/** Opaque sample description: a remux copies it byte for byte. */
internal val testStsd: ByteArray =
    fullBox("stsd", 0) {
        writeInt(1)
        write(box("avc1", ByteArray(8) { it.toByte() }))
    }

internal fun trak(t: TestTrack): ByteArray {
    val tkhd =
        fullBox("tkhd", 0) {
            writeInt(0) // creation
            writeInt(0) // modification
            writeInt(t.trackId)
            writeInt(0) // reserved
            writeInt(0) // duration
            write(ByteArray(8 + 2 + 2 + 2 + 2)) // reserved, layer, alternate group, volume, reserved
            t.matrix.forEach(::writeInt)
            writeInt(0) // width
            writeInt(0) // height
        }
    return box("trak", *listOfNotNull(tkhd, edts(t), mdia(t)).toTypedArray())
}

private fun edts(t: TestTrack): ByteArray? =
    t.elst?.let { entries ->
        box(
            "edts",
            fullBox("elst", 1) {
                writeInt(entries.size)
                entries.forEach { (duration, mediaTime) ->
                    writeLong(duration)
                    writeLong(mediaTime)
                    writeInt(1 shl 16) // media rate 1.0
                }
            },
        )
    }

private fun stbl(t: TestTrack): ByteArray {
    val tables =
        listOfNotNull(
            fullBox("stts", 0) {
                writeInt(t.stts.size)
                t.stts.forEach { (count, delta) ->
                    writeInt(count)
                    writeInt(delta)
                }
            },
            t.ctts?.let { runs ->
                fullBox("ctts", 0) {
                    writeInt(runs.size)
                    runs.forEach { (count, offset) ->
                        writeInt(count)
                        writeInt(offset)
                    }
                }
            },
            t.stss?.let { sync ->
                fullBox("stss", 0) {
                    writeInt(sync.size)
                    sync.forEach { writeInt(it) }
                }
            },
        )
    return box("stbl", *(tables + layoutBoxes(t)).toTypedArray())
}

private fun layoutBoxes(t: TestTrack): List<ByteArray> {
    val sizes = t.sizes ?: List(t.sampleCount) { 100 }
    val stsc = t.stsc ?: listOf(1 to t.sampleCount)
    val offsets = t.chunkOffsets ?: listOf(1000L)
    return listOf(
        testStsd,
        fullBox("stsz", 0) {
            writeInt(0)
            writeInt(sizes.size)
            sizes.forEach { writeInt(it) }
        },
        fullBox("stsc", 0) {
            writeInt(stsc.size)
            stsc.forEach { (first, count) ->
                writeInt(first)
                writeInt(count)
                writeInt(1)
            }
        },
        fullBox(if (t.co64) "co64" else "stco", 0) {
            writeInt(offsets.size)
            offsets.forEach { if (t.co64) writeLong(it) else writeInt(it.toInt()) }
        },
    )
}

private fun mdia(t: TestTrack): ByteArray {
    val duration = t.stts.sumOf { (count, delta) -> count * delta }
    return box(
        "mdia",
        fullBox("mdhd", 0) {
            writeInt(0) // creation
            writeInt(0) // modification
            writeInt(t.timescale)
            writeInt(duration)
            writeInt(0) // language + pre_defined
        },
        fullBox("hdlr", 0) {
            writeInt(0)
            writeBytes(t.handler)
            repeat(3) { writeInt(0) }
            writeByte(0)
        },
        box(
            "minf",
            if (t.handler == "soun") fullBox("smhd", 0) { writeInt(0) } else fullBox("vmhd", 0) { writeLong(0) },
            box("dinf", fullBox("dref", 0) { writeInt(0) }),
            stbl(t),
        ),
    )
}

internal fun moov(
    vararg tracks: TestTrack,
    movieTimescale: Int = 1000,
): ByteArray =
    box(
        "moov",
        fullBox("mvhd", 0) {
            writeInt(0) // creation
            writeInt(0) // modification
            writeInt(movieTimescale)
            writeInt(0) // duration
            write(ByteArray(4 + 2 + 10 + 36 + 24)) // rate, volume, reserved, matrix, pre_defined
            writeInt(tracks.size + 1) // next_track_ID
        },
        *tracks.map { trak(it) }.toTypedArray(),
    )

internal val ftyp: ByteArray = box("ftyp", bytes { writeBytes("isom") })
