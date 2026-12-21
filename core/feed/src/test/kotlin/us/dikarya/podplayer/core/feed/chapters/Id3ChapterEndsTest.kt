/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.feed.chapters

import java.io.ByteArrayOutputStream
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import us.dikarya.podplayer.core.model.ChapterProblem
import us.dikarya.podplayer.core.testing.Fixtures

/**
 * M2-S1 review fixes (CodeRabbit, PR #31): the pre-scan that finds ID3 `CHAP` ends of 0xFFFFFFFF, so the file reader
 * can keep those chapters. The tag is hostile: every limit, and every way a tag can lie about itself.
 */
class Id3ChapterEndsTest {
    private fun scan(bytes: ByteArray, limits: Id3ScanLimits = Id3ScanLimits(), timeUp: () -> Boolean = { false }) =
        Id3ChapterEnds.scan(TestTags.readAt(bytes), limits, timeUp)

    private fun ends(bytes: ByteArray): List<OpenChapterEnd> {
        val result = scan(bytes)
        return (result as? Id3ScanResult.Found)?.ends ?: throw AssertionError("expected ends, got $result")
    }

    /** Every end found points at four 0xFF bytes in [bytes], in order, and its start is what the frame says. */
    private fun assertSound(bytes: ByteArray, ends: List<OpenChapterEnd>) {
        ends.zipWithNext().forEach { (a, b) -> assertTrue(a.position < b.position) }
        for (end in ends) {
            assertTrue(end.position >= 0 && end.position + 4 <= bytes.size)
            val at = end.position.toInt()
            assertTrue("not an open end at $at", (0 until 4).all { bytes[at + it] == 0xFF.toByte() })
            assertTrue(end.startMs != -1)
        }
    }

    @Test
    fun anOpenEndInAV24Tag() {
        val tag = TestTags.tag(
            listOf(
                TestTags.chap("c1", 0, 3_000, "Intro"),
                TestTags.chap("c2", 3_000, -1, "No end"),
                TestTags.chap("c3", 6_000, -1),
            ),
        )
        val ends = ends(tag)
        assertEquals(listOf(3_000, 6_000), ends.map { it.startMs })
        assertSound(tag, ends)
    }

    @Test
    fun anOpenEndInAV23Tag() {
        val tag = TestTags.tag(listOf(TestTags.chap("a", 1_000, -1, "Plain sizes", major = 3)), major = 3)
        assertEquals(listOf(1_000), ends(tag).map { it.startMs })
        assertSound(tag, ends(tag))
    }

    /** Some taggers write v2.4 frame sizes as plain numbers; Media3 tries those when synchsafe sizes don't fit. */
    @Test
    fun aV24TagWithPlainFrameSizes() {
        val long = "A title long enough to need the high bit of a size byte. ".repeat(3)
        val tag = TestTags.tag(listOf(TestTags.chap("a", 2_000, -1, long, plainSize = true)))
        assertEquals(listOf(2_000), ends(tag).map { it.startMs })
        assertSound(tag, ends(tag))
    }

    @Test
    fun extendedHeadersAreSkipped() {
        val v3 = TestTags.tag(listOf(TestTags.chap("a", 1_000, -1, major = 3)), major = 3, flags = 0x40, extended = TestTags.int32(6) + ByteArray(6))
        assertEquals(listOf(1_000), ends(v3).map { it.startMs })
        assertSound(v3, ends(v3))
        val v4 = TestTags.tag(listOf(TestTags.chap("a", 1_000, -1)), flags = 0x40, extended = TestTags.synchSafe(6) + byteArrayOf(1, 0))
        assertEquals(listOf(1_000), ends(v4).map { it.startMs })
        assertSound(v4, ends(v4))
    }

    @Test
    fun paddingEndsTheFrames() {
        val tag = TestTags.tag(listOf(TestTags.chap("a", 1_000, -1)), padding = 500)
        assertEquals(1, ends(tag).size)
    }

    @Test
    fun framesWhoseBytesArentTheirOwnAreLeftAlone() {
        // v2.4: grouped, compressed, encrypted, unsynchronised, data length; v2.3: compressed, encrypted, grouped.
        for (flags in listOf(0x0040, 0x0008, 0x0004, 0x0002, 0x0001)) {
            assertEquals(emptyList<OpenChapterEnd>(), ends(TestTags.tag(listOf(TestTags.chap("a", 1_000, -1, flags = flags)))))
        }
        for (flags in listOf(0x0080, 0x0040, 0x0020)) {
            assertEquals(emptyList<OpenChapterEnd>(), ends(TestTags.tag(listOf(TestTags.chap("a", 1_000, -1, major = 3, flags = flags)), major = 3)))
        }
        // A v2.3 tag unsynchronised as a whole.
        assertEquals(emptyList<OpenChapterEnd>(), ends(TestTags.tag(listOf(TestTags.chap("a", 1_000, -1, major = 3)), major = 3, flags = 0x80)))
    }

