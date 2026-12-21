/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.feed

import com.code_intelligence.jazzer.junit.FuzzTest
import us.dikarya.podplayer.core.feed.chapters.ChapterLimits
import us.dikarya.podplayer.core.feed.chapters.ChaptersJson
import us.dikarya.podplayer.core.feed.chapters.ChaptersResult

/**
 * M2-S1, CLAUDE.md: chapters JSON is hostile, and bad input never crashes the app. Whatever the bytes, the parser
 * returns a typed result, and accepted chapters keep every rule: within the count limit, sorted with no two at the
 * same start, starts never negative, ends only after starts, titles short and free of control and formatting
 * characters, links http or https only. Seeds: the chapters corpus and samples (see `build.gradle.kts`).
 *
 * `./gradlew :core:feed:fuzzChapters` fuzzes it; `check` replays the seeds and saved findings.
 */
class ChaptersParserFuzzTest {
    @FuzzTest(maxDuration = "60s")
    fun chapters(body: ByteArray) {
        val chapters = (ChaptersJson.parse(body, LIMITS) as? ChaptersResult.Ok)?.chapters ?: return
        check(chapters.size <= LIMITS.maxChapters) { "${chapters.size} chapters, over the limit" }
        chapters.zipWithNext().forEach { (a, b) -> check(a.startMs < b.startMs) { "not sorted: ${a.startMs} then ${b.startMs}" } }
        for (chapter in chapters) {
            check(chapter.startMs >= 0) { "a negative start" }
            chapter.endMs?.let { check(it > chapter.startMs) { "an end before its start" } }
            chapter.title?.let { title ->
                check(title.length <= LIMITS.maxTitleChars) { "a title of ${title.length} characters" }
                check(title.isNotBlank() && title == title.trim()) { "an untrimmed title" }
                // Judged by code point, so formatting outside the BMP (U+E0001) is caught too (CodeRabbit, PR #31).
                check(title.codePoints().noneMatch { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() }) {
                    "a control or formatting character in a title"
                }
            }
            chapter.url?.let { url ->
                check(url.startsWith("http://") || url.startsWith("https://")) { "a link that isn't http(s): $url" }
                // As stored, after percent-encoding (CodeRabbit, PR #31).
                check(url.length <= LIMITS.maxUrlChars) { "a link of ${url.length} characters" }
            }
        }
    }

    private companion object {
        /** Small limits, so the fuzzer reaches the limit paths too. */
        val LIMITS = ChapterLimits(maxBytes = 256 * 1024, maxChapters = 100, maxJsonTokens = 5_000)
    }
}
