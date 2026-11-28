package de.steppicrew.kerf.export

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import de.steppicrew.kerf.edit.Edit
import de.steppicrew.kerf.mp4.FileChannelSource
import de.steppicrew.kerf.mp4.Mp4Parser
import de.steppicrew.kerf.mp4.Mp4WriteCancelledException
import de.steppicrew.kerf.mp4.RemuxSegment
import de.steppicrew.kerf.mp4.Remuxer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream

/**
 * Saves an edit as a new video in Movies/Kerf by stream copy; the source is never changed. The file
 * is written as a pending MediaStore entry, invisible to other apps until it is complete, and
 * deleted if the export fails or is cancelled, so no half-written video is ever left behind.
 */
class Exporter(
    private val context: Context,
) {
    /** Exports [edit]; [onProgress] gets 0..1. Returns the new video's URI. Cancellable. */
    suspend fun export(
        edit: Edit,
        onProgress: (Float) -> Unit,
    ): Uri =
        withContext(Dispatchers.IO) {
            val uris = edit.segments.map { it.sourceUri }.distinct()
            val descriptors = uris.map { open(Uri.parse(it), "r") }
            try {
                val sources = descriptors.map { FileChannelSource(FileInputStream(it.fileDescriptor).channel) }
                val movies = sources.map { Mp4Parser.parse(it) }
                val segments = edit.segments.map { RemuxSegment(uris.indexOf(it.sourceUri), it.startUs, it.endUs) }
                val plan = Remuxer.plan(movies, sources, segments)
                val target = createPending(displayName(Uri.parse(uris.first())))
                var published = false
                try {
                    val coroutine = currentCoroutineContext()
                    var reported = -1f
                    open(target, "w").use { out ->
                        FileOutputStream(out.fileDescriptor).channel.use { channel ->
                            plan.writer.write(channel) { written, total ->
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

    private fun open(
        uri: Uri,
        mode: String,
    ): ParcelFileDescriptor = context.contentResolver.openFileDescriptor(uri, mode) ?: throw FileNotFoundException("Cannot open $uri")

    private fun createPending(name: String): Uri {
        val values =
            ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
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

    /** "<source name> (Kerf).mp4"; MediaStore adds a number if that name is taken. */
    private fun displayName(source: Uri): String {
        val name =
            context.contentResolver
                .query(source, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
                ?: "video.mp4"
        return name.substringBeforeLast('.') + " (Kerf).mp4"
    }

    private companion object {
        const val PROGRESS_STEP = 0.005f
    }
}
