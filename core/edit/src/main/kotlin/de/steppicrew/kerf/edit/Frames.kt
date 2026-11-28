package de.steppicrew.kerf.edit

// The player reports positions in whole ms, floored, while frames sit at arbitrary µs: after
// seeking exactly to a frame at 33 366 µs it reports 33 000 µs and shows that frame.
private const val PLAYER_POSITION_SLACK_US = 999L

/** The frame on screen when the player reports [positionUs]. */
fun Source.frameAt(positionUs: Long): Long = frames.floor(positionUs + PLAYER_POSITION_SLACK_US) ?: frames.first

/**
 * The selection the In/Out marks describe. A missing In means the file's start, a missing Out its
 * end; with neither set there is no selection. The marks are frames, and the later one is
 * included, so the frame shown when setting Out is the last one kept or removed.
 */
fun Source.selection(
    markInUs: Long?,
    markOutUs: Long?,
): Selection? {
    if (markInUs == null && markOutUs == null) return null
    val a = markInUs ?: 0L
    val b = markOutUs ?: durationUs
    val last = maxOf(a, b)
    val end = if (last >= durationUs) durationUs else frames.ceil(last + 1) ?: durationUs
    return Selection(minOf(a, b), end)
}
