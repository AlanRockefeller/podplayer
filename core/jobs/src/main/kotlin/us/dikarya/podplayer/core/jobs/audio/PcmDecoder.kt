/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

@file:OptIn(UnstableApi::class)

package us.dikarya.podplayer.core.jobs.audio

import android.media.MediaCodec
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.mediacodec.SynchronousMediaCodecAdapter
import androidx.media3.extractor.MpegAudioUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** The PCM a decoder handed over: [encoding] is one of Media3's `C.ENCODING_PCM_*`. */
data class PcmFormat(val sampleRate: Int, val channels: Int, val encoding: Int)

/**
 * The seam between [PcmReader] and whatever turns compressed samples into PCM, so the part that can only be checked
 * on a phone (the platform codec) is one small class. Calls come from one thread. Implementations throw nothing but
 * [DecoderFailure] (and [OutOfMemoryError]).
 */
interface PcmDecoder {
    /** For the Developer screen: the platform codec's name, or "raw". */
    val name: String

    /**
     * Offers one compressed sample; false when the decoder has no room yet (drain, then offer it again). A decoder may
     * hold a sample back to join it with the next, until [queueEndOfStream].
     */
    fun queueInput(data: ByteArray, size: Int, timeUs: Long): Boolean

    /** Ends the input; false when the decoder has no room yet. */
    fun queueEndOfStream(): Boolean

    /**
     * Hands whatever PCM is ready to [out] with its presentation time in microseconds (the buffer is only valid during
     * the call). Returns [DRAINED_SOME] if anything came out, and [DRAINED_END] once the end of the stream came out.
     * Whatever [out] throws comes out of here unchanged, never as a [DecoderFailure].
     */
    fun drain(out: (ByteBuffer, PcmFormat, Long) -> Unit): Int

    fun release()

    companion object {
        const val DRAINED_SOME = 1
        const val DRAINED_END = 2
    }
}

