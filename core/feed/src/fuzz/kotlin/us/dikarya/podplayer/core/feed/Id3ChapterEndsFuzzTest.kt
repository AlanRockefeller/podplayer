/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.feed

import com.code_intelligence.jazzer.junit.FuzzTest
import us.dikarya.podplayer.core.feed.chapters.Id3ChapterEnds
import us.dikarya.podplayer.core.feed.chapters.Id3ScanLimits
import us.dikarya.podplayer.core.feed.chapters.Id3ScanResult
import us.dikarya.podplayer.core.feed.chapters.ReadAt

/**
 * M2-S1 review fixes (CodeRabbit, PR #31): the ID3 pre-scan that finds `CHAP` ends of 0xFFFFFFFF reads the start of
 * a downloaded file, which is hostile. Whatever the bytes, it returns a typed result within its limits, and every end
 * it reports is four 0xFF bytes inside the file, in order, with a start that isn't -1: the reader overlays exactly
 * those bytes, so nothing else of the file can change. Seeds: `corpus/id3` in :core:testing (see `build.gradle.kts`).
 *
 * `./gradlew :core:feed:fuzzId3Chapters` fuzzes it; `check` replays the seeds and saved findings.
 */
class Id3ChapterEndsFuzzTest {
    @FuzzTest(maxDuration = "60s")
    fun id3(file: ByteArray) {
        var reads = 0L
        val readAt = ReadAt { position, into, count ->
            check(count in 0..into.size) { "a read of $count into ${into.size}" }
            reads += count
            if (position < 0 || position >= file.size) {
                0
            } else {
                val n = minOf(count.toLong(), file.size - position).toInt()
                file.copyInto(into, 0, position.toInt(), position.toInt() + n)
                n
            }
        }
        val ends = (Id3ChapterEnds.scan(readAt, LIMITS) as? Id3ScanResult.Found)?.ends
        check(reads <= LIMITS.maxBytesRead + MAX_ONE_READ) { "read $reads bytes" }
        if (ends == null) return
        check(ends.size <= LIMITS.maxEnds) { "${ends.size} ends, over the limit" }
        ends.zipWithNext().forEach { (a, b) -> check(a.position + 4 <= b.position) { "overlapping ends" } }
        for (end in ends) {
            check(end.position >= 0 && end.position + 4 <= file.size) { "an end outside the file: ${end.position}" }
            val at = end.position.toInt()
            check((0 until 4).all { file[at + it] == 0xFF.toByte() }) { "not an open end at $at" }
            check(end.startMs != -1) { "a start of -1" }
        }
    }

    private companion object {
        /** Small limits, so the fuzzer reaches the limit paths too. */
        val LIMITS = Id3ScanLimits(maxFrames = 200, maxEnds = 20, maxBytesRead = 16 * 1024)

        /** The largest single read the scan asks for (a frame's first bytes). */
        const val MAX_ONE_READ = 265
    }
}
