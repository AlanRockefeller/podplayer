/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.model

import java.util.Locale

/** M2-S5: what kind of break it is. Each is a separate switch (ROADMAP M2). Stored by name. */
enum class BreakCategory {
    /** Paid advertising: sponsors, ad breaks, pre-, mid- and post-rolls. */
    PaidAd,

    /** A promo for another show. */
    CrossPromo,

    /** The creator asking for support: Patreon, memberships, donations. */
    CreatorAppeal,

    /** Intro and outro music or credits (off by default: "Intro" chapters often hold real content). */
    IntroOutro,
}

/** Where a break came from. Stored by name. */
enum class BreakSource {
    /** A publisher chapter whose title marks it (layer 1, M2-S5). */
    Chapter,

    /** A sound the owner taught (layer 2, M2-S6). */
    SoundTemplate,
}

/**
 * M2-S7: what the player does with a break. Stored nowhere; derived from the break's source and its sound's state.
 */
enum class BreakOffer {
    /** Skipped by itself in Auto-skip mode; "Skip ad" in Skip button mode. */
    Skip,

    /** "Skip ad" in either mode, never skipped by itself: a sound the owner kept undoing (M2-S7). */
    ButtonOnly,

    /**
     * "Skip to next chime" in either mode, never skipped by itself: a sound with no rule or no end found, from where it
     * played to where the show's next sound starts (M2-S7).
     */
    NextChime,
}

/**
 * One break in one episode, from [startMs] to [endMs]. [confidence] is 1 for a publisher's own label; a sound break
 * gives its weaker match score. [templateId] is the sound that started it (M2-S7), for corrections.
 */
data class AdBreak(
    val startMs: Long,
    val endMs: Long,
    val category: BreakCategory,
    val source: BreakSource,
    val confidence: Float = 1f,
    val templateId: Long? = null,
    val offer: BreakOffer = BreakOffer.Skip,
) {
    val lengthMs: Long get() = endMs - startMs
}

/** How a show's breaks are handled (ROADMAP M2: per show; the global default is Off). Stored by name. */
enum class AdSkipMode {
    /** Nothing happens: no skip, no button, no bands. */
    Off,

    /** A "Skip ad" button while a break plays; nothing is skipped unless it is tapped. */
    SkipButton,

    /** Breaks are skipped when playback reaches them, with Undo. */
    AutoSkip,
    ;

    companion object {
        /** The mode stored under [name], or null for none or anything else (a restored backup can hold anything). */
        fun fromStored(name: String?): AdSkipMode? = entries.firstOrNull { it.name == name }
    }
}

/** The owner's global ad-skip settings: the mode of shows that have none of their own, and the category switches. */
data class AdSkipSettings(
    val defaultMode: AdSkipMode = AdSkipMode.Off,
    val categories: Set<BreakCategory> = DEFAULT_CATEGORIES,
) {
    /** One show's settings: its own mode ([showMode], null for the default) with the global categories. */
    fun configFor(showMode: AdSkipMode?): AdSkipConfig = AdSkipConfig(showMode ?: defaultMode, categories)

    companion object {
        /** Paid ads and cross-promos; creator appeals and intros/outros only when the owner turns them on. */
        val DEFAULT_CATEGORIES: Set<BreakCategory> = setOf(BreakCategory.PaidAd, BreakCategory.CrossPromo)
    }
}

/** What applies to one episode: its show's mode, resolved, and the switched-on categories. */
data class AdSkipConfig(
    val mode: AdSkipMode = AdSkipMode.Off,
    val categories: Set<BreakCategory> = AdSkipSettings.DEFAULT_CATEGORIES,
)

/**
 * Breaks skipped as one, from [startMs] (inclusive) to [endMs] (exclusive): adjacent or overlapping breaks of the same
 * [offer], never more than [AdBreaks.MAX_BREAK_MS] together. [category] and [source] are the first break's.
 * [templateIds] are the sounds whose breaks started or lengthened it (PR #37 review: a chapter break that a sound made
 * longer still names that sound, so an Undo corrects it); [templateId] is the first of them.
 */
data class AdSpan(
    val startMs: Long,
    val endMs: Long,
    val category: BreakCategory,
    val source: BreakSource,
    val templateId: Long? = null,
    val offer: BreakOffer = BreakOffer.Skip,
    val templateIds: List<Long> = listOfNotNull(templateId),
) {
    val lengthMs: Long get() = endMs - startMs

    operator fun contains(positionMs: Long): Boolean = positionMs >= startMs && positionMs < endMs
}

/** Whether a skip happened by itself (Auto-skip) or because the owner tapped "Skip ad". Stored by name. */
enum class AdSkipTrigger { Auto, Button }

