/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.chapters

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.TrackOutput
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
        val slow = FileChapterReader(timeLimit = 1.seconds, nanoTime = { now.also { now += 600_000_000L } })
        assertEquals(ChaptersResult.Rejected(ChapterProblem.TooSlow), slow.read(fileOf(TestId3.tag(threeChapters) + TestAudio.mp3(400))))
    }

    /**
     * CodeRabbit review, PR #31: the loop checked the time only before each extractor read, so a last read that ran
     * past the deadline was accepted. The deadline is checked again after the extractor is done.
     */
    @Test
    fun aLastReadThatRunsPastTheDeadlineIsTooSlow() {
        var now = 0L
        val slowLastRead = FileChapterReader(timeLimit = 1.seconds, nanoTime = { now }, extractors = {
            arrayOf(OneSampleExtractor { now += 2_000_000_000L })
        })
        assertEquals(ChaptersResult.Rejected(ChapterProblem.TooSlow), slowLastRead.read(fileOf(TestAudio.mp3(10))))
        // The same extractor within the time is fine.
        val quick = FileChapterReader(timeLimit = 1.seconds, nanoTime = { now }, extractors = { arrayOf(OneSampleExtractor {}) })
        assertEquals(ChaptersResult.Ok(emptyList()), quick.read(fileOf(TestAudio.mp3(10))))
    }

    /**
     * CodeRabbit review, PR #31: in ADTS AAC files Media3 hands the ID3 tag to a metadata track's samples, which were
     * thrown away with the audio, so their chapters were never seen.
     */
    @Test
    fun id3ChaptersInAnAdtsAacFile() {
        val file = fileOf(TestId3.tag(threeChapters, listOf(TestId3.Toc("toc", listOf("c1", "c2")))) + TestAdts.aac(40))
        assertEquals(
            listOf(
                Chapter(0, 3_000, "Intro", "https://show.example.org/intro"),
                Chapter(3_000, 6_000, "Middle"),
                Chapter(6_000, 9_000, "End", toc = false),
            ),
            chapters(reader.read(file)),
        )
        assertEquals(ChaptersResult.Ok(emptyList()), reader.read(fileOf(TestAdts.aac(40))))
    }

    @Test
    fun anAdtsId3TagOverTheReadLimitIsRefused() {
        val big = listOf(TestId3.Chap("c1", 0, 1_000, "Big", pictureBytes = 300_000))
        val small = FileChapterReader(maxBytesRead = 100_000)
        assertEquals(ChaptersResult.Rejected(ChapterProblem.TooLarge), small.read(fileOf(TestId3.tag(big) + TestAdts.aac(40))))
    }

    @Test
    fun tooManyId3TagsInAnAdtsFileAreRefused() {
        val tag = TestId3.tag(listOf(TestId3.Chap("c1", 0, 1_000, "One")))
        val tags = (1..9).fold(ByteArray(0)) { acc, _ -> acc + tag }
        assertEquals(ChaptersResult.Rejected(ChapterProblem.TooMany), reader.read(fileOf(tags + TestAdts.aac(40))))
        // Two are fine.
        assertEquals(listOf(Chapter(0, 1_000, "One")), chapters(reader.read(fileOf(tag + tag + TestAdts.aac(40)))))
    }

    @Test
    fun openEndsOverTheCountLimitAreRejectedAndTheirReadIsBounded() {
        val many = List(11) { TestId3.Chap("c$it", it * 1_000, -1, "C$it") }
        val small = FileChapterReader(limits = ChapterLimits(maxChapters = 10))
        assertEquals(ChaptersResult.Rejected(ChapterProblem.TooMany), small.read(fileOf(TestId3.tag(many) + TestAudio.mp3(400))))
        // The pre-scan runs within the same time limit.
        var now = 0L
        val slow = FileChapterReader(timeLimit = 1.seconds, nanoTime = { now.also { now += 300_000_000L } })
        assertEquals(ChaptersResult.Rejected(ChapterProblem.TooSlow), slow.read(fileOf(TestId3.tag(many) + TestAudio.mp3(400))))
    }

    /**
     * CodeRabbit review, PR #31: ID3 writes 0xFFFFFFFF for "no end", and Media3 drops such a CHAP frame (it reads the
     * end as -1, before the start). The chapter keeps its start and title; its end is unknown.
     */
    @Test
    fun aChapterWithNoEndIsKept() {
        val open = listOf(
            TestId3.Chap("c1", 0, 3_000, "Intro"),
            TestId3.Chap("c2", 3_000, -1, "No end", url = "https://show.example.org/two"),
            TestId3.Chap("c3", 6_000, -1, "Also no end"),
        )
        val expected = listOf(
            Chapter(0, 3_000, "Intro"),
            Chapter(3_000, null, "No end", "https://show.example.org/two"),
            Chapter(6_000, null, "Also no end"),
        )
        assertEquals(expected, chapters(reader.read(fileOf(TestId3.tag(open) + TestAudio.mp3(400)))))
        assertEquals(expected, chapters(reader.read(fileOf(TestId3.tag(open) + TestAdts.aac(40)))))
    }

    /**
     * CodeRabbit review, PR #31: Media3 decodes the frames inside a CHAP by calling itself, so a deep nest overflowed
     * the stack and the StackOverflowError escaped the reader (it caught only runtime exceptions and out-of-memory).
     * The pre-scan refuses the nest before Media3 sees it; a nest the pre-scan can't see (a v2.3 tag unsynchronised as
     * a whole) overflows inside Media3 and is still a typed result, so the last good chapters stay.
     */
    @Test
    fun deeplyNestedChapterFramesAreRejectedNotACrash() {
        val malformed = ChaptersResult.Rejected(ChapterProblem.Malformed)
        assertEquals(malformed, reader.read(fileOf(TestId3.nested(200_000) + TestAudio.mp3(400))))
        assertEquals(malformed, reader.read(fileOf(TestId3.nested(200_000, major = 3, tagFlags = 0x80) + TestAudio.mp3(400))))
        assertEquals(malformed, reader.read(fileOf(TestId3.nested(200_000) + TestAdts.aac(40))))
        // A shallow nest is an ordinary file: the outer chapter is read.
        assertEquals(listOf(Chapter(0, 1_000)), chapters(reader.read(fileOf(TestId3.nested(3) + TestAudio.mp3(400)))))
    }

    /** Whatever Media3 decodes, a StackOverflowError in sniffing or reading is a malformed file, and the extractors are released. */
    @Test
    fun aStackOverflowInsideAnExtractorIsAMalformedFile() {
        for (inSniff in listOf(true, false)) {
            val extractor = OverflowingExtractor(inSniff)
            val overflowing = FileChapterReader(extractors = { arrayOf(extractor) })
            assertEquals(ChaptersResult.Rejected(ChapterProblem.Malformed), overflowing.read(fileOf(TestAudio.mp3(10))))
            assertTrue("released (overflow in sniff: $inSniff)", extractor.released)
        }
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

/** Overflows the stack, as Media3's ID3 decoder can on a deep nest: in [sniff] when [inSniff], else in [read]. */
@OptIn(markerClass = [UnstableApi::class])
private class OverflowingExtractor(private val inSniff: Boolean) : Extractor {
    var released = false

    override fun sniff(input: ExtractorInput): Boolean = if (inSniff) throw StackOverflowError() else true

    override fun init(output: ExtractorOutput) = Unit

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = throw StackOverflowError()

    override fun seek(position: Long, timeUs: Long) = Unit

    override fun release() {
        released = true
    }
}

/** Recognises anything; its first read runs [duringRead] (time passing, say) and then gives one audio sample. */
@OptIn(markerClass = [UnstableApi::class])
private class OneSampleExtractor(private val duringRead: () -> Unit) : Extractor {
    private lateinit var audio: TrackOutput

    override fun sniff(input: ExtractorInput) = true

    override fun init(output: ExtractorOutput) {
        audio = output.track(0, C.TRACK_TYPE_AUDIO)
        audio.format(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_MPEG).build())
        output.endTracks()
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        duringRead()
        audio.sampleMetadata(0, C.BUFFER_FLAG_KEY_FRAME, 0, 0, null)
        return Extractor.RESULT_CONTINUE
    }

    override fun seek(position: Long, timeUs: Long) = Unit

    override fun release() = Unit
}
