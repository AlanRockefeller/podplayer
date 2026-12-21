/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.repo

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.DecodeProblem
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.model.MediaFile
import us.dikarya.podplayer.core.model.NewSoundTemplate
import us.dikarya.podplayer.core.model.SoundMatch
import us.dikarya.podplayer.core.model.SoundTemplateRules

/** M2-S6: sounds per show, and scans and matches kept only for the download copy they searched. */
@RunWith(AndroidJUnit4::class)
class SoundTemplateRepositoryTest {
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

    private val sounds get() = repos.soundTemplates

    private suspend fun complete(id: Long, at: Long) {
        if (repos.media.get(id) == null) repos.media.upsert(MediaFile(id, "media/$id/a.mp3", DownloadState.Downloading, 0, null, null, null))
        repos.media.markComplete(id, 1_000, 60_000, "audio/mpeg", at)
    }

    private fun pcm(seconds: Double) = FloatArray((seconds * SoundTemplateRules.SAMPLE_RATE).toInt()) { (it % 100) / 100f - 0.5f }

    private suspend fun add(name: String? = "Chime", seconds: Double = 1.5, show: Long = feedId): AddSoundResult =
        sounds.add(NewSoundTemplate(show, BreakCategory.PaidAd, name, pcm(seconds), one, 42_000))

    private suspend fun added(name: String? = "Chime"): Long = (add(name) as AddSoundResult.Added).id

    private fun outcome(template: Long, vararg starts: Long, problem: DecodeProblem? = null) =
        SoundScanOutcome(template, starts.map { SoundMatch(0, template, it, it + 1_500, 0.9f) }, 60_000, 800, problem)

    @Test
    fun aSoundIsSavedForItsShowWithItsPcm() = runBlocking {
        clock.now = 5_000
        val id = added("  Mid-roll   chime ")
        val saved = sounds.forShow(feedId).first().single()
        assertEquals(id, saved.id)
        assertEquals("Mid-roll chime", saved.name)
        assertEquals(BreakCategory.PaidAd, saved.category)
        assertEquals(1_500L, saved.lengthMs)
        assertEquals(5_000L, saved.createdAt)
        assertEquals(one, saved.sourceEpisodeId)
        assertEquals(42_000L, saved.sourceStartMs)
        assertArrayEquals(pcm(1.5), sounds.pcm(id)!!, 1f / 16_000)
        assertEquals(saved, sounds.get(id))
    }

    @Test
    fun onlyOneToFourSecondsIsSaved() = runBlocking {
        assertEquals(AddSoundResult.BadLength, add(seconds = 0.9))
        assertEquals(AddSoundResult.BadLength, add(seconds = 4.1))
        assertTrue(add(seconds = 1.0) is AddSoundResult.Added)
        assertTrue(add(seconds = 4.0) is AddSoundResult.Added)
    }

    @Test
    fun aShowHoldsAtMostTwentySounds() = runBlocking {
        repeat(SoundTemplateRules.MAX_TEMPLATES_PER_SHOW) { assertTrue(add("s$it") is AddSoundResult.Added) }
        assertEquals(AddSoundResult.TooMany, add("one more"))
        assertEquals(SoundTemplateRules.MAX_TEMPLATES_PER_SHOW, sounds.forShow(feedId).first().size)
    }

    @Test
    fun aGoneShowGetsNoSound() = runBlocking {
        assertEquals(AddSoundResult.NoShow, add(show = 9_999))
    }

    @Test
    fun unsubscribingTakesTheShowsSoundsAlong() = runBlocking {
        added()
        repos.feeds.unsubscribe(feedId)
        assertEquals(emptyList<Any>(), sounds.forShow(feedId).first())
    }

    @Test
    fun finishedDownloadsOfShowsWithSoundsArePendingNewestFirst() = runBlocking {
        complete(one, at = 10)
        complete(two, at = 20)
        assertEquals("no sounds, nothing to search", emptyList<SoundScanJob>(), sounds.pendingScans())
        val a = added("a")
        val b = added("b")
        assertEquals(
            listOf(SoundScanJob(two, 20, "media/$two/a.mp3", listOf(a, b)), SoundScanJob(one, 10, "media/$one/a.mp3", listOf(a, b))),
            sounds.pendingScans(),
        )
    }

    @Test
    fun aStoredScanIsDoneAndANewSoundIsPendingAgain() = runBlocking {
        complete(one, at = 10)
        val a = added("a")
        val job = sounds.pendingScans().single()
        assertTrue(sounds.storeScan(job, listOf(outcome(a, 30_000, 90_000))))
        assertEquals(emptyList<SoundScanJob>(), sounds.pendingScans())
        assertEquals(listOf(30_000L, 90_000L), sounds.matches(one).first().map { it.startMs })
        val b = added("b")
        assertEquals(listOf(SoundScanJob(one, 10, "media/$one/a.mp3", listOf(b))), sounds.pendingScans())
        val scan = sounds.scans().first().single().scan
        assertEquals(800L, scan.cpuMs)
        assertEquals(60_000L, scan.audioMs)
        assertEquals(2, scan.matches)
    }

