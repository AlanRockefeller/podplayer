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
import us.dikarya.podplayer.core.data.FEED_URL
import us.dikarya.podplayer.core.data.TestClock
import us.dikarya.podplayer.core.data.db.PodDatabase
import us.dikarya.podplayer.core.data.episode
import us.dikarya.podplayer.core.data.openDatabase
import us.dikarya.podplayer.core.data.parsedFeed
import us.dikarya.podplayer.core.feed.Funding
import us.dikarya.podplayer.core.model.FundingLink

/**
 * M2-S7: a show's `podcast:funding` links, for the episode page. Stored with the show since M1; read back through a
 * cleaner because stored data can come from a restored backup (CLAUDE.md: every feed value is hostile).
 */
@RunWith(AndroidJUnit4::class)
class FundingLinksTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var db: PodDatabase
    private lateinit var repos: Repositories
    private var feedId = 0L

    @Before
    fun setUp() = runBlocking {
        db = openDatabase(File(tmp.root, "test.db"))
        repos = Repositories(db, TestClock()) { "device-1" }
        feedId = (repos.feeds.subscribe(FEED_URL, false) as SubscribeResult.Subscribed).feedId
    }

    @After
    fun tearDown() = db.close()

    private fun clean(vararg links: Pair<String, String?>) = FundingLinks.clean(links.map { StoredFunding(it.first, it.second) })

    @Test
    fun aShowsFundingLinksAreReadWithTheirTitles() = runBlocking {
        val feed = parsedFeed(listOf(episode(1))).copy(
            funding = listOf(Funding("https://donate.example.org/show", "Support the show"), Funding("https://members.example.com/join", null)),
        )
        repos.feeds.applyRefresh(feedId, feed)
        assertEquals(
            listOf(
                FundingLink("https://donate.example.org/show", "Support the show", "donate.example.org"),
                FundingLink("https://members.example.com/join", null, "members.example.com"),
            ),
            repos.feeds.funding(feedId).first(),
        )
        assertEquals(emptyList<FundingLink>(), repos.feeds.funding(9_999).first())
    }

    @Test
    fun onlyHttpAndHttpsLinksAreKept() {
        val links = clean(
            "javascript:alert(1)" to "Click",
            "data:text/html,hi" to "Data",
            "file:///sdcard/x" to "File",
            "mailto:host@example.com" to "Mail",
            "intent://scan#Intent;end" to "Intent",
            "ftp://example.com/x" to "Ftp",
            "https:/example.com/x" to "Odd",
            "http://example.com/ok" to "Plain http",
            "HTTPS://Example.COM/ok" to "Upper",
        )
        assertEquals(listOf("http://example.com/ok", "HTTPS://Example.COM/ok"), links.map { it.url })
        assertEquals("example.com", links.last().host)
    }

    @Test
    fun titlesAreCleanedAndCapped() {
        val bidi = String(Character.toChars(0x202E))
        val zeroWidth = String(Character.toChars(0x200B))
        val bell = String(Character.toChars(7))
        val links = clean(
            "https://a.example.com/" to "  Patreon$bidi page$bell  ",
            "https://b.example.com/" to "x".repeat(200),
            "https://c.example.com/" to " $zeroWidth ",
        )
        assertEquals("Patreon page", links[0].title)
        assertEquals(FundingLinks.MAX_TITLE_CHARS, links[1].title!!.length)
        assertEquals(null, links[2].title)
    }

    @Test
    fun duplicatesAreDroppedAndAtMostTenAreKept() {
        val many = (1..15).map { "https://d.example.com/$it" to "Link $it" }.toTypedArray()
        val links = clean("https://d.example.com/1" to "First", *many)
        assertEquals(FundingLinks.MAX_LINKS, links.size)
        assertEquals("First", links.first().title)
        assertEquals(links.map { it.url }.distinct(), links.map { it.url })
    }

    @Test
    fun aDamagedStoredValueReadsAsNoLinks() = runBlocking {
        repos.feeds.applyRefresh(feedId, parsedFeed(listOf(episode(1))))
        db.openHelper.writableDatabase.execSQL("UPDATE feeds SET extrasJson = '{\"funding\": [{\"url\": 5}' WHERE id = $feedId")
        assertEquals(emptyList<FundingLink>(), repos.feeds.funding(feedId).first())
        db.openHelper.writableDatabase.execSQL(
            "UPDATE feeds SET extrasJson = '{\"funding\": [{\"url\": \"javascript:x\"}, {\"url\": \"https://ok.example.com/\"}]}' WHERE id = $feedId",
        )
        assertEquals(listOf(FundingLink("https://ok.example.com/", null, "ok.example.com")), repos.feeds.funding(feedId).first())
    }
}
