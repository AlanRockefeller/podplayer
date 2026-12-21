/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.repo

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.cash.turbine.test
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.data.FEED_URL
import us.dikarya.podplayer.core.data.TestClock
import us.dikarya.podplayer.core.data.db.PodDatabase
import us.dikarya.podplayer.core.data.episode
import us.dikarya.podplayer.core.data.openDatabase
import us.dikarya.podplayer.core.data.parsedFeed
import us.dikarya.podplayer.core.model.DecodeProblem
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.model.LoudnessMeasurement
import us.dikarya.podplayer.core.model.MediaFile
import us.dikarya.podplayer.core.model.ShowLoudness

/** M2-S2: one loudness measurement per finished download, kept only while that very download is on the phone. */
@RunWith(AndroidJUnit4::class)
class LoudnessRepositoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val clock = TestClock()
    private lateinit var db: PodDatabase
    private lateinit var repos: Repositories
    private var feedId = 0L
    private var one = 0L
    private var two = 0L

    @Before
    fun setUp() = runBlocking {
        db = openDatabase(File(tmp.root, "test.db"))
        repos = Repositories(db, clock) { "device-1" }
        feedId = (repos.feeds.subscribe(FEED_URL, false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, parsedFeed(listOf(episode(1), episode(2))))
        val episodes = repos.episodes.forFeed(feedId).first()
        one = episodes.single { it.title == "Episode 1" }.id
        two = episodes.single { it.title == "Episode 2" }.id
    }

    @After
    fun tearDown() = db.close()

    private suspend fun complete(id: Long, at: Long) {
        if (repos.media.get(id) == null) repos.media.upsert(MediaFile(id, "media/$id/a.mp3", DownloadState.Downloading, 0, null, null, null))
        repos.media.markComplete(id, 1_000, 60_000, "audio/mpeg", at)
    }

    private fun measured(id: Long, completedAt: Long, lufs: Double? = -20.5, problem: DecodeProblem? = null) = LoudnessMeasurement(
        episodeId = id,
        completedAt = completedAt,
        integratedLufs = lufs,
        samplePeak = 0.9f,
        channels = 2,
        sampleRate = 44_100,
        durationMs = 60_000,
        decodeMs = 1_200,
        peakHeapBytes = 3_000_000,
        decoder = "c2.android.mp3.decoder",
        problem = problem,
        measuredAt = 99,
    )

    @Test
    fun finishedDownloadsWithoutAMeasurementArePending() = runBlocking {
        complete(one, at = 10)
        repos.media.upsert(MediaFile(two, "media/2/a.mp3", DownloadState.Paused, 500, 1_000, null, null))
        assertEquals(listOf(LoudnessJob(one, 10, "media/$one/a.mp3")), repos.loudness.pending())
        assertTrue(repos.loudness.store(measured(one, 10)))
        assertEquals(emptyList<LoudnessJob>(), repos.loudness.pending())
        assertEquals(measured(one, 10), repos.loudness.measurement(one))
    }

    @Test
    fun aFailedMeasurementIsKeptAndNotRetriedForTheSameDownload() = runBlocking {
        complete(one, at = 10)
        assertTrue(repos.loudness.store(measured(one, 10, lufs = null, problem = DecodeProblem.NoDecoder)))
        assertEquals(DecodeProblem.NoDecoder, repos.loudness.measurement(one)!!.problem)
        assertEquals(emptyList<LoudnessJob>(), repos.loudness.pending())
    }

    @Test
    fun aMeasurementOfAnOlderDownloadIsNotStored() = runBlocking {
        complete(one, at = 10)
        // Downloaded again while the first copy was being measured.
        complete(one, at = 20)
        assertFalse(repos.loudness.store(measured(one, 10)))
        assertNull(repos.loudness.measurement(one))
        assertEquals(listOf(20L), repos.loudness.pending().map { it.completedAt })
    }

    @Test
    fun aDownloadDoneAgainIsMeasuredAgain() = runBlocking {
        complete(one, at = 10)
        repos.loudness.store(measured(one, 10))
        complete(one, at = 20)
        assertNull("the old copy's value doesn't apply to the new file", repos.loudness.measurement(one))
        assertEquals(listOf(one), repos.loudness.pending().map { it.episodeId })
        assertTrue(repos.loudness.store(measured(one, 20, lufs = -14.0)))
        assertEquals(-14.0, repos.loudness.measurement(one)!!.integratedLufs!!, 0.0)
    }

    @Test
    fun theMeasurementGoesWithItsDownload() = runBlocking {
        complete(one, at = 10)
        repos.loudness.store(measured(one, 10))
        repos.media.delete(one)
        assertNull(repos.loudness.measurement(one))
        assertFalse("no row for a download that's gone", repos.loudness.store(measured(one, 10)))
        assertEquals(emptyList<MeasuredDownload>(), repos.loudness.all().first())
    }

    @Test
    fun unsubscribingTakesTheMeasurementsToo() = runBlocking {
        complete(one, at = 10)
        repos.loudness.store(measured(one, 10))
        repos.feeds.unsubscribe(feedId)
        assertEquals(emptyList<MeasuredDownload>(), repos.loudness.all().first())
    }

    @Test
    fun valuesThatArentFiniteAreStoredAsNoValue() = runBlocking {
        complete(one, at = 10)
        repos.loudness.store(measured(one, 10, lufs = Double.NaN).copy(samplePeak = Float.POSITIVE_INFINITY))
        val stored = repos.loudness.measurement(one)!!
        assertNull(stored.integratedLufs)
        assertNull(stored.samplePeak)
    }

    @Test
    fun theDeveloperListShowsEachMeasurementWithItsEpisode() = runBlocking {
        complete(one, at = 10)
        complete(two, at = 11)
        repos.loudness.store(measured(one, 10))
        repos.loudness.store(measured(two, 11, problem = DecodeProblem.DecoderFailed, lufs = null))
        val rows = repos.loudness.all().first()
        assertEquals(setOf("Episode 1", "Episode 2"), rows.map { it.episodeTitle }.toSet())
        assertEquals(DecodeProblem.DecoderFailed, rows.single { it.measurement.episodeId == two }.measurement.problem)
    }

    @Test
    fun theMeasurementCanBeWatched() = runBlocking {
        complete(one, at = 10)
        repos.loudness.observe(one).test {
            assertNull(awaitItem())
            repos.loudness.store(measured(one, 10))
            assertEquals(-20.5, awaitItem()!!.integratedLufs!!, 0.0)
            complete(one, at = 30)
            assertNull("stale once downloaded again", awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aShowIsLevelledWithNoOffsetUntilChanged() = runBlocking {
        assertEquals(ShowLoudness(), repos.feedSettings.loudness(feedId).first())
        repos.feedSettings.setLoudness(feedId, ShowLoudness(off = false, offsetDb = 3f))
        assertEquals(ShowLoudness(offsetDb = 3f), repos.feedSettings.loudness(feedId).first())
        repos.feedSettings.setLoudness(feedId, ShowLoudness(off = true, offsetDb = 3f))
        assertEquals(ShowLoudness(off = true, offsetDb = 3f), repos.feedSettings.loudnessNow(feedId))
        // The speed set before is untouched.
        repos.feedSettings.setSpeed(feedId, 1.5f)
        assertEquals(ShowLoudness(off = true, offsetDb = 3f), repos.feedSettings.loudnessNow(feedId))
        assertEquals(1.5f, repos.feedSettings.speed(feedId).first())
    }

    @Test
    fun aShowsOffsetIsHeldToItsRange() = runBlocking {
        repos.feedSettings.setLoudness(feedId, ShowLoudness(offsetDb = 40f))
        assertEquals(6f, repos.feedSettings.loudnessNow(feedId).offsetDb, 0f)
        repos.feedSettings.setLoudness(feedId, ShowLoudness(offsetDb = Float.NaN))
        assertEquals(0f, repos.feedSettings.loudnessNow(feedId).offsetDb, 0f)
        repos.feedSettings.setLoudness(9_999, ShowLoudness(off = true))
        assertEquals("no show, nothing stored", ShowLoudness(), repos.feedSettings.loudnessNow(9_999))
    }
}
