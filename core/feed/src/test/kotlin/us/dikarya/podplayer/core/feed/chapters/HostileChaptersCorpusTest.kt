/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.feed.chapters

import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.ChapterProblem
import us.dikarya.podplayer.core.testing.Fixtures
import us.dikarya.podplayer.core.testing.SyntheticChapters

/** M2-S1: chapters JSON is hostile input. One test per corpus file, plus the generated ones. */
class HostileChaptersCorpusTest {
    private fun parse(path: String) = ChaptersJson.parse(Fixtures.bytes("corpus/chapters/$path"))

    private fun ok(result: ChaptersResult): List<Chapter> = (result as? ChaptersResult.Ok)?.chapters ?: throw AssertionError("expected chapters, got $result")

    @Test
    fun anEmptyListIsNoChapters() {
        assertEquals(ChaptersResult.Ok(emptyList()), parse("empty.json"))
    }

    @Test
    fun aWebPageIsMalformed() {
        assertEquals(ChaptersResult.Rejected(ChapterProblem.Malformed), parse("not-json.json"))
    }

    @Test
    fun chaptersThatArentAListAreMalformed() {
        assertEquals(ChaptersResult.Rejected(ChapterProblem.Malformed), parse("wrong-shape.json"))
    }

    @Test
    fun aTruncatedFileIsMalformed() {
        assertEquals(ChaptersResult.Rejected(ChapterProblem.Malformed), parse("truncated.json"))
    }

    @Test
    fun unsortedChaptersAreSorted() {
        assertEquals(listOf("First", "Second", "Third"), ok(parse("unsorted.json")).map { it.title })
    }

    @Test
    fun overlappingChaptersKeepTheFirstOfEqualStartsAndOnlyEndsAfterStarts() {
        val chapters = ok(parse("overlapping.json"))
        assertEquals(listOf(0L, 60_000L, 120_000L), chapters.map { it.startMs })
        assertEquals(listOf("Long first", "Ends before it starts", "Ends where it starts"), chapters.map { it.title })
        assertEquals(listOf(500_000L, null, null), chapters.map { it.endMs })
    }

    @Test
    fun negativeMissingAndNonsenseTimesAreDropped() {
        val chapters = ok(parse("bad-times.json"))
        // Past the end of an episode is kept here: the episode's length decides when it is shown (ChapterList).
        assertEquals(listOf("Number in a string" to 42_500L, "Past any end" to 99_999_000L), chapters.map { it.title to it.startMs })
    }

    @Test
    fun onlyHttpAndHttpsLinksWithoutCredentialsAreKept() {
        val links = ok(parse("hostile-links.json")).associate { it.title to it.url }
        assertEquals(mapOf("ok" to "https://show.example.org/ok", "http ok" to "http://show.example.org/plain"), links.filterValues { it != null })
        assertEquals(11, links.size)
    }

    @Test
    fun titlesAreCleanedAndCapped() {
        val titles = ok(parse("hostile-titles.json")).map { it.title }
        assertEquals("Bidi gnp.exe trick", titles[0])
        assertEquals("Nul and tabs and lines", titles[1])
        assertNull(titles[2])
        assertEquals("<b>Markup</b> stays text", titles[3])
        assertEquals("ZerowidthBOM", titles[4])
        assertEquals("Lone surrogate", titles[5])
        assertEquals("12345", titles[6])
        assertNull(titles[7])
        assertEquals(200, titles[8]!!.length)
        for (title in titles.filterNotNull()) {
            assertTrue(title, title.none { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() })
        }
    }

    @Test
    fun tocFalseEntriesAreKeptAsMarks() {
        assertEquals(listOf(true, false, true, false), ok(parse("toc-false.json")).map { it.toc })
    }

    @Test
    fun tenThousandEntriesAreTooManyAndTheLimitItselfIsFine() {
        assertEquals(ChaptersResult.Rejected(ChapterProblem.TooMany), ChaptersJson.parse(SyntheticChapters.entries(10_000)))
        assertEquals(1_000, ok(ChaptersJson.parse(SyntheticChapters.entries(1_000))).size)
        assertEquals(ChaptersResult.Rejected(ChapterProblem.TooMany), ChaptersJson.parse(SyntheticChapters.entries(1_001)))
    }

    @Test
    fun overTheByteLimitIsRefusedUnread() {
        val limits = ChapterLimits(maxBytes = 1_000)
        val body = SyntheticChapters.entries(100)
        assertTrue(body.size > 1_000)
        assertEquals(ChaptersResult.Rejected(ChapterProblem.TooLarge), ChaptersJson.parse(body, limits))
        assertEquals(ChaptersResult.Rejected(ChapterProblem.TooLarge), ChaptersJson.parse(ByteArray(5 * 1024 * 1024 + 1) { ' '.code.toByte() }))
    }

    @Test
    fun deepNestingIsRefusedBeforeParsing() {
        assertEquals(ChaptersResult.Rejected(ChapterProblem.Malformed), ChaptersJson.parse(SyntheticChapters.nested(100_000)))
        // Inside the depth limit it is just a list of non-objects.
        assertEquals(ChaptersResult.Ok(emptyList()), ChaptersJson.parse(SyntheticChapters.nested(20)))
    }

    @Test
    fun millionsOfValuesAreRefusedQuicklyWithoutBuildingThem() {
        for (body in listOf(SyntheticChapters.zeros(5 * 1024 * 1024 - 10), SyntheticChapters.emptyObjects(5 * 1024 * 1024 - 10))) {
            Runtime.getRuntime().gc()
            val before = usedHeap()
            var result: ChaptersResult? = null
            val took = measureTime { result = ChaptersJson.parse(body) }
            val grew = usedHeap() - before
            assertEquals(ChaptersResult.Rejected(ChapterProblem.TooMany), result)
            assertTrue("took $took", took < 2.seconds)
            assertTrue("heap grew by $grew bytes", grew < 64L * 1024 * 1024)
        }
    }

    @Test
    fun theTimeLimitStopsAParse() {
        var now = 0L
        val slow = ChaptersJson.parse(SyntheticChapters.entries(500)) { now.also { now += 1_000_000_000L } }
        assertEquals(ChaptersResult.Rejected(ChapterProblem.TooSlow), slow)
    }

    private fun usedHeap(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
}
