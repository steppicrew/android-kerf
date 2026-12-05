package de.steppicrew.kerf.mkv

import de.steppicrew.kerf.mp4.SeekableSource
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.nio.Buffer
import java.nio.ByteBuffer

class MkvFormatException(
    message: String,
) : Exception(message)

internal inline fun mkvRequire(
    value: Boolean,
    lazyMessage: () -> String,
) {
    if (!value) throw MkvFormatException(lazyMessage())
}

/** Element IDs (with their length marker bits, as written) of the Matroska elements Kerf reads or writes. */
internal object Id {
    const val EBML = 0x1A45DFA3
    const val DOC_TYPE = 0x4282
    const val SEGMENT = 0x18538067
    const val SEEK_HEAD = 0x114D9B74
    const val SEEK = 0x4DBB
    const val SEEK_ID = 0x53AB
    const val SEEK_POSITION = 0x53AC
    const val INFO = 0x1549A966
    const val TIMESTAMP_SCALE = 0x2AD7B1
    const val DURATION = 0x4489
    const val SEGMENT_UID = 0x73A4
    const val PREV_UID = 0x3CB923
    const val NEXT_UID = 0x3EB923
    const val PREV_FILENAME = 0x3C83AB
    const val NEXT_FILENAME = 0x3E83BB
    const val TRACKS = 0x1654AE6B
    const val TRACK_ENTRY = 0xAE
    const val TRACK_NUMBER = 0xD7
    const val TRACK_TYPE = 0x83
    const val CODEC_ID = 0x86
    const val CODEC_PRIVATE = 0x63A2
    const val NAME = 0x536E
    const val LANGUAGE = 0x22B59C
    const val LANGUAGE_BCP47 = 0x22B59D
    const val AUDIO = 0xE1
    const val CHANNELS = 0x9F
    const val DEFAULT_DURATION = 0x23E383
    const val CONTENT_ENCODINGS = 0x6D80
    const val CLUSTER = 0x1F43B675
    const val TIMESTAMP = 0xE7
    const val SIMPLE_BLOCK = 0xA3
    const val BLOCK_GROUP = 0xA0
    const val BLOCK = 0xA1
    const val BLOCK_DURATION = 0x9B
    const val REFERENCE_BLOCK = 0xFB
    const val CUES = 0x1C53BB6B
    const val CUE_POINT = 0xBB
    const val CUE_TIME = 0xB3
    const val CUE_TRACK_POSITIONS = 0xB7
    const val CUE_TRACK = 0xF7
    const val CUE_CLUSTER_POSITION = 0xF1
    const val CHAPTERS = 0x1043A770
    const val EDITION_ENTRY = 0x45B9
    const val CHAPTER_ATOM = 0xB6
    const val CHAPTER_TIME_START = 0x91
    const val CHAPTER_TIME_END = 0x92
    const val TAGS = 0x1254C367
    const val TAG = 0x7373
    const val SIMPLE_TAG = 0x67C8
    const val TAG_NAME = 0x45A3
    const val ATTACHMENTS = 0x1941A469

    /** Children of a Segment; one of them ends a Cluster of unknown size. */
    val TOP_LEVEL = setOf(SEEK_HEAD, INFO, TRACKS, CLUSTER, CUES, CHAPTERS, TAGS, ATTACHMENTS)
}

internal const val UNKNOWN_SIZE = -1L

internal const val BYTE_MASK = 0xFF
private const val VINT_BITS = 7 // a vint carries 7 value bits per byte
private const val MAX_VINT_LENGTH = 8
private const val MAX_ID_LENGTH = 4

// Through Buffer: ByteBuffer's own position(Int) and limit(Int) only exist from Android 11 (API 30) on.
internal fun Buffer.setLimit(limit: Int) {
    limit(limit)
}

internal fun Buffer.setPosition(position: Int) {
    position(position)
}

internal fun Byte.unsigned(): Int = toInt() and BYTE_MASK

/** [value] as a big-endian unsigned integer of [length] bytes. */
internal fun bigEndian(
    value: Long,
    length: Int,
): ByteArray = ByteArray(length) { i -> (value ushr (Byte.SIZE_BITS * (length - 1 - i))).toByte() }

internal fun ByteArray.toUint(): Long = fold(0L) { acc, b -> (acc shl Byte.SIZE_BITS) or b.unsigned().toLong() }

