/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.model

import kotlin.math.roundToInt

/** M2-S7: how a sound marks breaks, set per sound on its show's page. Stored by name. */
enum class SoundRuleKind {
    /** No rule (every sound starts here): where it plays, "Skip to next chime" is offered, never a skip by itself. */
    None,

    /** The same sound marks a break's start and its end. */
    StartAndEnd,

    /** This sound starts a break; another of the show's sounds ([SoundBreakRule.endTemplateId]) ends it. */
    UntilSound,

    /** This sound starts a break that ends at the next sound of the show, or after [SoundBreakRule.minutes]. */
    UntilNextOrMinutes,
    ;

    companion object {
        /** The rule stored under [name]; none for anything else (a restored backup can hold anything). */
        fun fromStored(name: String?): SoundRuleKind = entries.firstOrNull { it.name == name } ?: None
    }
}

/** One sound's rule (M2-S7): [endTemplateId] for [SoundRuleKind.UntilSound], [minutes] for [SoundRuleKind.UntilNextOrMinutes]. */
data class SoundBreakRule(
    val kind: SoundRuleKind = SoundRuleKind.None,
    val endTemplateId: Long? = null,
    val minutes: Int? = null,
) {
    companion object {
        const val MIN_MINUTES = 1
        const val MAX_MINUTES = 10
    }
}

/**
 * M2-S7: corrections. An Undo of a sound's skip, or "Not an ad" in the skip log, counts once per skip: each raises that
 * sound's match threshold by [STEP] (stored matches keep every score from [SoundTemplateRules.MATCH_THRESHOLD] up, so
 * no new search is needed), and after [SWITCH_AFTER] the sound's breaks wait for "Skip ad".
 */
object SoundCorrections {
    const val STEP = 0.05f

    /** Real chimes in a pause score about 0.92 (TemplateMatcherTest): past this the sound would never match again. */
    const val MAX_THRESHOLD = 0.9f

    const val SWITCH_AFTER = 3

    /**
     * A stored threshold as used: anything outside [SoundTemplateRules.DEFAULT_THRESHOLD] to [MAX_THRESHOLD] is held to
     * it. So sounds saved with an older, lower default (0.6) follow the current one, with no change to the database.
     */
    fun usable(stored: Float): Float =
        if (stored.isNaN()) SoundTemplateRules.DEFAULT_THRESHOLD else stored.coerceIn(SoundTemplateRules.DEFAULT_THRESHOLD, MAX_THRESHOLD)

    /** [threshold] after one more correction, in hundredths. */
    fun raised(threshold: Float): Float = ((usable(threshold) + STEP) * 100).roundToInt().div(100f).coerceAtMost(MAX_THRESHOLD)

    /** Whether a sound with this many corrections waits for "Skip ad". */
    fun switchesToButton(corrections: Int): Boolean = corrections >= SWITCH_AFTER
}

/** M2-S7: a show's rules applied to the places its sounds were found in one episode. Pure, so the UI and player agree. */
object SoundBreaks {
    /** Where a break found by a rule ends: [endMs], with its weaker score, and the playing that ended it ([endIndex]) if one did. */
    private class Paired(val endMs: Long, val confidence: Float, val endIndex: Int?)

