package de.steppicrew.kerf.edit

/** A user selection in source time; the ends may be given in either order. */
class Selection(
    a: Long,
    b: Long,
) {
    val startUs: Long = minOf(a, b)
    val endUs: Long = maxOf(a, b)
}

sealed interface CutResult {
    data class Done(
        val edit: Edit,
    ) : CutResult

    /** The selection covers only parts that are already removed (Remove) or kept as is (Keep). */
    data object Unchanged : CutResult

    /** Remove: no keyframe inside the selection where the remaining video could resume. */
    data object NoKeyframe : CutResult

    /** Keep: the selection lies entirely in removed parts. Remove: nothing would be left. */
    data object NothingLeft : CutResult
}

/*
 * Selections are snapped so that Kerf never cuts away anything outside the selection; where a cut
 * must move to a keyframe, it keeps a little more instead. A selection end inside an already
 * removed gap needs no snapping: the next segment already starts at a keyframe.
 */

/** Keeps only [selection] of [source]. Its start moves back to the keyframe at or before it. */
fun Edit.keep(
    source: Source,
    selection: Selection,
): CutResult {
    val from = keepStartUs(source, selection)
    if (segments.none { it.sourceUri == source.uri && it.startUs < selection.endUs && it.endUs > from }) {
        return CutResult.NothingLeft
    }
    return result(keepRange(source.uri, from, selection.endUs))
}

/** Removes [selection] from [source]. Its end moves back to the keyframe at or before it. */
fun Edit.remove(
    source: Source,
    selection: Selection,
): CutResult {
    val to = removeEndUs(source, selection)
    return when {
        to == null -> CutResult.NoKeyframe
        segments.all { it.sourceUri == source.uri && it.startUs >= selection.startUs && it.endUs <= to } ->
            CutResult.NothingLeft
        else -> result(removeRange(source.uri, selection.startUs, to))
    }
}

/** Where Keep starts for [selection]: at the keyframe at or before its start, unless that lies in a removed part. */
fun Edit.keepStartUs(
    source: Source,
    selection: Selection,
): Long =
    if (segmentAt(source.uri, selection.startUs) == null) {
        selection.startUs
    } else {
        source.keyframes.floor(selection.startUs) ?: source.keyframes.first
    }

/**
 * Where the video resumes after Remove: at the keyframe at or before the selection's end, unless
 * that lies in a removed part; null if there is no keyframe inside the selection.
 */
fun Edit.removeEndUs(
    source: Source,
    selection: Selection,
): Long? =
    if (segmentAt(source.uri, selection.endUs) == null) {
        selection.endUs
    } else {
        source.keyframes.floor(selection.endUs)?.takeIf { it > selection.startUs }
    }

/** The segment of [sourceUri] that contains [us], or `null` if [us] lies in a removed part. */
fun Edit.segmentAt(
    sourceUri: String,
    us: Long,
): Segment? = segments.firstOrNull { it.sourceUri == sourceUri && us >= it.startUs && us < it.endUs }

private fun Edit.result(after: Edit): CutResult = if (after === this) CutResult.Unchanged else CutResult.Done(after)
