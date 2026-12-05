package de.steppicrew.kerf.mkv

import de.steppicrew.kerf.mp4.StreamInfo
import de.steppicrew.kerf.mp4.StreamKind

private val MKV_CODECS =
    mapOf(
        "A_AAC" to "AAC",
        "A_AC3" to "AC3",
        "A_EAC3" to "E-AC3",
        "A_TRUEHD" to "TrueHD",
        "A_DTS" to "DTS",
        "A_OPUS" to "Opus",
        "A_VORBIS" to "Vorbis",
        "A_FLAC" to "FLAC",
        "A_MPEG/L3" to "MP3",
        "A_MPEG/L2" to "MP2",
        "A_PCM/INT/LIT" to "PCM",
        "A_ALAC" to "ALAC",
        "S_TEXT/UTF8" to "SRT",
        "S_TEXT/ASS" to "ASS",
        "S_TEXT/SSA" to "SSA",
        "S_ASS" to "ASS",
        "S_SSA" to "SSA",
        "S_TEXT/WEBVTT" to "WebVTT",
        "S_HDMV/PGS" to "PGS",
        "S_HDMV/TEXTST" to "TextST",
        "S_VOBSUB" to "VobSub",
        "S_DVBSUB" to "DVB",
    )

/** The audio and subtitle tracks an export of this movie would keep, in file order. */
fun MkvMovie.streams(): List<StreamInfo> =
    tracks.mapIndexedNotNull { index, track ->
        val kind =
            when {
                track.isAudio -> StreamKind.AUDIO
                track.type == TrackType.SUBTITLE -> StreamKind.SUBTITLE
                else -> return@mapIndexedNotNull null
            }
        StreamInfo(
            track = index,
            kind = kind,
            language = track.language.takeIf { it != "und" },
            codec = MKV_CODECS[track.codecId] ?: MKV_CODECS[track.codecId.substringBefore('/')] ?: track.codecId.substringAfter('_'),
            channels = track.channels,
            name = track.name,
        )
    }
