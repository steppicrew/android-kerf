package de.steppicrew.kerf.mkv

import de.steppicrew.kerf.mp4.SeekableSource
import java.nio.ByteBuffer
import java.util.BitSet

/** Track types from the Matroska spec. */
object TrackType {
    const val VIDEO = 1
    const val AUDIO = 2
    const val SUBTITLE = 17
    const val METADATA = 33
}

/**
 * One track's frames in file (decode) order. Laced blocks are split into their frames, so every
 * entry is one frame with its own time. Times are in the segment's timestamp ticks.
 */
class MkvFrames internal constructor(
    val pts: LongArray,
    val offsets: LongArray,
    val sizes: IntArray,
    val key: BitSet,
    /** Only if a frame has a BlockDuration: few tracks do, and audio can have millions of frames. */
    private val durations: LongArray?,
) {
    val count: Int get() = pts.size

    /** Frame [i]'s BlockDuration, else -1. */
    fun duration(i: Int): Long = durations?.get(i) ?: -1
}

class MkvTrack internal constructor(
    val number: Long,
    val type: Int,
    val codecId: String,
    val codecPrivate: ByteArray?,
    /** Language as BCP 47 or ISO 639-2 ("eng" if the file says nothing, as the spec defaults). */
    val language: String,
    val name: String?,
    val channels: Int?,
    /** The whole TrackEntry element, copied to the output as is. */
    val entry: ByteArray,
    val frames: MkvFrames,
) {
    val isVideo: Boolean get() = type == TrackType.VIDEO
    val isAudio: Boolean get() = type == TrackType.AUDIO
}

class MkvMovie internal constructor(
    val docType: String,
    internal val ebmlHeader: ByteArray,
    /** Info's children, verbatim, except the scale and duration (the writer sets them) and the UIDs and links to other files. */
    internal val infoChildren: List<ByteArray>,
    /** Nanoseconds per timestamp tick. */
    val timestampScale: Long,
    private val durationTicks: Double?,
    val tracks: List<MkvTrack>,
    internal val chapters: ByteArray?,
    internal val tags: List<ByteArray>,
    internal val attachments: List<ByteArray>,
) {
    val videoTrack: MkvTrack? get() = tracks.firstOrNull { it.isVideo }

    fun ticksToUs(ticks: Long): Long = Math.floorDiv(ticks * timestampScale, NS_PER_US)

    /** The smallest tick count at or after [us]: the inverse of [ticksToUs] for times taken from it. */
    fun usToTicks(us: Long): Long = Math.ceilDiv(us * NS_PER_US, timestampScale)

    val durationUs: Long
        get() {
            durationTicks?.let { return (it * timestampScale / NS_PER_US).toLong() }
            val end = tracks.maxOfOrNull { track -> track.frames.pts.maxOrNull() ?: 0 } ?: 0
            return ticksToUs(end)
        }

    /** Keyframe presentation times of the video track in µs, ascending. */
    fun keyframeTimesUs(): LongArray {
        val video = requireNotNull(videoTrack) { "No video track" }.frames
        return (0 until video.count)
            .filter { video.key[it] }
            .map { ticksToUs(video.pts[it]) }
            .sorted()
            .toLongArray()
    }

    /**
     * Where the video ends: after its last frame, which is where an export of all of it ends too.
     * The segment's Duration may also count audio or subtitles that run on after the picture.
     */
    fun videoEndUs(): Long {
        val pts = requireNotNull(videoTrack) { "No video track" }.frames.pts
        if (pts.isEmpty()) return 0
        val first = pts.min()
        val last = pts.max()
        val frame = if (pts.size > 1) (last - first) / (pts.size - 1) else 0
        return ticksToUs(last + frame)
    }

    /** Every video frame's presentation time in µs, ascending. */
    fun frameTimesUs(): LongArray =
        requireNotNull(videoTrack) { "No video track" }
            .frames.pts
            .map { ticksToUs(it) }
            .sorted()
            .toLongArray()

    private companion object {
        const val NS_PER_US = 1000L
    }
}

/**
 * Reads a Matroska or WebM file's structure: header elements, and every block's header in the
 * clusters (never the frame data). Cues are not needed: the blocks themselves say which frames
 * are keyframes.
 */
object MkvParser {
    private const val DEFAULT_TIMESTAMP_SCALE = 1_000_000L

    /** Whether [source] starts with an EBML header, as Matroska and WebM files do. */
    fun isMatroska(source: SeekableSource): Boolean = source.size >= Int.SIZE_BYTES && source.read(0, Int.SIZE_BYTES).int == Id.EBML

