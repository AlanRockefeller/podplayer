/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** Owner, 2026-12-01: "when buffering, give some stats on what has buffered and how much will buffer" (debug builds). */
@RunWith(AndroidJUnit4::class)
class BufferStatsTest {
    private fun stats(
        aheadMs: Long = 1_000,
        resumeAtMs: Long = 5_000,
        rate: Long? = 16_000,
        bitrate: Long? = 128_000,
        source: BufferStats.Source = BufferStats.Source.Stream,
    ) = BufferStats(
        source = source,
        partBytes = null,
        partTotalBytes = null,
        bufferedAheadMs = aheadMs,
        resumeAtMs = resumeAtMs,
        goalMinMs = PlayerFactory.Buffers.STREAM_MIN_MS.toLong(),
        goalMaxMs = PlayerFactory.Buffers.STREAM_MAX_MS.toLong(),
        goalBytes = PlayerFactory.Buffers.TARGET_BYTES.toLong(),
        loading = true,
        networkBytes = 50_000,
        rateBytesPerSecond = rate,
        bitrate = bitrate,
        bufferingForMs = 3_000,
    )

    @Test
    fun theWaitIsTheMissingAudioAtTheBitrateOverTheDownloadRate() {
        // 4 s missing at 128 kbit/s = 64 000 bytes; at 16 000 bytes/s that is 4 s.
        assertEquals(4_000L, stats().resumeInMs)
    }

    @Test
    fun noWaitOnceEnoughIsBuffered() {
        assertEquals(0L, stats(aheadMs = 6_000).resumeInMs)
    }

    @Test
    fun noGuessWithoutARateOrABitrate() {
        assertNull(stats(rate = null).resumeInMs)
        assertNull(stats(rate = 0).resumeInMs)
        assertNull(stats(bitrate = null).resumeInMs)
    }

    @Test
    fun theStatsSurviveTheTripToTheScreens() {
        val sent = stats(source = BufferStats.Source.PartDownload).copy(partBytes = 1_000, partTotalBytes = 4_000)
        assertEquals(sent, BufferStats.from(sent.toBundle()))
        assertEquals(stats(rate = null, bitrate = null), BufferStats.from(stats(rate = null, bitrate = null).toBundle()))
        assertNull(BufferStats.from(android.os.Bundle()))
    }

    @Test
    fun theMeterCountsNetworkBytesOnlyAndMeasuresARate() {
        var now = 0L
        val meter = LoadMeter { now }
        val spec = DataSpec(Uri.parse("https://media.example.com/a.mp3"))
        meter.onBytesTransferred(FakeSource, spec, true, 10_000)
        meter.onBytesTransferred(FakeSource, spec, false, 99_999)
        assertEquals(10_000, meter.bytes)
        assertNull("one sample is no rate", meter.sample())
        now = 2_000
        meter.onBytesTransferred(FakeSource, spec, true, 20_000)
        assertEquals(10_000L, meter.sample())
    }

    /** CodeRabbit review, PR #18: each buffering episode and each item gets its own timer and history. */
    @Test
    fun theBufferingHistoryFollowsEventsAndStartsAfreshForANewItem() {
        var now = 1_000L
        val history = BufferingHistory { now }
        history.onBuffering(true)
        now = 3_000
        history.onBuffering(true)
        assertEquals("still the same episode", 1_000L, history.bufferingSince)
        history.onPlaying()
        history.onBuffering(false)
        assertNull(history.bufferingSince)
        now = 4_000
        history.onBuffering(true)
        assertEquals(4_000L, history.bufferingSince)
        assertEquals("a stall after playing", true, history.played)

        now = 5_000
        history.onItemChanged(buffering = true)
        assertEquals("the new item's own wait", 5_000L, history.bufferingSince)
        assertEquals("the new item hasn't played", false, history.played)
    }

    private object FakeSource : androidx.media3.datasource.DataSource {
        override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long = C.LENGTH_UNSET.toLong()
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = C.RESULT_END_OF_INPUT
        override fun getUri(): Uri? = null
        override fun close() = Unit
    }
}