    @Test
    fun onlyTheNoEndValueCounts() {
        val tag = TestTags.tag(
            listOf(
                // Both -1: Media3 keeps it (and our rules drop the start).
                TestTags.chap("both", -1, -1),
                // Backwards: Media3 drops it, and so do we.
                TestTags.chap("back", 5_000, 4_000),
                TestTags.chap("ok", 1_000, 2_000),
                // An element id with no zero byte before the frame ends.
                TestTags.frame("CHAP", "x".repeat(20).toByteArray()),
            ),
        )
        assertEquals(emptyList<OpenChapterEnd>(), ends(tag))
    }

    @Test
    fun filesWithoutAUsableTagHaveNoEnds() {
        val good = TestTags.tag(listOf(TestTags.chap("a", 1_000, -1)))
        assertEquals(emptyList<OpenChapterEnd>(), ends(ByteArray(0)))
        assertEquals(emptyList<OpenChapterEnd>(), ends("not a tag at all".toByteArray()))
        // ID3v2.2 has no CHAP frames.
        assertEquals(emptyList<OpenChapterEnd>(), ends(good.copyOf().also { it[3] = 2 }))
        // Truncated, or a frame that runs past the tag: Media3 couldn't read it either.
        assertEquals(emptyList<OpenChapterEnd>(), ends(good.copyOf(good.size - 1)))
        val pastTheEnd = TestTags.tag(listOf(TestTags.chap("a", 1_000, -1))).also { it[6 + 4 + 4 + 3] = 0x7F }
        assertEquals(emptyList<OpenChapterEnd>(), ends(pastTheEnd))
        // A tag that claims 256 MiB in a file of a few bytes is answered at once.
        val huge = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0, 0x7F, 0x7F, 0x7F, 0x7F)
        assertEquals(emptyList<OpenChapterEnd>(), ends(huge))
    }

    @Test
    fun tooManyFramesIsRejected() {
        val frames = List(11) { TestTags.frame("TXXX", byteArrayOf(0, 0)) }
        assertEquals(Id3ScanResult.Rejected(ChapterProblem.TooMany), scan(TestTags.tag(frames), Id3ScanLimits(maxFrames = 10)))
        // Frames of no size still move forward a header each: 200,000 of them meet the default limit quickly.
        val empty = TestTags.tag(List(200_000) { TestTags.frame("TXXX", ByteArray(0)) })
        val took = measureTime { assertEquals(Id3ScanResult.Rejected(ChapterProblem.TooMany), scan(empty)) }
        assertTrue("took $took", took < 2.seconds)
    }

    @Test
    fun tooManyOpenEndsIsRejected() {
        val chaps = List(3) { TestTags.chap("c$it", it * 1_000, -1) }
        assertEquals(Id3ScanResult.Rejected(ChapterProblem.TooMany), scan(TestTags.tag(chaps), Id3ScanLimits(maxEnds = 2)))
    }

    @Test
    fun theByteAndTimeLimits() {
        val tag = TestTags.tag(List(50) { TestTags.chap("c$it", it * 1_000, -1, "Chapter $it") })
        assertEquals(Id3ScanResult.Rejected(ChapterProblem.TooLarge), scan(tag, Id3ScanLimits(maxBytesRead = 500)))
        var calls = 0
        assertEquals(Id3ScanResult.Rejected(ChapterProblem.TooSlow), scan(tag) { ++calls > 5 })
    }

    /**
     * CodeRabbit review, PR #31: Media3 decodes the frames inside a `CHAP` or `CTOC` by calling itself, so a deep nest
     * of them overflowed the stack (a StackOverflowError, which escaped the reader). Nesting deeper than
     * [Id3ScanLimits.maxNesting] is refused before Media3 sees the tag, whatever the chapters' times.
     */
    @Test
    fun chapterFramesNestedTooDeeplyAreRejected() {
        val most = Id3ScanLimits().maxNesting
        val malformed = Id3ScanResult.Rejected(ChapterProblem.Malformed)
        assertEquals(emptyList<OpenChapterEnd>(), ends(TestTags.tag(listOf(TestTags.nest(most)))))
        assertEquals(malformed, scan(TestTags.tag(listOf(TestTags.nest(most + 1)))))
        assertEquals(malformed, scan(TestTags.tag(listOf(TestTags.nest(most + 1, major = 3)), major = 3)))
        // After ordinary frames, and with the outer chapter open-ended.
        val open = TestTags.chap("open", 1_000, -1, subFrames = TestTags.nest(most))
        assertEquals(malformed, scan(TestTags.tag(listOf(TestTags.chap("a", 0, 1_000, "A"), open))))
        // In a table of contents, after its entries.
        assertEquals(malformed, scan(TestTags.tag(listOf(TestTags.ctoc("toc", listOf("a", "b"), subFrames = TestTags.nest(most))))))
        // A grouped outer frame: Media3 skips its group byte and decodes the rest.
        val grouped = TestTags.frame("CHAP", byteArrayOf(7) + TestTags.chapBody("g", 0, 1_000, subFrames = TestTags.nest(most)), flags = 0x0040)
        assertEquals(malformed, scan(TestTags.tag(listOf(grouped))))
        // An element id longer than one read still hides nothing.
        val longId = TestTags.chap("x".repeat(1_000), 0, 1_000, subFrames = TestTags.nest(most))
        assertEquals(malformed, scan(TestTags.tag(listOf(longId))))
        // 200,000 levels (5.6 MB) are refused at once, reading a few hundred bytes.
        val deep = TestTags.tag(listOf(TestTags.nest(200_000)))
        val took = measureTime { assertEquals(malformed, scan(deep, Id3ScanLimits(maxBytesRead = 4_096))) }
        assertTrue("took $took", took < 2.seconds)
    }

    /** The nesting walk counts frames and bytes like the rest: a real tag's 1,000 chapters, each with its frames, pass. */
    @Test
    fun aThousandChaptersWithTheirFramesPass() {
        val chaps = List(1_000) {
            val link = TestTags.frame("WXXX", byteArrayOf(0, 0) + "https://show.example.org/$it".toByteArray())
            val picture = TestTags.frame("APIC", byteArrayOf(0) + "image/jpeg".toByteArray() + byteArrayOf(0, 3, 0) + ByteArray(2_000))
            TestTags.chap("c$it", it * 1_000, if (it % 2 == 0) -1 else it * 1_000 + 500, "Chapter $it", subFrames = link + picture)
        }
        val toc = TestTags.ctoc("toc", List(200) { "c$it" }, subFrames = TestTags.frame("TIT2", byteArrayOf(3) + "Contents".toByteArray()))
        val tag = TestTags.tag(listOf(toc) + chaps)
        assertEquals(500, ends(tag).size)
        assertSound(tag, ends(tag))
    }

    /** CodeRabbit review, PR #31: a deadline that passed during the last read was not noticed, and the ends were accepted. */
    @Test
    fun aDeadlineThatPassesDuringTheLastReadIsTooSlow() {
        val tag = TestTags.tag(listOf(TestTags.chap("a", 1_000, -1)))
        var late = false
        val file = TestTags.readAt(tag)
        // The time runs out while the chapter's own bytes (after its frame header, at 20) are read, not at the one-byte
        // read that checks the tag's last byte is in the file.
        val slowLastRead = ReadAt { position, into, count -> file.read(position, into, count).also { if (position >= 20 && count > 1) late = true } }
        assertEquals(Id3ScanResult.Rejected(ChapterProblem.TooSlow), Id3ChapterEnds.scan(slowLastRead, Id3ScanLimits()) { late })
        assertEquals(listOf(1_000), ends(tag).map { it.startMs })
    }

    /** The fuzz seeds in `corpus/id3` (:core:testing), one expectation each. */
    @Test
    fun theCorpus() {
        val expected = mapOf(
            "v24-open-end.id3" to listOf(3_000, 6_000),
            "v23-open-end.id3" to listOf(3_000),
            "v24-plain-sizes.id3" to listOf(2_000),
            "v24-extended-header.id3" to listOf(1_000),
            "v23-unsynchronised.id3" to emptyList(),
            "compressed-frame.id3" to emptyList(),
            "frame-past-end.id3" to emptyList(),
            "truncated.id3" to emptyList(),
        )
        for ((name, starts) in expected) {
            val bytes = Fixtures.bytes("corpus/id3/$name")
            val ends = ends(bytes)
            assertEquals(name, starts, ends.map { it.startMs })
            assertSound(bytes, ends)
        }
        assertEquals(Id3ScanResult.Rejected(ChapterProblem.Malformed), scan(Fixtures.bytes("corpus/id3/nested-chapters.id3")))
    }

    @Test
    fun randomBytesAndEveryTruncationAreTypedResults() {
        val random = Random(31)
        repeat(2_000) {
            val bytes = random.nextBytes(random.nextInt(0, 400))
            if (bytes.size >= 4) "ID3".toByteArray().copyInto(bytes)
            if (bytes.size >= 4) bytes[3] = (3 + random.nextInt(2)).toByte()
            (scan(bytes) as? Id3ScanResult.Found)?.let { assertSound(bytes, it.ends) }
        }
        val whole = TestTags.tag(List(5) { TestTags.chap("c$it", it * 1_000, if (it % 2 == 0) -1 else it * 1_000 + 500, "C$it") })
        for (length in 0..whole.size) {
            val cut = whole.copyOf(length)
            (scan(cut) as? Id3ScanResult.Found)?.let { assertSound(cut, it.ends) }
        }
    }
}

