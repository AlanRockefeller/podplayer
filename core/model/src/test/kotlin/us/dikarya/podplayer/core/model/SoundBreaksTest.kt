/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.model

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import us.dikarya.podplayer.core.model.BreakCategory.CrossPromo
import us.dikarya.podplayer.core.model.BreakCategory.PaidAd
import us.dikarya.podplayer.core.model.BreakOffer.ButtonOnly
import us.dikarya.podplayer.core.model.BreakOffer.NextChime
import us.dikarya.podplayer.core.model.BreakOffer.Skip

/**
 * M2-S7: how a show's rules turn the places its sounds were found into breaks. Episodes are synthetic lists of matches
 * (a 1.5 s chime at the given seconds); SoundBreakRulesAudioTest in :core:jobs runs the same rules over real audio.
 */
class SoundBreaksTest {
    private fun tpl(
        id: Long,
        rule: SoundBreakRule = SoundBreakRule(),
        category: BreakCategory = PaidAd,
        threshold: Float? = null,
        buttonOnlySince: Long? = null,
    ) = SoundTemplate(
        id = id,
        feedId = 1,
        category = category,
        name = null,
        lengthMs = CHIME_MS,
        createdAt = 0,
        sourceEpisodeId = null,
        sourceStartMs = null,
        rule = rule,
        buttonOnlySince = buttonOnlySince,
    ).let { if (threshold == null) it else it.copy(threshold = threshold) }

    private fun m(templateId: Long, atS: Double, score: Float = 0.9f): SoundMatch {
        val start = (atS * 1000).toLong()
        return SoundMatch(1, templateId, start, start + CHIME_MS, score)
    }

    private fun ms(s: Double) = (s * 1000).toLong()

    private fun brk(
        startS: Double,
        endS: Double,
        templateId: Long = 1,
        offer: BreakOffer = Skip,
        category: BreakCategory = PaidAd,
        confidence: Float = 0.9f,
    ) = AdBreak(ms(startS), ms(endS), category, BreakSource.SoundTemplate, confidence, templateId, offer)

    private val both = SoundBreakRule(SoundRuleKind.StartAndEnd)

