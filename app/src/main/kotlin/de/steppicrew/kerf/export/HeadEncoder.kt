package de.steppicrew.kerf.export

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer

/** One frame as the encoder gave it: Annex B NAL units (start codes), presentation time in µs. */
class EncodedFrame(
    val data: ByteArray,
    val ptsUs: Long,
    val isKey: Boolean,
)

/**
 * The frames from a cut to the next keyframe, encoded anew so the cut need not wait for a keyframe.
 * [parameterSets] are the encoder's SPS/PPS (and VPS for HEVC), Annex B, which the output carries
 * in-band in front of the first frame.
 */
class EncodedHead(
    val encoder: String,
    val mime: String,
    val parameterSets: List<ByteArray>,
    val frames: List<EncodedFrame>,
    val bitRate: Int,
    val tookMs: Long,
)

/** Whether a video can be smart cut here, or why not. */
enum class SmartCutSupport { SUPPORTED, CODEC, HDR, DEVICE }

private val SMART_MIMES = setOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)

/** The device cannot re-encode this video (codec, size, profile), so the cut stays at a keyframe. */
class HeadEncodingException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Smart cut's only re-encode: decodes from the keyframe before [fromUs] and encodes the frames shown
 * from [fromUs] up to the next keyframe [toUs], decoder and encoder joined through a Surface (no
 * pixel copies). The encoder gets the source's profile and size, no B-frames, one keyframe at the
 * start, and twice the bit rate the source spends on that stretch, so the new frames are not visibly
 * worse. Rotation is left to the track: the frames are encoded as stored.
 */
object HeadEncoder {
    fun encode(
        context: Context,
        uri: Uri,
        fromUs: Long,
        toUs: Long,
    ): EncodedHead {
        try {
            return encodeOrThrow(context, uri, fromUs, toUs)
        } catch (e: IllegalStateException) {
            // MediaCodec reports its failures, CodecException included, as IllegalStateException.
            throw HeadEncodingException("Re-encoding failed", e)
        } catch (e: IllegalArgumentException) {
            throw HeadEncodingException("Re-encoding failed", e)
        }
    }