    /** Which tracks' frames [parse] collects. */
    enum class Frames {
        /** Every track's, for an export. */
        ALL,

        /**
         * Only the first video track's: opening a video needs nothing else, and audio such as TrueHD
         * (1200 frames a second) would take far more memory than the video.
         */
        VIDEO,

        /** None: only the header elements, e.g. to list the tracks. Stops at the first Cluster. */
        NONE,
    }

    fun parse(
        source: SeekableSource,
        frames: Frames = Frames.ALL,
    ): MkvMovie {
        val reader = EbmlReader(source)
        val ebml = reader.header(0)
        mkvRequire(ebml.id == Id.EBML) { "Not a Matroska file" }
        val docType = reader.children(ebml.dataStart, ebml.end).firstOrNull { it.id == Id.DOC_TYPE }?.let(reader::string) ?: "matroska"
        mkvRequire(docType == "matroska" || docType == "webm") { "Unsupported EBML document type $docType" }
        val segment = reader.header(ebml.end)
        mkvRequire(segment.id == Id.SEGMENT) { "No Segment after the EBML header" }
        val end = if (segment.size == UNKNOWN_SIZE) reader.size else minOf(segment.end, reader.size)
        return SegmentReader(reader, docType, reader.raw(ebml), frames).read(segment.dataStart, end)
    }

