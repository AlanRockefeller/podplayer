/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.feed.chapters

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import us.dikarya.podplayer.core.feed.xml.Ticker
import us.dikarya.podplayer.core.model.ChapterProblem

/**
 * Podcasting 2.0 chapters JSON (`podcast:chapters`, `application/json+chapters`): an object whose `chapters` array holds
 * objects with `startTime` (seconds), and optionally `endTime`, `title`, `url`, `img` and `toc`. The body is hostile:
 * - over [ChapterLimits.maxBytes]: rejected unread;
 * - a pass over the bytes before anything is built: nesting deeper than [ChapterLimits.maxDepth] is malformed, and
 *   more than [ChapterLimits.maxJsonTokens] values is too many (kotlinx-serialization builds the whole tree first);
 * - anything that isn't an object with a `chapters` array is malformed; entries that aren't objects are skipped;
 * - then [ChapterRules]. Images (`img`) are not kept: chapter images aren't decoded in M2.
 * Never throws for bad input.
 */
object ChaptersJson {
    fun parse(body: ByteArray, limits: ChapterLimits = ChapterLimits(), ticker: Ticker = Ticker.SYSTEM): ChaptersResult {
        val budget = TimeBudget(ticker, limits.maxDuration)
        if (body.size > limits.maxBytes) return ChaptersResult.Rejected(ChapterProblem.TooLarge)
        scan(body, limits)?.let { return ChaptersResult.Rejected(it) }
        val root = try {
            Json.parseToJsonElement(body.toString(Charsets.UTF_8).removePrefix(BOM))
        } catch (_: SerializationException) {
            return ChaptersResult.Rejected(ChapterProblem.Malformed)
        } catch (_: IllegalArgumentException) {
            return ChaptersResult.Rejected(ChapterProblem.Malformed)
        } catch (_: StackOverflowError) {
            // The depth scan should make this unreachable; a parser change must not crash the app.
            return ChaptersResult.Rejected(ChapterProblem.Malformed)
        }
        if (budget.exceeded()) return ChaptersResult.Rejected(ChapterProblem.TooSlow)
        val entries = ((root as? JsonObject)?.get("chapters") as? JsonArray) ?: return ChaptersResult.Rejected(ChapterProblem.Malformed)
        if (entries.size > limits.maxChapters) return ChaptersResult.Rejected(ChapterProblem.TooMany)
        val raw = entries.mapNotNull { entry ->
            val chapter = entry as? JsonObject ?: return@mapNotNull null
            RawChapter(
                startMs = millis(chapter["startTime"]),
                endMs = millis(chapter["endTime"]),
                title = text(chapter["title"]),
                url = text(chapter["url"]),
                toc = (chapter["toc"] as? JsonPrimitive)?.booleanOrNull ?: true,
            )
        }
        return ChapterRules.normalize(raw, limits, budget)
    }

    /** Seconds as the file states them (a number, or a number in a string), in milliseconds; null when unusable. */
    private fun millis(value: JsonElement?): Long? {
        val seconds = (value as? JsonPrimitive)?.doubleOrNull ?: return null
        if (!seconds.isFinite() || seconds < 0 || seconds * 1000 > ChapterRules.MAX_START_MS) return null
        return (seconds * 1000).toLong()
    }

    private fun text(value: JsonElement?): String? = (value as? JsonPrimitive)?.contentOrNull

    /** Depth and value count from the raw bytes, outside strings; null when within the limits. */
    internal fun scan(body: ByteArray, limits: ChapterLimits): ChapterProblem? {
        var depth = 0
        var tokens = 0
        var inString = false
        var escaped = false
        for (b in body) {
            val c = b.toInt().toChar()
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{', '[' -> {
                    depth++
                    tokens++
                    if (depth > limits.maxDepth) return ChapterProblem.Malformed
                }
                '}', ']' -> depth--
                ',', ':' -> tokens++
            }
            if (tokens > limits.maxJsonTokens) return ChapterProblem.TooMany
        }
        return null
    }

    private val BOM = Char(0xFEFF).toString()
}
