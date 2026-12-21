/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Matroska files built in code: one 16-bit little-endian PCM track (`A_PCM/INT/LIT`, no codec needed) and one
 * cluster holding a single SimpleBlock whose frames use fixed-size lacing, so Media3's extractor commits every frame
 * of the block in one read.
 */
internal object TestMkv {
    /** [frames] laced frames of [frameBytes] bytes each (even), mono 16-bit at [rate]; sample n of the file is n. */
    fun lacedPcm(frames: Int, frameBytes: Int, rate: Int = 8_000): ByteArray {
        require(frames in 1..256 && frameBytes % 2 == 0)
        val audio = ByteArray(frames * frameBytes)
        for (i in 0 until audio.size / 2) {
            val v = (i % 32_000).toShort().toInt()
            audio[2 * i] = v.toByte()
            audio[2 * i + 1] = (v shr 8).toByte()
        }
        val block = ByteArrayOutputStream().apply {
            write(0x81) // track 1
            write(0)
            write(0) // timecode 0
            if (frames == 1) {
                write(0x80) // keyframe, no lacing
            } else {
                write(0x80 or 0x04) // keyframe, fixed-size lacing
                write(frames - 1)
            }
            write(audio)
        }.toByteArray()
        val header = element(
            0x1A45DFA3,
            uint(0x4286, 1) + uint(0x42F7, 1) + uint(0x42F2, 4) + uint(0x42F3, 8) +
                element(0x4282, "matroska".toByteArray()) + uint(0x4287, 4) + uint(0x4285, 2),
        )
        val info = element(0x1549A966, uint(0x2AD7B1, 1_000_000))
        val audioSettings = element(0xE1, element(0xB5, ByteBuffer.allocate(8).putDouble(rate.toDouble()).array()) + uint(0x9F, 1) + uint(0x6264, 16))
        val track = element(
            0xAE,
            uint(0xD7, 1) + uint(0x73C5, 1) + uint(0x83, 2) + element(0x86, "A_PCM/INT/LIT".toByteArray()) + audioSettings,
        )
        val tracks = element(0x1654AE6B, track)
        val cluster = element(0x1F43B675, uint(0xE7, 0) + element(0xA3, block))
        return header + element(0x18538067, info + tracks + cluster)
    }

    private fun id(id: Int): ByteArray = when {
        id > 0xFFFFFF -> byteArrayOf((id ushr 24).toByte(), (id ushr 16).toByte(), (id ushr 8).toByte(), id.toByte())
        id > 0xFFFF -> byteArrayOf((id ushr 16).toByte(), (id ushr 8).toByte(), id.toByte())
        id > 0xFF -> byteArrayOf((id ushr 8).toByte(), id.toByte())
        else -> byteArrayOf(id.toByte())
    }

    /** An element with an 8-byte size field. */
    private fun element(id: Int, body: ByteArray): ByteArray {
        val size = ByteArray(8)
        size[0] = 0x01
        var n = body.size.toLong()
        for (i in 7 downTo 1) {
            size[i] = n.toByte()
            n = n ushr 8
        }
        return id(id) + size + body
    }

    private fun uint(id: Int, value: Long): ByteArray = element(id, ByteBuffer.allocate(8).putLong(value).array())

    private fun uint(id: Int, value: Int): ByteArray = uint(id, value.toLong())
}
