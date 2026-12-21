/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.feed.identity

import us.dikarya.podplayer.core.feed.ParsedEpisode
import us.dikarya.podplayer.core.feed.identity.EpisodeMerge.day
import us.dikarya.podplayer.core.feed.identity.EpisodeMerge.fingerprint
import us.dikarya.podplayer.core.feed.identity.EpisodeMerge.normalizeTitle

/**
 * FEED-8: the merge as it was before title matching was indexed (commit d2d5420), kept only to check that the
 * indexed version makes exactly the same matches (EpisodeMergeEquivalenceTest). Quadratic when many items share a
 * title.
 */
internal object ReferenceMerge {
    fun merge(stored: List<StoredEpisode>, parsed: List<ParsedEpisode>, now: Long): FeedChanges {
        var skipped = 0
        var duplicates = 0
        val items = ArrayList<ParsedEpisode>(parsed.size)
        val seen = HashSet<List<Any?>>()
        val guidCounts = parsed.mapNotNull { it.guid }.groupingBy { it }.eachCount()
        for (item in parsed) {
            if (item.enclosure == null) {
                skipped++
                continue
            }
            val unique = item.guid != null && guidCounts[item.guid] == 1
            val key: List<Any?> = if (unique) listOf(item.guid) else listOf(item.guid, item.enclosure.url, normalizeTitle(item.title), day(item.publishedAt))
            if (!seen.add(key)) {
                duplicates++
                continue
            }
            items += item
        }

        val guidsInFeed = items.mapNotNullTo(HashSet()) { it.guid }
        val matched = HashMap<Int, Pair<StoredEpisode, MatchedBy>>()
        val taken = HashSet<Long>()

        // 1. Unique GUIDs.
        val storedByGuid = stored.filter { it.guid != null }.groupBy { it.guid }
        for ((index, item) in items.withIndex()) {
            if (item.guid == null || guidCounts[item.guid] != 1) continue
            val candidates = storedByGuid[item.guid].orEmpty().filter { it.id !in taken }
            // Several stored episodes with this GUID (it was reused before): only a matching enclosure tells
            // which one this is; otherwise the fallbacks below decide.
            val pick = if (candidates.size == 1) {
                candidates.single()
            } else {
                candidates.singleOrNull { it.enclosureUrl == item.enclosure?.url } ?: continue
            }
            matched[index] = pick to MatchedBy.Guid
            taken += pick.id
        }

        // A stored episode may be claimed by a fallback only if its own GUID isn't in this copy of the feed,
        // or if the claiming item shares that (duplicated) GUID.
        fun claimable(row: StoredEpisode, item: ParsedEpisode) =
            row.id !in taken && (row.guid == null || row.guid !in guidsInFeed || row.guid == item.guid)

        // 2. Enclosure URL, only when it is unambiguous on both sides.
        val itemsByUrl = items.indices.filter { it !in matched }.groupBy { items[it].enclosure!!.url }
        val storedByUrl = stored.filter { it.enclosureUrl != null }.groupBy { it.enclosureUrl }
        for ((url, indices) in itemsByUrl) {
            if (indices.size != 1) continue
            val index = indices.single()
            val candidates = storedByUrl[url].orEmpty().filter { claimable(it, items[index]) }
            if (candidates.size != 1) continue
            matched[index] = candidates.single() to MatchedBy.EnclosureUrl
            taken += candidates.single().id
        }

        // 3. Normalized title plus day; undated items by a unique title.
        val storedByTitle = stored.groupBy { normalizeTitle(it.title) }
        for ((index, item) in items.withIndex()) {
            if (index in matched) continue
            val title = normalizeTitle(item.title) ?: continue
            val candidates = storedByTitle[title].orEmpty().filter { claimable(it, item) }
            val itemDay = day(item.publishedAt)
            if (itemDay != null) {
                val pick = candidates
                    .filter { row -> day(row.publishedAt)?.let { kotlin.math.abs(it - itemDay) <= 1 } == true }
                    .minByOrNull { kotlin.math.abs((it.publishedAt ?: 0) - item.publishedAt!!) }
                    ?: continue
                matched[index] = pick to MatchedBy.TitleAndDay
                taken += pick.id
            } else if (candidates.size == 1) {
                matched[index] = candidates.single() to MatchedBy.Title
                taken += candidates.single().id
            }
        }

        val inserts = ArrayList<NewEpisode>()
        val updates = ArrayList<EpisodeUpdate>()
        val back = ArrayList<Long>()
        var unchanged = 0
        for ((index, item) in items.withIndex()) {
            val fingerprint = fingerprint(item)
            val match = matched[index]
            if (match == null) {
                inserts += NewEpisode(item, item.publishedAt ?: now, fingerprint)
                continue
            }
            val (row, by) = match
            if (!row.inFeed) back += row.id
            if (row.fingerprint == fingerprint) {
                unchanged++
            } else {
                val reposted = by == MatchedBy.Guid && item.publishedAt != null && row.publishedAt != null &&
                    item.publishedAt > row.publishedAt
                updates += EpisodeUpdate(row.id, item, fingerprint, by, reposted)
            }
        }
        val gone = stored.filter { it.inFeed && it.id !in taken }.map { it.id }
        return FeedChanges(inserts, updates, gone, back, unchanged, skipped, duplicates)
    }
}
