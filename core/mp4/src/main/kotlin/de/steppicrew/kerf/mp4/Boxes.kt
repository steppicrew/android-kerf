package de.steppicrew.kerf.mp4

import java.nio.ByteBuffer

class Mp4FormatException(
    message: String,
) : Exception(message)

/** Like `require`, for malformed or unsupported files. */
internal inline fun mp4Require(
    value: Boolean,
    lazyMessage: () -> String,
) {
    if (!value) throw Mp4FormatException(lazyMessage())
}

/** An ISO BMFF box header. [end] is exclusive; the body is `[bodyStart, end)`. */
internal data class Box(
    val type: String,
    val start: Long,
    val bodyStart: Long,
    val end: Long,
) {
    val bodySize: Long get() = end - bodyStart
}

private const val HEADER_SIZE = 8
private const val LARGE_HEADER_SIZE = 16
private const val MAX_TABLE_BYTES = 256L * 1024 * 1024

/** Box headers directly inside `[start, end)`. Bodies are not read, so `mdat` costs nothing. */
internal fun SeekableSource.boxes(
    start: Long,
    end: Long,
): List<Box> {
    val result = mutableListOf<Box>()
    var pos = start
    while (end - pos >= HEADER_SIZE) {
        val header = read(pos, HEADER_SIZE)
        val size32 = header.int.toUInt().toLong()
        val type = fourCc(header.int)
        val box =
            when (size32) {
                // Size 0: the box extends to the end of its parent (in practice: a trailing mdat).
                0L -> Box(type, pos, pos + HEADER_SIZE, end)
                1L -> {
                    val size64 = read(pos + HEADER_SIZE, LARGE_HEADER_SIZE - HEADER_SIZE).long
                    Box(type, pos, pos + LARGE_HEADER_SIZE, pos + size64)
                }
                else -> Box(type, pos, pos + HEADER_SIZE, pos + size32)
            }
        if (box.end < box.bodyStart || box.end > end) {
            throw Mp4FormatException("Box '$type' at $pos overruns its parent (ends ${box.end}, parent $end)")
        }
        result += box
        pos = box.end
    }
    return result
}

internal fun SeekableSource.children(parent: Box): List<Box> = boxes(parent.bodyStart, parent.end)

internal fun List<Box>.find(type: String): Box? = firstOrNull { it.type == type }

internal fun List<Box>.require(type: String): Box = find(type) ?: throw Mp4FormatException("Missing '$type' box")

/** Reads a whole box body; meant for headers and sample tables, which are small compared to media data. */
internal fun SeekableSource.body(box: Box): ByteBuffer {
    if (box.bodySize > MAX_TABLE_BYTES) {
        throw Mp4FormatException("Box '${box.type}' too large to read: ${box.bodySize} bytes")
    }
    return read(box.bodyStart, box.bodySize.toInt())
}

/** A whole box, header included, for boxes copied unchanged into a remux. */
internal fun SeekableSource.whole(box: Box): ByteArray {
    val size = box.end - box.start
    if (size > MAX_TABLE_BYTES) throw Mp4FormatException("Box '${box.type}' too large to copy: $size bytes")
    return ByteArray(size.toInt()).also { read(box.start, size.toInt()).get(it) }
}

private const val FULL_BOX_FLAG_BITS = 24
internal const val FOURCC_SIZE = 4

private fun fourCc(value: Int): String = String(ByteBuffer.allocate(FOURCC_SIZE).putInt(value).array(), Charsets.ISO_8859_1)

/** Reads the FullBox version byte and skips the 24 flag bits. */
internal fun ByteBuffer.fullBoxVersion(): Int = int ushr FULL_BOX_FLAG_BITS

internal fun ByteBuffer.skip(bytes: Int) {
    position(position() + bytes)
}

internal fun ByteBuffer.uint32(): Long = int.toUInt().toLong()
