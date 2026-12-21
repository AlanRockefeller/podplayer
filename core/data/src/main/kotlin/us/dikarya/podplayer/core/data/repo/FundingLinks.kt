/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.repo

import us.dikarya.podplayer.core.model.CleanText
import us.dikarya.podplayer.core.model.FundingLink
import us.dikarya.podplayer.core.net.UrlCheck
import us.dikarya.podplayer.core.net.UrlPolicy

/**
 * M2-S7: a show's stored funding links as the episode page shows them. The parser checked them once, but stored data can
 * come from a restored backup, so they are checked again: feed URL rules (http and https only, CLAUDE.md), titles as
 * plain one-line text, no duplicates, a few at most.
 */
object FundingLinks {
    const val MAX_LINKS = 10
    const val MAX_TITLE_CHARS = 80

    fun clean(stored: List<StoredFunding>): List<FundingLink> {
        val out = ArrayList<FundingLink>()
        val seen = HashSet<String>()
        for (item in stored) {
            if (out.size >= MAX_LINKS) break
            val raw = item.url.trim()
            val check = UrlPolicy.checkFeedUrl(raw) as? UrlCheck.Allowed ?: continue
            if (!seen.add(raw)) continue
            out += FundingLink(raw, CleanText.label(item.text, MAX_TITLE_CHARS), check.url.host)
        }
        return out
    }
}
