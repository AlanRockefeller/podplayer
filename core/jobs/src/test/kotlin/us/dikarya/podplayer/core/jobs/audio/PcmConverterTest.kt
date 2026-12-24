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
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

/** M2-S2: the same samples come out whatever the encoding, the kind of buffer and wherever the buffers are cut. */
@OptIn(markerClass = [UnstableApi::class])
class PcmConverterTest {
    /** [values] (each a whole number of 1/32768ths) as bytes in [encoding]. */
    private fun encode(values: IntArray, encoding: Int): ByteArray {
        val size = PcmConverter.bytesPerSample(encoding)
        val out = ByteBuffer.allocate(values.size * size)
        for (v in values) {
            when (encoding) {
                C.ENCODING_PCM_16BIT -> out.order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort())
                C.ENCODING_PCM_16BIT_BIG_ENDIAN -> out.order(ByteOrder.BIG_ENDIAN).putShort(v.toShort())
                C.ENCODING_PCM_24BIT -> out.put(0).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort())
                C.ENCODING_PCM_24BIT_BIG_ENDIAN -> out.order(ByteOrder.BIG_ENDIAN).putShort(v.toShort()).put(0)
                C.ENCODING_PCM_32BIT -> out.order(ByteOrder.LITTLE_ENDIAN).putInt(v shl 16)
                C.ENCODING_PCM_32BIT_BIG_ENDIAN -> out.order(ByteOrder.BIG_ENDIAN).putInt(v shl 16)
                else -> out.order(ByteOrder.LITTLE_ENDIAN).putFloat(v / 32768f)
            }
        }
        return out.array()
    }

    @Test
    fun everyEncodingComesOutExactlyWhereverTheBuffersAreCut() {
        val random = Random(11)
        val values = IntArray(6_002) { random.nextInt(-32_768, 32_768) }.also {
            it[0] = -32_768
            it[1] = 32_767
        }
        for (encoding in PcmConverter.SUPPORTED - C.ENCODING_PCM_8BIT) {
            val bytes = encode(values, encoding)
            for (direct in listOf(false, true)) for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
                val got = ArrayList<Float>()
                val blocks = ArrayList<Int>()
                val converter = PcmConverter(256, onFormat = {}, onBlock = { block, frames, _ ->
                    blocks += frames
                    for (i in 0 until frames * 2) got += block[i]
                })
                var at = 0
                while (at < bytes.size) {
                    // Cuts anywhere, inside samples too; the audio doesn't start at the buffer's first byte.
                    val n = minOf(random.nextInt(1, 3_000), bytes.size - at)
                    val buffer = (if (direct) ByteBuffer.allocateDirect(n + 3) else ByteBuffer.allocate(n + 3)).order(order)
                    buffer.position(3)
                    buffer.put(bytes, at, n)
                    buffer.position(3)
                    converter.accept(buffer, PcmFormat(8_000, 2, encoding), 0)
                    assertEquals("all of it was taken", 0, buffer.remaining())
                    at += n
                }
                converter.flush()
                val what = "encoding $encoding, direct $direct, $order"
                assertEquals(what, values.size, got.size)
                for (i in values.indices) assertEquals("$what, sample $i", values[i] / 32768f, got[i], 0f)
                assertEquals("$what: whole blocks", listOf(256), blocks.dropLast(1).distinct())
            }
        }
    }
}
