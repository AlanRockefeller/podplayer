/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.feed.chapters

import org.junit.Assert.assertEquals
import org.junit.Test
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.ChapterProblem
import us.dikarya.podplayer.core.testing.Fixtures

class ChaptersJsonTest {
    @Test
    fun anOrdinaryFile() {
        val result = ChaptersJson.parse(Fixtures.bytes("samples/chapters/podcasting20.json"))
        assertEquals(
            ChaptersResult.Ok(
                listOf(
                    Chapter(0, title = "Intro"),
                    Chapter(95_500, title = "The news", url = "https://news.example.org/story"),
                    Chapter(600_000, title = "Sponsor", toc = false),
                    Chapter(1_800_250, endMs = 2_400_000, title = "Interview"),
                ),
            ),
            result,
        )
    }

    @Test
    fun aByteOrderMarkIsAllowed() {
        val body = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "{\"chapters\":[{\"startTime\":1}]}".toByteArray()
        assertEquals(ChaptersResult.Ok(listOf(Chapter(1_000))), ChaptersJson.parse(body))
    }

    @Test
    fun anythingButAnObjectWithAChaptersListIsMalformed() {
        for (text in listOf("", "null", "[]", "42", "\"chapters\"", "{}", "{\"chapters\":null}", "{\"chapters\":\"x\"}")) {
            assertEquals(text, ChaptersResult.Rejected(ChapterProblem.Malformed), ChaptersJson.parse(text.toByteArray()))
        }
    }

    @Test
    fun invalidUtf8IsReplacedNotFatal() {
        val body = "{\"chapters\":[{\"startTime\":0,\"title\":\"A".toByteArray() + byteArrayOf(0xC3.toByte(), 0x28) + "B\"}]}".toByteArray()
        val chapters = (ChaptersJson.parse(body) as ChaptersResult.Ok).chapters
        assertEquals(1, chapters.size)
    }

    @Test
    fun aQuoteInsideAStringDoesNotFoolTheScan() {
        val body = "{\"chapters\":[{\"startTime\":0,\"title\":\"[[[[ \\\" {{{{ ,,,, \"}]}".toByteArray()
        val limits = ChapterLimits(maxDepth = 3, maxJsonTokens = 10)
        assertEquals(1, (ChaptersJson.parse(body, limits) as ChaptersResult.Ok).chapters.size)
    }
}
