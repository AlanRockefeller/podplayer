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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.data.DAY
import us.dikarya.podplayer.core.data.FEED_URL
import us.dikarya.podplayer.core.data.TestClock
import us.dikarya.podplayer.core.data.db.PodDatabase
import us.dikarya.podplayer.core.data.episode
import us.dikarya.podplayer.core.data.openDatabase
import us.dikarya.podplayer.core.data.parsedFeed
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.model.MediaFile

/**
 * M2-S4: Home's New episodes is where episodes are triaged (owner, 2026-12-20: no separate Inbox). A dismissed
 * episode leaves the list, stays in its show as it was, and no refresh brings it back; every dismissal can be undone.
 */
@RunWith(AndroidJUnit4::class)
class NewEpisodesRepositoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val clock = TestClock()
    private lateinit var db: PodDatabase
    private lateinit var repos: Repositories
    private var feedId = 0L

    /** Newest first, as Home lists them: ids[0] is "Episode 4". */
    private lateinit var ids: List<Long>

    @Before
    fun setUp() = runBlocking {
        db = openDatabase(File(tmp.root, "test.db"))
        repos = Repositories(db, clock) { "device-1" }
        feedId = (repos.feeds.subscribe(FEED_URL, false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, parsedFeed((1..4).map { episode(it) }))
        ids = repos.episodes.forFeed(feedId).first().map { it.id }
    }

    @After
    fun tearDown() = db.close()

    private suspend fun listed() = repos.episodes.latest(1_000).first().map { it.id }

    @Test
    fun dismissingTakesAnEpisodeOutOfNewEpisodesAndUndoPutsItBack() = runBlocking {
        val dismissal = repos.newEpisodes.dismiss(ids[1])!!
        assertEquals(1, dismissal.count)
        assertEquals(listOf(ids[0], ids[2], ids[3]), listed())
        assertEquals(1, repos.newEpisodes.undo(dismissal))
        assertEquals(ids, listed())
    }

    @Test
    fun aDismissedEpisodeStaysInItsShowAsItWas() = runBlocking {
        val id = ids[0]
        repos.playback.savePosition(id, 754_000, 1_800_000)
        repos.queue.add(id)
        repos.starred.setStarred(id, true)
        repos.media.upsert(MediaFile(id, "media/$id.mp3", DownloadState.Complete, 10, 10, 1_800_000, 5), clock.now)

        repos.newEpisodes.dismiss(id)!!

        assertTrue("still in its show", id in repos.episodes.forFeed(feedId).first().map { it.id })
        val record = repos.playback.get(id)!!
        assertEquals("its position kept", 754_000L, record.positionMs)
        assertEquals("still unplayed", false, record.played)
        assertEquals(listOf(id), repos.queue.entries().first().map { it.episodeId })
        assertTrue(repos.episodes.get(id)!!.starred)
        assertEquals(DownloadState.Complete, repos.media.get(id)!!.state)
    }

    @Test
    fun startedAndPlayedEpisodesStayListedUntilDismissed() = runBlocking {
        // M1 decision (owner, 2026-11-18): they stay in place, dimmed; now until the owner dismisses them.
        repos.playback.setPlayed(ids[0], true)
        repos.playback.savePosition(ids[1], 60_000, 1_800_000)
        assertEquals(ids, listed())
        repos.newEpisodes.dismiss(ids[0])!!
        repos.newEpisodes.dismiss(ids[1])!!
        assertEquals(listOf(ids[2], ids[3]), listed())
        assertTrue("played stays played", repos.playback.get(ids[0])!!.played)
    }

    @Test
    fun dismissingTwiceOrAnUnknownEpisodeIsNothingToUndo() = runBlocking {
        val first = repos.newEpisodes.dismiss(ids[0])!!
        assertNull(repos.newEpisodes.dismiss(ids[0]))
        assertNull(repos.newEpisodes.dismiss(999_999))
        repos.newEpisodes.undo(first)
        assertEquals(ids, listed())
    }

    @Test
    fun eachDismissalHasATimeOfItsOwnSoUndoNeverTouchesAnother() = runBlocking {
        // The same clock reading for both: Undo of one must leave the other dismissed.
        val first = repos.newEpisodes.dismiss(ids[0])!!
        val second = repos.newEpisodes.dismiss(ids[1])!!
        assertNotEquals(first.at, second.at)
        repos.newEpisodes.undo(first)
        assertEquals(listOf(ids[0], ids[2], ids[3]), listed())
    }

    @Test
    fun dismissAllTakesEveryListedEpisodeAtOrBelowTheNewestTheOwnerSaw() = runBlocking {
        val other = (repos.feeds.subscribe("https://other.example.com/rss", false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(other, parsedFeed(listOf(episode(2, guid = "o2", url = "https://cdn.example.com/o2.mp3")), title = "Other"))
        val shown = repos.episodes.latest(1_000).first()
        val cutoff = repos.newEpisodes.list(1_000).first().dismissAllCutoff!!
        val earlier = repos.newEpisodes.dismiss(ids[3])!!

        // A new episode arrives after the list was shown: it is not dismissed unseen.
        repos.feeds.applyRefresh(feedId, parsedFeed((1..5).map { episode(it) }))
        val arrived = repos.episodes.forFeed(feedId).first().first().id

        val all = repos.newEpisodes.dismissAll(cutoff)!!
        assertEquals("both shows' episodes but the one already dismissed", shown.size - 1, all.count)
        assertEquals(listOf(arrived), listed())

        // Undo of Dismiss all puts back exactly what it took, not the earlier single dismissal.
        assertEquals(all.count, repos.newEpisodes.undo(all))
        assertEquals((listOf(arrived) + shown.map { it.id }).filter { it != ids[3] }, listed())
        repos.newEpisodes.undo(earlier)
        assertEquals(5 + 1, listed().size)
    }

    @Test
    fun dismissAllLeavesAnOlderEpisodeThatArrivedAfterTheListWasShown() = runBlocking {
        // CodeRabbit, PR #34: the top row is "Episode 4"; a refresh then brings a distinct, older "Episode 0". Its date
        // puts it below the top row, but it wasn't stored when the list was drawn, so the owner never saw it.
        val cutoff = repos.newEpisodes.list(1_000).first().dismissAllCutoff!!
        repos.feeds.applyRefresh(feedId, parsedFeed((0..4).map { episode(it) }))
        val late = repos.episodes.forFeed(feedId).first().last().id
        assertTrue(late !in ids)

        val all = repos.newEpisodes.dismissAll(cutoff)!!
        assertEquals(4, all.count)
        assertEquals(listOf(late), listed())
    }

    @Test
    fun dismissAllStillTakesOlderEpisodesStoredBeforeTheListWasDrawnBeyondTheLoadedRows() = runBlocking {
        // Another show's back catalogue, stored after the first show (higher ids) but older: not loaded, still taken.
        val other = (repos.feeds.subscribe("https://other.example.com/rss", false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(other, parsedFeed((1..3).map { episode(it - 10, guid = "o$it", url = "https://cdn.example.com/o$it.mp3") }, title = "Other"))
        val drawn = repos.newEpisodes.list(1).first()
        assertEquals(listOf(ids[0]), drawn.episodes.map { it.id })
        assertTrue(repos.episodes.forFeed(other).first().all { it.id > ids[0] })

        assertEquals(7, repos.newEpisodes.dismissAll(drawn.dismissAllCutoff!!)!!.count)
        assertTrue(listed().isEmpty())
    }

    @Test
    fun dismissAllTakesADrawnRowThatARefreshRedatedAboveTheTopRow() = runBlocking {
        // CodeRabbit, PR #34: "Episode 1" was drawn at the bottom; a refresh then gives it a date newer than the top
        // row's ("Episode 4") before the tap. It was on screen, so Dismiss all must still take it.
        val cutoff = repos.newEpisodes.list(1_000).first().dismissAllCutoff!!
        val moved = 1_790_000_000_000L + 10 * DAY
        repos.feeds.applyRefresh(feedId, parsedFeed((1..4).map { if (it == 1) episode(1, publishedAt = moved) else episode(it) }))
        assertEquals("the same episode, not a new one", ids.toSet(), repos.episodes.forFeed(feedId).first().map { it.id }.toSet())
        assertEquals(moved, repos.episodes.get(ids[3])!!.publishedAt)
        assertEquals("now listed above the top row", ids[3], listed().first())

        val all = repos.newEpisodes.dismissAll(cutoff)!!
        assertEquals(4, all.count)
        assertTrue(listed().isEmpty())
        assertEquals(4, repos.newEpisodes.undo(all))
    }

    @Test
    fun dismissAllTakesMoreDrawnRowsThanOneStatementHoldsAfterARefreshRedatedThemAll() = runBlocking {
        // Added with the fix: the drawn ids go in batches (SQLite's 999-variable limit on old Android versions).
        repos.feeds.applyRefresh(feedId, parsedFeed((1..1_200).map { episode(it) }))
        val drawn = repos.newEpisodes.list(1_200).first()
        assertEquals(1_200, drawn.dismissAllCutoff!!.listedIds.size)
        // A refresh moves every date past the top row's (stands in for a feed that re-dated its whole catalogue).
        db.openHelper.writableDatabase.execSQL("UPDATE episodes SET publishedAt = publishedAt + ${10_000 * DAY}")

        val all = repos.newEpisodes.dismissAll(drawn.dismissAllCutoff!!)!!
        assertEquals(1_200, all.count)
        assertTrue(listed().isEmpty())
        assertEquals(1_200, repos.newEpisodes.undo(all))
    }

    @Test
    fun anEmptyListHasNoDismissAllCutoff() = runBlocking {
        repos.newEpisodes.dismissAll(repos.newEpisodes.list(10).first().dismissAllCutoff!!)!!
        val empty = repos.newEpisodes.list(10).first()
        assertTrue(empty.episodes.isEmpty())
        assertNull(empty.dismissAllCutoff)
    }

    @Test
    fun dismissAllReachesEpisodesBeyondTheLoadedPagesAndUndoBringsThemAllBack() = runBlocking {
        repos.feeds.applyRefresh(feedId, parsedFeed((1..70).map { episode(it) }))
        val cutoff = repos.newEpisodes.list(30).first().dismissAllCutoff!!
        val all = repos.newEpisodes.dismissAll(cutoff)!!
        assertEquals(70, all.count)
        assertTrue(listed().isEmpty())
        repos.newEpisodes.undo(all)
        assertEquals(70, listed().size)
    }

    @Test
    fun dismissAllLeavesAShowKeptAsideAlone() = runBlocking {
        repos.feeds.keepAside("https://aside.example.com/rss", parsedFeed(listOf(episode(9, guid = "a9", url = "https://cdn.example.com/a9.mp3"))))
        val cutoff = repos.newEpisodes.list(10).first().dismissAllCutoff!!
        assertEquals(4, repos.newEpisodes.dismissAll(cutoff)!!.count)
    }

    @Test
    fun nothingToDismissIsNothingToUndo() = runBlocking {
        val cutoff = repos.newEpisodes.list(10).first().dismissAllCutoff!!
        assertNotNull(repos.newEpisodes.dismissAll(cutoff))
        assertNull(repos.newEpisodes.dismissAll(cutoff))
    }

    @Test
    fun aDismissalTimeFromAHandMadeBackupDoesNotStopDismissing() = runBlocking {
        // A restored backup can hold anything; the next dismissal must still work and be undoable.
        db.openHelper.writableDatabase.execSQL("UPDATE episodes SET dismissedAt = ${Long.MAX_VALUE} WHERE id = ${ids[3]}")
        val first = repos.newEpisodes.dismiss(ids[0])!!
        assertEquals(listOf(ids[1], ids[2]), listed())
        // A second dismissal at the same clock reading (CodeRabbit, PR #34): it still gets a time of its own.
        val second = repos.newEpisodes.dismiss(ids[1])!!
        assertNotEquals(first.at, second.at)
        assertNotEquals(Long.MAX_VALUE, second.at)
        assertEquals(listOf(ids[2]), listed())
        assertEquals(1, repos.newEpisodes.undo(second))
        assertEquals("Undo of the second leaves the first dismissed", listOf(ids[1], ids[2]), listed())
        assertEquals(1, repos.newEpisodes.undo(first))
        assertEquals(listOf(ids[0], ids[1], ids[2]), listed())
    }

    @Test
    fun aHandMadeBackupHoldingTheLargestTimeAndNowStillGetsAnUnusedTime() = runBlocking {
        val sql = db.openHelper.writableDatabase
        sql.execSQL("UPDATE episodes SET dismissedAt = ${Long.MAX_VALUE} WHERE id = ${ids[3]}")
        sql.execSQL("UPDATE episodes SET dismissedAt = ${Long.MAX_VALUE - 1} WHERE id = ${ids[2]}")
        sql.execSQL("UPDATE episodes SET dismissedAt = ${clock.now} WHERE id = ${ids[1]}")
        val dismissal = repos.newEpisodes.dismiss(ids[0])!!
        assertTrue(dismissal.at !in setOf(clock.now, Long.MAX_VALUE - 1, Long.MAX_VALUE))
        assertEquals(1, repos.newEpisodes.undo(dismissal))
        assertEquals(listOf(ids[0]), listed())
    }

    @Test
    fun noRefreshBringsADismissedEpisodeBack() = runBlocking {
        // LESSONS "Episode identity": whatever the feed does to the item, it is the same episode, still dismissed.
        val id = ids[0]
        repos.newEpisodes.dismiss(id)!!
        val original = episode(4)

        // Edited and re-posted with a newer date.
        clock.advance(1_000)
        repos.feeds.applyRefresh(
            feedId,
            parsedFeed((1..3).map { episode(it) } + original.copy(title = "Episode 4 (updated)", notes = "<p>New notes</p>", publishedAt = original.publishedAt!! + 10 * 86_400_000L)),
        )
        assertEquals(listOf(ids[1], ids[2], ids[3]), listed())

        // Gone from the feed, then back.
        repos.feeds.applyRefresh(feedId, parsedFeed((1..3).map { episode(it) }))
        repos.feeds.applyRefresh(feedId, parsedFeed((1..4).map { episode(it) }))
        assertEquals(listOf(ids[1], ids[2], ids[3]), listed())

        // A new GUID with the same file, then a host move: the same GUID with a new file address.
        repos.feeds.applyRefresh(feedId, parsedFeed((1..3).map { episode(it) } + original.copy(guid = "moved-guid")))
        repos.feeds.applyRefresh(
            feedId,
            parsedFeed((1..3).map { episode(it) } + original.copy(guid = "moved-guid", enclosure = original.enclosure!!.copy(url = "https://newhost.example.com/4.mp3"))),
        )
        assertEquals("still one row for it", 4, repos.episodes.forFeed(feedId).first().size)
        assertEquals(listOf(ids[1], ids[2], ids[3]), listed())
    }
}
