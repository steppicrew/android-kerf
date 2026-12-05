package de.steppicrew.kerf.mp4

/** What a selectable track carries. */
enum class StreamKind { AUDIO, SUBTITLE }

/**
 * An audio or subtitle track that an export may keep or leave out. [track] is its index in the
 * movie's track list, which the remuxers take to leave it out.
 */
class StreamInfo(
    val track: Int,
    val kind: StreamKind,
    /** An ISO 639-2 or BCP 47 code as the file has it, or null if undetermined. */
    val language: String?,
    /** A short codec name, e.g. "AAC" or "TrueHD". */
    val codec: String,
    val channels: Int?,
    /** The track's own title, if the file gives one. */
    val name: String?,
)

/** Handler types of MP4 subtitle and caption tracks. */
private val SUBTITLE_HANDLERS = setOf("sbtl", "subt", "text", "clcp")

private val MP4_CODECS =
    mapOf(
        "mp4a" to "AAC",
        "ac-3" to "AC3",
        "ec-3" to "E-AC3",
        "ac-4" to "AC4",
        "Opus" to "Opus",
        "fLaC" to "FLAC",
        "alac" to "ALAC",
        "samr" to "AMR",
        "sawb" to "AMR-WB",
        "tx3g" to "Text",
        "wvtt" to "WebVTT",
        "stpp" to "TTML",
        "c608" to "CEA-608",
    )

/** The audio and subtitle tracks an export of this movie would keep, in file order. */
fun Mp4Movie.streams(): List<StreamInfo> =
    tracks.mapIndexedNotNull { index, track ->
        val kind =
            when {
                track.isAudio -> StreamKind.AUDIO
                track.handler in SUBTITLE_HANDLERS && track.samples.syncSamples == null -> StreamKind.SUBTITLE
                else -> return@mapIndexedNotNull null
            }
        val format = track.boxes.sampleFormat()
        StreamInfo(
            track = index,
            kind = kind,
            language = track.boxes.language(),
            codec = MP4_CODECS[format] ?: format.trim(),
            channels = if (kind == StreamKind.AUDIO) track.boxes.channels() else null,
            name = null,
        )
    }

// Offsets in whole boxes: header 8, version/flags 4.
private const val VERSION = 8
private const val MDHD_LANGUAGE_V0 = 28
private const val MDHD_LANGUAGE_V1 = 40
private const val STSD_FORMAT = 20
private const val STSD_CHANNELS = 40
private const val LETTER_BITS = 5
private const val LETTER_MASK = 0x1F
private const val LETTER_BASE = 0x60

/** mdhd's packed ISO 639-2 code: three letters of five bits each. */
private fun TrackBoxes.language(): String? {
    val at = if (mdhd[VERSION].toInt() == 1) MDHD_LANGUAGE_V1 else MDHD_LANGUAGE_V0
    if (mdhd.size < at + 2) return null
    val packed = mdhd.u16(at)
    val code =
        (2 downTo 0)
            .map { (packed shr (it * LETTER_BITS) and LETTER_MASK) + LETTER_BASE }
            .map { it.toChar() }
            .joinToString("")
    return code.takeIf { it.all { c -> c in 'a'..'z' } && it != "und" }
}

/** The first sample entry's four-character format, e.g. `mp4a`. */
private fun TrackBoxes.sampleFormat(): String =
    if (stsd.size < STSD_FORMAT + Int.SIZE_BYTES) "" else String(stsd, STSD_FORMAT, Int.SIZE_BYTES, Charsets.ISO_8859_1)

/** An audio sample entry's channel count. */
private fun TrackBoxes.channels(): Int? {
    if (stsd.size < STSD_CHANNELS + 2) return null
    return stsd.u16(STSD_CHANNELS).takeIf { it > 0 }
}

private const val BYTE_MASK = 0xFF

private fun ByteArray.u16(at: Int): Int = (this[at].toInt() and BYTE_MASK shl Byte.SIZE_BITS) or (this[at + 1].toInt() and BYTE_MASK)
