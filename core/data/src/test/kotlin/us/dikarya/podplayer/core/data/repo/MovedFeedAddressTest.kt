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
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.data.TestClock
import us.dikarya.podplayer.core.data.db.PodDatabase
import us.dikarya.podplayer.core.data.episode
import us.dikarya.podplayer.core.data.openDatabase
import us.dikarya.podplayer.core.data.parsedFeed

/**
 * UI1-4: a 301/308 moves a subscription to its new address (SPEC §3), but Apple's directory, old OPML files and old
 * lists keep the old one. The old address still finds the same show, so subscribing there again doesn't add it twice.
 */
@RunWith(AndroidJUnit4::class)
class MovedFeedAddressTest {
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

    private suspend fun subscribe(url: String): SubscribeResult = repos.feeds.subscribe(url, ownerTyped = false)

    @Test
    fun subscribingAtTheAddressAFeedMovedFromFindsTheSameShow() = runBlocking {
        val id = (subscribe(OLD) as SubscribeResult.Subscribed).feedId
        assertEquals(MoveResult.Moved, repos.feeds.moveUrl(id, NEW))

        assertEquals(SubscribeResult.AlreadySubscribed(id), subscribe(OLD))
        assertEquals(listOf(NEW), repos.feeds.feeds().first().map { it.url })
    }

    @Test
    fun theOldAddressIsListedAsSubscribedAndKeepingAsideThereUsesTheSameRow() = runBlocking {
        val id = (subscribe(OLD) as SubscribeResult.Subscribed).feedId
        repos.feeds.moveUrl(id, NEW)
        assertEquals(mapOf(NEW to id, OLD to id), repos.feeds.subscribedUrls().first())

        assertEquals(KeepAsideResult.Stored(id), repos.feeds.keepAside(OLD, parsedFeed(listOf(episode(1)))))
        assertEquals(1, repos.feeds.allFeeds().first().size)
    }

    @Test
    fun movingBackForgetsTheAddressItReturnsToAndTheHistoryIsBounded() = runBlocking {
        val id = (subscribe(OLD) as SubscribeResult.Subscribed).feedId
        repos.feeds.moveUrl(id, NEW)
        repos.feeds.moveUrl(id, OLD)
        assertEquals(mapOf(OLD to id, NEW to id), repos.feeds.subscribedUrls().first())
        assertEquals(listOf(OLD), repos.feeds.feeds().first().map { it.url })

        // A host can bounce a feed between as many addresses as it likes; only the latest few are kept.
        for (n in 1..30) {
            clock.advance(1_000)
            repos.feeds.moveUrl(id, "https://hop$n.example.com/show.xml")
        }
        val addresses = repos.feeds.subscribedUrls().first()
        assertEquals(1 + 10, addresses.size)
        assertEquals(id, addresses["https://hop29.example.com/show.xml"])
        assertEquals(null, addresses[OLD])
    }

    @Test
    fun anotherShowMayTakeAnOldAddressAndUnsubscribingForgetsThem() = runBlocking {
        val a = (subscribe(OLD) as SubscribeResult.Subscribed).feedId
        repos.feeds.moveUrl(a, NEW)
        val b = (subscribe("https://other.example.com/feed.xml") as SubscribeResult.Subscribed).feedId
        // Feed b moves onto a's old address: that address is b's now.
        assertEquals(MoveResult.Moved, repos.feeds.moveUrl(b, OLD))
        assertEquals(b, repos.feeds.subscribedUrls().first()[OLD])
        assertEquals(SubscribeResult.AlreadySubscribed(b), subscribe(OLD))

        repos.feeds.unsubscribe(a)
        repos.feeds.unsubscribe(b)
        assertEquals(emptyMap<String, Long>(), repos.feeds.subscribedUrls().first())
        assertEquals(0, db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM feed_previous_urls").use { it.moveToFirst(); it.getInt(0) })
    }

    private companion object {
        const val OLD = "http://feeds.example.com/show.xml?token=SECRET"
        const val NEW = "https://feeds.example.com/show.xml?token=SECRET"
    }
}