/** Anything the decoder threw: the file's audio is broken or the codec failed. */
class DecoderFailure(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Makes the decoder for an audio track's format, or returns null when the phone has none for it. */
fun interface PcmDecoders {
    fun create(format: Format, maxInputBytes: Int): PcmDecoder?

    companion object {
        /** Raw PCM converted in Kotlin; everything else on the platform's codecs through Media3 (CLAUDE.md). */
        val Platform = PcmDecoders { format, maxInputBytes ->
            if (format.sampleMimeType == MimeTypes.AUDIO_RAW) RawPcmDecoder.create(format) else MediaCodecPcmDecoder.create(format, maxInputBytes)
        }
    }
}

/** WAV, AIFF and other raw PCM: no codec, the samples are already PCM in the track's encoding. */
internal class RawPcmDecoder private constructor(private val format: PcmFormat) : PcmDecoder {
    override val name = "raw"
    private var pending: ByteArray? = null
    private var pendingSize = 0
    private var pendingTimeUs = 0L
    private var endQueued = false
    private var ended = false

    override fun queueInput(data: ByteArray, size: Int, timeUs: Long): Boolean {
        if (pending != null) return false
        pending = data
        pendingSize = size
        pendingTimeUs = timeUs
        return true
    }

    override fun queueEndOfStream(): Boolean {
        endQueued = true
        return true
    }

    override fun drain(out: (ByteBuffer, PcmFormat, Long) -> Unit): Int {
        var result = 0
        pending?.let {
            out(ByteBuffer.wrap(it, 0, pendingSize).order(ByteOrder.LITTLE_ENDIAN), format, pendingTimeUs)
            pending = null
            result = PcmDecoder.DRAINED_SOME
        }
        if (endQueued && !ended) {
            ended = true
            result = result or PcmDecoder.DRAINED_END
        }
        return result
    }

    override fun release() = Unit

    companion object {
        fun create(format: Format): PcmDecoder? {
            if (format.pcmEncoding !in PcmConverter.SUPPORTED) return null
            return RawPcmDecoder(PcmFormat(format.sampleRate, format.channelCount, format.pcmEncoding))
        }
    }
}

/**
 * A platform decoder (`MediaCodec`) through Media3's own classes: `MediaCodecUtil` picks it as ExoPlayer would and
 * `SynchronousMediaCodecAdapter` drives it. On Android 10+ software codecs run in the system's media codec process,
 * not in the app. The output format (channels, rate, encoding) is read from the codec, never assumed from the
 * extractor, and may change mid-stream.
 *
 * Each buffer handed to the codec costs up to 0.9 ms on the phone, however little audio is in it (phone check,
 * 2026-12-23), so MP3 frames, which say themselves where they end, go several to a buffer: up to [JOIN_FRAMES], as many
 * as the codec's buffer holds, and never where [PcmConverter] could find a gap in their timestamps. The first
 * [ALONE_FRAMES] go alone: a decoder gives nothing for its first frame, and the audio of frames joined to it would come
 * out under its time, too early. Other formats keep one sample a buffer.
 */
internal class MediaCodecPcmDecoder private constructor(
    override val name: String,
    private val adapter: MediaCodecAdapter,
    private val joinsFrames: Boolean,
) : PcmDecoder {
    private val info = MediaCodec.BufferInfo()
    private var format: PcmFormat? = null
    private val header = MpegAudioUtil.Header()

    /** Frames sent alone so far. */
    private var alone = 0

    /** The input buffer being filled with frames, not yet handed to the codec (null: none), and what is in it. */
    private var openBuffer: ByteBuffer? = null
    private var openIndex = 0
    private var openTimeUs = 0L
    private var openFrames = 0

    /** How long the audio in the open buffer lasts. */
    private var openUs = 0.0

    /** Where the last frame ends by its own timestamp; null before the first. */
    private var endUs: Double? = null

    /**
     * The furthest the timestamps can be ahead of the audio so far as [PcmConverter] counts it, whichever frame it
     * started at (a decoder may hold the first ones back). Past [PcmConverter.GAP_US] it may find a gap, so that frame's
     * time must reach it; after any frame it is at most that far behind.
     */
    private var aheadUs = 0.0

    override fun queueInput(data: ByteArray, size: Int, timeUs: Long): Boolean = guard {
        val frameUs = if (joinsFrames) frameUs(data, size) else 0.0
        val ahead = maxOf(0.0, aheadUs + timeUs - (endUs ?: timeUs.toDouble()))
        openBuffer?.let { open ->
            // Far back in time is no gap, but the buffer has only one timestamp.
            val follows = ahead <= PcmConverter.GAP_US + ROUNDING_US && abs(timeUs - (openTimeUs + openUs)) <= PcmConverter.GAP_US
            if (frameUs > 0 && follows && size <= open.remaining()) {
                open.put(data, 0, size)
                openUs += frameUs
                accepted(timeUs, frameUs, ahead)
                if (++openFrames == JOIN_FRAMES) queueOpen()
                return@guard true
            }
            queueOpen()
        }
        val index = adapter.dequeueInputBufferIndex()
        if (index < 0) return@guard false
        val buffer = adapter.getInputBuffer(index) ?: throw DecoderFailure("no input buffer")
        buffer.clear()
        if (size > buffer.remaining()) throw DecoderFailure("sample of $size bytes is larger than the codec's buffer")
        buffer.put(data, 0, size)
        openIndex = index
        openBuffer = buffer
        openTimeUs = timeUs
        openFrames = 1
        openUs = frameUs
        accepted(timeUs, frameUs, ahead)
        if (frameUs <= 0) {
            queueOpen()
        } else if (alone < ALONE_FRAMES) {
            alone++
            queueOpen()
        }
        true
    }

    private fun accepted(timeUs: Long, frameUs: Double, ahead: Double) {
        endUs = timeUs + frameUs
        aheadUs = minOf(ahead, PcmConverter.GAP_US)
    }

    /** Hands the open buffer to the codec. */
    private fun queueOpen() {
        val size = openBuffer?.position() ?: return
        openBuffer = null
        adapter.queueInputBuffer(openIndex, 0, size, openTimeUs, 0)
    }

    /** How long the MPEG audio frame in [data] lasts, or 0 when it doesn't start with a frame's header. */
    private fun frameUs(data: ByteArray, size: Int): Double {
        if (size < HEADER_BYTES || !header.setForHeaderData(ByteBuffer.wrap(data).getInt(0))) return 0.0
        return header.samplesPerFrame * 1_000_000.0 / header.sampleRate
    }

    override fun queueEndOfStream(): Boolean = guard {
        queueOpen()
        val index = adapter.dequeueInputBufferIndex()
        if (index < 0) return@guard false
        adapter.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        true
    }

    override fun drain(out: (ByteBuffer, PcmFormat, Long) -> Unit): Int {
        var result = 0
        while (true) {
            val index = guard { adapter.dequeueOutputBufferIndex(info) }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                format = guard { readFormat(adapter.outputFormat) }
                continue
            }
            if (index < 0) return result
            val ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            if (info.size > 0) {
                val (pcm, f) = guard {
                    val buffer = adapter.getOutputBuffer(index) ?: throw DecoderFailure("no output buffer")
                    buffer.limit(info.offset + info.size)
                    buffer.position(info.offset)
                    buffer.slice().order(ByteOrder.LITTLE_ENDIAN) to (format ?: readFormat(adapter.outputFormat).also { format = it })
                }
                // Outside the codec guard: the callback's own exceptions (the reader's limits: too long, cancelled)
                // must reach the reader as they are, not as a codec failure.
                try {
                    out(pcm, f, info.presentationTimeUs)
                } catch (t: Throwable) {
                    try {
                        adapter.releaseOutputBuffer(index, false)
                    } catch (_: RuntimeException) {
                        // The callback's exception is the one that matters.
                    }
                    throw t
                }
                result = result or PcmDecoder.DRAINED_SOME
            }
            guard { adapter.releaseOutputBuffer(index, false) }
            if (ended) return result or PcmDecoder.DRAINED_END
        }
    }

    override fun release() {
        try {
            adapter.release()
        } catch (_: RuntimeException) {
            // Already broken; nothing more to free.
        }
    }

    private fun readFormat(mf: MediaFormat): PcmFormat {
        val channels = MediaFormatUtil.getInteger(mf, MediaFormat.KEY_CHANNEL_COUNT, 0)
        val rate = MediaFormatUtil.getInteger(mf, MediaFormat.KEY_SAMPLE_RATE, 0)
        val encoding = MediaFormatUtil.getInteger(mf, MediaFormat.KEY_PCM_ENCODING, C.ENCODING_PCM_16BIT)
        if (encoding !in PcmConverter.SUPPORTED) throw DecoderFailure("codec output encoding $encoding")
        return PcmFormat(rate, channels, encoding)
    }

    /** Everything a codec throws (CodecException, IllegalStateException, ...) becomes a [DecoderFailure]. */
    private inline fun <T> guard(block: () -> T): T = try {
        block()
    } catch (e: DecoderFailure) {
        throw e
    } catch (e: RuntimeException) {
        throw DecoderFailure("codec failed: ${e.javaClass.simpleName}", e)
    }

    companion object {
        /** About 0.2 s of audio at 44.1 kHz. */
        private const val JOIN_FRAMES = 8

        private const val ALONE_FRAMES = 4

        /** Timestamps are whole microseconds, so each can be this much later than the frame before it ends. */
        private const val ROUNDING_US = 1.0

        /** An MPEG audio frame's header. */
        private const val HEADER_BYTES = 4

        fun create(format: Format, maxInputBytes: Int): PcmDecoder? {
            val mime = format.sampleMimeType ?: return null
            val info = try {
                MediaCodecUtil.getDecoderInfos(mime, false, false).firstOrNull()
            } catch (_: MediaCodecUtil.DecoderQueryException) {
                null
            } catch (_: RuntimeException) {
                null
            } ?: return null
            val mediaFormat = try {
                MediaFormatUtil.createMediaFormatFromFormat(format).apply { setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputBytes) }
            } catch (e: RuntimeException) {
                throw DecoderFailure("format refused", e)
            }
            val adapter = try {
                SynchronousMediaCodecAdapter.Factory().createAdapter(
                    MediaCodecAdapter.Configuration.createForAudioDecoding(info, mediaFormat, format, null, null),
                )
            } catch (e: java.io.IOException) {
                throw DecoderFailure("codec didn't start", e)
            } catch (e: RuntimeException) {
                throw DecoderFailure("codec didn't start", e)
            }
            return MediaCodecPcmDecoder(info.name, adapter, joinsFrames = mime == MimeTypes.AUDIO_MPEG)
        }
    }
}
