/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import us.dikarya.podplayer.dev.bufferStatsLines
import us.dikarya.podplayer.playback.BufferStats

/** Owner, 2026-12-01: while buffering, debug builds say what is buffered and how much more will be. */
@RunWith(AndroidJUnit4::class)
@Config(application = android.app.Application::class)
class BufferStatsPanelTest {
    private val resources = ApplicationProvider.getApplicationContext<Context>().resources

    @Test
    fun aPartDownloadBufferingShowsWhatIsLoadedAndWhatIsToCome() {
        val stats = BufferStats(
            source = BufferStats.Source.PartDownload,
            partBytes = 12L * 1_048_576,
            partTotalBytes = 48L * 1_048_576,
            bufferedAheadMs = 1_000,
            resumeAtMs = 5_000,
            goalMinMs = 600_000,
            goalMaxMs = 900_000,
            goalBytes = 96L * 1_048_576,
            loading = true,
            networkBytes = 3L * 1_048_576,
            rateBytesPerSecond = 16_000,
            bitrate = 128_000,
            bufferingForMs = 2_500,
        )
        assertEquals(
            listOf(
                "Buffering for 2.5 s · loading",
                "12.0 MiB of 48.0 MiB on the phone, the rest streamed",
                "Buffered ahead: 1.0 s; plays again at 5.0 s",
                "Then loads 10 min–15 min ahead (at most 96.0 MiB)",
                "Received 3.0 MiB · 16 KiB/s · audio 128 kbit/s",
                "About 4.0 s until it plays",
            ),
            bufferStatsLines(stats, resources),
        )
    }

    @Test
    fun theDebugBuildHasThePanel() {
        assertNotNull(BuildTypeSetup.bufferStatsPanel)
    }
}