    @Test
    fun aFailedScanIsRecordedOnceWithWhy() = runBlocking {
        complete(one, at = 10)
        val a = added()
        sounds.storeScan(sounds.pendingScans().single(), listOf(outcome(a, problem = DecodeProblem.NoDecoder)))
        assertEquals(DecodeProblem.NoDecoder, sounds.scans().first().single().scan.problem)
        assertEquals(emptyList<SoundScanJob>(), sounds.pendingScans())
    }

    @Test
    fun aScanOfAReplacedDownloadIsNotStored() = runBlocking {
        complete(one, at = 10)
        val a = added()
        val job = sounds.pendingScans().single()
        complete(one, at = 20)
        assertFalse(sounds.storeScan(job, listOf(outcome(a, 30_000))))
        assertEquals(emptyList<SoundMatch>(), sounds.matches(one).first())
        assertEquals(listOf(20L), sounds.pendingScans().map { it.completedAt })
    }

    @Test
    fun matchesOfAnEarlierCopyArentUsedAndTheNewCopyIsSearched() = runBlocking {
        complete(one, at = 10)
        val a = added()
        sounds.storeScan(sounds.pendingScans().single(), listOf(outcome(a, 30_000)))
        complete(one, at = 20)
        assertEquals(emptyList<SoundMatch>(), sounds.matches(one).first())
        val again = sounds.pendingScans().single()
        assertEquals(20L, again.completedAt)
        sounds.storeScan(again, listOf(outcome(a, 45_000)))
        assertEquals(listOf(45_000L), sounds.matches(one).first().map { it.startMs })
    }

    @Test
    fun deletingADownloadOrASoundTakesItsMatchesAlong() = runBlocking {
        complete(one, at = 10)
        complete(two, at = 20)
        val a = added("a")
        val b = added("b")
        for (job in sounds.pendingScans()) sounds.storeScan(job, listOf(outcome(a, 1_000), outcome(b, 5_000)))
        repos.media.delete(one)
        assertEquals(emptyList<SoundMatch>(), sounds.matches(one).first())
        assertTrue(sounds.delete(a))
        assertEquals(listOf(b), sounds.matches(two).first().map { it.templateId })
        assertEquals(listOf(b), sounds.scans().first().map { it.scan.templateId })
        assertFalse(sounds.delete(a))
    }

    @Test
    fun aSoundDeletedDuringTheScanIsLeftOut() = runBlocking {
        complete(one, at = 10)
        val a = added("a")
        val b = added("b")
        val job = sounds.pendingScans().single()
        sounds.delete(a)
        assertTrue(sounds.storeScan(job, listOf(outcome(a, 1_000), outcome(b, 2_000))))
        assertEquals(listOf(b), sounds.matches(one).first().map { it.templateId })
    }

    @Test
    fun atMostAHundredMatchesPerSoundAreKeptTheBestOnes() = runBlocking {
        complete(one, at = 10)
        val a = added()
        val many = (0 until 150).map { SoundMatch(one, a, it * 2_000L, it * 2_000L + 1_500, it / 150f) }
        val bad = listOf(SoundMatch(one, a, -5, 10, 1f), SoundMatch(one, a, 10, 10, 1f), SoundMatch(one, a, 20, 30, Float.NaN))
        sounds.storeScan(sounds.pendingScans().single(), listOf(SoundScanOutcome(a, many + bad, 300_000, 1, null)))
        val kept = sounds.matches(one).first()
        assertEquals(SoundTemplateRules.MAX_MATCHES_PER_SCAN, kept.size)
        assertEquals(many.drop(50).map { it.startMs }, kept.map { it.startMs })
    }

    @Test
    fun aDamagedStoredSoundReadsAsNone() = runBlocking {
        val id = added()
        db.openHelper.writableDatabase.execSQL("UPDATE sound_templates SET pcm = zeroblob(7) WHERE id = $id")
        assertNull(sounds.pcm(id))
        assertNull(sounds.pcm(9_999))
    }

    @Test
    fun theDeveloperListsNameEpisodesAndSounds() = runBlocking {
        complete(one, at = 10)
        val a = added("Bell")
        sounds.storeScan(sounds.pendingScans().single(), listOf(outcome(a, 30_000)))
        val listed = sounds.allMatches().first().single()
        assertEquals("Episode 1", listed.episodeTitle)
        assertEquals("Bell", listed.templateName)
        assertEquals(BreakCategory.PaidAd, listed.category)
        assertEquals(0.9f, listed.match.score)
        assertEquals("Episode 1", sounds.scans().first().single().episodeTitle)
    }
}
