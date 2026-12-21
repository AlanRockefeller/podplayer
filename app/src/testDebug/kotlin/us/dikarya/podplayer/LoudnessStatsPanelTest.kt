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
import us.dikarya.podplayer.core.data.repo.MeasuredDownload
import us.dikarya.podplayer.core.model.DecodeProblem
import us.dikarya.podplayer.core.model.LoudnessMeasurement
import us.dikarya.podplayer.dev.loudnessLines

/** M2-S2: the Developer screen shows each measurement, its decode speed and memory, and why one failed. */
@RunWith(AndroidJUnit4::class)
@Config(application = android.app.Application::class)
class LoudnessStatsPanelTest {
    private val resources = ApplicationProvider.getApplicationContext<Context>().resources

    private val measured = LoudnessMeasurement(
        episodeId = 42,
        completedAt = 1,
        integratedLufs = -19.44,
        samplePeak = 0.5f,
        channels = 2,
        sampleRate = 44_100,
        durationMs = 3_723_000,
        decodeMs = 37_230,
        peakHeapBytes = 12L * 1_048_576,
        decoder = "c2.android.mp3.decoder",
        problem = null,
        measuredAt = 2,
    )

    @Test
    fun aMeasurementShowsLevelSpeedAndMemory() {
        assertEquals(
            listOf(
                "#42 · An episode",
                "-19.4 LUFS · sample peak -6.0 dBFS",
                "Decoded 1:02:03 in 37.2 s (100× real time) · c2.android.mp3.decoder",
                "2 ch · 44.1 kHz · heap peak about 12.0 MiB",
            ),
            loudnessLines(MeasuredDownload(measured, "An episode"), resources),
        )
    }

    @Test
    fun aFailureSaysWhy() {
        val failed = measured.copy(integratedLufs = null, samplePeak = null, problem = DecodeProblem.NoDecoder, decoder = null, durationMs = 0)
        val lines = loudnessLines(MeasuredDownload(failed, null), resources)
        assertEquals("#42 · ?", lines[0])
        assertEquals("Not measured: NoDecoder", lines[1])
        assertEquals("Decoded 0:00 in 37.2 s (?× real time) · ?", lines[2])
    }
}
