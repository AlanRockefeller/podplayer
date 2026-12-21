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

    /** A stored threshold as used: anything outside [SoundTemplateRules.MATCH_THRESHOLD] to [MAX_THRESHOLD] is held to it. */
    fun usable(stored: Float): Float = if (stored.isNaN()) SoundTemplateRules.MATCH_THRESHOLD else stored.coerceIn(SoundTemplateRules.MATCH_THRESHOLD, MAX_THRESHOLD)

    /** [threshold] after one more correction, in hundredths. */
    fun raised(threshold: Float): Float = ((usable(threshold) + STEP) * 100).roundToInt().div(100f).coerceAtMost(MAX_THRESHOLD)

    /** Whether a sound with this many corrections waits for "Skip ad". */
    fun switchesToButton(corrections: Int): Boolean = corrections >= SWITCH_AFTER
}

/** M2-S7: a show's rules applied to the places its sounds were found in one episode. Pure, so the UI and player agree. */
object SoundBreaks {
    private class Pair(val endMs: Long, val confidence: Float)

    /**
     * The breaks [matches] mark under [templates]' rules, in time order. Matches of sounds not in [templates], damaged
     * ones and ones under their sound's threshold are left out. A playing less than [AdBreaks.MIN_BREAK_MS] after the
     * same sound's last one belongs to it. An end is looked for only up to [AdBreaks.MAX_BREAK_MS] after the start,
     * so a missed end never makes a skip past 10 minutes: that start is unpaired, like a sound with no rule, and offers
     * only "Skip to next chime", up to the show's next sound if that starts 10 s to 10 minutes later. A sound that is
     * only another's end starts nothing. A sound switched to the button ([SoundTemplate.buttonOnlySince]) offers its
     * breaks as [BreakOffer.ButtonOnly].
     */
    fun breaks(matches: List<SoundMatch>, templates: List<SoundTemplate>): List<AdBreak> {
        val byId = templates.associateBy { it.id }
        val usable = matches.filter { m ->
            val t = byId[m.templateId] ?: return@filter false
            m.score.isFinite() && m.startMs >= 0 && m.endMs > m.startMs && m.score >= SoundCorrections.usable(t.threshold)
        }.sortedWith(compareBy<SoundMatch>({ it.startMs }, { it.templateId }))
        if (usable.isEmpty()) return emptyList()
        val rules = templates.associate { it.id to resolve(it, byId) }
        val endOnly = rules.values.filter { it.kind == SoundRuleKind.UntilSound }.mapNotNull { it.endTemplateId }
            .filter { rules[it]?.kind == SoundRuleKind.None }.toSet()
        val out = ArrayList<AdBreak>()
        var coveredUntil = Long.MIN_VALUE
        val lastStart = HashMap<Long, Long>()
        for ((i, m) in usable.withIndex()) {
            if (m.startMs < coveredUntil) continue
            val previous = lastStart[m.templateId]
            if (previous != null && m.startMs - previous < AdBreaks.MIN_BREAK_MS) continue
            lastStart[m.templateId] = m.startMs
            val template = byId.getValue(m.templateId)
            val rule = rules.getValue(m.templateId)
            if (rule.kind == SoundRuleKind.None && m.templateId in endOnly) continue
            val paired = when (rule.kind) {
                SoundRuleKind.StartAndEnd -> pairWith(usable, i) { it.templateId == m.templateId }
                SoundRuleKind.UntilSound -> pairWith(usable, i) { it.templateId == rule.endTemplateId }
                SoundRuleKind.UntilNextOrMinutes -> untilNext(usable, i, rule.minutes ?: SoundBreakRule.MIN_MINUTES)
                SoundRuleKind.None -> null
            }
            if (paired != null) {
                val offer = if (template.buttonOnlySince != null) BreakOffer.ButtonOnly else BreakOffer.Skip
                out += AdBreak(m.startMs, paired.endMs, template.category, BreakSource.SoundTemplate, paired.confidence, template.id, offer)
                coveredUntil = paired.endMs
            } else {
                val next = nextSound(usable, i) ?: continue
                out += AdBreak(m.startMs, next.startMs, template.category, BreakSource.SoundTemplate, score(m), template.id, BreakOffer.NextChime)
            }
        }
        return out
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

    /** The first match after [i] that [isEnd] accepts, at least 10 s on; null when it would make the break over 10 minutes. */
    private inline fun pairWith(usable: List<SoundMatch>, i: Int, isEnd: (SoundMatch) -> Boolean): Pair? {
        val start = usable[i]
        for (j in i + 1 until usable.size) {
            val m = usable[j]
            if (m.startMs - start.startMs > AdBreaks.MAX_BREAK_MS) return null
            if (m.startMs - start.startMs < AdBreaks.MIN_BREAK_MS || !isEnd(m)) continue
            if (m.endMs - start.startMs > AdBreaks.MAX_BREAK_MS) return null
            return Pair(m.endMs, minOf(score(start), score(m)))
        }
        return null
    }

    /** To the end of the next sound at least 10 s on, or [minutes] after the start, whichever is first. */
    private fun untilNext(usable: List<SoundMatch>, i: Int, minutes: Int): Pair {
        val start = usable[i]
        val limit = start.startMs + minutes * 60_000L
        val next = nextAfter(usable, i)
        if (next == null || next.startMs >= limit) return Pair(limit, score(start))
        return Pair(minOf(next.endMs, limit), minOf(score(start), score(next)))
    }

    /** The show's next sound at least 10 s after match [i], whatever it is. */
    private fun nextAfter(usable: List<SoundMatch>, i: Int): SoundMatch? {
        val start = usable[i].startMs
        for (j in i + 1 until usable.size) if (usable[j].startMs - start >= AdBreaks.MIN_BREAK_MS) return usable[j]
        return null
    }

    /** [nextAfter], if it starts within 10 minutes: where "Skip to next chime" goes. */
    private fun nextSound(usable: List<SoundMatch>, i: Int): SoundMatch? =
        nextAfter(usable, i)?.takeIf { it.startMs - usable[i].startMs <= AdBreaks.MAX_BREAK_MS }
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