/** One skip, as Settings › Logs lists it (and M2-S7's corrections will read it). */
data class AdSkipRecord(
    val id: Long = 0,
    val episodeId: Long,
    val at: Long,
    val startMs: Long,
    val endMs: Long,
    val category: BreakCategory,
    val source: BreakSource,
    val trigger: AdSkipTrigger,
    /** When the owner undid it, or null. */
    val undoneAt: Long? = null,
    /** M2-S7: the sound that started the break (sound breaks only), or the first of [templateIds]. */
    val templateId: Long? = null,
    /** M2-S7: when it counted as a correction of its sound (an Undo or "Not an ad"), or null. */
    val correctedAt: Long? = null,
    /** PR #37 review: every sound whose break this skip covered ([AdSpan.templateIds]); a correction counts once for each. */
    val templateIds: List<Long> = emptyList(),
) {
    /** The sounds a correction of this skip counts against: [templateId] and [templateIds], each once. */
    val sounds: List<Long> get() = (listOfNotNull(templateId) + templateIds).distinct()
}

/**
 * Layer 1's word list (M2-S5): a chapter title marks a break only when the whole title is an ad phrase, starts with one
 * followed by a separator (`:`, `|`, `(`, `[`, `/`, `,`, or a dash with a space after it), starts with a "by" phrase
 * ("Sponsored by …"), or ends with one in brackets ("Acme (sponsor)"). Words are whole (case folded with
 * [Locale.ROOT]), so "Adventure", "Ad-free" and "Why ads ruin the web" are real content. Kept small on purpose; the
 * owner can edit it later (M2.md).
 */
object AdChapterWords {
    private val WHOLE: Map<BreakCategory, List<String>> = mapOf(
        BreakCategory.PaidAd to listOf(
            "ad", "ads", "advert", "adverts", "advertisement", "advertisements", "ad break", "ad breaks", "ad read",
            "commercial", "commercials", "commercial break", "sponsor", "sponsors", "sponsored", "sponsorship",
            "sponsor break", "sponsor message", "sponsor read", "our sponsor", "our sponsors", "a word from our sponsor",
            "a word from our sponsors", "message from our sponsor", "message from our sponsors", "paid promotion",
            "midroll", "mid roll", "preroll", "pre roll", "postroll", "post roll",
        ),
        BreakCategory.CrossPromo to listOf("promo", "promos", "cross promo", "show promo", "podcast promo", "promo swap"),
        BreakCategory.CreatorAppeal to listOf(
            "patreon", "support the show", "support the podcast", "support us", "become a patron", "become a member",
            "donate", "donations",
        ),
        BreakCategory.IntroOutro to listOf(
            "intro", "outro", "intro music", "outro music", "theme music", "opening theme", "closing theme", "credits",
            "end credits",
        ),
    )

    /** Phrases that mark a break whatever follows them. */
    private val BY_PHRASES: Map<BreakCategory, List<String>> = mapOf(
        BreakCategory.PaidAd to listOf(
            "sponsored by", "brought to you by", "this episode is sponsored by", "this episode is brought to you by",
            "support for this show comes from", "support for this podcast comes from", "thanks to our sponsor",
            "thanks to our sponsors",
        ),
    )

    private val whole: List<Pair<List<String>, BreakCategory>> =
        WHOLE.flatMap { (category, phrases) -> phrases.map { it.split(' ') to category } }.sortedByDescending { it.first.size }
    private val byPhrases: List<Pair<List<String>, BreakCategory>> =
        BY_PHRASES.flatMap { (category, phrases) -> phrases.map { it.split(' ') to category } }

    private const val SEPARATORS = ":|([/,"
    private val DASHES = setOf('-', Char(0x2013), Char(0x2014))

    /** The category [title] marks, or null when it is real content (or blank). */
    fun categoryOf(title: String?): BreakCategory? {
        val text = title?.lowercase(Locale.ROOT) ?: return null
        val tokens = tokens(text)
        if (tokens.isEmpty()) return null
        val words = tokens.map { it.word }
        whole.firstOrNull { it.first == words }?.let { return it.second }
        byPhrases.firstOrNull { startsWith(words, it.first) }?.let { return it.second }
        for ((phrase, category) in whole) {
            if (phrase.size < words.size && startsWith(words, phrase) && separatorAfter(text, tokens[phrase.size - 1].end)) return category
        }
        bracketedSuffix(text)?.let { inner ->
            val innerWords = tokens(inner).map { it.word }
            whole.firstOrNull { it.first == innerWords }?.let { return it.second }
        }
        return null
    }

    private class Token(val word: String, val end: Int)

