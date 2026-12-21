/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.jobs.PodplayerWorkerFactory
import us.dikarya.podplayer.core.jobs.appContext

/** M2-S6: searching downloads for sounds is low-priority background work, one at a time, never failing the chain. */
@RunWith(AndroidJUnit4::class)
class SoundScanWorkerTest {
    private val context = appContext()
    private lateinit var workManager: WorkManager

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        workManager = WorkManager.getInstance(context)
    }

    @After
    fun tearDown() = WorkManagerTestInitHelper.closeWorkDatabase()

    @Test
    fun itIsOneUniqueChainThatWaitsForEnoughBattery() {
        SoundScanWorker.enqueue(workManager)
        SoundScanWorker.enqueue(workManager)
        val infos = workManager.getWorkInfosForUniqueWork(SoundScanWorker.NAME).get()
        assertTrue(infos.isNotEmpty())
        for (info in infos) {
            assertTrue("battery not low", info.constraints.requiresBatteryNotLow())
            assertEquals("never waits for charging", false, info.constraints.requiresCharging())
            assertEquals("never waits for idle", false, info.constraints.requiresDeviceIdle())
        }
    }

    private fun worker(task: SoundScanTask): SoundScanWorker {
        val factory = PodplayerWorkerFactory(
            backups = { error("unused") },
            refresher = { error("unused") },
            downloads = { error("unused") },
            notifications = { error("unused") },
            soundScans = { task },
        )
        return TestListenableWorkerBuilder<SoundScanWorker>(context).setWorkerFactory(factory).build()
    }

    @Test
    fun theWorkerSearchesWhatIsPending() = runBlocking {
        var runs = 0
        val result = worker { runs++; 2 }.doWork()
        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(1, runs)
    }

    @Test
    fun anUnexpectedErrorDoesntFailTheChain() = runBlocking {
        assertEquals(ListenableWorker.Result.success(), worker { error("boom") }.doWork())
    }
}
