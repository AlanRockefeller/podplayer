/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** WAV files built in code from float samples, in each PCM encoding Media3's WAV extractor reads. */
internal object TestWav {
    enum class Encoding(val bits: Int, val formatTag: Int) { U8(8, 1), S16(16, 1), S24(24, 1), S32(32, 1), F32(32, 3) }

    /** [samples] interleaved; [declaredDataBytes] overrides the data chunk's size (a truncated file claims more). */
    fun build(rate: Int, channels: Int, samples: FloatArray, encoding: Encoding = Encoding.S16, declaredDataBytes: Int? = null): ByteArray {
        val bytesPerSample = encoding.bits / 8
        val dataBytes = samples.size * bytesPerSample
        val b = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + (declaredDataBytes ?: dataBytes)).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(encoding.formatTag.toShort()).putShort(channels.toShort())
        b.putInt(rate).putInt(rate * channels * bytesPerSample).putShort((channels * bytesPerSample).toShort()).putShort(encoding.bits.toShort())
        b.put("data".toByteArray()).putInt(declaredDataBytes ?: dataBytes)
        for (x in samples) {
            val v = x.coerceIn(-1f, 1f)
            when (encoding) {
                Encoding.U8 -> b.put(((v * 127f).roundToInt() + 128).toByte())
                Encoding.S16 -> b.putShort((v * 32767f).roundToInt().toShort())
                Encoding.S24 -> {
                    val i = (v * 8_388_607f).roundToInt()
                    b.put(i.toByte()).put((i shr 8).toByte()).put((i shr 16).toByte())
                }
                Encoding.S32 -> b.putInt((v.toDouble() * Int.MAX_VALUE).roundToInt())
                Encoding.F32 -> b.putFloat(v)
            }
        }
        return b.array()
    }
}
