/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.browse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import us.dikarya.podplayer.core.model.Enclosure
import us.dikarya.podplayer.core.model.Episode
import us.dikarya.podplayer.core.model.Feed

/**
 * Owner, 2026-11-18: copy or share a link to an episode or a show. Only the web pages the feed names; never the
 * feed's address or the audio file's, which can carry a private feed's token (CLAUDE.md "Feed URLs are secrets").
 */
class ShareLinksTest {
    private val feedUrl = "https://feeds.example.com/private/rss?token=FEEDSECRET"

    private fun feed(link: String?) = Feed(
        id = 1, url = feedUrl, title = "Science Hour", link = link, description = null, author = null, imageUrl = null,
        categories = emptyList(), ownerApprovedHost = null, subscribedAt = 0, lastRefreshSuccessAt = null,
        lastRefreshErrorAt = null, lastRefreshError = null,
    )

    private fun ep(link: String?) = Episode(
        id = 1, feedId = 1, guid = null, title = "Black holes", publishedAt = 0,
        enclosure = Enclosure("https://cdn.example.com/1.mp3?token=ENCLOSURESECRET", "audio/mpeg", null),
        durationMs = null, notes = null, imageUrl = null, link = link, season = null, number = null, chaptersUrl = null,
        inFeed = true,
    )

    @Test
    fun anEpisodeSharesItsOwnPage() {
        val link = ShareLinks.episode(ep("https://show.example.com/ep/1"), feed("https://show.example.com/"))!!
        assertEquals("https://show.example.com/ep/1", link.url)
        assertEquals(false, link.isShowSite)
        assertEquals("Black holes — Science Hour\nhttps://show.example.com/ep/1", ShareLinks.text("Black holes", "Science Hour", link))
    }

    @Test
    fun withoutItsOwnPageAnEpisodeOffersTheShowsSite() {
        val link = ShareLinks.episode(ep(null), feed("https://show.example.com/"))!!
        assertEquals("https://show.example.com/", link.url)
        assertEquals(true, link.isShowSite)
        assertNull(ShareLinks.episode(ep(null), feed(null)))
    }

    /** Codex review, PR #30: the show's website stood in for the episode without being checked against its audio. */
    @Test
    fun aShowSiteThatIsTheEpisodesAudioIsNeverOffered() {
        assertNull(ShareLinks.episode(ep(null), feed("https://cdn.example.com/1.mp3?token=ENCLOSURESECRET")))
        assertNull(ShareLinks.episode(ep(null), feed("https://cdn.example.com/1.mp3")))
    }

    @Test
    fun aShowSharesItsWebsite() {
        assertEquals("https://show.example.com/", ShareLinks.show(feed("https://show.example.com/"))?.url)
        assertEquals("Science Hour\nhttps://show.example.com/", ShareLinks.text(null, "Science Hour", ShareLinks.show(feed("https://show.example.com/"))!!))
        assertNull(ShareLinks.show(feed(null)))
    }

    @Test
    fun neverTheFeedOrTheAudioFileAndOnlyPlainWebLinks() {
        assertNull("the item link is the audio file", ShareLinks.episode(ep("https://cdn.example.com/1.mp3?token=ENCLOSURESECRET"), feed(null)))
        assertNull("the feed names itself as its website", ShareLinks.show(feed("https://feeds.example.com/private/rss?token=FEEDSECRET")))
        assertNull("the feed's address without its query is still the feed", ShareLinks.show(feed("https://feeds.example.com/private/rss")))
        assertNull(ShareLinks.show(feed("javascript:alert(1)")))
        assertNull(ShareLinks.show(feed("mailto:host@example.com")))
        assertNull(ShareLinks.show(feed("ftp://show.example.com/")))
        assertEquals("https://show.example.com/3", ShareLinks.episode(ep("https://alice:hunter2@show.example.com/3"), feed(null))?.url)
        assertEquals("https://show.example.com/", ShareLinks.show(feed("  https://show.example.com/  "))?.url)
    }

