/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.discover

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** SPEC §12: one field for search terms or a pasted feed URL. */
class DiscoverInputTest {
    @Test
    fun wordsAreASearch() {
        assertEquals(DiscoverInput.Search("the daily"), DiscoverInput.of("  the daily "))
        assertEquals(DiscoverInput.Search("re:Invent"), DiscoverInput.of("re:Invent"))
        assertEquals(DiscoverInput.Search("99.9"), DiscoverInput.of("99.9"))
        assertEquals(DiscoverInput.Search("javascript:alert(1)"), DiscoverInput.of("javascript:alert(1)"))
    }

    @Test
    fun anAddressIsAFeedUrl() {
        assertEquals(DiscoverInput.FeedUrl("https://feeds.example.com/x.xml?token=1"), DiscoverInput.of(" https://feeds.example.com/x.xml?token=1\n"))
        assertEquals(DiscoverInput.FeedUrl("http://192.168.1.5:8080/feed.xml"), DiscoverInput.of("http://192.168.1.5:8080/feed.xml"))
        // Any scheme with "//" is meant as an address; the URL policy refuses what isn't http(s), with a reason.
        assertEquals(DiscoverInput.FeedUrl("feed://example.com/rss"), DiscoverInput.of("feed://example.com/rss"))
    }

    @Test
    fun aHostWithoutASchemeGetsHttps() {
        assertEquals(DiscoverInput.FeedUrl("https://feeds.example.com/podcast.rss"), DiscoverInput.of("feeds.example.com/podcast.rss"))
        assertEquals(DiscoverInput.FeedUrl("https://example.org"), DiscoverInput.of("example.org"))
    }

    /**
     * UI1-1: text holding a feed address, or a piece of one that can carry a private feed's token, is never a
     * search (CLAUDE.md "Feed URLs are secrets"). It goes to the URL policy, which refuses it with a reason.
     */
    @Test
    fun textHoldingAnAddressIsNeverASearch() {
        val texts = listOf(
            "feed:https://private.example.com/feed.xml?token=SECRET",
            "<https://private.example.com/feed?token=SECRET>",
            "My feed https://private.example.com/feed?token=SECRET",
            "Your RSS link: https://www.example.com/rss/show?auth=SECRET",
            "[Show](https://host.example.com/feed?token=SECRET)",
            "Show feeds.example.com/private/SECRET.rss",
            "Show at 192.168.1.5/feed.xml",
            "Show ?auth=SECRET",
            "Show alice:SECRET@feeds.example.com",
            "Show https:SECRET",
        )
        for (text in texts) assertTrue(text, DiscoverInput.of(text) !is DiscoverInput.Search)
    }

    @Test
    fun nothingIsNothing() {
        assertEquals(DiscoverInput.Empty, DiscoverInput.of("   "))
    }

    @Test
    fun searchTermsAreCapped() {
        val long = "ab ".repeat(500)
        val term = (DiscoverInput.of(long) as DiscoverInput.Search).term
        assertEquals(DiscoverInput.MAX_TERM, term.length)
        assertEquals(long.take(DiscoverInput.MAX_TERM), term)
    }
}
