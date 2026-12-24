/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Turns PCM bytes in any of Media3's PCM encodings into interleaved floats in -1..1, in blocks of [blockFrames]
 * frames. A sample split across two buffers is carried over. A new format flushes the part block first.
 *
 * Each block comes with the file time of its first frame, in microseconds (M2-S6 review, CodeRabbit PR 36): from the
 * buffers' presentation timestamps, since decoded audio has no gaps but a file's timestamps can (a Matroska file whose
 * clusters jump, audio cut out of a recording). Within a block the frames are contiguous: when a buffer's timestamp is
 * more than [GAP_US] past where the audio so far ends, the part block is handed over and a new one starts at that
 * timestamp. A timestamp at or before the end of the audio so far (jitter, or a hostile file going backwards) changes
 * nothing, so block times only move forward, and timestamps are held to 0..[maxTimeUs], so a hostile one can't place
 * audio past the longest file the reader accepts.
 */
@OptIn(markerClass = [UnstableApi::class])
internal class PcmConverter(
    private val blockFrames: Int,
    private val onFormat: (PcmFormat) -> Unit,
    private val onBlock: (FloatArray, Int, Long) -> Unit,
    private val maxTimeUs: Long = Long.MAX_VALUE / 4,
) {
    private var format: PcmFormat? = null
    private var block = FloatArray(0)
    private var filled = 0
    private val shorts = ShortArray(SHORTS)
    private val carry = ByteArray(8)
    private var carried = 0
    private var bytesPerSample = 2

    /** The file time of the current block's first frame; null until the first buffer's timestamp is seen. */
    private var blockStartUs: Double? = null

    /** Converts [buffer], whose first byte is the audio at [timeUs] (its presentation timestamp). */
    fun accept(buffer: ByteBuffer, newFormat: PcmFormat, timeUs: Long) {
        if (newFormat != format) {
            flush()
            format = newFormat
            bytesPerSample = bytesPerSample(newFormat.encoding)
            block = FloatArray(blockFrames * newFormat.channels)
            carried = 0
            onFormat(newFormat)
        }
        place(timeUs)
        val encoding = newFormat.encoding
        while (carried > 0 && buffer.hasRemaining()) {
            carry[carried++] = buffer.get()
            if (carried == bytesPerSample) {
                put(decode(ByteBuffer.wrap(carry, 0, bytesPerSample), 0, encoding))
                carried = 0
            }
        }
        when (encoding) {
            C.ENCODING_PCM_16BIT -> putShorts(buffer, ByteOrder.LITTLE_ENDIAN)
            C.ENCODING_PCM_16BIT_BIG_ENDIAN -> putShorts(buffer, ByteOrder.BIG_ENDIAN)
            C.ENCODING_PCM_FLOAT -> putFloats(buffer)
        }
        var position = buffer.position()
        val end = buffer.limit()
        while (end - position >= bytesPerSample) {
            put(decode(buffer, position, encoding))
            position += bytesPerSample
        }
        buffer.position(position)
        while (buffer.hasRemaining()) carry[carried++] = buffer.get()
    }

    /** Hands over the whole frames gathered so far; a part frame at the end is dropped. */
    fun flush() {
        val channels = format?.channels ?: return
        val frames = filled / channels
        if (frames > 0) handOver(frames)
        filled = 0
    }

    /**
     * Where the audio of a buffer stamped [timeUs] goes: straight after the audio so far, unless the stamp is more than
     * [GAP_US] later (a gap). Only at a frame boundary; a buffer that starts inside a frame can't be placed apart from it.
     */
    private fun place(timeUs: Long) {
        val f = format ?: return
        if (carried != 0 || filled % f.channels != 0) return
        val t = timeUs.coerceIn(0, maxTimeUs).toDouble()
        val start = blockStartUs
        if (start == null) {
            blockStartUs = t
            return
        }
        val end = start + framesToUs(filled / f.channels)
        if (t - end > GAP_US) {
            flush()
            blockStartUs = t
        }
    }

    private fun framesToUs(frames: Int): Double {
        val rate = format?.sampleRate ?: 0
        return if (rate > 0) frames * 1_000_000.0 / rate else 0.0
    }

    /** Hands over the block's first [frames] frames with their time; the next block starts right after them. */
    private fun handOver(frames: Int) {
        val start = blockStartUs ?: 0.0
        blockStartUs = start + framesToUs(frames)
        onBlock(block, frames, Math.round(start))
    }

    private fun put(value: Float) {
        block[filled++] = value
        handOverIfFull()
    }

    private fun handOverIfFull() {
        if (filled == block.size) {
            filled = 0
            handOver(blockFrames)
        }
    }

    /**
     * Every whole 16-bit sample left in [buffer]. This and [putFloats] take what codecs give, in bulk: byte by byte it
     * was a sixth of a sound search's time on the phone (2026-12-23).
     */
    private fun putShorts(buffer: ByteBuffer, order: ByteOrder) {
        val source = buffer.duplicate().order(order).asShortBuffer()
        buffer.position(buffer.position() + source.remaining() * 2)
        while (source.hasRemaining()) {
            val n = minOf(source.remaining(), shorts.size, block.size - filled)
            source.get(shorts, 0, n)
            for (i in 0 until n) block[filled + i] = shorts[i] / 32768f
            filled += n
            handOverIfFull()
        }
    }

    private fun putFloats(buffer: ByteBuffer) {
        val source = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        buffer.position(buffer.position() + source.remaining() * 4)
        while (source.hasRemaining()) {
            val n = minOf(source.remaining(), block.size - filled)
            source.get(block, filled, n)
            filled += n
            handOverIfFull()
        }
    }

    companion object {
        /** Timestamps this far past the end of the audio so far are a gap; less is jitter (Matroska's are whole ms). */
        const val GAP_US = 10_000.0

        private const val SHORTS = 4_096

        val SUPPORTED = setOf(
            C.ENCODING_PCM_8BIT,
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_16BIT_BIG_ENDIAN,
            C.ENCODING_PCM_24BIT,
            C.ENCODING_PCM_24BIT_BIG_ENDIAN,
            C.ENCODING_PCM_32BIT,
            C.ENCODING_PCM_32BIT_BIG_ENDIAN,
            C.ENCODING_PCM_FLOAT,
        )

        fun bytesPerSample(encoding: Int): Int = when (encoding) {
            C.ENCODING_PCM_8BIT -> 1
            C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> 2
            C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 3
            else -> 4
        }

        /** The sample at absolute [at] in [b], whatever [b]'s byte order. */
        private fun decode(b: ByteBuffer, at: Int, encoding: Int): Float {
            fun u(i: Int) = b.get(at + i).toInt() and 0xFF
            return when (encoding) {
                C.ENCODING_PCM_8BIT -> (u(0) - 128) / 128f
                C.ENCODING_PCM_16BIT -> ((u(1) shl 8) or u(0)).toShort() / 32768f
                C.ENCODING_PCM_16BIT_BIG_ENDIAN -> ((u(0) shl 8) or u(1)).toShort() / 32768f
                C.ENCODING_PCM_24BIT -> (((u(2) shl 24) or (u(1) shl 16) or (u(0) shl 8)) shr 8) / 8_388_608f
                C.ENCODING_PCM_24BIT_BIG_ENDIAN -> (((u(0) shl 24) or (u(1) shl 16) or (u(2) shl 8)) shr 8) / 8_388_608f
                C.ENCODING_PCM_32BIT -> ((u(3) shl 24) or (u(2) shl 16) or (u(1) shl 8) or u(0)) / 2_147_483_648f
                C.ENCODING_PCM_32BIT_BIG_ENDIAN -> ((u(0) shl 24) or (u(1) shl 16) or (u(2) shl 8) or u(3)) / 2_147_483_648f
                else -> Float.fromBits((u(3) shl 24) or (u(2) shl 16) or (u(1) shl 8) or u(0))
            }
        }
    }
}
