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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import us.dikarya.podplayer.core.data.repo.ListedSoundMatch
import us.dikarya.podplayer.core.data.repo.ListedSoundScan
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.DecodeProblem
import us.dikarya.podplayer.core.model.SoundMatch
import us.dikarya.podplayer.core.model.SoundScan
import us.dikarya.podplayer.dev.soundMatchLines
import us.dikarya.podplayer.dev.soundScanLines

/** M2-S6: the Developer screen shows each sound search with its CPU time per hour of audio, and each match's score. */
@RunWith(AndroidJUnit4::class)
@Config(application = android.app.Application::class)
class SoundStatsPanelTest {
    private val resources = ApplicationProvider.getApplicationContext<Context>().resources

    private val scan = SoundScan(episodeId = 42, templateId = 7, completedAt = 1, scannedAt = 2, audioMs = 3_723_000, cpuMs = 15_512, matches = 3, problem = null)

    @Test
    fun aSearchShowsItsCpuTimePerHourOfAudio() {
        assertEquals(
            listOf(
                "#42 · An episode",
                "Sound #7 · Bell",
                "Matches: 3",
                "CPU 15.5 s for 1:02:03 of audio (15.0 s per hour of audio)",
            ),
            soundScanLines(ListedSoundScan(scan, "An episode", "Bell"), resources),
        )
    }

    @Test
    fun aFailedSearchSaysWhy() {
        val lines = soundScanLines(ListedSoundScan(scan.copy(problem = DecodeProblem.NoDecoder, audioMs = 0, matches = 0), null, null), resources)
        assertEquals(listOf("#42 · ?", "Sound #7 · ?", "Not searched: NoDecoder", "CPU 15.5 s for 0:00 of audio (? per hour of audio)"), lines)
    }

    @Test
    fun aMatchShowsWhereAndItsScore() {
        val match = SoundMatch(episodeId = 42, templateId = 7, startMs = 754_300, endMs = 756_000, score = 0.9134f)
        assertEquals(
            listOf("#42 · An episode", "12:34 to 12:36 · score 0.91 · Bell (PaidAd)"),
            soundMatchLines(ListedSoundMatch(match, "An episode", "Bell", BreakCategory.PaidAd), resources),
        )
        assertEquals("12:34 to 12:36 · score 0.91 · #7 (PaidAd)", soundMatchLines(ListedSoundMatch(match, null, null, BreakCategory.PaidAd), resources)[1])
    }
}