    /** Runs of letters and digits, with where each ends in [text]. */
    private fun tokens(text: String): List<Token> {
        val out = ArrayList<Token>()
        var i = 0
        while (i < text.length) {
            if (!text[i].isLetterOrDigit()) {
                i++
                continue
            }
            val start = i
            while (i < text.length && text[i].isLetterOrDigit()) i++
            out += Token(text.substring(start, i), i)
        }
        return out
    }

    private fun startsWith(words: List<String>, phrase: List<String>) =
        phrase.size <= words.size && phrase.indices.all { words[it] == phrase[it] }

    /** The first character after [from] that isn't a space is a separator (a dash only with a space after it). */
    private fun separatorAfter(text: String, from: Int): Boolean {
        var i = from
        while (i < text.length && text[i].isWhitespace()) i++
        if (i >= text.length) return false
        val c = text[i]
        if (c in SEPARATORS) return true
        return c in DASHES && i + 1 < text.length && text[i + 1].isWhitespace()
    }

    /** What the last pair of round or square brackets at the end of [text] hold, or null. */
    private fun bracketedSuffix(text: String): String? {
        val trimmed = text.trimEnd()
        val close = trimmed.lastOrNull() ?: return null
        val open = when (close) {
            ')' -> '('
            ']' -> '['
            else -> return null
        }
        val at = trimmed.lastIndexOf(open)
        if (at <= 0) return null
        return trimmed.substring(at + 1, trimmed.length - 1)
    }
}

/** Layer 1 (M2-S5): the breaks an episode's chapters mark, and the spans the player skips. */
object AdBreaks {
    /** Shorter breaks are ignored (M2.md): a short mark is more likely a mistake than an ad. */
    const val MIN_BREAK_MS = 10_000L

    /** Longer breaks are ignored, and no span grows past this (M2.md: a skip never removes more than 10 minutes). */
    const val MAX_BREAK_MS = 600_000L

    /**
     * The most chapters [plan] reads: the chapter parsers' and the chapter store's own limit (1,000). Stored data can
     * hold more (a restored backup); then nothing is planned rather than a part, whose breaks could run on into real
     * content where a dropped chapter began (CLAUDE.md: on a limit, reject).
     */
    const val MAX_PLANNED_CHAPTERS = 1_000

    private const val NO_START = -1L

    /**
     * Every chapter (listed or not) whose title marks it ([AdChapterWords]) is a break from its start to its own end,
     * the next chapter's start or the episode's end, whichever comes first. With none of these known there is no break.
     * Negative starts and starts at or past the end are dropped; each break must be [MIN_BREAK_MS] to [MAX_BREAK_MS].
     */
    fun fromChapters(chapters: List<Chapter>, lengthMs: Long?): List<AdBreak> {
        val length = lengthMs?.takeIf { it > 0 }
        val sorted = chapters.filter { it.startMs >= 0 }.sortedBy { it.startMs }
        // Each chapter's next distinct start, in one pass from the end (NO_START for none): chapters that share a
        // start share it, so a restored list of thousands at one start costs no more than any other (PR #35 review).
        val nextStarts = LongArray(sorted.size)
        var following = NO_START
        var index = sorted.size - 1
        while (index >= 0) {
            val start = sorted[index].startMs
            var first = index
            while (first > 0 && sorted[first - 1].startMs == start) first--
            for (k in first..index) nextStarts[k] = following
            following = start
            index = first - 1
        }
        val out = ArrayList<AdBreak>()
        for ((i, chapter) in sorted.withIndex()) {
            val category = AdChapterWords.categoryOf(chapter.title) ?: continue
            val start = chapter.startMs
            if (length != null && start >= length) continue
            val nextStart = nextStarts[i].takeIf { it != NO_START }
            val ends = listOfNotNull(chapter.endMs?.takeIf { it > start }, nextStart, length)
            val end = ends.minOrNull() ?: continue
            if (end - start !in MIN_BREAK_MS..MAX_BREAK_MS) continue
            out += AdBreak(start, end, category, BreakSource.Chapter)
        }
        return out
    }

