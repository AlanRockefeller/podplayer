/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.starred

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import us.dikarya.podplayer.core.model.Enclosure
import us.dikarya.podplayer.core.model.Episode
import us.dikarya.podplayer.core.model.Feed

/** SPEC §12 "Share starred": titles and the feed's item links, never the enclosure URL (it can carry tokens). */
class StarredShareTest {
    private fun ep(id: Long, title: String?, link: String?) = Episode(
        id = id, feedId = 1, guid = null, title = title, publishedAt = 0,
        enclosure = Enclosure("https://cdn.example.com/$id.mp3?token=ENCLOSURESECRET", "audio/mpeg", null),
        durationMs = null, notes = null, imageUrl = null, link = link, season = null, number = null, chaptersUrl = null,
        inFeed = true, starredAt = 1,
    )

    private fun feed(url: String = "https://show.example.com/feed.xml", title: String? = "Show") = Feed(
        id = 1, url = url, title = title, link = null, description = null, author = null, imageUrl = null,
        categories = emptyList(), ownerApprovedHost = null, subscribedAt = 0, lastRefreshSuccessAt = null,
        lastRefreshErrorAt = null, lastRefreshError = null,
    )

    @Test
    fun titlesShowsAndItemLinks() {
        val text = StarredShare.text(
            heading = "Starred episodes",
            untitled = "Untitled episode",
            episodes = listOf(
                ep(1, "Black holes", "https://show.example.com/ep/1") to feed(title = "Science Hour"),
                ep(2, null, null) to null,
            ),
        )
        assertEquals(
            "Starred episodes\n\nBlack holes — Science Hour\nhttps://show.example.com/ep/1\n\nUntitled episode\n",
            text,
        )
    }

    /**
     * UI2-2: "Share starred" applies the episode page's rules: an item link that is the private feed itself, or
     * the enclosure spelled with an escaped slash, is left out.
     */
    @Test
    fun neverThePrivateFeedsAddress() {
        val private = feed("https://host.example.com/private/FEEDSECRET.rss")
        val text = StarredShare.text(
            heading = "Starred",
            untitled = "Untitled",
            episodes = listOf(
                ep(1, "One", "https://host.example.com/private/FEEDSECRET.rss") to private,
                ep(2, "Two", "https://cdn.example.com/a%2F2.mp3?token=ENCLOSURESECRET").let {
                    it.copy(enclosure = it.enclosure.copy(url = "https://cdn.example.com/a/2.mp3?token=ENCLOSURESECRET"))
                } to private,
                ep(3, "Three", "https://host.example.com/ep/3") to private,
            ),
        )
        assertFalse(text, "FEEDSECRET" in text)
        assertFalse(text, "ENCLOSURESECRET" in text)
        assertTrue(text, "One — Show\n" in text)
        assertTrue(text, "https://host.example.com/ep/3" in text)
    }

    @Test
    fun noEnclosureUrlsAndNoUnsafeOrPrivateLinks() {
        val text = StarredShare.text(
            heading = "Starred",
            untitled = "Untitled",
            episodes = listOf(
                ep(1, "One", "https://cdn.example.com/1.mp3?token=ENCLOSURESECRET") to feed(title = "S"),
                ep(2, "Two", "javascript:alert(1)") to feed(title = "S"),
                ep(3, "Three", "https://alice:hunter2@show.example.com/3") to feed(title = "S"),
                ep(4, "Four${Char(7)}${Char(0x202E)}", "mailto:host@example.com") to feed(title = "S${Char(0)}"),
            ),
        )
        assertFalse(text, "ENCLOSURESECRET" in text)
        assertFalse("an item link that is the enclosure is left out", "cdn.example.com" in text)
        assertFalse("javascript" in text)
        assertFalse("mailto" in text)
        assertFalse("user names and passwords are removed", "hunter2" in text || "alice" in text)
        assertEquals(true, "https://show.example.com/3" in text)
        assertEquals(true, "Four — S\n" in text)
    }
}
