package de.steppicrew.kerf.ui

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.StringRes
import de.steppicrew.kerf.R
import de.steppicrew.kerf.edit.Edit
import de.steppicrew.kerf.edit.Sequence
import de.steppicrew.kerf.edit.Source
import de.steppicrew.kerf.export.Exporter
import de.steppicrew.kerf.media.VideoIndexer
import de.steppicrew.kerf.media.displayName
import de.steppicrew.kerf.mkv.MkvFormatException
import de.steppicrew.kerf.mp4.DifferentRotationsException
import de.steppicrew.kerf.mp4.IncompatibleSourcesException
import de.steppicrew.kerf.mp4.Mp4FormatException
import de.steppicrew.kerf.project.ProjectPart
import java.io.IOException

// Joining videos in the editor: appending one to the open sequence, and reopening a saved join.

/** A video read for appending, with the name it is saved under. */
class NamedSource(
    val source: Source,
    val name: String,
)

sealed interface AppendResult {
    class Appended(
        val sequence: Sequence,
        val part: NamedSource,
    ) : AppendResult

    class Refused(
        @param:StringRes val message: Int,
    ) : AppendResult
}

private const val TAG = "Kerf"

/**
 * Reads [uri] and checks that it can be joined to [sequence] by stream copy: the same container
 * and identical stream settings. Plans the export of the whole join without writing anything.
 */
suspend fun append(
    context: Context,
    sequence: Sequence,
    uri: Uri,
): AppendResult {
    @StringRes val message: Int
    try {
        val next = VideoIndexer.index(context, uri)
        val longer = sequence.append(next)
        checkJoinable(context, longer)
        return AppendResult.Appended(longer, NamedSource(next, context.displayName(uri) ?: uri.lastPathSegment.orEmpty()))
    } catch (e: DifferentRotationsException) {
        message = refused(uri, e, R.string.join_error_rotation)
    } catch (e: IncompatibleSourcesException) {
        message = refused(uri, e, R.string.export_error_incompatible)
    } catch (e: Mp4FormatException) {
        message = refused(uri, e, R.string.error_unsupported)
    } catch (e: MkvFormatException) {
        message = refused(uri, e, R.string.error_unsupported)
    } catch (e: IOException) {
        message = refused(uri, e, R.string.error_unreadable)
    } catch (e: SecurityException) {
        message = refused(uri, e, R.string.error_unreadable)
    }
    return AppendResult.Refused(message)
}

/** Plans the export of all of [sequence]; a video that only fails in company is incompatible. */
private suspend fun checkJoinable(
    context: Context,
    sequence: Sequence,
) {
    try {
        Exporter(context).check(sequence.real(Edit.of(sequence.source)))
    } catch (e: Mp4FormatException) {
        throw IncompatibleSourcesException("Cannot join", e)
    } catch (e: MkvFormatException) {
        throw IncompatibleSourcesException("Cannot join", e)
    }
}

@StringRes
private fun refused(
    uri: Uri,
    e: Exception,
    @StringRes message: Int,
): Int {
    Log.w(TAG, "Cannot append $uri", e)
    return message
}

/**
 * The saved [appended] videos after [first], read again. If one is gone or changed, the join
 * cannot be restored and only [first] is returned; its saved edit is then dropped too.
 */
suspend fun reopen(
    context: Context,
    first: NamedSource,
    appended: List<ProjectPart>,
): List<NamedSource> {
    val parts = mutableListOf(first)
    for (part in appended) {
        val source =
            try {
                VideoIndexer.index(context, Uri.parse(part.uri)).takeIf { it.durationUs == part.durationUs }
            } catch (e: Mp4FormatException) {
                logLost(part, e)
            } catch (e: MkvFormatException) {
                logLost(part, e)
            } catch (e: IOException) {
                logLost(part, e)
            } catch (e: SecurityException) {
                logLost(part, e)
            } ?: return listOf(first)
        parts += NamedSource(source, part.name)
    }
    return parts
}

private fun logLost(
    part: ProjectPart,
    e: Exception,
): Source? {
    Log.w(TAG, "Appended video ${part.uri} is gone; the join is dropped", e)
    return null
}

/** [present] with all of the last part of [longer] kept: the appended video joins the result. */
fun withAppended(
    present: Edit,
    longer: Sequence,
): Edit = Edit.of(longer.source, present.segments.map { it.startUs to it.endUs } + (longer.boundariesUs.last() to longer.source.durationUs))