    private fun until(end: Long) = SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = end)

    private fun forMinutes(n: Int) = SoundBreakRule(SoundRuleKind.UntilNextOrMinutes, minutes = n)

    // --- One sound marks start and end ---

    @Test
    fun aSoundThatMarksStartAndEndPairsItsPlayingsInOrder() {
        val breaks = SoundBreaks.breaks(listOf(m(1, 60.0), m(1, 150.0), m(1, 600.0), m(1, 700.0)), listOf(tpl(1, both)))
        assertEquals(listOf(brk(60.0, 151.5), brk(600.0, 701.5)), breaks)
    }

    @Test
    fun aSecondPlayingWithinTenSecondsOfTheStartBelongsToTheStart() {
        val breaks = SoundBreaks.breaks(listOf(m(1, 60.0), m(1, 63.0), m(1, 150.0)), listOf(tpl(1, both)))
        assertEquals(listOf(brk(60.0, 151.5)), breaks)
    }

    @Test
    fun aLeftOverPlayingAtTheEndIsUnpaired() {
        // The third chime has no partner and no sound after it: nothing, not even a button.
        val breaks = SoundBreaks.breaks(listOf(m(1, 60.0), m(1, 150.0), m(1, 900.0)), listOf(tpl(1, both)))
        assertEquals(listOf(brk(60.0, 151.5)), breaks)
    }

    // --- Sound A starts, sound B ends ---

    @Test
    fun soundAStartsAndSoundBEnds() {
        val matches = listOf(m(1, 60.0), m(2, 150.0), m(1, 400.0), m(2, 460.0), m(2, 900.0))
        val breaks = SoundBreaks.breaks(matches, listOf(tpl(1, until(2)), tpl(2)))
        // The stray B at 15:00 is only an end sound: it starts nothing and offers nothing.
        assertEquals(listOf(brk(60.0, 151.5), brk(400.0, 461.5)), breaks)
    }

    @Test
    fun anotherStartBeforeTheEndIsInsideTheBreak() {
        val breaks = SoundBreaks.breaks(listOf(m(1, 60.0), m(1, 90.0), m(2, 150.0)), listOf(tpl(1, until(2)), tpl(2)))
        assertEquals(listOf(brk(60.0, 151.5)), breaks)
    }

    @Test
    fun anEndSoundThatIsItselfIsTheSameAsStartAndEnd() {
        val breaks = SoundBreaks.breaks(listOf(m(1, 60.0), m(1, 150.0)), listOf(tpl(1, until(1))))
        assertEquals(listOf(brk(60.0, 151.5)), breaks)
    }

    @Test
    fun anEndSoundTheShowDoesntHaveLeavesTheStartUnpaired() {
        val breaks = SoundBreaks.breaks(listOf(m(1, 60.0), m(3, 200.0)), listOf(tpl(1, until(9)), tpl(3)))
        assertEquals(listOf(brk(60.0, 200.0, offer = NextChime)), breaks)
    }

    // --- A sound starts a break that ends at the next sound or after N minutes ---

    @Test
    fun aStartEndsAtTheNextSoundOrAfterItsMinutes() {
        val matches = listOf(m(1, 60.0), m(3, 120.0), m(1, 300.0), m(1, 600.0), m(3, 800.0))
        val breaks = SoundBreaks.breaks(matches, listOf(tpl(1, forMinutes(2)), tpl(3)))
        assertEquals(
            listOf(
                // Ends with the next sound, which then starts nothing of its own.
                brk(60.0, 121.5),
                // No sound within 2 minutes: 2 minutes.
                brk(300.0, 420.0),
                brk(600.0, 720.0),
            ),
            breaks,
        )
    }

    @Test
    fun theNextSoundCanBeTheSameSound() {
        val breaks = SoundBreaks.breaks(listOf(m(1, 60.0), m(1, 100.0)), listOf(tpl(1, forMinutes(5))))
        assertEquals(listOf(brk(60.0, 101.5)), breaks)
    }

    @Test
    fun storedMinutesOutsideOneToTenAreHeldToThem() {
        val long = SoundBreaks.breaks(listOf(m(1, 60.0)), listOf(tpl(1, forMinutes(30))))
        assertEquals(listOf(brk(60.0, 660.0)), long)
        val none = SoundBreaks.breaks(listOf(m(1, 60.0)), listOf(tpl(1, SoundBreakRule(SoundRuleKind.UntilNextOrMinutes, minutes = null))))
        assertEquals(listOf(brk(60.0, 120.0)), none)
        val negative = SoundBreaks.breaks(listOf(m(1, 60.0)), listOf(tpl(1, forMinutes(-4))))
        assertEquals(listOf(brk(60.0, 120.0)), negative)
    }

    // --- A missed end sound ---

    @Test
    fun aMissedEndSoundNeverSkipsPastTenMinutes() {
        // Start and end: the next playing is 12 minutes on.
        assertEquals(emptyList<AdBreak>(), SoundBreaks.breaks(listOf(m(1, 60.0), m(1, 780.0)), listOf(tpl(1, both))))
        // A starts, B ends: B comes 11 minutes on.
        assertEquals(emptyList<AdBreak>(), SoundBreaks.breaks(listOf(m(1, 60.0), m(2, 720.0)), listOf(tpl(1, until(2)), tpl(2))))
        // Another sound within 10 minutes: only "Skip to next chime", never a skip by itself.
        val offered = SoundBreaks.breaks(listOf(m(1, 60.0), m(3, 500.0), m(2, 1200.0)), listOf(tpl(1, until(2)), tpl(2), tpl(3)))
        assertEquals(listOf(brk(60.0, 500.0, offer = NextChime)), offered)
        assertTrue(offered.none { it.offer == Skip })
    }

    @Test
    fun theTenMinuteLimitIsInclusive() {
        val breaks = SoundBreaks.breaks(listOf(m(1, 0.0), m(1, 598.5)), listOf(tpl(1, both)))
        assertEquals(listOf(brk(0.0, 600.0)), breaks)
        // 100 ms more and the pair is too long: unpaired, so only "Skip to next chime" (which starts are 598.6 s apart).
        assertEquals(listOf(brk(0.0, 598.6, offer = NextChime)), SoundBreaks.breaks(listOf(m(1, 0.0), m(1, 598.6)), listOf(tpl(1, both))))
    }

    // --- Unpaired sounds ---

    @Test
    fun aSoundWithNoRuleOffersSkipToTheNextChime() {
        val breaks = SoundBreaks.breaks(listOf(m(1, 60.0), m(1, 200.0), m(1, 1000.0)), listOf(tpl(1)))
        // 3:20 to 16:40 is more than 10 minutes: no button there.
        assertEquals(listOf(brk(60.0, 200.0, offer = NextChime)), breaks)
    }

    @Test
    fun theNextChimeIsAtLeastTenSecondsOn() {
        val breaks = SoundBreaks.breaks(listOf(m(1, 60.0), m(1, 64.0), m(2, 200.0)), listOf(tpl(1), tpl(2)))
        assertEquals(listOf(brk(60.0, 200.0, offer = NextChime)), breaks)
    }

    @Test
    fun aNextChimeOfferNeverHidesARealBreakAfterIt() {
        val matches = listOf(m(3, 30.0), m(1, 60.0), m(1, 150.0))
        val breaks = SoundBreaks.breaks(matches, listOf(tpl(1, both), tpl(3)))
        assertEquals(listOf(brk(30.0, 60.0, templateId = 3, offer = NextChime), brk(60.0, 151.5)), breaks)
    }

    // --- Review of PR #37: each sound and rule on its own, duplicates, filtering before overlaps ---

    @Test
    fun eachSoundPairsItsOwnPlayingsWhenTheirBreaksOverlap() {
        // Codex: A's break (60 to 151.5 s) once swallowed B's start at 100 s but not B's end at 200 s, so B's 200 s end
        // paired with its 600 s start and 200 to 601.5 s of show was skipped.
        val matches = listOf(m(1, 60.0), m(2, 100.0), m(1, 150.0), m(2, 200.0), m(2, 600.0), m(2, 700.0))
        val breaks = SoundBreaks.breaks(matches, listOf(tpl(1, both), tpl(2, both)))
        assertEquals(listOf(brk(60.0, 151.5), brk(100.0, 201.5, templateId = 2), brk(600.0, 701.5, templateId = 2)), breaks)
        val spans = AdBreaks.spans(breaks, setOf(PaidAd))
        assertEquals(listOf(ms(60.0) to ms(201.5), ms(600.0) to ms(701.5)), spans.map { it.startMs to it.endMs })
        assertTrue("the show between the breaks plays", spans.none { ms(300.0) in it })
    }

    @Test
    fun aDuplicateOfTheEndChimeStartsNothing() {
        // CodeRabbit: the end chime found again 3 s later started another break up to the next chime.
        assertEquals(listOf(brk(60.0, 151.5)), SoundBreaks.breaks(listOf(m(1, 60.0), m(1, 150.0), m(1, 153.0), m(1, 240.0)), listOf(tpl(1, both))))
        // The same with "ends at the next sound": its own next playing ends the break, and a duplicate of it starts nothing.
        assertEquals(listOf(brk(60.0, 101.5)), SoundBreaks.breaks(listOf(m(1, 60.0), m(1, 100.0), m(1, 103.0)), listOf(tpl(1, forMinutes(5)))))
        // A run of playings, each within 10 s of the one before, is one playing.
        assertEquals(listOf(brk(60.0, 151.5)), SoundBreaks.breaks(listOf(m(1, 60.0), m(1, 150.0), m(1, 158.0), m(1, 166.0), m(1, 240.0)), listOf(tpl(1, both))))
    }

    @Test
    fun aRuleNestedInsideAnotherSoundsBreakIsKeptUntilCategoriesAndOffersAreApplied() {
        // CodeRabbit: a creator appeal's pair (switched off) hid a paid ad's pair inside it, so neither was skipped.
        val matches = listOf(m(1, 60.0), m(2, 90.0), m(2, 120.0), m(1, 180.0))
        val appeal = SoundBreaks.breaks(matches, listOf(tpl(1, both, category = BreakCategory.CreatorAppeal), tpl(2, both)))
        assertEquals(listOf(ms(90.0) to ms(121.5)), AdBreaks.spans(appeal, setOf(PaidAd)).map { it.startMs to it.endMs })
        // A button-only pair around a skipped one: the skipped one is skipped, the rest waits for the button.
        val button = SoundBreaks.breaks(matches, listOf(tpl(1, both, buttonOnlySince = 5), tpl(2, both)))
        assertEquals(
            listOf(Triple(ms(60.0), ms(90.0), ButtonOnly), Triple(ms(90.0), ms(121.5), Skip), Triple(ms(121.5), ms(181.5), ButtonOnly)),
            AdBreaks.spans(button, setOf(PaidAd)).map { Triple(it.startMs, it.endMs, it.offer) },
        )
    }

    // --- Thresholds, switched sounds, categories ---

    @Test
    fun aRaisedThresholdLeavesOutWeakerMatches() {
        val matches = listOf(m(1, 60.0, score = 0.82f), m(1, 150.0), m(1, 300.0))
        assertEquals(listOf(brk(60.0, 151.5, confidence = 0.82f)), SoundBreaks.breaks(matches, listOf(tpl(1, both))))
        assertEquals(listOf(brk(150.0, 301.5)), SoundBreaks.breaks(matches, listOf(tpl(1, both, threshold = 0.85f))))
    }

    @Test
    fun aSoundSwitchedToTheButtonOffersItsBreaksWithoutSkippingThem() {
        val breaks = SoundBreaks.breaks(
            listOf(m(1, 60.0), m(1, 150.0), m(2, 300.0), m(2, 400.0)),
            listOf(tpl(1, both, buttonOnlySince = 5), tpl(2, buttonOnlySince = 5)),
        )
        assertEquals(listOf(brk(60.0, 151.5, offer = ButtonOnly), brk(300.0, 400.0, templateId = 2, offer = NextChime)), breaks)
    }

    @Test
    fun theBreakHasTheStartSoundsCategoryAndTheWeakerScore() {
        val breaks = SoundBreaks.breaks(
            listOf(m(1, 60.0, score = 0.95f), m(2, 150.0, score = 0.8f)),
            listOf(tpl(1, until(2), category = CrossPromo), tpl(2, category = PaidAd)),
        )
        assertEquals(listOf(brk(60.0, 151.5, category = CrossPromo, confidence = 0.8f)), breaks)
    }

    @Test
    fun matchesOfOtherSoundsAndDamagedMatchesAreIgnored() {
        val matches = listOf(
            m(9, 30.0),
            SoundMatch(1, 1, 40_000, 41_500, Float.NaN),
            SoundMatch(1, 1, -5_000, -3_500, 0.9f),
            SoundMatch(1, 1, 50_000, 50_000, 0.9f),
            m(1, 150.0, score = 1.5f),
            m(1, 60.0),
        )
        assertEquals(listOf(brk(60.0, 151.5)), SoundBreaks.breaks(matches, listOf(tpl(1, both))))
    }

    @Test
    fun noTemplatesOrNoMatchesMakeNoBreaks() {
        assertEquals(emptyList<AdBreak>(), SoundBreaks.breaks(emptyList(), listOf(tpl(1, both))))
        assertEquals(emptyList<AdBreak>(), SoundBreaks.breaks(listOf(m(1, 60.0), m(1, 150.0)), emptyList()))
    }

    @Test
    fun everyBreakIsTenSecondsToTenMinutesWhateverTheMatchesAndRules() {
        val random = Random(7)
        val rules = listOf(SoundBreakRule(), both, until(2), until(3), forMinutes(10), forMinutes(1))
        repeat(300) {
            val templates = (1L..3L).map { tpl(it, rules[random.nextInt(rules.size)], buttonOnlySince = if (random.nextBoolean()) 1 else null) }
            val matches = (0 until random.nextInt(0, 60)).map {
                m(random.nextLong(1, 4), random.nextDouble(0.0, 7_200.0), score = random.nextDouble(0.5, 1.0).toFloat())
            }
            val breaks = SoundBreaks.breaks(matches, templates)
            for (b in breaks) {
                assertTrue("$b", b.lengthMs in AdBreaks.MIN_BREAK_MS..AdBreaks.MAX_BREAK_MS)
                assertEquals(BreakSource.SoundTemplate, b.source)
            }
            assertEquals("in time order", breaks.sortedBy { it.startMs }, breaks)
        }
    }

    @Test
    fun theMostMatchesAShowCanHaveStayQuick() {
        val count = SoundTemplateRules.MAX_TEMPLATES_PER_SHOW
        val templates = (1L..count).map { tpl(it, if (it % 2 == 0L) both else until(it + 1)) }
        val matches = (1L..count).flatMap { id -> (0 until SoundTemplateRules.MAX_MATCHES_PER_SCAN).map { m(id, it * 30.0 + id) } }
        val started = System.nanoTime()
        repeat(10) { SoundBreaks.breaks(matches.shuffled(Random(it)), templates) }
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("10 plans of 2,000 matches took $ms ms", ms < 2_000)
    }

    // --- The score a match needs ---

    /**
     * Trial on real shows, 2026-12-24: matches of 0.6 to 0.8 were nearly all something else (1,386 of 1,392). They are
     * stored for the Developer screen, but mark no break.
     */
    @Test
    fun aNewSoundNeedsAMatchOfEightyPercent() {
        val sound = tpl(1, both)
        assertEquals(emptyList<AdBreak>(), SoundBreaks.breaks(listOf(m(1, 60.0, 0.79f), m(1, 120.0, 0.79f)), listOf(sound)))
        assertEquals(1, SoundBreaks.breaks(listOf(m(1, 60.0, 0.8f), m(1, 120.0, 0.8f)), listOf(sound)).size)
    }

    @Test
    fun aSoundSavedWithTheOldThresholdFollowsTheNewOne() {
        val old = tpl(1, both, threshold = 0.6f)
        assertEquals(emptyList<AdBreak>(), SoundBreaks.breaks(listOf(m(1, 60.0, 0.79f), m(1, 120.0, 0.79f)), listOf(old)))
        // One corrected once before (0.65): its next correction counts from the new first threshold.
        assertEquals(0.85f, SoundCorrections.raised(0.65f), 1e-6f)
    }

    // --- Corrections ---

    @Test
    fun eachCorrectionRaisesTheThresholdUpToItsLimit() {
        var threshold = tpl(1).threshold
        val seen = mutableListOf<Float>()
        repeat(10) {
            threshold = SoundCorrections.raised(threshold)
            seen += threshold
        }
        assertEquals(0.85f, seen[0], 1e-6f)
        assertEquals(0.9f, seen[1], 1e-6f)
        assertEquals(SoundCorrections.MAX_THRESHOLD, seen.last(), 1e-6f)
        assertTrue(seen.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test
    fun aSoundIsSwitchedToTheButtonAfterThreeCorrections() {
        assertEquals(false, SoundCorrections.switchesToButton(2))
        assertEquals(true, SoundCorrections.switchesToButton(3))
        assertEquals(true, SoundCorrections.switchesToButton(4))
    }

    @Test
    fun aDamagedStoredThresholdIsHeldToTheRange() {
        assertEquals(0.8f, SoundCorrections.usable(Float.NaN), 0f)
        assertEquals(0.8f, SoundCorrections.usable(-1f), 0f)
        assertEquals(SoundCorrections.MAX_THRESHOLD, SoundCorrections.usable(5f), 0f)
        assertEquals(0.85f, SoundCorrections.usable(0.85f), 0f)
        assertEquals(SoundCorrections.MAX_THRESHOLD, SoundCorrections.raised(Float.POSITIVE_INFINITY), 0f)
    }

    @Test
    fun rulesAreReadByNameAndAnythingElseIsNoRule() {
        assertEquals(SoundRuleKind.StartAndEnd, SoundRuleKind.fromStored("StartAndEnd"))
        assertEquals(SoundRuleKind.None, SoundRuleKind.fromStored("Gremlins"))
        assertEquals(SoundRuleKind.None, SoundRuleKind.fromStored(null))
    }

    private companion object {
        const val CHIME_MS = 1_500L
    }
}