    /**
     * The breaks [matches] mark under [templates]' rules, in time order. Matches of sounds not in [templates], damaged
     * ones and ones under their sound's threshold are left out. A playing less than [AdBreaks.MIN_BREAK_MS] after the
     * same sound's previous one (kept or not) belongs to it, before anything is paired, so a chime found twice never
     * starts a break of its own. An end is looked for only up to [AdBreaks.MAX_BREAK_MS] after the start, so a missed
     * end never makes a skip past 10 minutes: that start is unpaired, like a sound with no rule, and offers only "Skip to
     * next chime", up to the show's next sound if that starts 10 s to 10 minutes later. A sound that is only another's
     * end starts nothing, and a playing that ended a break offers nothing. A sound switched to the button
     * ([SoundTemplate.buttonOnlySince]) offers its breaks as [BreakOffer.ButtonOnly].
     *
     * PR #37 review: each sound's rule pairs its own playings on its own. Breaks of different sounds may overlap; which
     * of them count (the owner's categories) and how they join (Skip first) is [AdBreaks.spans]'s, so one sound's break
     * never hides another's start while leaving that start's end to pair with a later start.
     */
    fun breaks(matches: List<SoundMatch>, templates: List<SoundTemplate>): List<AdBreak> {
        val byId = templates.associateBy { it.id }
        val usable = matches.filter { m ->
            val t = byId[m.templateId] ?: return@filter false
            m.score.isFinite() && m.startMs >= 0 && m.endMs > m.startMs && m.score >= SoundCorrections.usable(t.threshold)
        }.sortedWith(compareBy<SoundMatch>({ it.startMs }, { it.templateId }))
        if (usable.isEmpty()) return emptyList()
        val plays = oncePerPlaying(usable)
        val bySound = HashMap<Long, MutableList<Int>>()
        for ((i, m) in plays.withIndex()) bySound.getOrPut(m.templateId) { ArrayList() } += i
        val rules = byId.mapValues { (_, t) -> resolve(t, byId) }
        val endOnly = rules.values.filter { it.kind == SoundRuleKind.UntilSound }.mapNotNull { it.endTemplateId }
            .filter { rules[it]?.kind == SoundRuleKind.None }.toSet()
        val out = ArrayList<AdBreak>()
        val endedABreak = BooleanArray(plays.size)
        val unpaired = ArrayList<Int>()
        for (template in byId.values) {
            val own = bySound[template.id] ?: continue
            val rule = rules.getValue(template.id)
            if (rule.kind == SoundRuleKind.None) {
                if (template.id !in endOnly) unpaired += own
                continue
            }
            val offer = if (template.buttonOnlySince != null) BreakOffer.ButtonOnly else BreakOffer.Skip
            // Within one rule, a start inside that rule's own break belongs to it.
            var coveredUntil = Long.MIN_VALUE
            for (i in own) {
                val start = plays[i]
                if (start.startMs < coveredUntil) continue
                val paired = when (rule.kind) {
                    SoundRuleKind.StartAndEnd -> pairWith(plays, i, own)
                    SoundRuleKind.UntilSound -> pairWith(plays, i, rule.endTemplateId?.let(bySound::get).orEmpty())
                    SoundRuleKind.UntilNextOrMinutes -> untilNext(plays, i, rule.minutes ?: SoundBreakRule.MIN_MINUTES)
                    SoundRuleKind.None -> null
                }
                if (paired == null) {
                    unpaired += i
                    continue
                }
                out += AdBreak(start.startMs, paired.endMs, template.category, BreakSource.SoundTemplate, paired.confidence, template.id, offer)
                paired.endIndex?.let { endedABreak[it] = true }
                coveredUntil = paired.endMs
            }
        }
        for (i in unpaired) {
            if (endedABreak[i]) continue
            val m = plays[i]
            val template = byId.getValue(m.templateId)
            val next = nextSound(plays, i) ?: continue
            out += AdBreak(m.startMs, next.startMs, template.category, BreakSource.SoundTemplate, score(m), template.id, BreakOffer.NextChime)
        }
        return out.sortedWith(compareBy<AdBreak>({ it.startMs }, { it.endMs }, { it.templateId }))
    }

    /**
     * [usable] (in time order) with each playing once: a match less than [AdBreaks.MIN_BREAK_MS] after its sound's
     * previous match, kept or not, is the same playing found again (the scanner only keeps matches a sound's length
     * apart), so a run of them is one.
     */
    private fun oncePerPlaying(usable: List<SoundMatch>): List<SoundMatch> {
        val previous = HashMap<Long, Long>()
        return usable.filter { m ->
            val before = previous.put(m.templateId, m.startMs)
            before == null || m.startMs - before >= AdBreaks.MIN_BREAK_MS
        }
    }

