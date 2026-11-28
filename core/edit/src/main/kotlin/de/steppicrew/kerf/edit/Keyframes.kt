package de.steppicrew.kerf.edit

/** Keyframe presentation times (µs) of one source: the only places a segment may start. */
class Keyframes(
    timesUs: LongArray,
) {
    private val timesUs: LongArray = timesUs.copyOf().apply { sort() }

    init {
        require(this.timesUs.isNotEmpty()) { "A video needs at least one keyframe" }
    }

    val size: Int get() = timesUs.size
    val first: Long get() = timesUs.first()

    operator fun get(index: Int): Long = timesUs[index]

    fun toLongArray(): LongArray = timesUs.copyOf()

    fun isKeyframe(us: Long): Boolean = timesUs.binarySearch(us) >= 0

    /** The last keyframe at or before [us], or `null` if [us] is before the first one. */
    fun floor(us: Long): Long? = insertionPoint(us, inclusive = true).let { if (it > 0) timesUs[it - 1] else null }

    /** The first keyframe at or after [us], or `null` if [us] is after the last one. */
    fun ceil(us: Long): Long? = insertionPoint(us, inclusive = false).let { if (it < timesUs.size) timesUs[it] else null }

    /** The closest keyframe; ties go to the earlier one. */
    fun nearest(us: Long): Long {
        val before = floor(us)
        val after = ceil(us)
        return when {
            before == null -> after!!
            after == null -> before
            us - before <= after - us -> before
            else -> after
        }
    }

    /**
     * For the ±1 keyframe buttons: the [steps]-th keyframe strictly after [us] (positive) or strictly
     * before it (negative), clamped to the first/last keyframe.
     */
    fun step(
        us: Long,
        steps: Int,
    ): Long {
        require(steps != 0) { "steps must not be 0" }
        val index =
            if (steps > 0) {
                insertionPoint(us, inclusive = true) + steps - 1
            } else {
                insertionPoint(us, inclusive = false) + steps
            }
        return timesUs[index.coerceIn(0, timesUs.lastIndex)]
    }

    /** Index of the first time `> us` ([inclusive]) or `>= us` (not [inclusive]). */
    private fun insertionPoint(
        us: Long,
        inclusive: Boolean,
    ): Int {
        val found = timesUs.binarySearch(us)
        return when {
            found < 0 -> -(found + 1)
            inclusive -> found + 1
            else -> found
        }
    }
}
