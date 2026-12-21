/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertTrue
import org.junit.Test
import us.dikarya.podplayer.core.jobs.audio.LoudnessTask
import us.dikarya.podplayer.dev.measureLoudnessNow

/**
 * M2-S2 review: the Developer screen's "measure now" runs in the screen's scope. Leaving the screen must stop the
 * decode, or the measurer keeps its lock and the scheduled worker waits for a decode nobody is looking at.
 */
class MeasureLoudnessNowTest {
    @Test
    fun leavingTheScreenStopsTheMeasurement() {
        val started = CountDownLatch(1)
        val returned = CountDownLatch(1)
        // Like PcmReader: a long decode that polls its stop callback between steps.
        val task = LoudnessTask { stopped ->
            started.countDown()
            val giveUpAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (!stopped() && System.nanoTime() < giveUpAt) Thread.sleep(1)
            returned.countDown()
            0
        }
        val screen = CoroutineScope(SupervisorJob())
        measureLoudnessNow(screen, task)
        assertTrue("started", started.await(10, TimeUnit.SECONDS))
        screen.cancel() // The screen leaves the composition.
        assertTrue("the decode was told to stop", returned.await(5, TimeUnit.SECONDS))
    }
}