    /** CodeRabbit review, PR #1: the same path spelled with percent escapes slipped past the check. */
    @Test
    fun theFeedOrAudioSpelledWithPercentEscapesIsStillLeftOut() {
        assertNull(ShareLinks.show(feed("https://feeds.example.com/%70rivate/rss?token=FEEDSECRET")))
        assertNull(ShareLinks.show(feed("https://feeds.example.com/private/%72%73%73?token=FEEDSECRET")))
        assertNull(ShareLinks.episode(ep("https://cdn.example.com/%31.mp3?token=ENCLOSURESECRET"), feed(null)))
        assertNull(ShareLinks.episode(ep("https://CDN.example.com/1%2emp3?token=ENCLOSURESECRET"), feed(null)))
    }

    /** CodeRabbit review, PR #8: an escaped slash made one segment of two, so the lists differed. */
    @Test
    fun theFeedSpelledWithAnEscapedSlashIsStillLeftOut() {
        assertNull(ShareLinks.show(feed("https://feeds.example.com/private%2Frss?token=FEEDSECRET")))
        assertNull(ShareLinks.show(feed("https://feeds.example.com/private%2frss")))
        assertNull(ShareLinks.show(feed("https://feeds.example.com/private%5Crss?token=FEEDSECRET")))
        assertNull(ShareLinks.show(feed("https://feeds.example.com/private//rss/")))
        assertEquals("https://feeds.example.com/private/", ShareLinks.show(feed("https://feeds.example.com/private/"))?.url)
    }

    /**
     * UI2-3: a link to another page on the feed's host can repeat the feed's token in its query. That parameter
     * is left out; the rest of the link, and links on a site whose feed carries no token, stay as they are.
     */
    @Test
    fun aTokenFromTheFeedOrTheAudioIsNeverShared() {
        val members = Feed(
            id = 1, url = "https://members.example.com/feed.xml?auth=SECRETTOKEN1", title = "Members", link = null,
            description = null, author = null, imageUrl = null, categories = emptyList(), ownerApprovedHost = null,
            subscribedAt = 0, lastRefreshSuccessAt = null, lastRefreshError = null, lastRefreshErrorAt = null,
        )
        fun member(link: String) = ep(link).copy(enclosure = Enclosure("https://cdn.example.com/42.mp3?sig=AUDIOSECRET2", "audio/mpeg", null))
        assertEquals("https://members.example.com/episodes/42", ShareLinks.episode(member("https://members.example.com/episodes/42?auth=SECRETTOKEN1"), members)?.url)
        assertEquals("https://members.example.com/episodes?id=42", ShareLinks.episode(member("https://members.example.com/episodes?id=42&auth=SECRETTOKEN1"), members)?.url)
        assertEquals("https://members.example.com/ep/42", ShareLinks.episode(member("https://members.example.com/ep/42#auth=SECRETTOKEN1"), members)?.url)
        assertEquals("https://members.example.com/ep/42", ShareLinks.episode(member("https://members.example.com/ep/42?s=AUDIOSECRET2"), members)?.url)
        assertEquals("https://www.example.com/ep/42", ShareLinks.episode(member("https://www.example.com/ep/42?back=https%3A%2F%2Fmembers.example.com%2Ffeed.xml%3Fauth%3DSECRETTOKEN1"), members)?.url)
        // A site whose feed carries no token keeps its own query links (WordPress: /?p=123).
        val site = feed("https://show.example.com/").copy(url = "https://show.example.com/feed/")
        assertEquals("https://show.example.com/?p=123", ShareLinks.episode(ep("https://show.example.com/?p=123"), site)?.url)
    }

    @Test
    fun titlesAreCleanedOfControlCharacters() {
        val link = ShareLinks.show(feed("https://show.example.com/"))!!
        assertEquals("Four — S\nhttps://show.example.com/", ShareLinks.text("Four${Char(7)}${Char(0x202E)}", "S${Char(0)}", link))
    }
}