    private class SegmentReader(
        val reader: EbmlReader,
        val docType: String,
        val ebmlHeader: ByteArray,
        val wanted: Frames,
    ) {
        /** With [Frames.VIDEO], the one track whose frames are collected, once Tracks has been read. */
        var onlyTrack: Long? = null
        var scale = DEFAULT_TIMESTAMP_SCALE
        var durationTicks: Double? = null
        val info = mutableListOf<ByteArray>()
        val entries = mutableListOf<Pair<Long, ElementHeader>>()
        val frames = HashMap<Long, FrameBuilder>()
        var chapters: ByteArray? = null
        val tags = mutableListOf<ByteArray>()
        val attachments = mutableListOf<ByteArray>()

        fun read(
            start: Long,
            end: Long,
        ): MkvMovie {
            var position = start
            while (position < end) {
                val element = reader.header(position)
                // A cluster of unknown size can only be skipped by reading it; without frames, stop there.
                val stop = if (element.id == Id.CLUSTER) wanted == Frames.NONE else element.size == UNKNOWN_SIZE
                if (stop) break
                position = if (element.id == Id.CLUSTER) cluster(element, end) else header(element)
            }
            mkvRequire(entries.isNotEmpty()) { "No tracks" }
            val tracks = entries.map { (number, entry) -> track(number, entry) }
            return MkvMovie(docType, ebmlHeader, info, scale, durationTicks, tracks, chapters, tags, attachments)
        }

        /** Reads a top-level element other than a Cluster; returns where the next one starts. */
        fun header(element: ElementHeader): Long {
            when (element.id) {
                Id.INFO -> info(element)
                Id.TRACKS -> tracks(element)
                Id.CHAPTERS -> chapters = reader.raw(element)
                Id.TAGS -> tags += reader.raw(element)
                Id.ATTACHMENTS -> attachments += reader.raw(element)
            }
            return element.end
        }

        fun track(
            number: Long,
            entry: ElementHeader,
        ): MkvTrack {
            val fields = reader.children(entry.dataStart, entry.end).associateBy { it.id }
            val defaultDuration = fields[Id.DEFAULT_DURATION]?.let(reader::uint)
            return MkvTrack(
                number = number,
                type = fields[Id.TRACK_TYPE]?.let(reader::uint)?.toInt() ?: 0,
                codecId = fields[Id.CODEC_ID]?.let(reader::string).orEmpty(),
                codecPrivate = fields[Id.CODEC_PRIVATE]?.let(reader::bytes),
                language = (fields[Id.LANGUAGE_BCP47] ?: fields[Id.LANGUAGE])?.let(reader::string) ?: "eng",
                name = fields[Id.NAME]?.let(reader::string)?.takeIf { it.isNotBlank() },
                channels =
                    fields[Id.AUDIO]?.let { audio ->
                        reader
                            .children(audio.dataStart, audio.end)
                            .firstOrNull { it.id == Id.CHANNELS }
                            ?.let(reader::uint)
                            ?.toInt()
                    },
                entry = reader.raw(entry),
                frames = (frames[number] ?: FrameBuilder()).build(defaultDuration?.let { it.toDouble() / scale }),
            )
        }

        fun info(element: ElementHeader) {
            for (child in reader.children(element.dataStart, element.end)) {
                when (child.id) {
                    Id.TIMESTAMP_SCALE -> scale = reader.uint(child).also { mkvRequire(it > 0) { "Timestamp scale 0" } }
                    Id.DURATION -> durationTicks = reader.float(child)
                    Id.SEGMENT_UID, Id.PREV_UID, Id.NEXT_UID, Id.PREV_FILENAME, Id.NEXT_FILENAME -> Unit
                    else -> info += reader.raw(child)
                }
            }
        }

        fun tracks(element: ElementHeader) {
            for (entry in reader.children(element.dataStart, element.end).filter { it.id == Id.TRACK_ENTRY }) {
                val number = reader.children(entry.dataStart, entry.end).firstOrNull { it.id == Id.TRACK_NUMBER }?.let(reader::uint)
                mkvRequire(number != null) { "Track without number" }
                entries += number!! to entry
                val type = reader.children(entry.dataStart, entry.end).firstOrNull { it.id == Id.TRACK_TYPE }?.let(reader::uint)
                if (wanted == Frames.VIDEO && onlyTrack == null && type == TrackType.VIDEO.toLong()) onlyTrack = number
            }
        }

        /** Reads a Cluster's blocks; returns where the next top-level element starts. */
        fun cluster(
            cluster: ElementHeader,
            segmentEnd: Long,
        ): Long {
            val end = if (cluster.size == UNKNOWN_SIZE) segmentEnd else minOf(cluster.end, segmentEnd)
            var time = 0L
            var position = cluster.dataStart
            var next: Long? = null
            while (next == null && position < end) {
                val child = reader.headerOrNull(position)
                next =
                    when {
                        // A truncated file: keep what was complete.
                        child == null || (child.size != UNKNOWN_SIZE && child.end > reader.size) -> segmentEnd
                        // A cluster of unknown size ends where the next top-level element begins.
                        child.id in Id.TOP_LEVEL || child.size == UNKNOWN_SIZE -> position
                        else -> {
                            time = clusterChild(child, time)
                            position = child.end
                            null
                        }
                    }
            }
            return next ?: end
        }

        /** Reads one child of a Cluster; returns the cluster's time, which a Timestamp child sets. */
        fun clusterChild(
            child: ElementHeader,
            time: Long,
        ): Long {
            when (child.id) {
                Id.TIMESTAMP -> return reader.uint(child)
                Id.SIMPLE_BLOCK -> block(child.dataStart, child.size, time, group = null)
                Id.BLOCK_GROUP -> group(child, time)
            }
            return time
        }

        /** What a BlockGroup says about its Block: a keyframe unless it references another, and its duration. */
        class Group(
            val key: Boolean,
            val duration: Long,
        )

        fun group(
            group: ElementHeader,
            clusterTime: Long,
        ) {
            var block: ElementHeader? = null
            var duration = -1L
            var referenced = false
            for (child in reader.children(group.dataStart, group.end)) {
                when (child.id) {
                    Id.BLOCK -> block = child
                    Id.BLOCK_DURATION -> duration = reader.uint(child)
                    Id.REFERENCE_BLOCK -> referenced = true
                }
            }
            block?.let { block(it.dataStart, it.size, clusterTime, Group(key = !referenced, duration = duration)) }
        }

        fun block(
            start: Long,
            size: Long,
            clusterTime: Long,
            group: Group?,
        ) {
            val duration = group?.duration ?: -1
            val head = reader.read(start, minOf(size, BLOCK_HEAD).toInt())
            val track = head.readVint().value
            if (onlyTrack != null && track != onlyTrack) return
            val time = clusterTime + head.short
            val flags = head.get().unsigned()
            val key = group?.key ?: (flags and FLAG_KEY != 0)
            val builder = frames.getOrPut(track) { FrameBuilder() }
            val lacing = flags and LACING_MASK
            if (lacing == 0) {
                builder.add(time, start + head.position(), (size - head.position()).toInt(), key, duration)
                return
            }
            // Laced: a frame count and the frame sizes follow; the header may be longer than first read.
            val laced = reader.read(start, minOf(size, LACE_HEAD).toInt())
            laced.setPosition(head.position())
            val count = laced.get().unsigned() + 1
            val sizes = laceSizes(laced, lacing, count, size)
            var offset = start + laced.position()
            builder.laced(count)
            sizes.forEach { frameSize ->
                builder.add(time, offset, frameSize, key, if (duration >= 0) duration / count else -1)
                offset += frameSize
            }
        }

        fun laceSizes(
            buffer: ByteBuffer,
            lacing: Int,
            count: Int,
            blockSize: Long,
        ): IntArray {
            val sizes = IntArray(count)
            when (lacing) {
                LACING_XIPH ->
                    for (i in 0 until count - 1) {
                        var value = 0
                        do {
                            val b = buffer.get().unsigned()
                            value += b
                        } while (b == BYTE_MASK)
                        sizes[i] = value
                    }
                LACING_EBML -> {
                    sizes[0] = buffer.readVint().value.toInt()
                    for (i in 1 until count - 1) {
                        val raw = buffer.readVint()
                        val bias = vintMax(raw.length) / 2 // signed: the range is centred on zero
                        sizes[i] = (sizes[i - 1] + raw.value - bias).toInt()
                    }
                }
                LACING_FIXED -> {
                    val each = ((blockSize - buffer.position()) / count).toInt()
                    sizes.fill(each)
                    return sizes
                }
            }
            sizes[count - 1] = (blockSize - buffer.position() - sizes.take(count - 1).sum()).toInt()
            mkvRequire(sizes.all { it >= 0 }) { "Invalid lacing" }
            return sizes
        }
    }

