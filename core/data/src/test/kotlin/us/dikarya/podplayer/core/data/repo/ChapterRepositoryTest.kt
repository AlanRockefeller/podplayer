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
import us.dikarya.podplayer.core.feed.Chapters
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.ChapterProblem
import us.dikarya.podplayer.core.model.ChapterSource
import us.dikarya.podplayer.core.net.Validators

/** M2-S1: chapters stored per episode and source, with the choice (feed over file) recorded. */
@RunWith(AndroidJUnit4::class)
class ChapterRepositoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val clock = TestClock()
    private lateinit var db: PodDatabase
    private lateinit var repos: Repositories
    private var feedId = 0L
    private var id = 0L

    private val feedChapters = listOf(Chapter(0, title = "Intro"), Chapter(60_000, title = "News", url = "https://news.example.org/"))
    private val fileChapters = listOf(Chapter(0, title = "Start"), Chapter(30_000, title = "Middle"), Chapter(90_000, title = "End"))

    @Before
    fun setUp() = runBlocking {
        db = openDatabase(File(tmp.root, "test.db"))
        repos = Repositories(db, clock) { "device-1" }
        feedId = (repos.feeds.subscribe(FEED_URL, false) as SubscribeResult.Subscribed).feedId
        val withChapters = episode(1).copy(chapters = Chapters("https://show.example.com/1.json?token=SECRET", "application/json+chapters"))
        repos.feeds.applyRefresh(feedId, parsedFeed(listOf(withChapters, episode(2))))
        id = repos.episodes.forFeed(feedId).first().single { it.title == "Episode 1" }.id
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun theFeedsAddressComesFromTheEpisode() = runBlocking {
        assertEquals(ChapterAddress("https://show.example.com/1.json?token=SECRET", "application/json+chapters"), repos.chapters.address(id))
        val other = repos.episodes.forFeed(feedId).first().single { it.title == "Episode 2" }.id
        assertNull(repos.chapters.address(other))
        assertFalse("addresses are secrets", repos.chapters.address(id).toString().contains("SECRET"))
    }

    @Test
    fun fileChaptersAreUsedUntilTheFeedHasSome() = runBlocking {
        val first = repos.chapters.saveChapters(id, ChapterSource.File, fileChapters, fileCompletedAt = 5)!!
        assertEquals(ChapterChoice(ChapterSource.File, 3, changed = true), first)
        assertEquals(fileChapters, repos.chapters.chosenNow(id))

        val feed = repos.chapters.saveChapters(id, ChapterSource.Feed, feedChapters, url = "https://show.example.com/1.json")!!
        assertEquals(ChapterChoice(ChapterSource.Feed, 2, changed = true), feed)
        assertEquals(feedChapters, repos.chapters.chosenNow(id))
        assertTrue(repos.chapters.state(id, ChapterSource.Feed)!!.chosen)
        assertFalse(repos.chapters.state(id, ChapterSource.File)!!.chosen)
        // Both are kept.
        assertEquals(fileChapters, repos.chapters.chapters(id, ChapterSource.File))

        // A feed list with nothing in it doesn't hide the file's.
        val empty = repos.chapters.saveChapters(id, ChapterSource.Feed, emptyList(), url = "https://show.example.com/1.json")!!
        assertEquals(ChapterChoice(ChapterSource.File, 3, changed = true), empty)
        assertEquals(fileChapters, repos.chapters.chosenNow(id))
    }

    @Test
    fun aFailureKeepsTheLastGoodChaptersAndValidators() = runBlocking {
        val url = "https://show.example.com/1.json"
        repos.chapters.saveChapters(id, ChapterSource.Feed, feedChapters, url = url, validators = Validators.of("\"v1\"", null))
        clock.advance(1_000)
        val choice = repos.chapters.saveProblem(id, ChapterSource.Feed, ChapterProblem.TooLarge, url = url)!!
        assertEquals(ChapterChoice(ChapterSource.Feed, 2, changed = false), choice)
        assertEquals(feedChapters, repos.chapters.chosenNow(id))
        val state = repos.chapters.state(id, ChapterSource.Feed)!!
        assertEquals(ChapterProblem.TooLarge, state.problem)
        assertEquals(clock.now, state.attemptAt)
        assertEquals(clock.now - 1_000, state.successAt)
        assertEquals("\"v1\"", state.validators.etag)

        // A new address: the old validators don't belong to it.
        repos.chapters.saveProblem(id, ChapterSource.Feed, ChapterProblem.Network, url = "https://show.example.com/other.json")
        assertNull(repos.chapters.state(id, ChapterSource.Feed)!!.validators.etag)
        assertEquals(feedChapters, repos.chapters.chosenNow(id))
    }

    /**
     * Codex and CodeRabbit review, PR #31: the source address was cut to the chapter-link limit (2,048), so a longer
     * address the URL policy accepts never matched again (recheck interval, validators and backoff all skipped).
     */
    @Test
    fun aLongSourceAddressIsStoredWhole() = runBlocking {
        val long = "https://show.example.com/1.json?token=" + "a".repeat(3_000)
        repos.chapters.saveChapters(id, ChapterSource.Feed, feedChapters, url = long, validators = Validators.of("\"v1\"", null))
        assertEquals(long, repos.chapters.state(id, ChapterSource.Feed)!!.url)
        repos.chapters.saveProblem(id, ChapterSource.Feed, ChapterProblem.Network, url = long)
        val state = repos.chapters.state(id, ChapterSource.Feed)!!
        assertEquals(long, state.url)
        assertEquals("the same address keeps its validators", "\"v1\"", state.validators.etag)
        val longest = "https://show.example.com/2.json?token=" + "b".repeat(8 * 1024 - 38)
        repos.chapters.saveProblem(id, ChapterSource.Feed, ChapterProblem.Network, url = longest)
        assertEquals(longest, repos.chapters.state(id, ChapterSource.Feed)!!.url)
    }

    /** CodeRabbit review, PR #31: a cut link names another resource; an over-long one is dropped, never cut. */
    @Test
    fun anOverLongChapterLinkIsDroppedNotCut() = runBlocking {
        val long = Chapter(0, title = "Long", url = "https://news.example.org/" + "a".repeat(3_000))
        repos.chapters.saveChapters(id, ChapterSource.Feed, listOf(long), url = "https://show.example.com/1.json")
        assertEquals(listOf(Chapter(0, title = "Long")), repos.chapters.chosenNow(id))
    }

    @Test
    fun notModifiedRecordsASuccess() = runBlocking {
        repos.chapters.saveChapters(id, ChapterSource.Feed, feedChapters, url = "https://show.example.com/1.json")
        repos.chapters.saveProblem(id, ChapterSource.Feed, ChapterProblem.Network, url = "https://show.example.com/1.json")
        clock.advance(5_000)
        repos.chapters.stillGood(id, ChapterSource.Feed)
        val state = repos.chapters.state(id, ChapterSource.Feed)!!
        assertNull(state.problem)
        assertEquals(clock.now, state.successAt)
        assertEquals(feedChapters, repos.chapters.chosenNow(id))
    }

    @Test
    fun droppingTheFileSourceFallsBackToNone() = runBlocking {
        repos.chapters.saveChapters(id, ChapterSource.File, fileChapters, fileCompletedAt = 5)
        assertEquals(ChapterChoice(null, 0, changed = true), repos.chapters.drop(id, ChapterSource.File))
        assertEquals(emptyList<Chapter>(), repos.chapters.chosenNow(id))
        assertNull(repos.chapters.state(id, ChapterSource.File))
        assertNull("nothing to drop", repos.chapters.drop(id, ChapterSource.File))
    }

    @Test
    fun theChosenListIsObservable() = runBlocking {
        repos.chapters.chosen(id).test {
            assertEquals(emptyList<Chapter>(), awaitItem())
            repos.chapters.saveChapters(id, ChapterSource.File, fileChapters, fileCompletedAt = 5)
            assertEquals(fileChapters, awaitItem())
            repos.chapters.saveChapters(id, ChapterSource.Feed, feedChapters, url = "https://show.example.com/1.json")
            assertEquals(feedChapters, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun chaptersGoWithTheirEpisode() = runBlocking {
        repos.chapters.saveChapters(id, ChapterSource.Feed, feedChapters, url = "https://show.example.com/1.json")
        repos.feeds.unsubscribe(feedId)
        assertEquals(emptyList<Chapter>(), repos.chapters.chosenNow(id))
        assertNull(repos.chapters.saveChapters(id, ChapterSource.File, fileChapters))
        assertNull(repos.chapters.saveProblem(id, ChapterSource.File, ChapterProblem.Malformed))
    }
}
