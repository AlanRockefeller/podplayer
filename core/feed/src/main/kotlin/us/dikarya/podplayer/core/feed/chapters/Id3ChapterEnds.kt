/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.feed.chapters

import us.dikarya.podplayer.core.model.ChapterProblem

/** Reads up to [count] bytes of a file at [position] into [into] (from index 0); returns how many, fewer only at its end. */
fun interface ReadAt {
    fun read(position: Long, into: ByteArray, count: Int): Int
}

/**
 * A `CHAP` frame's end field that reads 0xFFFFFFFF ("no end"), at [position] in the file, and the chapter's start
 * as its own field states it.
 */
data class OpenChapterEnd(val position: Long, val startMs: Int)

sealed interface Id3ScanResult {
    /** Sorted by position; empty when the file has no ID3v2.3/2.4 tag at its start, or no such end. */
    data class Found(val ends: List<OpenChapterEnd>) : Id3ScanResult

    data class Rejected(val problem: ChapterProblem) : Id3ScanResult
}

/**
 * Limits of one [Id3ChapterEnds.scan]: frame headers looked at (both walks together), open ends found, and bytes read.
 * A real tag has a few dozen frames; one per chapter at most [ChapterLimits.maxChapters].
 */
class Id3ScanLimits(
    val maxFrames: Int = 10_000,
    val maxEnds: Int = 1_000,
    val maxBytesRead: Int = 4 * 1024 * 1024,
)

/**
 * ID3 writes 0xFFFFFFFF as a `CHAP` frame's end when the chapter has none, and Media3 (1.11.1) drops such a frame: it
 * reads the end as a signed -1, before the start (CodeRabbit review, PR #31). This finds those end fields in the
 * ID3v2.3 or v2.4 tag at the start of a file, so the file reader can show Media3 the chapter's start there instead:
 * an end equal to its start, which [ChapterRules] then treats as unknown. Media3 still decodes everything; this only
 * walks frame headers, the way Media3's `Id3Decoder` does (synchsafe frame sizes in v2.4, then plain ones if those
 * don't fit, as some taggers write them).
 *
 * The file is hostile: at most [Id3ScanLimits.maxFrames] frame headers, [Id3ScanLimits.maxEnds] ends and
 * [Id3ScanLimits.maxBytesRead] bytes, and [timeUp] is asked at every frame; a breach rejects the file. Every step
 * moves forward by at least a frame header. Left alone (their bytes on disk aren't the frame's own): a v2.3 tag that
 * is unsynchronised as a whole, and frames that are compressed, encrypted, unsynchronised, grouped or carry a data
 * length. A tag Media3 couldn't read either (truncated, a frame past its end) gives no ends.
 */
object Id3ChapterEnds {
    fun scan(file: ReadAt, limits: Id3ScanLimits = Id3ScanLimits(), timeUp: () -> Boolean = { false }): Id3ScanResult = try {
        Id3ScanResult.Found(Scan(file, limits, timeUp).run())
    } catch (e: Breach) {
        Id3ScanResult.Rejected(e.problem)
    }

    private class Breach(val problem: ChapterProblem) : RuntimeException(null, null, false, false)

    private class Scan(private val file: ReadAt, private val limits: Id3ScanLimits, private val timeUp: () -> Boolean) {
        private var bytesRead = 0L
        private var frames = 0

        fun run(): List<OpenChapterEnd> {
            val header = read(0, HEADER) ?: return emptyList()
            if (header[0] != 'I'.code.toByte() || header[1] != 'D'.code.toByte() || header[2] != '3'.code.toByte()) return emptyList()
            val major = header[3].u
            if (major != 3 && major != 4) return emptyList()
            val flags = header[5].u
            if (major == 3 && flags and TAG_UNSYNCHRONISED != 0) return emptyList()
            // As Media3 reads it: the size bytes are not masked.
            var framesSize = synchSafe(header, 6).toLong()
            var start = HEADER.toLong()
            if (flags and TAG_EXTENDED_HEADER != 0) {
                val extended = read(start, 4) ?: return emptyList()
                // v2.3: the size leaves out its own four bytes; v2.4: synchsafe, and includes them.
                val size = if (major == 3) int32(extended, 0).toLong() + 4 else synchSafe(extended, 0).toLong()
                if (size < 4) return emptyList()
                start += size
                framesSize -= size
            }
            if (major == 4 && flags and TAG_FOOTER != 0) framesSize -= HEADER
            if (framesSize <= 0) return emptyList()
            val limit = start + framesSize
            // A tag the file doesn't hold whole is one Media3 can't read either.
            read(limit - 1, 1) ?: return emptyList()
            return if (major == 3) {
                walk(start, limit, major, synchSafeSizes = false)
            } else {
                walk(start, limit, major, synchSafeSizes = true) ?: walk(start, limit, major, synchSafeSizes = false)
            } ?: emptyList()
        }

