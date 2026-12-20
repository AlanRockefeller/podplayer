/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.feed.identity

import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import us.dikarya.podplayer.core.feed.ParsedEnclosure
import us.dikarya.podplayer.core.feed.ParsedEpisode
import us.dikarya.podplayer.core.feed.millis

/**
 * FEED-8: title-and-day matching runs inside the refresh transaction, so it must stay fast when thousands of items
 * share one title, and indexing it must not change a single match.
 */
class EpisodeMergeEquivalenceTest {
    private val hour = 3600 * 1000L
    private val day = 24 * hour
    private val base = millis("2026-01-01T00:00:00Z")
    private val now = millis("2026-11-08T12:00:00Z")

    @Test
    fun `random feeds merge exactly as the unindexed merge did`() {
        val random = Random(20261220)
        repeat(4_000) { case ->
            val stored = (1..random.nextInt(0, 14)).map { id ->
                StoredEpisode(
                    id = id.toLong(),
                    guid = pick(random, listOf(null, "g1", "g2", "g3", "g4", "g5")),
                    enclosureUrl = pick(random, listOf("https://m.example.com/1.mp3", "https://m.example.com/2.mp3", "https://m.example.com/3.mp3")),
                    title = pick(random, listOf(null, "Same", "same ", "Other", "Third")),
                    publishedAt = pick(random, listOf(null, base, base + 3 * hour, base + 20 * hour, base + day, base + 2 * day + 5 * hour)),
                    fingerprint = pick(random, listOf(null, "x")),
                    inFeed = random.nextBoolean(),
                )
            }
            val parsed = (1..random.nextInt(0, 14)).map {
                ParsedEpisode(
                    guid = pick(random, listOf(null, "g1", "g2", "g3", "g6", "g7")),
                    title = pick(random, listOf(null, "Same", "SAME", "Other", "Fourth")),
                    publishedAt = pick(random, listOf(null, base, base + 2 * hour, base + 15 * hour, base + day + hour, base + 3 * day)),
                    enclosure = pick(
                        random,
                        listOf(null, "https://m.example.com/1.mp3", "https://m.example.com/2.mp3", "https://m.example.com/4.mp3", "https://m.example.com/5.mp3"),
                    )?.let { ParsedEnclosure(it, "audio/mpeg", null) },
                )
            }
            assertEquals("case $case", ReferenceMerge.merge(stored, parsed, now), EpisodeMerge.merge(stored, parsed, now))
        }
    }

    @Test
    fun `thousands of items sharing one title are matched quickly`() {
        for ((sameDay, sharedGuid) in listOf(false to false, true to false, false to true)) {
            // No GUIDs (or one GUID they all share) and an enclosure token that changes on every fetch: only the title
            // and the date match.
            fun item(n: Int, fetch: Int) = ParsedEpisode(
                guid = if (sharedGuid) "the-one-guid" else null,
                title = "Same Title",
                publishedAt = if (sameDay) base + n * 1000L else base + n * day,
                enclosure = ParsedEnclosure("https://media.example.com/a.mp3?n=$n&fetch=$fetch", "audio/mpeg", null),
            )
            val stored = EpisodeMerge.merge(emptyList(), (1..20_000).map { item(it, 1) }, now).inserts.mapIndexed { i, new ->
                StoredEpisode(i + 1L, new.episode.guid, new.episode.enclosure!!.url, new.episode.title, new.publishedAt, new.fingerprint, true)
            }
            val items = (1..10_000).map { item(it, 2) }
            lateinit var changes: FeedChanges
            val took = measureTime { changes = EpisodeMerge.merge(stored, items, now + day) }
            assertEquals((1L..10_000L).toList(), changes.updates.map { it.id })
            assertTrue(changes.updates.all { it.matchedBy == MatchedBy.TitleAndDay })
            // The unindexed merge took over 10 s here; the indexed one about a tenth of a second.
            assertTrue("took $took (all on one day: $sameDay, one shared GUID: $sharedGuid)", took < 2.seconds)
        }
    }

    private fun <T> pick(random: Random, values: List<T>): T = values[random.nextInt(values.size)]
}
