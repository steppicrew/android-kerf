package de.steppicrew.kerf.export

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import de.steppicrew.kerf.edit.Edit
import de.steppicrew.kerf.edit.Segment
import de.steppicrew.kerf.media.displayName
import de.steppicrew.kerf.mkv.MkvParser
import de.steppicrew.kerf.mkv.MkvRemuxer
import de.steppicrew.kerf.mkv.streams
import de.steppicrew.kerf.mp4.FileChannelSource
import de.steppicrew.kerf.mp4.IncompatibleSourcesException
import de.steppicrew.kerf.mp4.Mp4Parser
import de.steppicrew.kerf.mp4.Mp4WriteCancelledException
import de.steppicrew.kerf.mp4.ReencodedHead
import de.steppicrew.kerf.mp4.RemuxSegment
import de.steppicrew.kerf.mp4.Remuxer
import de.steppicrew.kerf.mp4.StreamInfo
import de.steppicrew.kerf.mp4.StreamKind
import de.steppicrew.kerf.mp4.streams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.nio.channels.WritableByteChannel

/**
 * Saves an edit as a new video in Movies/Kerf by stream copy, in the source's container; the
 * source is never changed. The file
 * is written as a pending MediaStore entry, invisible to other apps until it is complete, and
 * deleted if the export fails or is cancelled, so no half-written video is ever left behind.
 */
