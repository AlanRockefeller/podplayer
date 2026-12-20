/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.starred

import us.dikarya.podplayer.core.data.importing.ImportText
import us.dikarya.podplayer.core.model.Episode
import us.dikarya.podplayer.core.model.Feed
import us.dikarya.podplayer.ui.browse.ShareLinks

/**
 * The plain-text list "Share starred" sends (SPEC §12): each episode's title and show, and its item link from the
 * feed. The link goes through the same rules as the episode page's Share ([ShareLinks.itemLink]): never the feed's
 * or the enclosure's address, which can carry a private feed's token (UI2-2), only http and https, without user
 * names or passwords.
 */
object StarredShare {
    fun text(heading: String, untitled: String, episodes: List<Pair<Episode, Feed?>>): String = buildString {
        append(heading).append('\n')
        for ((episode, feed) in episodes) {
            val show = feed?.title
            append('\n')
            append(ImportText.clean(episode.title) ?: untitled)
            ImportText.clean(show)?.let { append(" — ").append(it) }
            append('\n')
            ShareLinks.itemLink(episode, feed)?.let { append(it).append('\n') }
        }
    }
}
