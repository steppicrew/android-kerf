package de.steppicrew.kerf.media

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import de.steppicrew.kerf.edit.Sequence
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Small frames of the videos being edited, for the timeline, one per keyframe of the [sequence]'s
 * combined timeline (each read from its own file): a keyframe decodes on its own,
 * so each costs a single decode. The timeline says which it wants ([want]); they are decoded one
 * at a time in the background, newest wish first, and kept in a bounded cache. Reading [get] and
 * [aspect] from composition redraws as images arrive.
 */
class Thumbnails(
    private val context: Context,
    private val sequence: Sequence,
) {
    private val keyframes = sequence.source.keyframes

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // MediaMetadataRetriever is not thread-safe: every call goes through this one thread.
    private val worker = Dispatchers.IO.limitedParallelism(1)
    private val retrievers = mutableMapOf<String, MediaMetadataRetriever?>() // null: cannot be read

    private val images = mutableStateMapOf<Long, ImageBitmap>()
    private val order = ArrayDeque<Long>() // least recently added first, for evicting
    private val wanted = MutableStateFlow<List<Long>>(emptyList())

    /** Width / height of a thumbnail as shown: from the first decoded frame, 16:9 until then. */
    var aspect by mutableFloatStateOf(DEFAULT_ASPECT)
        private set

    init {
        scope.launch {
            wanted.collectLatest { keys ->
                for (key in keys.filter { it !in images }) {
                    withContext(worker) { load(key) }?.let { image ->
                        aspect = image.width.toFloat() / image.height
                        put(key, image)
                    }
                }
            }
        }
    }

    /** The keyframe whose image stands for [us]. */
    fun keyframeAt(us: Long): Long = keyframes.floor(us) ?: keyframes.first

    operator fun get(keyframeUs: Long): ImageBitmap? = images[keyframeUs]

    /** The keyframes to show now, most important first; replaces the previous wish. */
    fun want(keyframesUs: List<Long>) {
        wanted.value = keyframesUs
    }

    fun close() {
        scope.cancel()
        // Queued behind a decode still running on the worker, so the retriever is never released under it.
        CoroutineScope(worker).launch { retrievers.values.forEach { it?.release() } }
    }

    private fun put(
        key: Long,
        image: ImageBitmap,
    ) {
        images[key] = image
        order.addLast(key)
        while (order.size > MAX_IMAGES) images.remove(order.removeFirst())
    }

    private fun load(keyframeUs: Long): ImageBitmap? {
        val (part, us) = sequence.toPart(keyframeUs)
        val retriever = open(sequence.parts[part].uri) ?: return null
        return try {
            retriever
                .getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, MAX_WIDTH, HEIGHT)
                ?.asImageBitmap()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "No thumbnail at $us", e)
            null
        }
    }

    /** The file's retriever, opened on first use; null if the video can't be read this way. */
    private fun open(uri: String): MediaMetadataRetriever? =
        retrievers.getOrPut(uri) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, Uri.parse(uri))
                retriever
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "No thumbnails for $uri", e)
                retriever.release()
                null
            } catch (e: SecurityException) {
                Log.w(TAG, "No thumbnails for $uri", e)
                retriever.release()
                null
            }
        }

    private companion object {
        const val TAG = "Kerf"
        const val DEFAULT_ASPECT = 16f / 9f

        // Pixels: enough for a 40 dp high strip on a dense screen; the width follows the frame's shape.
        const val HEIGHT = 128
        const val MAX_WIDTH = 4 * HEIGHT
        const val MAX_IMAGES = 200
    }
}