    private fun encodeOrThrow(
        context: Context,
        uri: Uri,
        fromUs: Long,
        toUs: Long,
    ): EncodedHead {
        val started = SystemClock.elapsedRealtime()
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val track = videoTrack(extractor) ?: throw HeadEncodingException("No video track")
            extractor.selectTrack(track)
            val source = extractor.getTrackFormat(track)
            val mime = source.getString(MediaFormat.KEY_MIME)!!
            val bitRate = stretchBitRate(extractor, fromUs, toUs)
            val (encoder, format) = encoderFor(source, mime, bitRate)
            val name = encoder.name // released by transcode
            val head = transcode(extractor, source, encoder, format, fromUs, toUs)
            return EncodedHead(name, mime, head.first, head.second, bitRate, SystemClock.elapsedRealtime() - started)
        } finally {
            extractor.release()
        }
    }

    /** Whether the video in [uri] can be smart cut on this device: H.264 or HEVC, 8-bit SDR, an encoder for its size. */
    fun check(
        context: Context,
        uri: Uri,
    ): SmartCutSupport {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            val format = videoTrack(extractor)?.let { extractor.getTrackFormat(it) }
            val mime = format?.getString(MediaFormat.KEY_MIME)
            when {
                format == null || mime !in SMART_MIMES -> SmartCutSupport.CODEC
                isHdr(format) -> SmartCutSupport.HDR
                encoderInfo(mime!!, format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT)) == null ->
                    SmartCutSupport.DEVICE
                else -> SmartCutSupport.SUPPORTED
            }
        } catch (e: java.io.IOException) {
            Log.w(TAG, "Cannot check $uri for smart cut", e)
            SmartCutSupport.CODEC
        } finally {
            extractor.release()
        }
    }

    private fun videoTrack(extractor: MediaExtractor): Int? =
        (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        }

    /** HDR (PQ or HLG) or 10-bit: the 8-bit Surface path would lose what makes it so. */
    private fun isHdr(format: MediaFormat): Boolean {
        val transfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else 0
        val profile = if (format.containsKey(MediaFormat.KEY_PROFILE)) format.getInteger(MediaFormat.KEY_PROFILE) else 0
        val tenBit =
            when (format.getString(MediaFormat.KEY_MIME)) {
                MediaFormat.MIMETYPE_VIDEO_HEVC -> profile != MediaCodecInfo.CodecProfileLevel.HEVCProfileMain && profile != 0
                else -> profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10
            }
        return transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG || tenBit
    }

    /** A hardware encoder for [mime] at this size if there is one, else any. */
    private fun encoderInfo(
        mime: String,
        width: Int,
        height: Int,
    ): MediaCodecInfo? {
        val candidates =
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
                info.isEncoder &&
                    mime in info.supportedTypes.map { it.lowercase() } &&
                    info.getCapabilitiesForType(mime).videoCapabilities?.isSizeSupported(width, height) == true
            }
        return candidates.firstOrNull { it.isHardwareAccelerated } ?: candidates.firstOrNull()
    }

    /** Twice the bits per second the source spends from the keyframe before [fromUs] to [toUs]. */
    private fun stretchBitRate(
        extractor: MediaExtractor,
        fromUs: Long,
        toUs: Long,
    ): Int {
        extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val startUs = extractor.sampleTime
        var bytes = 0L
        while (extractor.sampleTime in 0 until toUs) {
            bytes += extractor.sampleSize
            extractor.advance()
        }
        val seconds = (toUs - startUs).coerceAtLeast(MIN_STRETCH_US) / US_PER_S.toDouble()
        return (bytes * Byte.SIZE_BITS / seconds * BIT_RATE_FACTOR).toLong().coerceIn(MIN_BIT_RATE, Int.MAX_VALUE.toLong()).toInt()
    }

    private fun encoderFor(
        source: MediaFormat,
        mime: String,
        bitRate: Int,
    ): Pair<MediaCodec, MediaFormat> {
        val width = source.getInteger(MediaFormat.KEY_WIDTH)
        val height = source.getInteger(MediaFormat.KEY_HEIGHT)
        val format =
            MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate(source))
                // Only the first frame is a keyframe: the next one is the source's own.
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEYFRAME_INTERVAL_S)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                if (source.containsKey(
                        MediaFormat.KEY_PROFILE,
                    )
                ) {
                    setInteger(MediaFormat.KEY_PROFILE, source.getInteger(MediaFormat.KEY_PROFILE))
                }
                if (source.containsKey(MediaFormat.KEY_LEVEL)) setInteger(MediaFormat.KEY_LEVEL, source.getInteger(MediaFormat.KEY_LEVEL))
                for (key in listOf(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.KEY_COLOR_RANGE)) {
                    if (source.containsKey(key)) setInteger(key, source.getInteger(key))
                }
            }
        // Chosen by capabilities: findEncoderForFormat refuses a format whose bit rate is out of range.
        val info = encoderInfo(mime, width, height) ?: throw HeadEncodingException("No encoder for $mime ${width}x$height")
        val caps = info.getCapabilitiesForType(mime)
        val range = caps.videoCapabilities!!.bitrateRange
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate.coerceIn(range.lower, range.upper))
        val profile = if (format.containsKey(MediaFormat.KEY_PROFILE)) format.getInteger(MediaFormat.KEY_PROFILE) else null
        if (profile != null && caps.profileLevels.none { it.profile == profile }) {
            format.removeKey(MediaFormat.KEY_PROFILE)
            format.removeKey(MediaFormat.KEY_LEVEL)
        }
        Log.i(TAG, "smart cut encoder ${info.name}: $format")
        return MediaCodec.createByCodecName(info.name) to format
    }

    private fun frameRate(source: MediaFormat): Int =
        if (source.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            runCatching { source.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrElse { source.getFloat(MediaFormat.KEY_FRAME_RATE).toInt() }
        } else {
            DEFAULT_FRAME_RATE
        }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "NestedBlockDepth", "LongParameterList") // spike: one loop over both codecs
    private fun transcode(
        extractor: MediaExtractor,
        source: MediaFormat,
        encoder: MediaCodec,
        encoderFormat: MediaFormat,
        fromUs: Long,
        toUs: Long,
    ): Pair<List<ByteArray>, List<EncodedFrame>> {
        encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = encoder.createInputSurface()
        encoder.start()
        // The frames are encoded as stored; the output track keeps the source's rotation.
        val decoderFormat = MediaFormat(source).apply { removeKey(MediaFormat.KEY_ROTATION) }
        val decoder = MediaCodec.createDecoderByType(source.getString(MediaFormat.KEY_MIME)!!)
        decoder.configure(decoderFormat, surface, null, 0)
        decoder.start()
        extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val parameterSets = mutableListOf<ByteArray>()
        val frames = mutableListOf<EncodedFrame>()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var decoderDone = false
        var encoderDone = false
        try {
            while (!encoderDone) {
                if (!inputDone) {
                    val index = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        val time = extractor.sampleTime
                        // Up to the next keyframe; its own frame and all after it are copied.
                        if (time < 0 || (time >= toUs && extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)) {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val size = extractor.readSampleData(decoder.getInputBuffer(index)!!, 0)
                            decoder.queueInputBuffer(index, 0, size, time, 0)
                            extractor.advance()
                        }
                    }
                }
                if (!decoderDone) {
                    val index = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                    if (index >= 0) {
                        val show = info.size > 0 && info.presentationTimeUs in fromUs until toUs
                        if (show) {
                            decoder.releaseOutputBuffer(
                                index,
                                info.presentationTimeUs * NS_PER_US,
                            )
                        } else {
                            decoder.releaseOutputBuffer(index, false)
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            encoder.signalEndOfInputStream()
                            decoderDone = true
                        }
                    }
                }
                val index = encoder.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val out = encoder.outputFormat
                        listOf("csd-0", "csd-1", "csd-2").mapNotNullTo(parameterSets) { key -> out.getByteBuffer(key)?.bytes() }
                        Log.i(TAG, "smart cut encoder format: $out")
                    }
                    index >= 0 -> {
                        val buffer = encoder.getOutputBuffer(index)!!
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!config && info.size > 0) {
                            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            frames += EncodedFrame(buffer.bytes(), info.presentationTimeUs, key)
                        }
                        encoder.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) encoderDone = true
                    }
                }
            }
        } finally {
            decoder.stop()
            decoder.release()
            encoder.stop()
            encoder.release()
            surface.release()
        }
        return parameterSets to frames
    }

    private fun ByteBuffer.bytes(): ByteArray = ByteArray(remaining()).also { get(it) }

    private const val TAG = "Kerf"
    private const val TIMEOUT_US = 10_000L
    private const val NS_PER_US = 1000L
    private const val US_PER_S = 1_000_000L
    private const val MIN_STRETCH_US = 100_000L
    private const val BIT_RATE_FACTOR = 2.0
    private const val MIN_BIT_RATE = 1_000_000L
    private const val KEYFRAME_INTERVAL_S = 60
    private const val DEFAULT_FRAME_RATE = 30
}
