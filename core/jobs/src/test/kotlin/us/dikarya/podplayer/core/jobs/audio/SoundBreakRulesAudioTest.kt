/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import us.dikarya.podplayer.core.jobs.audio.SoundFixtures as F
import us.dikarya.podplayer.core.model.AdBreak
import us.dikarya.podplayer.core.model.AdBreaks
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.BreakOffer
import us.dikarya.podplayer.core.model.SoundBreakRule
import us.dikarya.podplayer.core.model.SoundBreaks
import us.dikarya.podplayer.core.model.SoundMatch
import us.dikarya.podplayer.core.model.SoundRuleKind
import us.dikarya.podplayer.core.model.SoundTemplate
import us.dikarya.podplayer.core.model.SoundTemplateRules

/**
 * M2-S7: every break rule over synthetic episodes, end to end: speech-like audio with the taught chimes played where an
 * ad would start and end, matched as the scanner matches downloads (M2-S6), then turned into breaks by the show's rules.
 */
class SoundBreakRulesAudioTest {
    private val threshold = SoundTemplateRules.MATCH_THRESHOLD

    /** The owner's trims, each cut from its own first episode: 0.1 s before the chime to 0.1 s after its 1.5 s. */
    private val chimeA: TemplatePatch = TemplatePatch.of(A, F.slice(F.mixIn(F.talkWithPauses(30.0, 1, 10.0), F.chime(), 10.0), 9.9, 11.6))!!
    private val chimeB: TemplatePatch = TemplatePatch.of(B, F.slice(F.mixIn(F.talkWithPauses(30.0, 2, 10.0), F.otherChime(), 10.0), 9.9, 11.6))!!

    private fun template(id: Long, rule: SoundBreakRule = SoundBreakRule()) =
        SoundTemplate(id, 1, BreakCategory.PaidAd, null, 1_700, 0, null, null, rule = rule)

    /** An episode of [seconds] with chime A at [a] and chime B at [b] (seconds), each in a pause in the talk. */
    private fun episode(seconds: Double, a: List<Double>, b: List<Double> = emptyList(), seed: Int = 7): FloatArray {
        var pcm = F.talkWithPauses(seconds, seed, *(a + b).toDoubleArray())
        for (at in a) pcm = F.mixIn(pcm, F.chime(), at)
        for (at in b) pcm = F.mixIn(pcm, F.otherChime(), at)
        return pcm
    }

    /** What the scanner stores: each match from its frame's time for the sound's length. */
    private fun matches(pcm: FloatArray): List<SoundMatch> {
        val (found) = F.match(pcm, threshold, chimeA, chimeB)
        return found.map {
            val start = it.frame * LogMelSpectrogram.HOP_MS
            val length = if (it.templateId == A) chimeA.lengthMs else chimeB.lengthMs
            SoundMatch(1, it.templateId, start, start + length, it.score)
        }
    }

    private fun breaks(pcm: FloatArray, vararg templates: SoundTemplate) = SoundBreaks.breaks(matches(pcm), templates.toList())

    /** [b] starts about [startS] (where the trim starts, 0.1 s before the chime) and ends about [endS], within 60 ms. */
    private fun assertNear(b: AdBreak, startS: Double, endS: Double, offer: BreakOffer = BreakOffer.Skip) {
        assertEquals("$b", startS * 1000, b.startMs.toDouble(), 60.0)
        assertEquals("$b", endS * 1000, b.endMs.toDouble(), 60.0)
        assertEquals(offer, b.offer)
        assertTrue("$b", b.confidence >= threshold)
    }

    @Test
    fun oneSoundMarksTheStartAndTheEnd() {
        val pcm = episode(150.0, a = listOf(20.0, 80.0, 120.0))
        val found = breaks(pcm, template(A, SoundBreakRule(SoundRuleKind.StartAndEnd)), template(B))
        // 0:20 to 1:20 (to the end of the end chime); the chime at 2:00 has no partner and nothing after it.
        assertEquals("$found", 1, found.size)
        assertNear(found.single(), 19.9, 81.6)
    }

    @Test
    fun soundAStartsAndSoundBEnds() {
        val pcm = episode(150.0, a = listOf(20.0), b = listOf(95.0))
        val found = breaks(pcm, template(A, SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = B)), template(B))
        assertEquals("$found", 1, found.size)
        assertNear(found.single(), 19.9, 96.6)
    }

    @Test
    fun aSoundStartsABreakThatEndsAtTheNextSoundOrAfterItsMinutes() {
        val pcm = episode(200.0, a = listOf(20.0, 120.0), b = listOf(50.0))
        val found = breaks(pcm, template(A, SoundBreakRule(SoundRuleKind.UntilNextOrMinutes, minutes = 1)), template(B))
        assertEquals("$found", 2, found.size)
        // Ends with chime B at 0:50; the second start has no sound after it, so it ends a minute on.
        assertNear(found[0], 19.9, 51.6)
        assertNear(found[1], 119.9, 179.9)
    }

    @Test
    fun anUnpairedSoundOffersSkipToTheNextChime() {
        val pcm = episode(120.0, a = listOf(20.0, 70.0))
        val found = breaks(pcm, template(A), template(B))
        assertEquals("$found", 1, found.size)
        assertNear(found.single(), 19.9, 69.9, BreakOffer.NextChime)
    }

    @Test
    fun aMissedEndSoundNeverMakesASkip() {
        // Chime A starts a break at 0:20; its end chime was missed (talk over it, say) and the next A is 11 minutes on.
        val pcm = episode(720.0, a = listOf(20.0, 680.0), seed = 9)
        val found = breaks(pcm, template(A, SoundBreakRule(SoundRuleKind.StartAndEnd)), template(B))
        assertEquals("$found", emptyList<AdBreak>(), found.filter { it.offer == BreakOffer.Skip })
        assertTrue(found.all { it.lengthMs <= AdBreaks.MAX_BREAK_MS })
    }

    private companion object {
        const val A = 1L
        const val B = 2L
    }
}
