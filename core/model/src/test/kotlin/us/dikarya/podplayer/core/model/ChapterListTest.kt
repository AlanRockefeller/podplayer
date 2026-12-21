/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChapterListTest {
    private val chapters = listOf(
        Chapter(0, title = "Intro"),
        Chapter(60_000, title = "Hidden mark", toc = false),
        Chapter(120_000, title = "Two"),
        Chapter(300_000, title = "Three"),
        Chapter(900_000, title = "Past the end"),
    )
    private val duration = 600_000L

    @Test
    fun chaptersPastTheEndAreNeverShown() {
        assertEquals(listOf("Intro", "Two", "Three"), ChapterList.listed(chapters, duration).map { it.title })
        assertEquals(listOf(60_000L, 120_000L, 300_000L), ChapterList.marks(chapters, duration))
        // The length unknown: nothing can be judged past the end.
        assertEquals(4, ChapterList.listed(chapters, null).size)
    }

    @Test
    fun tocFalseChaptersAreMarksButNotListed() {
        assertEquals(60_000L, ChapterList.marks(chapters, duration).first())
        assertEquals("Intro", ChapterList.current(chapters, 90_000, duration)?.title)
    }

    @Test
    fun currentChapter() {
        assertEquals("Intro", ChapterList.current(chapters, 0, duration)?.title)
        assertEquals("Two", ChapterList.current(chapters, 120_000, duration)?.title)
        assertEquals("Three", ChapterList.current(chapters, 599_000, duration)?.title)
        assertNull(ChapterList.current(listOf(Chapter(10_000)), 5_000, duration))
    }

    @Test
    fun nextChapter() {
        assertEquals(120_000L, ChapterList.next(chapters, 0, duration)?.startMs)
        assertEquals(300_000L, ChapterList.next(chapters, 120_000, duration)?.startMs)
        // The last chapter inside the episode has no next.
        assertNull(ChapterList.next(chapters, 300_000, duration))
    }

    @Test
    fun previousChapterRestartsTheCurrentOneFirst() {
        assertEquals(120_000L, ChapterList.previous(chapters, 130_000, duration)?.startMs)
        assertEquals(0L, ChapterList.previous(chapters, 121_000, duration)?.startMs)
        assertEquals(0L, ChapterList.previous(chapters, 1_000, duration)?.startMs)
        assertNull(ChapterList.previous(listOf(Chapter(10_000)), 5_000, duration))
    }

    @Test
    fun noChaptersMeansNothing() {
        assertNull(ChapterList.current(emptyList(), 1, duration))
        assertNull(ChapterList.next(emptyList(), 1, duration))
        assertNull(ChapterList.previous(emptyList(), 1, duration))
        assertEquals(emptyList<Long>(), ChapterList.marks(emptyList(), duration))
    }
}
