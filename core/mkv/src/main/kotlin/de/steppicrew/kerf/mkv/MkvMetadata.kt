package de.steppicrew.kerf.mkv

/** Moves chapters to where their content lands in the output; chapters whose content is all cut away go. */
internal object Chapters {
    /** Source ticks `[showStart, showEnd)` land at output tick [outStart]. */
    class Range(
        val showStart: Long,
        val showEnd: Long,
        val outStart: Long,
    )

    private const val CHAPTER_TRACK = 0x8F
    private const val CHAPTER_DISPLAY = 0x80
    private val MASTERS = setOf(Id.CHAPTERS, Id.EDITION_ENTRY, Id.CHAPTER_ATOM, CHAPTER_TRACK, CHAPTER_DISPLAY)

    /** [chapters] is the whole Chapters element; returns it rewritten, or null if no chapter is left. */
    fun retime(
        chapters: ByteArray,
        scale: Long,
        ranges: List<Range>,
    ): ByteArray? {
        val root = Element.parse(chapters, MASTERS).singleOrNull()
        val editions = root?.children.orEmpty().mapNotNull { if (it.id == Id.EDITION_ENTRY) edition(it, scale, ranges) else it }
        if (root == null || editions.none { it.id == Id.EDITION_ENTRY }) return null
        return EbmlWriter().apply { root.withChildren(editions).write(this) }.toByteArray()
    }

    private fun edition(
        edition: Element,
        scale: Long,
        ranges: List<Range>,
    ): Element? {
        val children = edition.children.orEmpty().mapNotNull { if (it.id == Id.CHAPTER_ATOM) atom(it, scale, ranges) else it }
        return if (children.any { it.id == Id.CHAPTER_ATOM }) edition.withChildren(children) else null
    }

    private fun atom(
        atom: Element,
        scale: Long,
        ranges: List<Range>,
    ): Element? {
        val endNs = atom.child(Id.CHAPTER_TIME_END)?.uint
        val start = atom.child(Id.CHAPTER_TIME_START)?.uint?.let { mapStart(it, scale, ranges, endNs) }
        val end = endNs?.let { mapEnd(it, scale, ranges) }
        if (start == null || (end != null && end <= start)) return null
        val children =
            atom.children.orEmpty().mapNotNull { child ->
                when (child.id) {
                    Id.CHAPTER_TIME_START -> uint(Id.CHAPTER_TIME_START, start)
                    Id.CHAPTER_TIME_END -> end?.let { uint(Id.CHAPTER_TIME_END, it) }
                    Id.CHAPTER_ATOM -> atom(child, scale, ranges)
                    else -> child
                }
            }
        return atom.withChildren(children)
    }

    /** Output ns of the first kept moment at or after [ns], if it comes before [endNs]. */
    private fun mapStart(
        ns: Long,
        scale: Long,
        ranges: List<Range>,
        endNs: Long?,
    ): Long? {
        val range = ranges.firstOrNull { it.showEnd * scale > ns } ?: return null
        val from = maxOf(ns, range.showStart * scale)
        return (range.outStart * scale + from - range.showStart * scale).takeIf { endNs == null || from < endNs }
    }

    /** Output ns of the last kept moment at or before [ns]. */
    private fun mapEnd(
        ns: Long,
        scale: Long,
        ranges: List<Range>,
    ): Long? {
        val range = ranges.lastOrNull { it.showStart * scale < ns } ?: return null
        return range.outStart * scale + minOf(ns, range.showEnd * scale) - range.showStart * scale
    }

    private fun uint(
        id: Int,
        value: Long,
    ): Element = Element(id, bigEndian(value, EbmlWriter.uintLength(value)), null)
}

/** Drops the statistics tags muxers write (duration, frame and byte counts), which a cut makes wrong. */
internal object Tags {
    private const val TARGETS = 0x63C0
    private val MASTERS = setOf(Id.TAGS, Id.TAG, Id.SIMPLE_TAG, TARGETS)
    private val STATISTICS = setOf("DURATION", "BPS", "NUMBER_OF_FRAMES", "NUMBER_OF_BYTES")

    fun withoutStatistics(tags: List<ByteArray>): List<ByteArray> =
        tags.mapNotNull { bytes ->
            val root = Element.parse(bytes, MASTERS).singleOrNull() ?: return@mapNotNull null
            val kept =
                root.children.orEmpty().mapNotNull { tag ->
                    if (tag.id != Id.TAG) return@mapNotNull tag
                    val children = tag.children.orEmpty().filterNot { it.id == Id.SIMPLE_TAG && isStatistic(it) }
                    if (children.any { it.id == Id.SIMPLE_TAG }) tag.withChildren(children) else null
                }
            if (kept.none { it.id == Id.TAG }) null else EbmlWriter().apply { root.withChildren(kept).write(this) }.toByteArray()
        }

    private fun isStatistic(simpleTag: Element): Boolean {
        val name = simpleTag.child(Id.TAG_NAME)?.string ?: return false
        return name in STATISTICS || name.startsWith("_STATISTICS_")
    }
}