/** The largest value a vint of [length] bytes holds; all ones means "unknown" for sizes. */
internal fun vintMax(length: Int): Long = (1L shl (VINT_BITS * length)) - 1

/** An element's header: [id], where its data starts, and its data [size] ([UNKNOWN_SIZE] if not given). */
internal class ElementHeader(
    val id: Int,
    val position: Long,
    val dataStart: Long,
    val size: Long,
) {
    val end: Long get() = dataStart + size
}

/** A variable-length integer: the value with the length marker removed, and its byte length. */
internal class Vint(
    val value: Long,
    val length: Int,
)

internal fun vintLength(first: Int): Int {
    val length = Integer.numberOfLeadingZeros(first and BYTE_MASK) - (Int.SIZE_BITS - Byte.SIZE_BITS) + 1
    mkvRequire(length in 1..MAX_VINT_LENGTH) { "Invalid EBML variable-length integer" }
    return length
}

/** Reads a vint from [buffer]; [keepMarker] keeps the length marker, as element IDs do. */
internal fun ByteBuffer.readVint(keepMarker: Boolean = false): Vint {
    val first = get().unsigned()
    val length = vintLength(first)
    var value = (if (keepMarker) first else first and (BYTE_MASK shr length)).toLong()
    repeat(length - 1) { value = (value shl Byte.SIZE_BITS) or get().unsigned().toLong() }
    return Vint(value, length)
}

/**
 * Reads element headers from a [SeekableSource]. Small reads go through a read-ahead window:
 * a file has tens of thousands of blocks, and a read per block header is slow on Android's
 * shared storage, while audio blocks and the headers between frames often share one window.
 */
internal class EbmlReader(
    val source: SeekableSource,
) {
    /** Asked once: for a file channel every query is a system call, through the media provider on shared storage. */
    val size: Long = source.size

    // One buffer for the whole parse: a new one per refill would allocate the file's size in garbage.
    private val window: ByteBuffer = ByteBuffer.allocate(WINDOW).also { it.setLimit(0) }
    private var windowStart = 0L

    /** [length] bytes at [position], at most up to the end of the file. */
    fun read(
        position: Long,
        length: Int,
    ): ByteBuffer {
        val available = minOf(length.toLong(), size - position).toInt()
        if (available > WINDOW) return source.read(position, available)
        val inWindow = position >= windowStart && position + available <= windowStart + window.limit()
        if (!inWindow) {
            windowStart = position
            window.clear()
            window.setLimit(minOf(WINDOW.toLong(), size - position).toInt())
            source.readInto(position, window)
            window.setLimit(window.position())
            window.setPosition(0)
        }
        val view = window.duplicate()
        view.setLimit((position - windowStart).toInt() + available)
        view.setPosition((position - windowStart).toInt())
        return view.slice()
    }

    fun header(position: Long): ElementHeader {
        val buffer = read(position, MAX_HEADER)
        val id = buffer.readVint(keepMarker = true)
        mkvRequire(id.length <= MAX_ID_LENGTH) { "Invalid element ID at $position" }
        val size = buffer.readVint()
        val unknown = size.value == vintMax(size.length)
        val dataStart = position + id.length + size.length
        return ElementHeader(id.value.toInt(), position, dataStart, if (unknown) UNKNOWN_SIZE else size.value)
    }

    /** The header at [position], or null at the end of a truncated file. */
    fun headerOrNull(position: Long): ElementHeader? =
        try {
            header(position)
        } catch (_: EOFException) {
            null
        }

    /** The children of the element with data `[start, end)`. */
    fun children(
        start: Long,
        end: Long,
    ): Sequence<ElementHeader> =
        sequence {
            var position = start
            while (position < end) {
                // A truncated file: keep what was complete.
                val child = headerOrNull(position)
                if (child == null || child.size == UNKNOWN_SIZE || child.end > end) return@sequence
                yield(child)
                position = child.end
            }
        }

    fun bytes(element: ElementHeader): ByteArray = array(element.dataStart, element.size.toInt())

    /** The whole element, header included, for copying it verbatim. */
    fun raw(element: ElementHeader): ByteArray = array(element.position, (element.end - element.position).toInt())

    fun uint(element: ElementHeader): Long = bytes(element).toUint()

    fun float(element: ElementHeader): Double {
        val bytes = ByteBuffer.wrap(bytes(element))
        return when (element.size) {
            0L -> 0.0
            Float.SIZE_BYTES.toLong() -> bytes.float.toDouble()
            Double.SIZE_BYTES.toLong() -> bytes.double
            else -> throw MkvFormatException("Invalid float size ${element.size}")
        }
    }

    fun string(element: ElementHeader): String = String(bytes(element), Charsets.UTF_8).trimEnd('\u0000')

    private fun array(
        position: Long,
        length: Int,
    ): ByteArray {
        val buffer = read(position, length)
        if (buffer.remaining() < length) throw EOFException("EOF: wanted $length bytes at $position")
        return ByteArray(length).also { buffer.get(it) }
    }

    private companion object {
        const val MAX_HEADER = 12
        const val WINDOW = 64 * 1024
    }
}