/** ID3v2.3 and v2.4 tags built in code, for the pre-scan's tests. */
internal object TestTags {
    fun readAt(bytes: ByteArray) = ReadAt { position, into, count ->
        if (position < 0 || position >= bytes.size) {
            0
        } else {
            val n = minOf(count.toLong(), bytes.size - position).toInt()
            bytes.copyInto(into, 0, position.toInt(), position.toInt() + n)
            n
        }
    }

    fun tag(frames: List<ByteArray>, major: Int = 4, flags: Int = 0, extended: ByteArray = ByteArray(0), padding: Int = 0): ByteArray {
        val out = ByteArrayOutputStream()
        frames.forEach(out::write)
        val body = extended + out.toByteArray() + ByteArray(padding)
        return "ID3".toByteArray() + byteArrayOf(major.toByte(), 0, flags.toByte()) + synchSafe(body.size) + body
    }

    fun chap(
        id: String,
        startMs: Int,
        endMs: Int,
        title: String? = null,
        major: Int = 4,
        flags: Int = 0,
        plainSize: Boolean = false,
        subFrames: ByteArray = ByteArray(0),
    ): ByteArray = frame("CHAP", chapBody(id, startMs, endMs, title, major, plainSize, subFrames), major, flags, plainSize)

    fun chapBody(
        id: String,
        startMs: Int,
        endMs: Int,
        title: String? = null,
        major: Int = 4,
        plainSize: Boolean = false,
        subFrames: ByteArray = ByteArray(0),
    ): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(id.toByteArray(Charsets.ISO_8859_1))
        body.write(0)
        body.write(int32(startMs))
        body.write(int32(endMs))
        body.write(int32(-1))
        body.write(int32(-1))
        title?.let { body.write(frame("TIT2", byteArrayOf(3) + it.toByteArray(Charsets.UTF_8), major, plainSize = plainSize)) }
        body.write(subFrames)
        return body.toByteArray()
    }

    /** A table of contents (top-level, ordered) naming [children], then [subFrames]. At most 255 children. */
    fun ctoc(id: String, children: List<String>, major: Int = 4, subFrames: ByteArray = ByteArray(0)): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(id.toByteArray(Charsets.ISO_8859_1))
        body.write(0)
        body.write(0x03)
        body.write(children.size)
        for (child in children) {
            body.write(child.toByteArray(Charsets.ISO_8859_1))
            body.write(0)
        }
        body.write(subFrames)
        return frame("CTOC", body.toByteArray(), major)
    }

    /**
     * [levels] `CHAP` frames, each inside the one before, each from 0 to 1,000 ms (so Media3 decodes the frames inside
     * every one). Written outside in, each frame's size known in advance, so 200,000 levels take one pass.
     */
    fun nest(levels: Int, major: Int = 4): ByteArray {
        val each = NEST_FRAME
        val out = ByteArray(levels * each)
        for (level in 0 until levels) {
            val at = level * each
            val body = (levels - level) * each - 10
            "CHAP".toByteArray(Charsets.ISO_8859_1).copyInto(out, at)
            (if (major == 4) synchSafe(body) else int32(body)).copyInto(out, at + 4)
            // Flags 0; element id "n" and its zero byte; start 0; end 1,000; offsets 0.
            out[at + 10] = 'n'.code.toByte()
            int32(1_000).copyInto(out, at + 16)
        }
        return out
    }

    /** One level of [nest]: a frame header, "n", a zero byte and four times. */
    private const val NEST_FRAME = 10 + 2 + 16

    fun frame(id: String, body: ByteArray, major: Int = 4, flags: Int = 0, plainSize: Boolean = false): ByteArray =
        id.toByteArray(Charsets.ISO_8859_1) + (if (major == 4 && !plainSize) synchSafe(body.size) else int32(body.size)) +
            byteArrayOf((flags ushr 8).toByte(), flags.toByte()) + body

    fun synchSafe(n: Int): ByteArray =
        byteArrayOf((n ushr 21 and 0x7F).toByte(), (n ushr 14 and 0x7F).toByte(), (n ushr 7 and 0x7F).toByte(), (n and 0x7F).toByte())

    fun int32(n: Int): ByteArray = byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())
}
