/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.browse

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import us.dikarya.podplayer.core.data.importing.ImportText
import us.dikarya.podplayer.core.model.Episode
import us.dikarya.podplayer.core.model.Feed

/** A link the owner may copy or share. [isShowSite]: an episode without its own page, so the show's website. */
data class ShareLink(val url: String, val isShowSite: Boolean)

/**
 * Links to copy or share (owner, 2026-11-18; SPEC §12): only the web pages a feed names, the episode's item link
 * or the show's website. Never the feed's address or the enclosure's (they can carry a private feed's token), so a
 * link on the same host and path as either is left out, and a query parameter or fragment repeating one of their
 * query values (a token on another page of the same site) is removed (UI2-3). Only http and https, without user
 * names or passwords.
 */
object ShareLinks {
    /** The episode's own page, else the show's website, else null. */
    fun episode(episode: Episode, feed: Feed?): ShareLink? {
        val secrets = listOfNotNull(episode.enclosure.url, feed?.url)
        safe(episode.link, secrets)?.let { return ShareLink(it, isShowSite = false) }
        // The show's website is checked against the enclosure too (Codex review, PR #30).
        return safe(feed?.link, secrets)?.let { ShareLink(it, isShowSite = true) }
    }

    /** The episode's own page only, never the show's website: what "Share starred" lists (SPEC §12). */
    fun itemLink(episode: Episode, feed: Feed?): String? = safe(episode.link, listOfNotNull(episode.enclosure.url, feed?.url))

    /** The show's website, or null. */
    fun show(feed: Feed): ShareLink? = safe(feed.link, listOf(feed.url))?.let { ShareLink(it, isShowSite = false) }

    /** What Share sends: "Title — Show" (whichever are known), then the link. */
    fun text(title: String?, show: String?, link: ShareLink): String {
        val heading = listOfNotNull(ImportText.clean(title), ImportText.clean(show)).joinToString(" — ")
        return if (heading.isEmpty()) link.url else "$heading\n${link.url}"
    }

    private fun safe(raw: String?, secrets: List<String>): String? {
        val url = raw?.trim()?.toHttpUrlOrNull() ?: return null
        val secretUrls = secrets.mapNotNull { it.toHttpUrlOrNull() }
        if (secretUrls.any { sameResource(url, it) }) return null
        val tokens = secretUrls.flatMap(::queryTokens).toSet()
        val builder = url.newBuilder().username("").password("")
        if (tokens.isNotEmpty()) {
            fun carriesToken(text: String?) = text != null && tokens.any { it in text }
            if (url.querySize > 0) {
                builder.query(null)
                for (i in 0 until url.querySize) {
                    val name = url.queryParameterName(i)
                    val value = url.queryParameterValue(i)
                    if (!carriesToken(name) && !carriesToken(value)) builder.addQueryParameter(name, value)
                }
            }
            if (carriesToken(url.fragment)) builder.fragment(null)
        }
        return builder.build().toString()
    }

    /**
     * The query values of a feed or enclosure URL long enough to be a token (and names given without a value):
     * any parameter of a shared link holding one is left out. Short values ("1", "rss") would only strip harmless
     * parameters, but the cut-off keeps ordinary links whole.
     */
    private fun queryTokens(url: HttpUrl): List<String> = (0 until url.querySize).mapNotNull { i ->
        (url.queryParameterValue(i) ?: url.queryParameterName(i)).takeIf { it.length >= MIN_TOKEN }
    }

    private const val MIN_TOKEN = 6

    /**
     * Decoded segments, so a path spelled with percent escapes (`%66eed.xml`) still matches (CodeRabbit, PR #1).
     * Read the way a lenient server would: an escaped slash or a backslash separates segments, and empty segments
     * (`//`, a trailing `/`) don't count (CodeRabbit, PR #8). Erring towards "same" only leaves a link out.
     */
    private fun sameResource(a: HttpUrl, b: HttpUrl) = a.host == b.host && segments(a) == segments(b)

    private fun segments(url: HttpUrl): List<String> =
        url.pathSegments.joinToString("/").replace('\\', '/').split('/').filter { it.isNotEmpty() }
}
