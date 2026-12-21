/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.feed.chapters

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import us.dikarya.podplayer.core.feed.xml.Ticker
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.ChapterProblem
import us.dikarya.podplayer.core.net.UrlCheck
import us.dikarya.podplayer.core.net.UrlPolicy

/**
 * Limits for chapters from any source (M2-S1, CLAUDE.md: every parser has byte, item-count and time limits). SPEC §3
 * caps a chapters file at 5 MB; real chapter lists have tens of entries, so 1,000 is generous.
 */
class ChapterLimits(
    val maxBytes: Int = 5 * MIB,
    val maxChapters: Int = 1_000,
    val maxDuration: Duration = 2.seconds,
    val maxTitleChars: Int = 200,
    val maxUrlChars: Int = 2_048,
    /** JSON nesting; a chapter object with a location is four deep. */
    val maxDepth: Int = 32,
    /**
     * JSON values and members (counted as structural characters before anything is built). A chapter has about a
     * dozen; a file of nothing but `0,0,0` or `{},{}` would otherwise build millions of objects before the entry limit
     * could look at it.
     */
    val maxJsonTokens: Int = 100_000,
) {
    private companion object {
        const val MIB = 1024 * 1024
    }
}

/** A chapter as a source states it, before [ChapterRules.normalize] checks it. Times in milliseconds. */
data class RawChapter(
    val startMs: Long?,
    val endMs: Long? = null,
    val title: String? = null,
    val url: String? = null,
    val toc: Boolean = true,
) {
    override fun toString() = "RawChapter(startMs=$startMs, endMs=$endMs, title=$title, toc=$toc)"
}

sealed interface ChaptersResult {
    /** Sorted by start, no two with the same start; may be empty (the source has none). */
    data class Ok(val chapters: List<Chapter>) : ChaptersResult

    data class Rejected(val problem: ChapterProblem) : ChaptersResult
}

/** The wall-clock budget of one parse. */
internal class TimeBudget(private val ticker: Ticker, limit: Duration) {
    private val start = ticker.nanos()
    private val budget = limit.inWholeNanoseconds

    fun exceeded(): Boolean = ticker.nanos() - start > budget
}

/**
 * One set of rules for chapters from the feed and from downloaded files: the source is hostile either way.
 * - more entries than [ChapterLimits.maxChapters]: the whole set is rejected (CLAUDE.md: reject, keep the last good);
 * - a start that is missing, negative or absurd (over [MAX_START_MS]) drops that entry; chapters past the episode's
 *   end are dropped when shown ([us.dikarya.podplayer.core.model.ChapterList]), since the length isn't known here;
 * - sorted by start; of two with the same start, the first the source listed is kept;
 * - an end is kept only after its start;
 * - titles lose control and invisible formatting characters (bidi overrides included), runs of white space become
 *   one space, and they are capped at [ChapterLimits.maxTitleChars]; an empty title is none;
 * - links are kept only when http or https, through the URL policy, without user names or passwords.
 */
object ChapterRules {
    /** About 115 days: no episode is longer, and it keeps every product in milliseconds far from overflow. */
    const val MAX_START_MS = 10_000_000_000L

    fun normalize(raw: List<RawChapter>, limits: ChapterLimits = ChapterLimits(), ticker: Ticker = Ticker.SYSTEM): ChaptersResult =
        normalize(raw, limits, TimeBudget(ticker, limits.maxDuration))

    internal fun normalize(raw: List<RawChapter>, limits: ChapterLimits, budget: TimeBudget): ChaptersResult {
        if (raw.size > limits.maxChapters) return ChaptersResult.Rejected(ChapterProblem.TooMany)
        val kept = ArrayList<Chapter>(raw.size)
        for ((index, entry) in raw.withIndex()) {
            if (index % CHECK_EVERY == 0 && budget.exceeded()) return ChaptersResult.Rejected(ChapterProblem.TooSlow)
            val start = entry.startMs?.takeIf { it in 0..MAX_START_MS } ?: continue
            kept += Chapter(
                startMs = start,
                endMs = entry.endMs?.takeIf { it in (start + 1)..MAX_START_MS },
                title = cleanTitle(entry.title, limits.maxTitleChars),
                url = cleanUrl(entry.url, limits.maxUrlChars),
                toc = entry.toc,
            )
        }
        if (budget.exceeded()) return ChaptersResult.Rejected(ChapterProblem.TooSlow)
        // sortedBy is stable: of equal starts, the source's first comes first and is the one kept.
        val sorted = kept.sortedBy { it.startMs }
        val chapters = sorted.filterIndexed { i, chapter -> i == 0 || chapter.startMs != sorted[i - 1].startMs }
        return ChaptersResult.Ok(chapters)
    }

    /** A title cleaned and capped as described on [ChapterRules], or null when nothing is left. */
    fun cleanTitle(raw: String?, maxChars: Int): String? {
        if (raw == null) return null
        val out = StringBuilder(minOf(raw.length, maxChars + 1))
        var pendingSpace = false
        var i = 0
        while (i < raw.length && out.length <= maxChars) {
            val c = raw[i]
            when {
                c.isHighSurrogate() && i + 1 < raw.length && raw[i + 1].isLowSurrogate() -> {
                    // Judged as the whole code point: outside the BMP too, formatting (U+E0001 and the like) is
                    // invisible and must not use up the cap (CodeRabbit review, PR #31).
                    if (Character.getType(Character.toCodePoint(c, raw[i + 1])) != Character.FORMAT.toInt()) {
                        if (pendingSpace && out.isNotEmpty()) out.append(' ')
                        pendingSpace = false
                        out.append(c).append(raw[i + 1])
                    }
                    i++
                }
                // A lone surrogate can't be shown and breaks some text APIs.
                c.isSurrogate() -> Unit
                c.isWhitespace() || Character.isISOControl(c) || Character.isSpaceChar(c) -> pendingSpace = true
                // Bidi overrides and isolates, zero-width characters, the BOM: invisible, and able to disguise text.
                Character.getType(c) == Character.FORMAT.toInt() -> Unit
                else -> {
                    if (pendingSpace && out.isNotEmpty()) out.append(' ')
                    pendingSpace = false
                    out.append(c)
                }
            }
            i++
        }
        var text = out.toString()
        if (text.length > maxChars) {
            text = text.substring(0, maxChars)
            if (text.last().isHighSurrogate()) text = text.dropLast(1)
        }
        return text.trim().takeIf { it.isNotEmpty() }
    }

    /**
     * An http or https link the owner could open, or null. [maxChars] holds for the link as stored, after
     * percent-encoding (which can make it nine times longer); a longer one is dropped, never cut (CodeRabbit review,
     * PR #31). The raw text is checked first too, so a huge one isn't parsed.
     */
    fun cleanUrl(raw: String?, maxChars: Int): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= maxChars } ?: return null
        val url = (UrlPolicy.checkFeedUrl(trimmed) as? UrlCheck.Allowed)?.url ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        return url.toString().takeIf { it.length <= maxChars }
    }

    private const val CHECK_EVERY = 64
}