class Exporter(
    private val context: Context,
) {
    /**
     * Exports [edit] without the first video's tracks in [drop] (indices from [streams]);
     * [onProgress] gets 0..1. Returns the new video's URI. Cancellable.
     */
    suspend fun export(
        edit: Edit,
        drop: Set<Int>,
        onProgress: (Float) -> Unit,
    ): Uri {
        val uris = edit.segments.map { it.sourceUri }.distinct()
        val segments =
            withContext(
                Dispatchers.IO,
            ) { edit.segments.map { RemuxSegment(uris.indexOf(it.sourceUri), it.startUs, it.endUs, head(edit, it)) } }
        return export(uris, segments, drop, onProgress)
    }

    /**
     * Smart cut: the frames from [segment]'s start to its next keyframe (or its end, if that comes
     * first) encoded anew; null if it starts at a keyframe.
     */
    private suspend fun head(
        edit: Edit,
        segment: Segment,
    ): ReencodedHead? {
        val keyframes = edit.source(segment).keyframes
        if (keyframes.isKeyframe(segment.startUs)) return null
        currentCoroutineContext().ensureActive()
        val toUs = minOf(keyframes.ceil(segment.startUs + 1) ?: segment.endUs, segment.endUs)
        val head = HeadEncoder.encode(context, Uri.parse(segment.sourceUri), segment.startUs, toUs)
        Log.i("Kerf", "Smart cut: ${head.frames.size} frames re-encoded by ${head.encoder} in ${head.tookMs} ms")
        return ReencodedHead(head.frames.map { it.data }, head.parameterSets)
    }

    /** Exports [segments] of [uris] as planned, smart cut heads included. */
    private suspend fun export(
        uris: List<String>,
        segments: List<RemuxSegment>,
        drop: Set<Int>,
        onProgress: (Float) -> Unit,
    ): Uri =
        withContext(Dispatchers.IO) {
            val descriptors = uris.map { open(Uri.parse(it), "r") }
            try {
                val sources = descriptors.map { FileChannelSource(FileInputStream(it.fileDescriptor).channel) }
                val plan = plan(sources, segments, drop)
                val target = createPending(displayName(Uri.parse(uris.first()), plan.extension), plan.mimeType)
                var published = false
                try {
                    val coroutine = currentCoroutineContext()
                    var reported = -1f
                    open(target, "w").use { out ->
                        FileOutputStream(out.fileDescriptor).channel.use { channel ->
                            plan.write(channel) { written, total ->
                                // Per sample is hundreds of thousands of calls; the UI needs a few hundred.
                                val progress = written.toFloat() / total
                                if (progress - reported >= PROGRESS_STEP) {
                                    reported = progress
                                    onProgress(progress)
                                }
                                coroutine.isActive
                            }
                        }
                    }
                    publish(target)
                    published = true
                    target
                } catch (_: Mp4WriteCancelledException) {
                    throw CancellationException("Export cancelled")
                } finally {
                    // Failed or cancelled: remove the pending entry, never leave a half-written video.
                    if (!published) context.contentResolver.delete(target, null, null)
                }
            } finally {
                descriptors.forEach { it.close() }
            }
        }

    /**
     * Plans [edit] without writing anything: throws what [export] would, e.g.
     * [IncompatibleSourcesException] for videos that cannot be joined. Reads only the files' tables.
     */
    suspend fun check(edit: Edit) =
        withContext(Dispatchers.IO) {
            val uris = edit.segments.map { it.sourceUri }.distinct()
            val descriptors = uris.map { open(Uri.parse(it), "r") }
            try {
                val sources = descriptors.map { FileChannelSource(FileInputStream(it.fileDescriptor).channel) }
                plan(sources, edit.segments.map { RemuxSegment(uris.indexOf(it.sourceUri), it.startUs, it.endUs) })
                Unit
            } finally {
                descriptors.forEach { it.close() }
            }
        }

    private fun open(
        uri: Uri,
        mode: String,
    ): ParcelFileDescriptor = context.contentResolver.openFileDescriptor(uri, mode) ?: throw FileNotFoundException("Cannot open $uri")

    /** A planned export in the sources' container: MP4 (and MOV) to MP4, Matroska to Matroska, WebM to WebM. */
    private class Plan(
        val mimeType: String,
        val extension: String,
        val write: (WritableByteChannel, (Long, Long) -> Boolean) -> Unit,
    )

    /**
     * The audio and subtitle tracks of [edit]'s first video, which the export keeps unless told to
     * drop them. Reads only the files' headers and tables.
     */
    suspend fun streams(edit: Edit): TrackChoice =
        withContext(Dispatchers.IO) {
            val uris = edit.segments.map { it.sourceUri }.distinct()
            val lists =
                uris.map { uri ->
                    open(Uri.parse(uri), "r").use { pfd ->
                        FileChannelSource(FileInputStream(pfd.fileDescriptor).channel).use { source ->
                            if (MkvParser.isMatroska(
                                    source,
                                )
                            ) {
                                MkvParser.parse(source, MkvParser.Frames.NONE).streams()
                            } else {
                                Mp4Parser.parse(source).streams()
                            }
                        }
                    }
                }
            val first = lists.first()
            val laterHaveMore =
                lists.drop(1).any { later ->
                    StreamKind.entries.any { kind ->
                        later.count { it.kind == kind } >
                            first.count { it.kind == kind }
                    }
                }
            TrackChoice(first, laterHaveMore)
        }

    private fun plan(
        sources: List<FileChannelSource>,
        segments: List<RemuxSegment>,
        drop: Set<Int> = emptySet(),
    ): Plan {
        val matroska = sources.map { MkvParser.isMatroska(it) }
        if (matroska.distinct().size > 1) throw IncompatibleSourcesException("MP4 and Matroska sources can't be joined")
        if (!matroska.first()) {
            val writer = Remuxer.plan(sources.map { Mp4Parser.parse(it) }, sources, segments, drop).writer
            return Plan("video/mp4", "mp4") { out, progress -> writer.write(out, progress) }
        }
        val writer = MkvRemuxer.plan(sources.map { MkvParser.parse(it) }, sources, segments, drop).writer
        return if (writer.docType == "webm") {
            Plan("video/webm", "webm") { out, progress -> writer.write(out, progress) }
        } else {
            Plan("video/x-matroska", "mkv") { out, progress -> writer.write(out, progress) }
        }
    }

    private fun createPending(
        name: String,
        mimeType: String,
    ): Uri {
        val values =
            ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, mimeType)
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Kerf")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        return context.contentResolver.insert(collection, values) ?: throw FileNotFoundException("Cannot create the video")
    }

    private fun publish(uri: Uri) {
        val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
        context.contentResolver.update(uri, values, null, null)
    }

    /** "<source name> (Kerf).<extension>"; MediaStore adds a number if that name is taken. */
    private fun displayName(
        source: Uri,
        extension: String,
    ): String {
        val name = context.displayName(source) ?: "video"
        return name.substringBeforeLast('.') + " (Kerf).$extension"
    }

    private companion object {
        const val PROGRESS_STEP = 0.005f
    }
}

/** [edit]'s first video's audio and subtitle tracks, to choose from when saving. */
class TrackChoice(
    val streams: List<StreamInfo>,
    /** Whether a later, appended video has more tracks of a kind: the extra ones are left out. */
    val laterHaveMore: Boolean,
) {
    /** A video with one audio track and no subtitles saves without asking. */
    val worthAsking: Boolean get() = streams.count { it.kind == StreamKind.AUDIO } > 1 || streams.any { it.kind == StreamKind.SUBTITLE }
}
