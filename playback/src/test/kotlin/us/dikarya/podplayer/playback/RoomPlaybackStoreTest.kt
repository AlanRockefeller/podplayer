/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.data.DataFiles
import us.dikarya.podplayer.core.data.DataLayer
import us.dikarya.podplayer.core.data.backup.StageResult
import us.dikarya.podplayer.core.data.logs.AppLog
import us.dikarya.podplayer.core.data.repo.AddSoundResult
import us.dikarya.podplayer.core.data.repo.SoundScanOutcome
import us.dikarya.podplayer.core.data.repo.SubscribeResult
import us.dikarya.podplayer.core.feed.FeedFormat
import us.dikarya.podplayer.core.feed.ParsedEnclosure
import us.dikarya.podplayer.core.feed.ParsedEpisode
import us.dikarya.podplayer.core.feed.ParsedFeed
import us.dikarya.podplayer.core.model.AdBreak
import us.dikarya.podplayer.core.model.AdSkipConfig
import us.dikarya.podplayer.core.model.AdSkipMode
import us.dikarya.podplayer.core.model.AdSkipRecord
import us.dikarya.podplayer.core.model.AdSkipTrigger
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.BreakOffer
import us.dikarya.podplayer.core.model.BreakSource
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.model.LoudnessMeasurement
import us.dikarya.podplayer.core.model.MediaFile
import us.dikarya.podplayer.core.model.NewSoundTemplate
import us.dikarya.podplayer.core.model.ShowLoudness
import us.dikarya.podplayer.core.model.ShowSkips
import us.dikarya.podplayer.core.model.SoundBreakRule
import us.dikarya.podplayer.core.model.SoundMatch
import us.dikarya.podplayer.core.model.SoundRuleKind

