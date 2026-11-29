package de.steppicrew.kerf.ui

import java.util.Locale

private const val US_PER_MS = 1_000L
private const val MS_PER_S = 1_000L
private const val S_PER_MIN = 60L
private const val S_PER_HOUR = 3_600L

/** `m:ss.mmm`, or `h:mm:ss.mmm` from one hour on. */
internal fun formatUs(us: Long): String {
    val totalMs = us / US_PER_MS
    val ms = totalMs % MS_PER_S
    val totalS = totalMs / MS_PER_S
    val s = totalS % S_PER_MIN
    val m = (totalS / S_PER_MIN) % S_PER_MIN
    val h = totalS / S_PER_HOUR
    return if (h > 0) {
        String.format(Locale.ROOT, "%d:%02d:%02d.%03d", h, m, s, ms)
    } else {
        String.format(Locale.ROOT, "%d:%02d.%03d", m, s, ms)
    }
}

/** [formatUs] without the milliseconds, for durations at a glance. */
internal fun formatDurationUs(us: Long): String = formatUs(us).substringBeforeLast('.')
