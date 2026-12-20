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
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.model.MediaFile

/**
 * DATA-7: list Flows re-run whenever their tables change (every second while a download runs), so they read only
 * the columns a list shows: no notes, descriptions or extras, which can be half a megabyte a row. One episode's
 * or one show's own Flow still has everything.
 */
@RunWith(AndroidJUnit4::class)
class ListColumnsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val clock = TestClock()
    private lateinit var db: PodDatabase
    private lateinit var repos: Repositories

    @Before
    fun setUp() {
        db = openDatabase(File(tmp.root, "test.db"))
        repos = Repositories(db, clock) { "device-1" }
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun listsLeaveOutNotesAndDescriptionsWhileSingleReadsKeepThem() = runBlocking {
        val feedId = (repos.feeds.subscribe(FEED_URL, ownerTyped = false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, parsedFeed((1..3).map { episode(it) }))
        val id = repos.episodes.forFeed(feedId).first().first().id
        repos.queue.add(id)
        repos.playback.savePosition(id, 5_000, 60_000)
        repos.starred.setStarred(id, true)
        repos.media.upsert(MediaFile(id, "media/$id.mp3", DownloadState.Complete, 10, 100, null, null), clock.now)

        val lists = mapOf(
            "forFeed" to repos.episodes.forFeed(feedId).first(),
            "latest" to repos.episodes.latest(10).first(),
            "downloaded" to repos.episodes.downloaded().first(),
            "queue" to repos.queue.episodes().first(),
            "inProgress" to repos.playback.inProgress(10).first(),
            "starred" to repos.starred.starred().first(),
        )
        for ((name, episodes) in lists) {
            assertTrue("$name is empty", episodes.isNotEmpty())
            assertTrue("$name carries notes", episodes.all { it.notes == null })
            // Everything a row shows is still there.
            assertTrue(name, episodes.all { it.title != null && it.enclosure.url.isNotEmpty() && it.durationMs != null })
        }
        assertTrue(repos.feeds.feeds().first().all { it.description == null && it.title == "A Show" })
        assertTrue(repos.feeds.allFeeds().first().all { it.description == null })

        // The newest episode, number 3, is first in the show's list.
        assertEquals("<p>Notes for 3</p>", repos.episodes.observe(id).first()!!.notes)
        assertEquals("<p>Notes for 3</p>", repos.episodes.get(id)!!.notes)
        assertEquals("<p>About the show</p>", repos.feeds.feed(feedId).first()!!.description)
        assertEquals(listOf("Technology", "News"), repos.feeds.get(feedId)!!.categories)
    }
}