/** [RoomPlaybackStore] over a real library, as the app opens it. */
@RunWith(AndroidJUnit4::class)
class RoomPlaybackStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var data: DataLayer

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun open(start: Boolean = true): RoomPlaybackStore {
        val root = tmp.root
        val log = AppLog({ File(root, "logs") }, echo = false)
        data = DataLayer(
            context = appContext(),
            scope = scope,
            appVersion = "test",
            log = log,
            filesProvider = { DataFiles.under(File(root, "app")) },
        )
        if (start) data.start()
        return RoomPlaybackStore(data, log, artwork = { null })
    }

    private fun feed(vararg n: Int) = ParsedFeed(
        format = FeedFormat.Rss,
        title = "A Show",
        link = "https://show.example.com/",
        description = null,
        author = null,
        imageUrl = null,
        categories = emptyList(),
        episodes = n.map {
            ParsedEpisode(
                guid = "guid-$it",
                title = "Episode $it",
                publishedAt = 1_790_000_000_000L + it * 86_400_000L,
                enclosure = ParsedEnclosure("https://media.example.com/$it.mp3", "audio/mpeg", 1_000_000L),
                durationMs = 1_800_000L,
                notes = null,
            )
        },
    )

    /** DATA-5: unsubscribing a show takes its episodes with it (cascade), and the engine is told so. */
    @Test
    fun anEpisodeOfAnUnsubscribedShowStopsExisting() = runBlocking {
        val store = open()
        val repos = data.awaitRepositories()!!
        val feedId = (repos.feeds.subscribe("https://feeds.example.com/show.xml", ownerTyped = false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, feed(1))
        val id = repos.episodes.forFeed(feedId).first().single().id
        // One collection held open across the unsubscribe, as the engine holds it.
        val seen = mutableListOf<Boolean>()
        val gone = async { store.episodeExists(id).onEach { seen += it }.first { !it } }
        withTimeout(10_000) { while (seen.isEmpty()) delay(10) }
        assertEquals(listOf(true), seen.toList())
        repos.feeds.unsubscribe(feedId)
        assertFalse(withTimeout(10_000) { gone.await() })
        assertEquals(null, store.episode(id))
    }

    /**
     * BAK-8: a restore clears this phone's loaded episode while the library opens, because its id belongs to the
     * replaced library. Playback asking before that, as the service does at start, must not get the old id: it would
     * win over the restored Up Next whenever a restored episode has that id.
     */
    @Test
    fun playbackNeverGetsTheReplacedLibrarysLoadedEpisode() = runBlocking {
        open()
        val repos = data.awaitRepositories()!!
        val feedId = (repos.feeds.subscribe("https://feeds.example.com/show.xml", ownerTyped = false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, feed(1))
        val id = repos.episodes.forFeed(feedId).first().single().id
        data.device.setCurrentEpisodeId(id)
        val backup = ByteArrayOutputStream()
        assertNull(data.backups.exportTo(backup))
        assertTrue(data.restore { backup.toByteArray().inputStream() } is StageResult.Staged)
        data.close()

        // The next start: playback asks for the loaded episode before the library has opened.
        val store = open(start = false)
        val asked = async { store.currentEpisodeId() }
        delay(300)
        data.start()
        assertNull(withTimeout(30_000) { asked.await() })
    }
    /** M2-S3: an episode's skips are its show's, as they change; an unknown episode skips nothing. */
    @Test
    fun anEpisodesSkipsAreItsShowsAndFollowChanges() = runBlocking {
        val store = open()
        val repos = data.awaitRepositories()!!
        val feedId = (repos.feeds.subscribe("https://feeds.example.com/show.xml", ownerTyped = false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, feed(1))
        val id = repos.episodes.forFeed(feedId).first().single().id
        assertEquals(ShowSkips(), store.skips(id).first())
        repos.feedSettings.setSkips(feedId, ShowSkips(introSeconds = 45, outroSeconds = 20))
        assertEquals(ShowSkips(45, 20), withTimeout(10_000) { store.skips(id).first { it.introSeconds == 45 } })
        assertEquals(ShowSkips(), store.skips(9_999).first())
    }

    /**
     * M2-S5: an episode's ad skipping is its show's mode (else the global default) with the global categories, as they
     * change; an unknown episode is Off. Skips are recorded and an Undo marked.
     */
    @Test
    fun anEpisodesAdSkippingIsItsShowsModeOrTheDefaultAndSkipsAreRecorded() = runBlocking {
        val store = open()
        val repos = data.awaitRepositories()!!
        val feedId = (repos.feeds.subscribe("https://feeds.example.com/show.xml", ownerTyped = false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, feed(1))
        val id = repos.episodes.forFeed(feedId).first().single().id
        assertEquals(AdSkipConfig(), store.adSkip(id).first())
        data.settings.setAdSkipDefaultMode(AdSkipMode.SkipButton)
        data.settings.setAdSkipCategory(BreakCategory.CreatorAppeal, true)
        val defaults = withTimeout(10_000) { store.adSkip(id).first { it.mode == AdSkipMode.SkipButton } }
        assertEquals(setOf(BreakCategory.PaidAd, BreakCategory.CrossPromo, BreakCategory.CreatorAppeal), defaults.categories)
        repos.feedSettings.setAdSkipMode(feedId, AdSkipMode.Off)
        assertEquals(AdSkipMode.Off, withTimeout(10_000) { store.adSkip(id).first { it.mode == AdSkipMode.Off } }.mode)
        assertEquals(AdSkipConfig(), store.adSkip(9_999).first())
        val recordId = store.recordAdSkip(
            AdSkipRecord(episodeId = id, at = 0, startMs = 0, endMs = 30_000, category = BreakCategory.PaidAd, source = BreakSource.Chapter, trigger = AdSkipTrigger.Auto),
        )!!
        store.markAdSkipUndone(recordId)
        val logged = repos.logs.adSkips(10).first().single()
        assertEquals(recordId, logged.id)
        assertTrue(logged.undoneAt != null)
    }

    /**
     * M2-S7: an episode's sound breaks come from its download's matches and its show's rules; an Undo of a sound's skip
     * also counts as a correction, which raises that sound's threshold, so a weak match no longer makes a break.
     */
    @Test
    fun soundBreaksFollowTheMatchesAndAnUndoCorrectsTheSound() = runBlocking {
        val store = open()
        val repos = data.awaitRepositories()!!
        val feedId = (repos.feeds.subscribe("https://feeds.example.com/show.xml", ownerTyped = false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, feed(1))
        val id = repos.episodes.forFeed(feedId).first().single().id
        assertEquals(emptyList<AdBreak>(), store.soundBreaks(id).first())
        repos.media.upsert(MediaFile(id, "media/$id/a.mp3", DownloadState.Downloading, 0, null, null, null))
        repos.media.markComplete(id, 1_000, 1_800_000, "audio/mpeg", 10)
        val pcm = FloatArray(24_000) { (it % 40) / 40f - 0.5f }
        val sound = (repos.soundTemplates.add(NewSoundTemplate(feedId, BreakCategory.PaidAd, "Chime", pcm, null, null)) as AddSoundResult.Added).id
        assertTrue(repos.soundTemplates.setRule(sound, SoundBreakRule(SoundRuleKind.StartAndEnd)))
        val found = listOf(SoundMatch(id, sound, 60_000, 61_500, 0.82f), SoundMatch(id, sound, 150_000, 151_500, 0.82f))
        assertTrue(repos.soundTemplates.storeScan(repos.soundTemplates.pendingScans().single(), listOf(SoundScanOutcome(sound, found, 1_800_000, 1, null))))
        assertEquals(
            listOf(AdBreak(60_000, 151_500, BreakCategory.PaidAd, BreakSource.SoundTemplate, 0.82f, sound, BreakOffer.Skip)),
            withTimeout(10_000) { store.soundBreaks(id).first { it.isNotEmpty() } },
        )
        val recordId = store.recordAdSkip(
            AdSkipRecord(
                episodeId = id, at = 0, startMs = 60_000, endMs = 151_500, category = BreakCategory.PaidAd,
                source = BreakSource.SoundTemplate, trigger = AdSkipTrigger.Auto, templateId = sound,
            ),
        )!!
        store.markAdSkipUndone(recordId)
        assertEquals(0.85f, repos.soundTemplates.get(sound)!!.threshold)
        assertEquals(sound, repos.logs.adSkips(10).first().single().templateId)
        assertEquals(emptyList<AdBreak>(), withTimeout(10_000) { store.soundBreaks(id).first { it.isEmpty() } })
        assertEquals(emptyList<AdBreak>(), store.soundBreaks(9_999).first())
    }

    /** M2-S3: Undo of an outro skip takes the played mark off and keeps the position written after it. */
    @Test
    fun theUnplayedMarkKeepsThePosition() = runBlocking {
        val store = open()
        val repos = data.awaitRepositories()!!
        val feedId = (repos.feeds.subscribe("https://feeds.example.com/show.xml", ownerTyped = false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, feed(1))
        val id = repos.episodes.forFeed(feedId).first().single().id
        assertFalse(store.playedNow(id))
        store.markPlayed(id)
        assertTrue(store.playedNow(id))
        store.markUnplayed(id)
        store.savePosition(id, 1_740_000, null)
        assertFalse(store.playedNow(id))
        assertEquals(1_740_000L, store.startPosition(id))
    }

    /** PLAY-3: an episode played again goes on where it was left; marked played or finished again, it starts over. */
    @Test
    fun anEpisodePlayedAgainKeepsItsPlaceUntilItIsPlayedToTheEndAgain() = runBlocking {
        val store = open()
        val repos = data.awaitRepositories()!!
        val feedId = (repos.feeds.subscribe("https://feeds.example.com/show.xml", ownerTyped = false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, feed(1))
        val id = repos.episodes.forFeed(feedId).first().single().id
        store.savePosition(id, 1_300_000, 2_230_778)
        store.markPlayed(id)
        assertEquals("a mark starts it over", 0L, store.startPosition(id))
        store.savePosition(id, 1_636_836, 2_230_778)
        assertTrue(store.playedNow(id))
        assertEquals("the replay's place", 1_636_836L, store.startPosition(id))
        store.savePosition(id, 2_200_000, 2_230_778)
        assertEquals("past 98%", 0L, store.startPosition(id))
        store.savePosition(id, 1_636_836, null)
        store.markPlayed(id)
        assertEquals("marked again", 0L, store.startPosition(id))
    }

    /** CodeRabbit review, PR #46: an unmoved position is saved only while the episode is unplayed, in one transaction. */
    @Test
    fun aPositionSavedUnlessPlayedLeavesAPlayedMarkAlone() = runBlocking {
        val store = open()
        val repos = data.awaitRepositories()!!
        val feedId = (repos.feeds.subscribe("https://feeds.example.com/show.xml", ownerTyped = false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, feed(1))
        val id = repos.episodes.forFeed(feedId).first().single().id
        store.savePosition(id, 300_000, 1_800_000, unlessPlayed = true)
        assertEquals("unplayed", 300_000L, store.startPosition(id))
        store.markPlayed(id)
        store.savePosition(id, 300_000, 1_800_000, unlessPlayed = true)
        assertEquals("played", 0L, store.startPosition(id))
    }

    /** Codex review, PR #46: marked played before it was ever played, its record has no length; the library's counts. */
    @Test
    fun aReplaysPlaceIsKeptWhenTheRecordHasNoLength() = runBlocking {
        val store = open()
        val repos = data.awaitRepositories()!!
        val feedId = (repos.feeds.subscribe("https://feeds.example.com/show.xml", ownerTyped = false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, feed(1))
        val id = repos.episodes.forFeed(feedId).first().single().id
        store.markPlayed(id)
        store.savePosition(id, 300_000, null)
        assertEquals(300_000L, store.startPosition(id))
        store.savePosition(id, 1_790_000, null)
        assertEquals("past 98% of the feed's 30 min", 0L, store.startPosition(id))
    }

    /** M2-S2: the gain follows the measurement, the show's Loudness setting and the global switch. */
    @Test
    fun theLoudnessGainFollowsMeasurementShowAndSwitch() = runBlocking {
        val store = open()
        val repos = data.awaitRepositories()!!
        val feedId = (repos.feeds.subscribe("https://feeds.example.com/show.xml", ownerTyped = false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, feed(1))
        val id = repos.episodes.forFeed(feedId).first().single().id
        assertEquals("not measured", null, store.loudnessGainDb(id).first())
        repos.media.upsert(MediaFile(id, "media/$id/a.mp3", DownloadState.Downloading, 0, null, null, null))
        repos.media.markComplete(id, 1_000, 60_000, "audio/mpeg", 10)
        val measured = LoudnessMeasurement(id, 10, -22.0, 0.5f, 2, 44_100, 60_000, 100, 0, "raw", null, 11)
        assertTrue(repos.loudness.store(measured))
        assertEquals(6f, withTimeout(10_000) { store.loudnessGainDb(id).first { it != null } })
        repos.feedSettings.setLoudness(feedId, ShowLoudness(offsetDb = -3f))
        assertEquals(3f, withTimeout(10_000) { store.loudnessGainDb(id).first { it == 3f } })
        repos.feedSettings.setLoudness(feedId, ShowLoudness(off = true))
        assertEquals(null, withTimeout(10_000) { store.loudnessGainDb(id).first { it == null } })
        repos.feedSettings.setLoudness(feedId, ShowLoudness())
        data.settings.setLevelLoudness(false)
        assertEquals(null, withTimeout(10_000) { store.loudnessGainDb(id).first() })
        data.settings.setLevelLoudness(true)
        assertEquals(6f, withTimeout(10_000) { store.loudnessGainDb(id).first { it != null } })
        assertEquals("unknown episode", null, store.loudnessGainDb(id + 100).first())
    }
}