    private const val FLAG_KEY = 0x80
    private const val LACING_MASK = 0x06
    private const val LACING_XIPH = 0x02
    private const val LACING_FIXED = 0x04
    private const val LACING_EBML = 0x06
    private const val BLOCK_HEAD = 16L
    private const val LACE_HEAD = 4096L
}

/**
 * Collects a track's frames; laced frames get their times once the next block's time is known.
 * Values go into fixed-size chunks, so growing never holds an old and a new copy of everything:
 * a TrueHD track has 1200 frames a second, millions in a film.
 */
private class FrameBuilder {
    private var n = 0
    private val pts = LongChunks()
    private val offsets = LongChunks()
    private val sizes = IntChunks()
    private val key = BitSet()

    /** Created at the first frame with a BlockDuration; -1 for the frames before it. */
    private var durations: LongChunks? = null

    /** First frame and frame count of each laced block. */
    private val lacedStarts = IntChunks()
    private val lacedCounts = IntChunks()

    /** The next [count] frames come from one laced block and share its time. */
    fun laced(count: Int) {
        lacedStarts.add(n)
        lacedCounts.add(count)
    }

    fun add(
        time: Long,
        offset: Long,
        size: Int,
        isKey: Boolean,
        duration: Long,
    ) {
        pts.add(time)
        offsets.add(offset)
        sizes.add(size)
        key[n] = isKey
        if (duration >= 0 && durations == null) durations = LongChunks().also { d -> repeat(n) { d.add(-1) } }
        durations?.add(duration)
        n++
    }

    /** [defaultDuration] is the track's frame duration in ticks, if it declares one. */
    fun build(defaultDuration: Double?): MkvFrames {
        val times = pts.toArray()
        val frameDurations = durations?.toArray()
        val starts = lacedStarts.toArray()
        val counts = lacedCounts.toArray()
        for (b in starts.indices) {
            // A block's frames share its time; spread them by the default duration, else over the gap to the next block.
            val i = starts[b]
            val count = counts[b]
            val blockTime = times[i]
            val next = i + count
            val each =
                defaultDuration
                    ?: when {
                        next < n -> (times[next] - blockTime).toDouble() / count
                        frameDurations != null && frameDurations[i] >= 0 -> frameDurations[i].toDouble()
                        else -> 0.0
                    }
            for (k in 0 until count) times[i + k] = blockTime + Math.round(k * each)
        }
        return MkvFrames(times, offsets.toArray(), sizes.toArray(), key.get(0, n), frameDurations)
    }
}

private const val CHUNK = 1 shl 16

/** Longs appended in chunks; [toArray] hands them over in one array and frees the chunks. */
private class LongChunks {
    private val chunks = ArrayList<LongArray>()
    private var size = 0

    fun add(value: Long) {
        if (size % CHUNK == 0) chunks += LongArray(CHUNK)
        chunks[size / CHUNK][size % CHUNK] = value
        size++
    }

    fun toArray(): LongArray {
        val result = LongArray(size)
        chunks.forEachIndexed { c, chunk -> chunk.copyInto(result, c * CHUNK, 0, minOf(CHUNK, size - c * CHUNK)) }
        chunks.clear()
        return result
    }
}

private class IntChunks {
    private val chunks = ArrayList<IntArray>()
    private var size = 0

    fun add(value: Int) {
        if (size % CHUNK == 0) chunks += IntArray(CHUNK)
        chunks[size / CHUNK][size % CHUNK] = value
        size++
    }

    fun toArray(): IntArray {
        val result = IntArray(size)
        chunks.forEachIndexed { c, chunk -> chunk.copyInto(result, c * CHUNK, 0, minOf(CHUNK, size - c * CHUNK)) }
        chunks.clear()
        return result
    }
}
