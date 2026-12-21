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

/**
 * Turns PCM bytes in any of Media3's PCM encodings into interleaved floats in -1..1, in blocks of [blockFrames]
 * frames. A sample split across two buffers is carried over. A new format flushes the part block first.
 */
@OptIn(markerClass = [UnstableApi::class])
internal class PcmConverter(
    private val blockFrames: Int,
    private val onFormat: (PcmFormat) -> Unit,
    private val onBlock: (FloatArray, Int) -> Unit,
) {
    private var format: PcmFormat? = null
    private var block = FloatArray(0)
    private var filled = 0
    private val carry = ByteArray(8)
    private var carried = 0
    private var bytesPerSample = 2

    fun accept(buffer: ByteBuffer, newFormat: PcmFormat) {
        if (newFormat != format) {
            flush()
            format = newFormat
            bytesPerSample = bytesPerSample(newFormat.encoding)
            block = FloatArray(blockFrames * newFormat.channels)
            carried = 0
            onFormat(newFormat)
        }
        val encoding = newFormat.encoding
        while (carried > 0 && buffer.hasRemaining()) {
            carry[carried++] = buffer.get()
            if (carried == bytesPerSample) {
                put(decode(ByteBuffer.wrap(carry, 0, bytesPerSample), 0, encoding))
                carried = 0
            }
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
        if (frames > 0) onBlock(block, frames)
        filled = 0
    }

    private fun put(value: Float) {
        block[filled++] = value
        if (filled == block.size) {
            onBlock(block, blockFrames)
            filled = 0
        }
    }

    companion object {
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
