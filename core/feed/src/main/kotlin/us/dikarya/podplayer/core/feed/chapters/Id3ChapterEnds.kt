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
 * Limits of one [Id3ChapterEnds.scan]: frame headers looked at (both walks and the frames inside chapters together),
 * open ends found, bytes read, and how deep `CHAP` and `CTOC` frames may sit inside each other (1: none inside
 * another). A real tag has a few frames per chapter, at most [ChapterLimits.maxChapters] chapters, and no nesting.
 */
class Id3ScanLimits(
    val maxFrames: Int = 10_000,
    val maxEnds: Int = 1_000,
    val maxBytesRead: Int = 4 * 1024 * 1024,
    val maxNesting: Int = 4,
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
 * [Id3ScanLimits.maxBytesRead] bytes, and [timeUp] is asked at every frame and once more at the end (a last read may
 * run past the deadline); a breach rejects the file. Every step moves forward by at least a frame header.
 *
 * Media3 decodes the frames inside a `CHAP` or `CTOC` by calling itself, so a deep nest of them overflows the stack
 * (CodeRabbit review, PR #31). This walks into every such frame Media3 would decode in place, as Media3 reads it (each
 * inner frame bounded by the tag, not by its parent), and rejects the file as malformed when they nest deeper than
 * [Id3ScanLimits.maxNesting], before Media3 sees it. Frames Media3 skips (compressed, encrypted) can't recurse. Left alone (their bytes on disk aren't the frame's own): a v2.3 tag that
 * is unsynchronised as a whole, and frames that are compressed, encrypted, unsynchronised, grouped or carry a data
 * length. A tag Media3 couldn't read either (truncated, a frame past its end) gives no ends. The nesting walk can't
 * follow what Media3 un-synchronises first (a v2.3 tag as a whole, a v2.4 frame) nor a second tag after the first:
 * the file reader turns a stack overflow there into a rejection too.
 */
object Id3ChapterEnds {
    fun scan(file: ReadAt, limits: Id3ScanLimits = Id3ScanLimits(), timeUp: () -> Boolean = { false }): Id3ScanResult = try {
        val ends = Scan(file, limits, timeUp).run()
        // The last read may have run past the deadline: checked before anything is accepted (CodeRabbit, PR #31).
        if (timeUp()) Id3ScanResult.Rejected(ChapterProblem.TooSlow) else Id3ScanResult.Found(ends)
    } catch (e: Breach) {
        Id3ScanResult.Rejected(e.problem)
    }

    private class Breach(val problem: ChapterProblem) : RuntimeException(null, null, false, false)

    /** A `CHAP` (else `CTOC`) frame whose own bytes run from [data] to [end], which Media3 decodes in place. */
    private class Container(val chap: Boolean, val data: Long, val end: Long)

    /** One walk over the tag's frames: the open ends, and the chapter frames to look inside. */
    private class Walk(val ends: List<OpenChapterEnd>, val containers: List<Container>)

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
            val synchSafeFirst = major == 4
            var synchSafeSizes = synchSafeFirst
            val found = walk(start, limit, major, synchSafeSizes)
                ?: if (synchSafeFirst) walk(start, limit, major, false).also { synchSafeSizes = false } else null
            found ?: return emptyList()
            // Only after the frame sizes are settled, as Media3 settles them for the frames inside too.
            for (container in found.containers) inside(container, limit, major, synchSafeSizes, depth = 1)
            return found.ends
        }

        /** The frames from [start] to [limit], or null when they don't fit (Media3's check). */
        private fun walk(start: Long, limit: Long, major: Int, synchSafeSizes: Boolean): Walk? {
            val ends = mutableListOf<OpenChapterEnd>()
            val containers = mutableListOf<Container>()
            var position = start
            while (limit - position >= FRAME_HEADER) {
                if (++frames > limits.maxFrames) throw Breach(ChapterProblem.TooMany)
                if (timeUp()) throw Breach(ChapterProblem.TooSlow)
                val header = read(position, FRAME_HEADER) ?: return null
                val id = int32(header, 0)
                var size = int32(header, 4).toLong() and 0xFFFFFFFFL
                val flags = (header[8].u shl 8) or header[9].u
                // Zero padding after the last frame.
                if (id == 0 && size == 0L && flags == 0) return Walk(ends, containers)
                if (synchSafeSizes) {
                    if (size and 0x808080L != 0L) return null
                    size = unSynchSafe(size)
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
                container(id, flags, major, data, size)?.let { containers += it }
                position = data + size
            }
            return Walk(ends, containers)
        }

        /**
         * The `CHAP` or `CTOC` frame [id] at [data] ([size] bytes, [flags]) when Media3 decodes the frames inside it in
         * place: not compressed or encrypted (Media3 skips those), not unsynchronised (Media3 rewrites those first; we
         * can't follow), past a group byte and a data length when the frame has them.
         */
        private fun container(id: Int, flags: Int, major: Int, data: Long, size: Long): Container? {
            if (id != CHAP && id != CTOC) return null
            val skip = if (major == 4) V4_COMPRESSED or V4_ENCRYPTED or V4_UNSYNCHRONISED else V3_COMPRESSED or V3_ENCRYPTED
            if (flags and skip != 0) return null
            val grouped = flags and (if (major == 4) V4_GROUPED else V3_GROUPED) != 0
            val dataLength = major == 4 && flags and V4_DATA_LENGTH != 0
            val from = data + (if (grouped) 1 else 0) + (if (dataLength) 4 else 0)
            val end = data + size
            return if (from < end) Container(id == CHAP, from, end) else null
        }

        /**
         * The frames inside [container], [depth] deep, and inside those, as Media3's decoder recurses: from the end of
         * the chapter's own fields to the container's end, each frame bounded by the tag's [limit] only; a zero header
         * or a frame past the tag ends the list. A container deeper than [Id3ScanLimits.maxNesting] rejects the file.
         */
        private fun inside(container: Container, limit: Long, major: Int, synchSafeSizes: Boolean, depth: Int) {
            var position = innerFrames(container) ?: return
            while (position < container.end) {
                if (limit - position < FRAME_HEADER) return
                if (++frames > limits.maxFrames) throw Breach(ChapterProblem.TooMany)
                if (timeUp()) throw Breach(ChapterProblem.TooSlow)
                val header = read(position, FRAME_HEADER) ?: return
                val id = int32(header, 0)
                val raw = int32(header, 4).toLong() and 0xFFFFFFFFL
                val flags = (header[8].u shl 8) or header[9].u
                if (id == 0 && raw == 0L && flags == 0) return
                // Media3 checks no bits of the sizes inside a chapter; it only converts them.
                val size = if (synchSafeSizes) unSynchSafe(raw) else raw
                val data = position + FRAME_HEADER
                if (size > limit - data) return
                container(id, flags, major, data, size)?.let { inner ->
                    if (depth + 1 > limits.maxNesting) throw Breach(ChapterProblem.Malformed)
                    inside(inner, limit, major, synchSafeSizes, depth + 1)
                }
                position = data + size
            }
        }

        /**
         * Where the frames inside [container] start, as Media3 reads its fields: an element id up to a zero byte, then
         * four times (`CHAP`), or flags, a count and that many ids each up to a zero byte (`CTOC`). Null when they
         * would start at or past its end (Media3 then decodes none).
         */
        private fun innerFrames(container: Container): Long? {
            val end = container.end
            var at = (zeroAt(container.data, end) ?: return null) + 1
            if (container.chap) {
                at += 16
            } else {
                if (end - at < 2) return null
                val count = (read(at + 1, 1) ?: return null)[0].u
                at += 2
                repeat(count) { at = (zeroAt(at, end) ?: return null) + 1 }
            }
            return at.takeIf { it < end }
        }

        /** The first zero byte from [from] before [end], read a little at a time (every read counts), or null. */
        private fun zeroAt(from: Long, end: Long): Long? {
            var at = from
            while (at < end) {
                val chunk = read(at, minOf(end - at, ZERO_CHUNK.toLong()).toInt(), exact = false) ?: return null
                if (chunk.isEmpty()) return null
                val zero = chunk.indexOf(0.toByte())
                if (zero >= 0) return at + zero
                at += chunk.size
            }
            return null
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

    /** A v2.4 frame size as Media3 converts it: each byte's low seven bits (Media3 masks with 0xFF, as here). */
    private fun unSynchSafe(size: Long): Long =
        (size and 0xFF) or ((size shr 8 and 0xFF) shl 7) or ((size shr 16 and 0xFF) shl 14) or ((size shr 24 and 0xFF) shl 21)

    private fun synchSafe(b: ByteArray, at: Int): Int = (b[at].u shl 21) or (b[at + 1].u shl 14) or (b[at + 2].u shl 7) or b[at + 3].u

    private const val HEADER = 10
    private const val FRAME_HEADER = 10
    private const val MAX_ELEMENT_ID = 256
    private const val CHAP = 0x43484150
    private const val CTOC = 0x43544F43

    /** Bytes read at a time while looking for the zero byte that ends an id (under the fuzz target's largest read). */
    private const val ZERO_CHUNK = 64
    private const val TAG_UNSYNCHRONISED = 0x80
    private const val TAG_EXTENDED_HEADER = 0x40
    private const val TAG_FOOTER = 0x10
    private const val V3_COMPRESSED = 0x0080
    private const val V3_GROUPED = 0x0020
    private const val V3_ENCRYPTED = 0x0040
    private const val V4_COMPRESSED = 0x0008
    private const val V4_ENCRYPTED = 0x0004
    private const val V4_UNSYNCHRONISED = 0x0002

    /** v2.3: compressed, encrypted, grouped. */
    private const val V3_RELAID = 0x00E0
    private const val V4_GROUPED = 0x0040
    private const val V4_DATA_LENGTH = 0x0001

    /** v2.4: grouped, compressed, encrypted, unsynchronised, data length. */
    private const val V4_RELAID = 0x004F
}
