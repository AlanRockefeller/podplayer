/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.feed.chapters

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import us.dikarya.podplayer.core.model.ChapterProblem

class ChapterRulesTest {
    @Test
    fun theSameRulesForAnySource() {
        val result = ChapterRules.normalize(
            listOf(
                RawChapter(startMs = 5_000, endMs = 1_000, title = "  Late  ", url = "javascript:x"),
                RawChapter(startMs = -1, title = "Negative"),
                RawChapter(startMs = null, title = "None"),
                RawChapter(startMs = 0, endMs = 5_000, title = "First", url = "https://x.example.org/"),
                RawChapter(startMs = 0, title = "Duplicate start"),
                RawChapter(startMs = ChapterRules.MAX_START_MS + 1, title = "Absurd"),
            ),
        ) as ChaptersResult.Ok
        assertEquals(listOf("First" to 0L, "Late" to 5_000L), result.chapters.map { it.title to it.startMs })
        assertEquals(listOf(5_000L, null), result.chapters.map { it.endMs })
        assertEquals(listOf("https://x.example.org/", null), result.chapters.map { it.url })
    }

    @Test
    fun overTheCountLimitIsRejected() {
        val raw = List(11) { RawChapter(startMs = it * 1_000L) }
        assertEquals(ChaptersResult.Rejected(ChapterProblem.TooMany), ChapterRules.normalize(raw, ChapterLimits(maxChapters = 10)))
    }

    @Test
    fun aTitleCutAtTheLimitNeverSplitsASurrogatePair() {
        val face = String(Character.toChars(0x1F600))
        val title = ChapterRules.cleanTitle("a" + face.repeat(10), maxChars = 4)!!
        assertEquals("a$face", title)
    }

    @Test
    fun emptyTitlesAreNone() {
        assertNull(ChapterRules.cleanTitle(" " + Char(0x202E) + " ", 200))
    }
}
