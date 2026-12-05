package de.steppicrew.kerf.mkv

import de.steppicrew.kerf.mp4.Mp4WriteCancelledException
import de.steppicrew.kerf.mp4.SeekableSource
import java.nio.ByteBuffer
import java.nio.channels.WritableByteChannel

/** What the output copies from the first source, and its new duration, chapters and tags. */
internal class MkvHeader(
    movie: MkvMovie,
    val durationTicks: Long,
    val chapters: ByteArray?,
    val tags: List<ByteArray>,
) {
    val docType = movie.docType
    val ebml = movie.ebmlHeader
    val scale = movie.timestampScale
    val infoChildren = movie.infoChildren
    val attachments = movie.attachments
}

/**
 * Writes a Matroska file: the EBML header, then a Segment of known size with a SeekHead, Info,
 * Tracks (copied), chapters, attachments and tags, the clusters, and Cues for every video
 * keyframe. A cluster starts at each video keyframe; frame data is copied byte for byte.
 */
class MkvWriter internal constructor(
    private val header: MkvHeader,
    private val tracks: List<OutTrack>,
    private val sources: List<SeekableSource>,
) {
    /** "matroska" or "webm", which decides the file extension and MIME type. */
    val docType: String get() = header.docType

    /** [frames] frames in interleaving order, from where the previous cluster ended. */
    private class Cluster(
        val time: Long,
        val frames: Int,
        val dataSize: Long,
        /** Whether it starts with a video keyframe, which gets a cue. */
        val cued: Boolean,
    )

    private val clusters: List<Cluster>
    private val head: ByteArray
    private val cues: ByteArray

    /** Total bytes [write] produces. */
    val fileSize: Long

    init {
        clusters = buildClusters()
        val metadata = metadataElements()
        // SeekHead entries use fixed-width positions, so its size is known before the positions are.
        val seekHeadSize = seekHead(metadata.map { it.first to 0L } + (Id.CUES to 0L)).size
        var position = seekHeadSize.toLong()
        val positions = mutableListOf<Pair<Int, Long>>()
        for ((id, bytes) in metadata) {
            positions += id to position
            position += bytes.size
        }
        val video = tracks.first { it.isVideo }
        val cuePoints = mutableListOf<Pair<Long, Long>>()
        for (cluster in clusters) {
            if (cluster.cued) cuePoints += cluster.time to position
            position += CLUSTER_HEADER + cluster.dataSize
        }
        positions += Id.CUES to position
        cues = cues(video.number, cuePoints)
        val segmentSize = position + cues.size
        head =
            EbmlWriter()
                .apply {
                    raw(header.ebml)
                    id(Id.SEGMENT)
                    size(segmentSize, SIZE_WIDTH)
                    raw(seekHead(positions))
                    metadata.forEach { raw(it.second) }
                }.toByteArray()
        fileSize = header.ebml.size + SEGMENT_HEADER + segmentSize
    }

    /**
     * Writes the file to [out]. [onProgress] gets the bytes written so far and returns false to
     * cancel, which throws [Mp4WriteCancelledException]; the caller deletes the partial file.
     */
    fun write(
        out: WritableByteChannel,
        onProgress: (written: Long, total: Long) -> Boolean = { _, _ -> true },
    ) {
        out.writeFully(head)
        var written = head.size.toLong()
        val order = Interleaving()
        for (cluster in clusters) {
            val clusterHead =
                EbmlWriter().apply {
                    id(Id.CLUSTER)
                    size(cluster.dataSize, SIZE_WIDTH)
                    uint(Id.TIMESTAMP, cluster.time)
                }
            out.writeFully(clusterHead.toByteArray())
            written += clusterHead.size
            repeat(cluster.frames) {
                val t = order.next()
                val frame = tracks[t].frames[order.index(t)]
                val blockHead = blockHeader(tracks[t], frame, cluster.time)
                out.writeFully(blockHead)
                sources[frame.sourceIndex].copyTo(frame.offset, frame.size, out)
                written += blockHead.size + frame.size
                if (!onProgress(written, fileSize)) throw Mp4WriteCancelledException()
            }
        }
        out.writeFully(cues)
    }

    /**
     * Walks all tracks' frames in interleaving order: by [OutFrame.order], then track. Each track's
     * order never decreases, so merging the tracks gives that order without sorting every frame.
     */
    private inner class Interleaving {
        private val next = IntArray(tracks.size)

        /** The track of the next frame; [index] then gives that frame's index. */
        fun next(): Int {
            var best = -1
            var bestOrder = Long.MAX_VALUE
            for (t in tracks.indices) {
                if (next[t] < tracks[t].frames.count) {
                    val order = tracks[t].frames[next[t]].order
                    if (best < 0 || order < bestOrder) {
                        best = t
                        bestOrder = order
                    }
                }
            }
            check(best >= 0) { "No frames left" }
            return best
        }

        /** The index of the frame [next] returned for track [t], moving past it. */
        fun index(t: Int): Int = next[t]++

        val hasNext: Boolean get() = tracks.indices.any { next[it] < tracks[it].frames.count }
    }

    /** All frames in interleaving order, grouped into clusters. */
    private fun buildClusters(): List<Cluster> {
        val result = mutableListOf<Cluster>()
        val order = Interleaving()
        var count = 0
        var cued = false
        var time = 0L
        var size = 0L
        while (order.hasNext) {
            val t = order.next()
            val track = tracks[t]
            val frame = track.frames[order.index(t)]
            val relative = frame.pts - time
            val split = count > 0 && ((track.isVideo && frame.key) || relative !in Short.MIN_VALUE..Short.MAX_VALUE)
            if (count == 0 || split) {
                if (count > 0) result += Cluster(time, count, size, cued)
                count = 0
                cued = track.isVideo && frame.key
                time = frame.pts
                size = EbmlWriter.elementSize(Id.TIMESTAMP, EbmlWriter.uintLength(time).toLong())
            }
            count++
            size += blockSize(track, frame)
        }
        if (count > 0) result += Cluster(time, count, size, cued)
        return result
    }

    private fun usesGroup(frame: OutFrame) = frame.duration >= 0

    private fun blockBodySize(
        track: OutTrack,
        frame: OutFrame,
    ): Long = EbmlWriter.sizeLength(track.number) + BLOCK_TIME_AND_FLAGS + frame.size.toLong()

    private fun blockSize(
        track: OutTrack,
        frame: OutFrame,
    ): Long {
        if (!usesGroup(frame)) return EbmlWriter.elementSize(Id.SIMPLE_BLOCK, blockBodySize(track, frame))
        return EbmlWriter.elementSize(Id.BLOCK_GROUP, groupDataSize(track, frame))
    }

    private fun groupDataSize(
        track: OutTrack,
        frame: OutFrame,
    ): Long =
        EbmlWriter.elementSize(Id.BLOCK, blockBodySize(track, frame)) +
            EbmlWriter.elementSize(Id.BLOCK_DURATION, EbmlWriter.uintLength(frame.duration).toLong())

    /** Everything of a frame's block before its data. */
    private fun blockHeader(
        track: OutTrack,
        frame: OutFrame,
        clusterTime: Long,
    ): ByteArray {
        val body = blockBodySize(track, frame)
        return EbmlWriter()
            .apply {
                if (usesGroup(frame)) {
                    // BlockDuration first, so the Block's data can be streamed last.
                    id(Id.BLOCK_GROUP)
                    size(groupDataSize(track, frame))
                    uint(Id.BLOCK_DURATION, frame.duration)
                    id(Id.BLOCK)
                } else {
                    id(Id.SIMPLE_BLOCK)
                }
                size(body)
                size(track.number) // a track number is a vint like a size
                val relative = (frame.pts - clusterTime).toInt()
                raw(bigEndian(relative.toLong(), Short.SIZE_BYTES))
                raw(byteArrayOf(if (frame.key && !usesGroup(frame)) KEY_FLAG else 0))
            }.toByteArray()
    }

    private fun metadataElements(): List<Pair<Int, ByteArray>> {
        val info =
            EbmlWriter().apply {
                master(Id.INFO) {
                    uint(Id.TIMESTAMP_SCALE, header.scale)
                    header.infoChildren.forEach { raw(it) }
                    float(Id.DURATION, header.durationTicks.toDouble())
                }
            }
        val trackList = EbmlWriter().apply { master(Id.TRACKS) { tracks.forEach { raw(it.entry) } } }
        return buildList {
            add(Id.INFO to info.toByteArray())
            add(Id.TRACKS to trackList.toByteArray())
            header.chapters?.let { add(Id.CHAPTERS to it) }
            header.attachments.forEach { add(Id.ATTACHMENTS to it) }
            header.tags.forEach { add(Id.TAGS to it) }
        }
    }

    private fun seekHead(entries: List<Pair<Int, Long>>): ByteArray =
        EbmlWriter()
            .apply {
                master(Id.SEEK_HEAD) {
                    for ((id, position) in entries) {
                        master(Id.SEEK) {
                            binary(Id.SEEK_ID, bigEndian(id.toLong(), EbmlWriter.idLength(id)))
                            uint(Id.SEEK_POSITION, position, SIZE_WIDTH)
                        }
                    }
                }
            }.toByteArray()

    private fun cues(
        videoTrack: Long,
        points: List<Pair<Long, Long>>,
    ): ByteArray =
        EbmlWriter()
            .apply {
                master(Id.CUES) {
                    for ((time, position) in points) {
                        master(Id.CUE_POINT) {
                            uint(Id.CUE_TIME, time)
                            master(Id.CUE_TRACK_POSITIONS) {
                                uint(Id.CUE_TRACK, videoTrack)
                                uint(Id.CUE_CLUSTER_POSITION, position)
                            }
                        }
                    }
                }
            }.toByteArray()

    private fun WritableByteChannel.writeFully(bytes: ByteArray) {
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) write(buffer)
    }

    private companion object {
        /** Segment and Cluster sizes and SeekHead positions use 8 bytes, so they can be known up front. */
        const val SIZE_WIDTH = 8
        const val CLUSTER_HEADER = 4 + SIZE_WIDTH
        const val SEGMENT_HEADER = 4 + SIZE_WIDTH
        const val BLOCK_TIME_AND_FLAGS = 3
        const val KEY_FLAG = 0x80.toByte()
    }
}