    /**
     * The breaks of switched-on [categories], merged where they touch or overlap while the span stays within
     * [MAX_BREAK_MS]; a break that would pass it starts the next span where this one ends (dropped if less than
     * [MIN_BREAK_MS] is left). M2-S7: breaks merge only with breaks of the same [BreakOffer]. Skipped breaks come
     * first; a button-only span loses what they cover, and a next-chime span what any other span covers, so nothing
     * the owner didn't choose is ever skipped by itself. Pieces under [MIN_BREAK_MS] are dropped.
     */
    fun spans(breaks: List<AdBreak>, categories: Set<BreakCategory>): List<AdSpan> {
        val on = breaks.filter { it.category in categories }
        val skipped = merged(on.filter { it.offer == BreakOffer.Skip })
        val buttons = merged(on.filter { it.offer == BreakOffer.ButtonOnly }).flatMap { minus(it, skipped) }
        val taken = (skipped + buttons).sortedBy { it.startMs }
        val chimes = ArrayList<AdSpan>()
        for (b in on.filter { it.offer == BreakOffer.NextChime }.sortedBy { it.startMs }) {
            chimes += minus(b.toSpan(), taken + chimes)
        }
        return (taken + chimes).sortedBy { it.startMs }
    }

    private fun AdBreak.toSpan() = AdSpan(startMs, endMs, category, source, templateId, offer)

    /** [span] made longer by [b] (its end, up to [endMs]): b's sound, if any, is named in it too. */
    private fun lengthened(span: AdSpan, b: AdBreak, endMs: Long): AdSpan {
        val ids = (span.templateIds + listOfNotNull(b.templateId)).distinct()
        return span.copy(endMs = endMs, templateId = span.templateId ?: ids.firstOrNull(), templateIds = ids)
    }

    /** What is left of [span] outside [covering], in pieces of at least [MIN_BREAK_MS]. */
    private fun minus(span: AdSpan, covering: List<AdSpan>): List<AdSpan> {
        var pieces = listOf(span)
        for (c in covering) {
            if (c.endMs <= span.startMs || c.startMs >= span.endMs) continue
            pieces = pieces.flatMap { p ->
                if (c.endMs <= p.startMs || c.startMs >= p.endMs) {
                    listOf(p)
                } else {
                    listOfNotNull(
                        p.copy(endMs = c.startMs).takeIf { c.startMs > p.startMs },
                        p.copy(startMs = c.endMs).takeIf { c.endMs < p.endMs },
                    )
                }
            }
        }
        return pieces.filter { it.lengthMs >= MIN_BREAK_MS }
    }

    /** M2-S5's merge, for breaks of one offer. */
    private fun merged(breaks: List<AdBreak>): List<AdSpan> {
        val out = ArrayList<AdSpan>()
        for (b in breaks.sortedBy { it.startMs }) {
            val last = out.lastOrNull()
            if (last == null || b.startMs > last.endMs) {
                out += b.toSpan()
                continue
            }
            if (b.endMs <= last.endMs) continue
            if (b.endMs - last.startMs <= MAX_BREAK_MS) {
                out[out.size - 1] = lengthened(last, b, b.endMs)
            } else if (b.endMs - last.endMs >= MIN_BREAK_MS) {
                out += AdSpan(last.endMs, b.endMs, b.category, b.source, b.templateId, b.offer)
            }
        }
        return out
    }

    /** The spans the player uses for [chapters] under [config]: none when the mode is Off or past [MAX_PLANNED_CHAPTERS]. */
    fun plan(chapters: List<Chapter>, lengthMs: Long?, config: AdSkipConfig): List<AdSpan> = plan(chapters, emptyList(), lengthMs, config)

    /**
     * M2-S7: the spans for [chapters] and the episode's [soundBreaks] ([SoundBreaks.breaks]) under [config]. Sound
     * breaks are held to the episode's length (dropped when less than [MIN_BREAK_MS] is left); chapters past
     * [MAX_PLANNED_CHAPTERS] plan nothing of their own, but the sound breaks still count. Nothing when the mode is Off.
     */
    fun plan(chapters: List<Chapter>, soundBreaks: List<AdBreak>, lengthMs: Long?, config: AdSkipConfig): List<AdSpan> {
        if (config.mode == AdSkipMode.Off) return emptyList()
        val fromChapters = if (chapters.isEmpty() || chapters.size > MAX_PLANNED_CHAPTERS) emptyList() else fromChapters(chapters, lengthMs)
        val length = lengthMs?.takeIf { it > 0 }
        val sounds = soundBreaks.mapNotNull { b ->
            val end = if (length != null) minOf(b.endMs, length) else b.endMs
            val fits = b.startMs >= 0 && (length == null || b.startMs < length) && end - b.startMs in MIN_BREAK_MS..MAX_BREAK_MS
            if (fits) b.copy(endMs = end) else null
        }
        if (fromChapters.isEmpty() && sounds.isEmpty()) return emptyList()
        return spans(fromChapters + sounds, config.categories)
    }

    /** The span [positionMs] is in, if any. */
    fun spanAt(spans: List<AdSpan>, positionMs: Long): AdSpan? = spans.firstOrNull { positionMs in it }
}