        /** The open ends of the frames from [start] to [limit], or null when the frames don't fit (Media3's check). */
        private fun walk(start: Long, limit: Long, major: Int, synchSafeSizes: Boolean): List<OpenChapterEnd>? {
            val ends = mutableListOf<OpenChapterEnd>()
            var position = start
            while (limit - position >= FRAME_HEADER) {
                if (++frames > limits.maxFrames) throw Breach(ChapterProblem.TooMany)
                if (timeUp()) throw Breach(ChapterProblem.TooSlow)
                val header = read(position, FRAME_HEADER) ?: return null
                val id = int32(header, 0)
                var size = int32(header, 4).toLong() and 0xFFFFFFFFL
                val flags = (header[8].u shl 8) or header[9].u
                // Zero padding after the last frame.
                if (id == 0 && size == 0L && flags == 0) return ends
                if (synchSafeSizes) {
                    if (size and 0x808080L != 0L) return null
                    size = (size and 0xFF) or ((size shr 8 and 0xFF) shl 7) or ((size shr 16 and 0xFF) shl 14) or ((size shr 24 and 0xFF) shl 21)
                }
                val grouped = flags and (if (major == 4) V4_GROUPED else V3_GROUPED) != 0
                val dataLength = flags and (if (major == 4) V4_DATA_LENGTH else V3_COMPRESSED) != 0
                val minimum = (if (grouped) 1 else 0) + (if (dataLength) 4 else 0)
                val data = position + FRAME_HEADER
                if (size < minimum || limit - data < size) return null
                if (id == CHAP && flags and (if (major == 4) V4_RELAID else V3_RELAID) == 0) {
                    openEnd(data, size)?.let { end ->
                        if (ends.size >= limits.maxEnds) throw Breach(ChapterProblem.TooMany)
                        ends += end
                    }
                }
                position = data + size
            }
            return ends
        }

        /** The frame at [data] ([size] bytes): element id, a zero byte, then start and end, four bytes each. */
        private fun openEnd(data: Long, size: Long): OpenChapterEnd? {
            val bytes = read(data, minOf(size, (MAX_ELEMENT_ID + 1 + 8).toLong()).toInt(), exact = false) ?: return null
            val zero = bytes.indexOf(0.toByte())
            if (zero < 0 || zero + 1 + 8 > bytes.size) return null
            val startMs = int32(bytes, zero + 1)
            val endMs = int32(bytes, zero + 5)
            // Media3 drops the frame only when the start is after the end: -1 after any start that isn't -1 itself.
            if (endMs != -1 || startMs == -1) return null
            return OpenChapterEnd(data + zero + 5, startMs)
        }

        /** [count] bytes at [position]; null when the file ends first (unless not [exact]: then what there is). */
        private fun read(position: Long, count: Int, exact: Boolean = true): ByteArray? {
            bytesRead += count
            if (bytesRead > limits.maxBytesRead) throw Breach(ChapterProblem.TooLarge)
            val bytes = ByteArray(count)
            var got = 0
            while (got < count) {
                val chunk = ByteArray(count - got)
                val n = file.read(position + got, chunk, chunk.size)
                if (n <= 0) break
                chunk.copyInto(bytes, got, 0, minOf(n, chunk.size))
                got += minOf(n, chunk.size)
            }
            return when {
                got == count -> bytes
                exact -> null
                else -> bytes.copyOf(got)
            }
        }
    }

    private val Byte.u: Int get() = toInt() and 0xFF

    private fun int32(b: ByteArray, at: Int): Int = (b[at].u shl 24) or (b[at + 1].u shl 16) or (b[at + 2].u shl 8) or b[at + 3].u

    private fun synchSafe(b: ByteArray, at: Int): Int = (b[at].u shl 21) or (b[at + 1].u shl 14) or (b[at + 2].u shl 7) or b[at + 3].u

    private const val HEADER = 10
    private const val FRAME_HEADER = 10
    private const val MAX_ELEMENT_ID = 256
    private const val CHAP = 0x43484150
    private const val TAG_UNSYNCHRONISED = 0x80
    private const val TAG_EXTENDED_HEADER = 0x40
    private const val TAG_FOOTER = 0x10
    private const val V3_COMPRESSED = 0x0080
    private const val V3_GROUPED = 0x0020

    /** v2.3: compressed, encrypted, grouped. */
    private const val V3_RELAID = 0x00E0
    private const val V4_GROUPED = 0x0040
    private const val V4_DATA_LENGTH = 0x0001

    /** v2.4: grouped, compressed, encrypted, unsynchronised, data length. */
    private const val V4_RELAID = 0x004F
}
