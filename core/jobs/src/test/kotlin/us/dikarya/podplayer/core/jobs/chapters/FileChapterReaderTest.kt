/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.chapters

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.feed.chapters.ChapterLimits
import us.dikarya.podplayer.core.feed.chapters.ChaptersResult
import us.dikarya.podplayer.core.jobs.TestAudio
import us.dikarya.podplayer.core.jobs.download.AudioProbe
import us.dikarya.podplayer.core.jobs.download.ProbeResult
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.ChapterProblem

/** M2-S1: chapters inside downloaded files, read with Media3's JVM extractors, within limits. */
@RunWith(AndroidJUnit4::class)
class FileChapterReaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val reader = FileChapterReader()

    private fun fileOf(bytes: ByteArray): File = tmp.newFile().apply { writeBytes(bytes) }

    private fun chapters(result: ChaptersResult): List<Chapter> =
        (result as? ChaptersResult.Ok)?.chapters ?: throw AssertionError("expected chapters, got $result")

    private val threeChapters = listOf(
        TestId3.Chap("c1", 0, 3_000, "Intro", url = "https://show.example.org/intro", pictureBytes = 2_000),
        TestId3.Chap("c2", 3_000, 6_000, "Middle"),
        TestId3.Chap("c3", 6_000, 9_000, "End"),
    )

    @Test
    fun id3ChaptersInAnMp3() {
        val file = fileOf(TestId3.tag(threeChapters, listOf(TestId3.Toc("toc", listOf("c1", "c2", "c3")))) + TestAudio.mp3(400))
        assertEquals(
            listOf(
                Chapter(0, 3_000, "Intro", "https://show.example.org/intro"),
                Chapter(3_000, 6_000, "Middle"),
                Chapter(6_000, 9_000, "End"),
            ),
            chapters(reader.read(file)),
        )
        // The file is still the audio it was.
        assertTrue(AudioProbe().probe(file) is ProbeResult.Audio)
    }

    @Test
    fun impossibleTimesAreDropped() {
        val odd = listOf(
            // 0xFFFFFFFF as a start reads as -1: dropped by our rules.
            TestId3.Chap("neg", -1, 1_000, "Negative start"),
            // An end before its start: Media3 drops the frame itself.
            TestId3.Chap("back", 5_000, 4_000, "Backwards"),
            TestId3.Chap("ok", 2_000, 2_000, "Ends at its start"),
        )
        val result = chapters(reader.read(fileOf(TestId3.tag(odd) + TestAudio.mp3(400))))
        assertEquals(listOf(Chapter(2_000, null, "Ends at its start")), result)
    }

    @Test
    fun withoutATableOfContentsEveryChapterIsListed() {
        val file = fileOf(TestId3.tag(threeChapters) + TestAudio.mp3(400))
        assertEquals(listOf(true, true, true), chapters(reader.read(file)).map { it.toc })
    }

    @Test
    fun chaptersTheTableOfContentsLeavesOutAreMarks() {
        val tocs = listOf(TestId3.Toc("toc", listOf("c1", "sub")), TestId3.Toc("sub", listOf("c3"), root = false))
        val file = fileOf(TestId3.tag(threeChapters, tocs) + TestAudio.mp3(400))
        assertEquals(listOf(true, false, true), chapters(reader.read(file)).map { it.toc })
    }

    @Test
    fun aTableOfContentsThatNamesItselfIsReadOnce() {
        val tocs = listOf(TestId3.Toc("toc", listOf("c1", "toc", "loop")), TestId3.Toc("loop", listOf("toc", "c2"), root = false))
        val file = fileOf(TestId3.tag(threeChapters, tocs) + TestAudio.mp3(400))
        assertEquals(listOf(true, true, false), chapters(reader.read(file)).map { it.toc })
    }

    @Test
    fun anMp3WithoutChaptersHasNone() {
        assertEquals(ChaptersResult.Ok(emptyList()), reader.read(fileOf(TestAudio.mp3(400))))
    }

    @Test
    fun hostileTitlesAndLinksFollowTheSameRules() {
        val chaps = listOf(
            TestId3.Chap("a", 1_000, 2_000, "Bidi " + Char(0x202E) + "evil", url = "javascript:alert(1)"),
            TestId3.Chap("b", 2_000, 3_000, "x".repeat(1_000), url = "https://u:p@show.example.org/"),
        )
        val result = chapters(reader.read(fileOf(TestId3.tag(chaps) + TestAudio.mp3(400))))
        assertEquals("Bidi evil", result[0].title)
        assertEquals(200, result[1].title!!.length)
        assertEquals(listOf<String?>(null, null), result.map { it.url })
    }

    @Test
    fun overTheCountLimitIsRejected() {
        val many = List(11) { TestId3.Chap("c$it", it * 1_000, it * 1_000 + 1_000, "C$it") }
        val small = FileChapterReader(limits = ChapterLimits(maxChapters = 10))
        assertEquals(ChaptersResult.Rejected(ChapterProblem.TooMany), small.read(fileOf(TestId3.tag(many) + TestAudio.mp3(400))))
    }

    @Test
    fun anId3TagDeclaringTooMuchIsRefusedBeforeItIsRead() {
        val tag = TestId3.tag(threeChapters, declaredSize = 200 * 1024 * 1024)
        assertEquals(ChaptersResult.Rejected(ChapterProblem.TooLarge), reader.read(fileOf(tag + TestAudio.mp3(400))))
    }

    @Test
    fun theReadLimitStopsAHugeTag() {
        val big = listOf(TestId3.Chap("c1", 0, 1_000, "Big", pictureBytes = 300_000))
        val small = FileChapterReader(maxBytesRead = 100_000)
        assertEquals(ChaptersResult.Rejected(ChapterProblem.TooLarge), small.read(fileOf(TestId3.tag(big) + TestAudio.mp3(400))))
    }

    @Test
    fun theTimeLimitStopsARead() {
        var now = 0L
        val slow = FileChapterReader(timeLimit = 1.seconds) { now.also { now += 600_000_000L } }
        assertEquals(ChaptersResult.Rejected(ChapterProblem.TooSlow), slow.read(fileOf(TestId3.tag(threeChapters) + TestAudio.mp3(400))))
    }

    @Test
    fun brokenFilesAreTypedResults() {
        assertEquals(ChaptersResult.Rejected(ChapterProblem.Malformed), reader.read(fileOf(ByteArray(0))))
        assertEquals(ChaptersResult.Rejected(ChapterProblem.Malformed), reader.read(fileOf(Random(7).nextBytes(100_000))))
        assertEquals(ChaptersResult.Rejected(ChapterProblem.Malformed), reader.read(File(tmp.root, "missing.mp3")))
        val whole = TestId3.tag(threeChapters) + TestAudio.mp3(20)
        for (length in 0..whole.size step 37) reader.read(fileOf(whole.copyOf(length)))
    }

    @Test
    fun aQuickTimeChapterTrackInAnM4a() {
        val marks = listOf(TestMp4.Mark(0, "Opening"), TestMp4.Mark(1_500, "Second part"), TestMp4.Mark(3_000, "Close"))
        val file = fileOf(TestMp4.m4a(chapterTrack = marks))
        assertEquals(listOf(0L to "Opening", 1_500L to "Second part", 3_000L to "Close"), chapters(reader.read(file)).map { it.startMs to it.title })
        assertTrue(AudioProbe().probe(file) is ProbeResult.Audio)
    }

    @Test
    fun neroChaptersInAnM4a() {
        val marks = listOf(TestMp4.Mark(0, "One"), TestMp4.Mark(2_000, "Two"))
        val result = chapters(reader.read(fileOf(TestMp4.m4a(nero = marks))))
        assertEquals(listOf(0L to "One", 2_000L to "Two"), result.map { it.startMs to it.title })
        assertNull(result.first().url)
    }
}
