package de.steppicrew.kerf.mp4

import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.WritableByteChannel

/** Random-access byte source. The parser only reads box headers and sample tables, never `mdat`. */
interface SeekableSource {
    val size: Long

    /** Reads exactly [length] bytes at [position] into a new buffer, or throws [EOFException]. */
    fun read(
        position: Long,
        length: Int,
    ): ByteBuffer

    /** Fills [buffer] from [position] up to its limit, or throws [EOFException]; lets a caller reuse one buffer. */
    fun readInto(
        position: Long,
        buffer: ByteBuffer,
    ) {
        buffer.put(read(position, buffer.remaining()))
    }

    /** Copies [length] bytes at [position] to [target]; sources backed by a file override this to avoid copies. */
    fun copyTo(
        position: Long,
        length: Int,
        target: WritableByteChannel,
    ) {
        val buffer = read(position, length)
        while (buffer.hasRemaining()) target.write(buffer)
    }
}

/** Source backed by a [FileChannel], e.g. from a `ParcelFileDescriptor` on Android. */
class FileChannelSource(
    private val channel: FileChannel,
) : SeekableSource,
    Closeable {
    override val size: Long get() = channel.size()

    override fun close() = channel.close()

    override fun copyTo(
        position: Long,
        length: Int,
        target: WritableByteChannel,
    ) {
        // transferTo lets the kernel move the bytes file to file, which matters for multi-GB exports.
        var done = 0L
        while (done < length) {
            val n = channel.transferTo(position + done, length - done, target)
            if (n <= 0) throw EOFException("EOF at ${position + done}, wanted $length bytes from $position")
            done += n
        }
    }

    override fun read(
        position: Long,
        length: Int,
    ): ByteBuffer {
        val buffer = ByteBuffer.allocate(length)
        readInto(position, buffer)
        // Through Buffer: ByteBuffer's own flip() only exists from Android 11 (API 30) on.
        (buffer as Buffer).flip()
        return buffer
    }

    override fun readInto(
        position: Long,
        buffer: ByteBuffer,
    ) {
        val wanted = buffer.remaining()
        var pos = position
        while (buffer.hasRemaining()) {
            val n = channel.read(buffer, pos)
            if (n < 0) throw EOFException("EOF at $pos, wanted $wanted bytes from $position")
            pos += n
        }
    }

    companion object {
        fun open(file: File): FileChannelSource = FileChannelSource(RandomAccessFile(file, "r").channel)
    }
}

class ByteArraySource(
    private val bytes: ByteArray,
) : SeekableSource {
    override val size: Long get() = bytes.size.toLong()

    override fun read(
        position: Long,
        length: Int,
    ): ByteBuffer {
        if (position < 0 || position + length > bytes.size) {
            throw EOFException("EOF: wanted $length bytes at $position of ${bytes.size}")
        }
        return ByteBuffer.wrap(bytes, position.toInt(), length).slice()
    }
}
