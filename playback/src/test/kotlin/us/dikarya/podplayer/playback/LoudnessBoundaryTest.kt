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

/**
 * M2-S2: the player holds the current episode and the next, so the sink starts on the next one's samples while the
 * current one is still audible. The gain must switch there, inside the sink, not when the engine hears of the
 * transition. A real ExoPlayer with the production renderers and sink, playing two WAV files through.
 */
@RunWith(AndroidJUnit4::class)
class LoudnessBoundaryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun wav(name: String, seconds: Int = 1): File {
        val frames = 44_100 * seconds
        val b = ByteBuffer.allocate(44 + frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + frames * 4).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(2).putInt(44_100).putInt(44_100 * 4).putShort(4).putShort(16)
        b.put("data".toByteArray()).putInt(frames * 4)
        repeat(frames * 2) { b.putShort(1000) }
        return File(tmp.root, name).apply { writeBytes(b.array()) }
    }

    private fun item(id: Long, file: File, downloaded: Boolean): MediaItem = MediaItem.Builder()
        .setMediaId(id.toString())
        .setUri(Uri.fromFile(file))
        .setTag(ItemSource(id, file.takeIf { downloaded }, "https://media.example.com/$id.mp3", null))
        .build()

    private fun streamsSeen(vararg items: MediaItem): List<Long?> {
        val gains = LoudnessGains().apply {
            set(1, 6f)
            set(2, -6f)
        }
        val processor = LoudnessProcessor(gains)
        val seen = CopyOnWriteArrayList<Long?>()
        processor.onStream = { seen += it }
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
        return seen.toList()
    }

    @Test
    fun theSinkNamesEachEpisodeAsItsSamplesStart() {
        val seen = streamsSeen(item(1, wav("a.wav"), downloaded = true), item(2, wav("b.wav"), downloaded = true))
        assertEquals(listOf(1L, 2L), seen.distinct())
    }

    @Test
    fun aStreamAfterADownloadGetsNoGain() {
        val seen = streamsSeen(item(1, wav("a.wav"), downloaded = true), item(2, wav("b.wav"), downloaded = false))
        assertEquals(listOf(1L, null), seen.distinct())
    }
}