/** An element tree parsed from bytes, for the few parts Kerf rewrites (chapters, tags). */
internal class Element(
    val id: Int,
    val data: ByteArray,
    val children: List<Element>?,
) {
    fun child(id: Int): Element? = children?.firstOrNull { it.id == id }

    val uint: Long get() = data.toUint()

    val string: String get() = String(data, Charsets.UTF_8).trimEnd('\u0000')

    fun withChildren(children: List<Element>) = Element(id, data, children)

    fun write(out: EbmlWriter) {
        if (children == null) out.binary(id, data) else out.master(id) { children.forEach { it.write(this) } }
    }

    companion object {
        /** Parses [bytes] as a sequence of elements, descending into those listed in [masters]. */
        fun parse(
            bytes: ByteArray,
            masters: Set<Int>,
        ): List<Element> {
            val buffer = ByteBuffer.wrap(bytes)
            val elements = mutableListOf<Element>()
            while (buffer.hasRemaining()) {
                val id = buffer.readVint(keepMarker = true).value.toInt()
                val size = buffer.readVint().value.toInt()
                mkvRequire(size <= buffer.remaining()) { "Element ${"%x".format(id)} overruns its parent" }
                val data = ByteArray(size).also { buffer.get(it) }
                elements += Element(id, data, if (id in masters) parse(data, masters) else null)
            }
            return elements
        }
    }
}

/** Builds EBML bytes. Sizes are written in their shortest form, unless a fixed length is asked for. */
internal class EbmlWriter {
    private val out = ByteArrayOutputStream()

    val size: Int get() = out.size()

    fun toByteArray(): ByteArray = out.toByteArray()

    fun raw(bytes: ByteArray) = out.write(bytes)

    fun id(id: Int) {
        out.write(bigEndian(id.toLong(), idLength(id)))
    }

    fun size(
        value: Long,
        length: Int = sizeLength(value),
    ) {
        out.write(bigEndian(value or (vintMax(length) + 1), length))
    }

    fun binary(
        id: Int,
        data: ByteArray,
    ) {
        id(id)
        size(data.size.toLong())
        out.write(data)
    }

    /** An unsigned integer, in [length] bytes or the fewest that hold it. */
    fun uint(
        id: Int,
        value: Long,
        length: Int = uintLength(value),
    ) {
        binary(id, bigEndian(value, length))
    }

    fun float(
        id: Int,
        value: Double,
    ) = binary(id, ByteBuffer.allocate(Double.SIZE_BYTES).putDouble(value).array())

    fun master(
        id: Int,
        content: EbmlWriter.() -> Unit,
    ) = binary(id, EbmlWriter().apply(content).toByteArray())

    companion object {
        fun idLength(id: Int): Int = Math.ceilDiv(Int.SIZE_BITS - Integer.numberOfLeadingZeros(id), Byte.SIZE_BITS)

        /** Bytes a size vint needs; all-ones is reserved for "unknown". */
        fun sizeLength(value: Long): Int = (1..MAX_VINT_LENGTH).first { value < vintMax(it) }

        fun uintLength(value: Long): Int =
            maxOf(1, Math.ceilDiv(Long.SIZE_BITS - java.lang.Long.numberOfLeadingZeros(value), Byte.SIZE_BITS))

        /** Bytes of an element with [dataSize] bytes of data. */
        fun elementSize(
            id: Int,
            dataSize: Long,
        ): Long = idLength(id) + sizeLength(dataSize) + dataSize
    }
}
