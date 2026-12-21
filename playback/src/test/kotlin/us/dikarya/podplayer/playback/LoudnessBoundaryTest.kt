/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

@file:OptIn(UnstableApi::class)

package us.dikarya.podplayer.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.test.utils.FakeClock
import androidx.media3.test.utils.robolectric.ShadowMediaCodecConfig
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowMediaCodec

/**
 * M2-S2: the player holds the current episode and the next, so the sink starts on the next one's samples while the
 * current one is still audible. The gain must switch there, at the next episode's first sample inside the sink, not
 * when the engine hears of the transition. A real ExoPlayer with the production renderers and sink plays two files
 * through: raw PCM (WAV), and MP3 through a stand-in platform decoder (Robolectric's codec shadow), so both the
 * codec-free and the MediaCodec renderer paths are covered.
 */
@RunWith(AndroidJUnit4::class)
class LoudnessBoundaryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    /** A stand-in MP3 decoder: every frame in becomes 1,152 stereo frames of 16-bit PCM. */
    @get:Rule
    val codecs: ShadowMediaCodecConfig = ShadowMediaCodecConfig.withNoDefaultSupportedCodecs().apply {
        addCodec(
            ShadowMediaCodecConfig.CODEC_INFO_MPEG,
            false,
            ShadowMediaCodec.CodecConfig(64 * 1024, 64 * 1024) { input, output ->
                if (input.remaining() > 0) {
                    input.position(input.limit())
                    output.order(ByteOrder.LITTLE_ENDIAN)
                    repeat(MP3_FRAME_SAMPLES * 2) { output.putShort(1000) }
                }
            },
        )
    }

    private fun wav(name: String): File {
        val frames = WAV_FRAMES
        val b = ByteBuffer.allocate(44 + frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + frames * 4).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(2).putInt(44_100).putInt(44_100 * 4).putShort(4).putShort(16)
        b.put("data".toByteArray()).putInt(frames * 4)
        repeat(frames * 2) { b.putShort(1000) }
        return File(tmp.root, name).apply { writeBytes(b.array()) }
    }

    /** MPEG-1 Layer III, 128 kbit/s, 44.1 kHz, stereo: 417 bytes and 1,152 samples per frame. */
    private fun mp3(name: String): File {
        val frame = ByteArray(417).also {
            it[0] = 0xFF.toByte()
            it[1] = 0xFB.toByte()
            it[2] = 0x90.toByte()
        }
        val bytes = ByteArray(MP3_FRAMES * frame.size).also { out -> repeat(MP3_FRAMES) { frame.copyInto(out, it * frame.size) } }
        return File(tmp.root, name).apply { writeBytes(bytes) }
    }

    private fun item(id: Long, file: File, downloaded: Boolean): MediaItem = MediaItem.Builder()
        .setMediaId(id.toString())
        .setUri(Uri.fromFile(file))
        .setTag(ItemSource(id, file.takeIf { downloaded }, "https://media.example.com/$id.mp3", null))
        .build()

    /** Each stream the sink started: its episode (null: no gain) and the frames processed before it. */
    private fun streamsSeen(vararg items: MediaItem): List<Pair<Long?, Long>> {
        val processor = LoudnessProcessor(LoudnessGains())
        val seen = CopyOnWriteArrayList<Pair<Long?, Long>>()
        processor.onStream = { id, before -> seen += id to before }
        val context = appContext()
        val player = PlayerFactory.create(
            context,
            ProgressiveMediaSource.Factory(FileDataSource.Factory()),
            FakeClock(true),
            PlayerFactory.NoImageRenderersFactory(context, processor),
        )
        try {
            player.setMediaItems(items.toList())
            player.prepare()
            player.play()
            TestPlayerRunHelper.run(player).untilState(Player.STATE_ENDED)
        } finally {
            player.release()
        }
        // Consecutive repeats (a flush within the same episode) collapse; a return to episode 1 would not.
        return seen.filterIndexed { i, s -> i == 0 || s.first != seen[i - 1].first }
    }

    @Test
    fun theSinkNamesEachEpisodeAtItsFirstSample() {
        val seen = streamsSeen(item(1, wav("a.wav"), downloaded = true), item(2, wav("b.wav"), downloaded = true))
        assertEquals(listOf(1L to 0L, 2L to WAV_FRAMES.toLong()), seen)
    }

    @Test
    fun aStreamAfterADownloadGetsNoGain() {
        val seen = streamsSeen(item(1, wav("a.wav"), downloaded = true), item(2, wav("b.wav"), downloaded = false))
        assertEquals(listOf(1L to 0L, null to WAV_FRAMES.toLong()), seen)
    }

    @Test
    fun decodedEpisodesSwitchAtTheirFirstSampleToo() {
        val seen = streamsSeen(item(1, mp3("a.mp3"), downloaded = true), item(2, mp3("b.mp3"), downloaded = true))
        assertEquals(listOf(1L, 2L), seen.map { it.first })
        assertEquals("every frame of episode 1 first", MP3_FRAMES * MP3_FRAME_SAMPLES.toLong(), seen[1].second)
    }

    private companion object {
        const val WAV_FRAMES = 44_100
        const val MP3_FRAMES = 40
        const val MP3_FRAME_SAMPLES = 1152
    }
}