    /** [template]'s rule as it can be used: its own end is "start and end"; an end the show doesn't have is no rule. */
    private fun resolve(template: SoundTemplate, byId: Map<Long, SoundTemplate>): SoundBreakRule {
        val rule = template.rule
        return when (rule.kind) {
            SoundRuleKind.UntilSound -> when (rule.endTemplateId) {
                template.id -> SoundBreakRule(SoundRuleKind.StartAndEnd)
                null -> SoundBreakRule()
                else -> if (rule.endTemplateId in byId) rule else SoundBreakRule()
            }
            SoundRuleKind.UntilNextOrMinutes ->
                rule.copy(minutes = (rule.minutes ?: SoundBreakRule.MIN_MINUTES).coerceIn(SoundBreakRule.MIN_MINUTES, SoundBreakRule.MAX_MINUTES))
            else -> rule
        }
    }

    private fun score(m: SoundMatch) = m.score.coerceIn(0f, 1f)

    /** The first index in [indices] (playings in time order) that starts at or after [fromMs], or [indices]'s size. */
    private fun firstFrom(plays: List<SoundMatch>, indices: List<Int>, fromMs: Long): Int {
        var low = 0
        var high = indices.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (plays[indices[mid]].startMs < fromMs) low = mid + 1 else high = mid
        }
        return low
    }

    /** The first index of [plays] that starts at or after [fromMs], or [plays]'s size. */
    private fun firstFrom(plays: List<SoundMatch>, fromMs: Long): Int {
        var low = 0
        var high = plays.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (plays[mid].startMs < fromMs) low = mid + 1 else high = mid
        }
        return low
    }

    /** The first of [ends] (playings of the end sound) at least 10 s after playing [i]; null when the break would pass 10 minutes. */
    private fun pairWith(plays: List<SoundMatch>, i: Int, ends: List<Int>): Paired? {
        val start = plays[i]
        val at = firstFrom(plays, ends, start.startMs + AdBreaks.MIN_BREAK_MS)
        if (at >= ends.size) return null
        val j = ends[at]
        val end = plays[j]
        if (end.startMs - start.startMs > AdBreaks.MAX_BREAK_MS || end.endMs - start.startMs > AdBreaks.MAX_BREAK_MS) return null
        return Paired(end.endMs, minOf(score(start), score(end)), j)
    }

    /** To the end of the next sound at least 10 s on, or [minutes] after the start, whichever is first. */
    private fun untilNext(plays: List<SoundMatch>, i: Int, minutes: Int): Paired {
        val start = plays[i]
        val limit = start.startMs + minutes * 60_000L
        val j = nextAfter(plays, i)
        if (j == null || plays[j].startMs >= limit) return Paired(limit, score(start), null)
        val next = plays[j]
        return Paired(minOf(next.endMs, limit), minOf(score(start), score(next)), j)
    }

    /** The index of the show's next sound at least 10 s after playing [i], whatever it is. */
    private fun nextAfter(plays: List<SoundMatch>, i: Int): Int? =
        firstFrom(plays, plays[i].startMs + AdBreaks.MIN_BREAK_MS).takeIf { it < plays.size }

    /** [nextAfter], if it starts within 10 minutes: where "Skip to next chime" goes. */
    private fun nextSound(plays: List<SoundMatch>, i: Int): SoundMatch? =
        nextAfter(plays, i)?.let(plays::get)?.takeIf { it.startMs - plays[i].startMs <= AdBreaks.MAX_BREAK_MS }
}

/** M2-S7: feed-supplied labels shown as plain one-line text (funding titles; sound names use it too). */
object CleanText {
    private val SPACES = Regex(" {2,}")

    /** Control, format (direction, zero-width) and unassigned characters out, white space as one space, at most [maxChars]. */
    fun label(raw: String?, maxChars: Int): String? {
        if (raw == null) return null
        val spaced = StringBuilder()
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            i += Character.charCount(cp)
            val type = Character.getType(cp)
            when {
                Character.isWhitespace(cp) || Character.isSpaceChar(cp) -> spaced.append(' ')
                type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt() || type == Character.UNASSIGNED.toInt() ||
                    type == Character.PRIVATE_USE.toInt() || type == Character.SURROGATE.toInt() -> Unit
                else -> spaced.appendCodePoint(cp)
            }
        }
        val collapsed = spaced.trim().replace(SPACES, " ")
        val end = if (collapsed.codePointCount(0, collapsed.length) > maxChars) collapsed.offsetByCodePoints(0, maxChars) else collapsed.length
        return collapsed.substring(0, end).trimEnd().takeIf { it.isNotEmpty() }
    }
}
