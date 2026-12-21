/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import us.dikarya.podplayer.core.model.BreakCategory.CreatorAppeal
import us.dikarya.podplayer.core.model.BreakCategory.CrossPromo
import us.dikarya.podplayer.core.model.BreakCategory.IntroOutro
import us.dikarya.podplayer.core.model.BreakCategory.PaidAd

/** M2-S5 layer 1: which chapters are ad breaks, how long a break may be, and the spans the player skips. */
class AdBreaksTest {
    private fun ch(startS: Long, title: String?, endS: Long? = null, toc: Boolean = true) =
        Chapter(startS * 1000, endS?.let { it * 1000 }, title, toc = toc)

    private fun brk(startS: Long, endS: Long, category: BreakCategory = PaidAd) =
        AdBreak(startS * 1000, endS * 1000, category, BreakSource.Chapter)

    // --- The word list ---

    @Test
    fun titlesThatAreAnAdPhraseMarkABreak() {
        for (title in listOf("Ad", "ADS", "Advertisement", "Ad break", "Sponsor", "Sponsors", "Sponsored", "Our sponsors", "Commercial break", "Mid-roll", "Midroll", "pre-roll", "Paid promotion", "A word from our sponsors")) {
            assertEquals(title, PaidAd, AdChapterWords.categoryOf(title))
        }
    }

    @Test
    fun anAdPhraseFollowedByASeparatorMarksABreak() {
        for (title in listOf("Sponsor: Acme", "Ad - Acme Mattresses", "Ad ${DASH} Acme", "Sponsor | Acme", "Sponsor (Acme)", "Ads: Acme, Bolt", "Sponsor/Acme")) {
            assertEquals(title, PaidAd, AdChapterWords.categoryOf(title))
        }
    }

    @Test
    fun aByPhraseMarksABreakWhateverFollows() {
        for (title in listOf("Sponsored by Acme", "Brought to you by Acme and Bolt", "This episode is sponsored by Acme", "Support for this show comes from Acme")) {
            assertEquals(title, PaidAd, AdChapterWords.categoryOf(title))
        }
    }

    @Test
    fun anAdPhraseInBracketsAtTheEndMarksABreak() {
        assertEquals(PaidAd, AdChapterWords.categoryOf("Acme Mattresses (sponsor)"))
        assertEquals(PaidAd, AdChapterWords.categoryOf("Acme [Ad]"))
        assertEquals(CrossPromo, AdChapterWords.categoryOf("The Daily Thing (promo)"))
    }

    @Test
    fun leadingSymbolsAndSpacesDoNotHideAPhrase() {
        assertEquals(PaidAd, AdChapterWords.categoryOf("  " + String(Character.toChars(0x1F4B0)) + " Sponsor: Acme"))
        assertEquals(PaidAd, AdChapterWords.categoryOf("*** AD BREAK ***"))
    }

    @Test
    fun eachCategoryHasItsOwnWords() {
        assertEquals(CrossPromo, AdChapterWords.categoryOf("Promo"))
        assertEquals(CrossPromo, AdChapterWords.categoryOf("Cross-promo: Another Show"))
        assertEquals(CreatorAppeal, AdChapterWords.categoryOf("Patreon"))
        assertEquals(CreatorAppeal, AdChapterWords.categoryOf("Support the show"))
        assertEquals(IntroOutro, AdChapterWords.categoryOf("Intro"))
        assertEquals(IntroOutro, AdChapterWords.categoryOf("Outro music"))
    }

    @Test
    fun realContentThatMentionsAdsIsNotABreak() {
        for (title in listOf(
            "Adventure time", "Why ads ruin the web", "Advertising history", "Ad-free life", "Ads ruin everything",
            "Sponsorship deals in sports", "The intro to quantum physics", "Introduction", "Mad men", "Promotional strategy",
            "Interview: the ad man", "AD 1066", "Patreon's new rules explained", "", "   ",
        )) {
            assertNull(title, AdChapterWords.categoryOf(title))
        }
        assertNull(AdChapterWords.categoryOf(null))
    }

    // --- Breaks from chapters ---

    @Test
    fun anAdChapterRunsToTheNextChapter() {
        val chapters = listOf(ch(0, "Hello"), ch(300, "Sponsor: Acme"), ch(390, "Interview"))
        assertEquals(listOf(brk(300, 390)), AdBreaks.fromChapters(chapters, lengthMs = 3_600_000))
    }

    @Test
    fun aChapterEndBeforeTheNextChapterEndsTheBreakThere() {
        val chapters = listOf(ch(0, "Hello"), ch(300, "Ad", endS = 345), ch(390, "Interview"))
        assertEquals(listOf(brk(300, 345)), AdBreaks.fromChapters(chapters, 3_600_000))
        // An end past the next chapter's start: the next chapter starts real content, so the break ends there.
        val late = listOf(ch(0, "Hello"), ch(300, "Ad", endS = 500), ch(390, "Interview"))
        assertEquals(listOf(brk(300, 390)), AdBreaks.fromChapters(late, 3_600_000))
    }

    @Test
    fun aMarkLeftOutOfTheChapterListCanBeABreakAndEndsOne() {
        val chapters = listOf(ch(0, "Hello"), ch(300, "Ad", toc = false), ch(360, "back", toc = false), ch(900, "Next"))
        assertEquals(listOf(brk(300, 360)), AdBreaks.fromChapters(chapters, 3_600_000))
    }

    @Test
    fun aBreakAtTheStartAndOneThatRunsToTheEnd() {
        val chapters = listOf(ch(0, "Pre-roll"), ch(30, "Show"), ch(3_540, "Sponsors"))
        assertEquals(listOf(brk(0, 30), brk(3_540, 3_600)), AdBreaks.fromChapters(chapters, 3_600_000))
    }

    @Test
    fun aLastAdChapterWithNoEndAndNoKnownLengthIsNoBreak() {
        assertEquals(emptyList<AdBreak>(), AdBreaks.fromChapters(listOf(ch(0, "Show"), ch(3_540, "Sponsors")), lengthMs = null))
        // With its own end it is one.
        assertEquals(listOf(brk(3_540, 3_600)), AdBreaks.fromChapters(listOf(ch(0, "Show"), ch(3_540, "Sponsors", endS = 3_600)), null))
    }

    @Test
    fun aBreakIsHeldToTheEpisodesLengthAndOnePastTheEndIsIgnored() {
        val chapters = listOf(ch(0, "Show"), ch(3_550, "Ad", endS = 4_000), ch(3_700, "Ad"))
        assertEquals(listOf(brk(3_550, 3_600)), AdBreaks.fromChapters(chapters, 3_600_000))
    }

    @Test
    fun breaksShorterThanTenSecondsOrLongerThanTenMinutesAreIgnored() {
        val chapters = listOf(
            ch(0, "Show"),
            ch(100, "Ad"), ch(109, "Show"), // 9 s
            ch(200, "Ad"), ch(210, "Show"), // 10 s exactly
            ch(300, "Ad"), ch(900, "Show"), // 10 min exactly
            ch(1_000, "Ad"), ch(1_601, "Show"), // 10 min 1 s
        )
        assertEquals(listOf(brk(200, 210), brk(300, 900)), AdBreaks.fromChapters(chapters, 3_600_000))
    }

    @Test
    fun negativeAndOutOfOrderChaptersAreHandled() {
        val chapters = listOf(ch(600, "Show"), ch(-5, "Ad"), ch(300, "Sponsor"), ch(0, "Hello"))
        assertEquals(listOf(brk(300, 600)), AdBreaks.fromChapters(chapters, 3_600_000))
    }

    @Test
    fun tenThousandChaptersStayQuick() {
        val chapters = (0 until 10_000).map { ch(it * 20L, if (it % 2 == 0) "Ad" else "Show") }
        val started = System.nanoTime()
        val breaks = AdBreaks.fromChapters(chapters, 200_000_000)
        assertEquals(5_000, breaks.size)
        assertTrue("took too long", System.nanoTime() - started < 2_000_000_000)
    }

    /**
     * A restored backup can hold any number of chapters, all at one start (PR #35 review): finding each break's end
     * scanned every later chapter, 5e9 comparisons for 100,000, on the playback thread.
     */
    @Test(timeout = 10_000)
    fun oneHundredThousandChaptersAtOneStartStayQuick() {
        val chapters = List(100_000) { ch(300, "Ad") } + ch(400, "Show")
        val started = System.nanoTime()
        val breaks = AdBreaks.fromChapters(chapters, 3_600_000)
        assertEquals(100_000, breaks.size)
        assertTrue(breaks.all { it == brk(300, 400) })
        assertTrue("took too long", System.nanoTime() - started < 2_000_000_000)
    }

    @Test
    fun equalStartsEndAtTheNextDistinctStart() {
        val chapters = listOf(ch(0, "Show"), ch(300, "Ad"), ch(300, "Sponsor"), ch(300, "Show"), ch(360, "Promo"), ch(360, "Show"), ch(400, "Show"))
        assertEquals(listOf(brk(300, 360), brk(300, 360), brk(360, 400, CrossPromo)), AdBreaks.fromChapters(chapters, 3_600_000))
    }

    /** The player plans from at most [AdBreaks.MAX_PLANNED_CHAPTERS] chapters; more (hostile stored data) plan nothing. */
    @Test(timeout = 10_000)
    fun planningRefusesMoreChaptersThanTheLimit() {
        val config = AdSkipConfig(AdSkipMode.AutoSkip)
        val atLimit = listOf(ch(0, "Show"), ch(300, "Ad")) + List(AdBreaks.MAX_PLANNED_CHAPTERS - 2) { ch(400L + it, "Show") }
        assertEquals(listOf(AdSpan(300_000, 400_000, PaidAd, BreakSource.Chapter)), AdBreaks.plan(atLimit, 3_600_000, config))
        assertEquals(emptyList<AdSpan>(), AdBreaks.plan(atLimit + ch(5_000, "Show"), 3_600_000, config))
        val started = System.nanoTime()
        assertEquals(emptyList<AdSpan>(), AdBreaks.plan(List(100_000) { ch(300, "Ad") }, 3_600_000, config))
        assertTrue("took too long", System.nanoTime() - started < 1_000_000_000)
    }

    // --- Spans ---

    @Test
    fun onlySwitchedOnCategoriesBecomeSpans() {
        val breaks = listOf(brk(0, 30, IntroOutro), brk(300, 360, PaidAd), brk(900, 960, CreatorAppeal))
        assertEquals(listOf(AdSpan(300_000, 360_000, PaidAd, BreakSource.Chapter)), AdBreaks.spans(breaks, setOf(PaidAd, CrossPromo)))
        assertEquals(emptyList<AdSpan>(), AdBreaks.spans(breaks, emptySet()))
    }

    @Test
    fun adjacentAndOverlappingBreaksMergeIntoOneSpan() {
        val adjacent = listOf(brk(300, 360), brk(360, 420, CrossPromo))
        assertEquals(listOf(AdSpan(300_000, 420_000, PaidAd, BreakSource.Chapter)), AdBreaks.spans(adjacent, setOf(PaidAd, CrossPromo)))
        val overlapping = listOf(brk(300, 400), brk(350, 450))
        assertEquals(listOf(AdSpan(300_000, 450_000, PaidAd, BreakSource.Chapter)), AdBreaks.spans(overlapping, setOf(PaidAd)))
        val inside = listOf(brk(300, 500), brk(350, 400))
        assertEquals(listOf(AdSpan(300_000, 500_000, PaidAd, BreakSource.Chapter)), AdBreaks.spans(inside, setOf(PaidAd)))
        // A gap of real content between them keeps them apart.
        val apart = listOf(brk(300, 360), brk(361, 420))
        assertEquals(2, AdBreaks.spans(apart, setOf(PaidAd)).size)
    }

    @Test
    fun aMergedSpanNeverPassesTenMinutes() {
        // A hostile feed titling every chapter "Sponsor": no single jump skips more than 10 minutes.
        val breaks = (0 until 12).map { brk(it * 300L, it * 300L + 300) }
        val spans = AdBreaks.spans(breaks, setOf(PaidAd))
        assertTrue(spans.all { it.lengthMs <= AdBreaks.MAX_BREAK_MS })
        assertEquals(listOf(0L, 600_000L, 1_200_000L, 1_800_000L, 2_400_000L, 3_000_000L), spans.map { it.startMs })
        // An overlap that would pass 10 minutes starts the next span where the first ends.
        val overlapping = AdBreaks.spans(listOf(brk(0, 500), brk(400, 900)), setOf(PaidAd))
        assertEquals(listOf(AdSpan(0, 500_000, PaidAd, BreakSource.Chapter), AdSpan(500_000, 900_000, PaidAd, BreakSource.Chapter)), overlapping)
    }

    @Test
    fun theSpanAtAPositionIsHalfOpen() {
        val spans = listOf(AdSpan(300_000, 360_000, PaidAd, BreakSource.Chapter))
        assertNull(AdBreaks.spanAt(spans, 299_999))
        assertEquals(spans[0], AdBreaks.spanAt(spans, 300_000))
        assertEquals(spans[0], AdBreaks.spanAt(spans, 359_999))
        assertNull(AdBreaks.spanAt(spans, 360_000))
    }

    @Test
    fun modeOffPlansNothing() {
        val chapters = listOf(ch(0, "Sponsor"), ch(60, "Show"))
        assertEquals(emptyList<AdSpan>(), AdBreaks.plan(chapters, 3_600_000, AdSkipConfig(AdSkipMode.Off)))
        assertEquals(1, AdBreaks.plan(chapters, 3_600_000, AdSkipConfig(AdSkipMode.SkipButton)).size)
        assertEquals(1, AdBreaks.plan(chapters, 3_600_000, AdSkipConfig(AdSkipMode.AutoSkip)).size)
    }

    // --- Settings ---

    @Test
    fun adSkippingIsOffByDefaultAndAShowCanChooseItsOwnMode() {
        val defaults = AdSkipSettings()
        assertEquals(AdSkipMode.Off, defaults.defaultMode)
        assertEquals(setOf(PaidAd, CrossPromo), defaults.categories)
        assertEquals(AdSkipConfig(AdSkipMode.Off, setOf(PaidAd, CrossPromo)), defaults.configFor(showMode = null))
        assertEquals(AdSkipMode.AutoSkip, defaults.configFor(AdSkipMode.AutoSkip).mode)
        assertEquals(AdSkipMode.Off, AdSkipSettings(defaultMode = AdSkipMode.AutoSkip).configFor(AdSkipMode.Off).mode)
        assertEquals(AdSkipMode.SkipButton, AdSkipSettings(defaultMode = AdSkipMode.SkipButton).configFor(null).mode)
    }

    @Test
    fun storedModesAreReadByNameAndAnythingElseIsNone() {
        assertEquals(AdSkipMode.AutoSkip, AdSkipMode.fromStored("AutoSkip"))
        assertNull(AdSkipMode.fromStored("Always"))
        assertNull(AdSkipMode.fromStored(null))
    }

    private companion object {
        /** An en dash, spelled as a code point (source files hold no look-alike characters). */
        val DASH = Char(0x2013).toString()
    }

    // --- M2-S7: sound breaks and what each offers ---

    private fun sound(startS: Long, endS: Long, offer: BreakOffer, templateId: Long = 1, category: BreakCategory = PaidAd) =
        AdBreak(startS * 1000, endS * 1000, category, BreakSource.SoundTemplate, 0.9f, templateId, offer)

    private fun span(startS: Long, endS: Long, offer: BreakOffer = BreakOffer.Skip, source: BreakSource = BreakSource.SoundTemplate, templateId: Long? = 1) =
        AdSpan(startS * 1000, endS * 1000, PaidAd, source, templateId, offer)

    @Test
    fun spansCarryTheSoundAndWhatTheyOffer() {
        val spans = AdBreaks.spans(listOf(sound(300, 400, BreakOffer.ButtonOnly, templateId = 7)), setOf(PaidAd))
        assertEquals(listOf(span(300, 400, BreakOffer.ButtonOnly, templateId = 7)), spans)
        assertEquals(listOf(AdSpan(300_000, 360_000, PaidAd, BreakSource.Chapter)), AdBreaks.spans(listOf(brk(300, 360)), setOf(PaidAd)))
    }

    @Test
    fun aButtonOnlyBreakNeverMergesIntoASkippedOne() {
        val spans = AdBreaks.spans(listOf(sound(300, 400, BreakOffer.Skip), sound(350, 500, BreakOffer.ButtonOnly, templateId = 2)), setOf(PaidAd))
        assertEquals(listOf(span(300, 400), span(400, 500, BreakOffer.ButtonOnly, templateId = 2)), spans)
    }

    @Test
    fun aNextChimeOfferLosesWhatASkipOrButtonCovers() {
        val spans = AdBreaks.spans(
            listOf(sound(100, 450, BreakOffer.NextChime, templateId = 3), sound(300, 400, BreakOffer.Skip)),
            setOf(PaidAd),
        )
        assertEquals(listOf(span(100, 300, BreakOffer.NextChime, templateId = 3), span(300, 400), span(400, 450, BreakOffer.NextChime, templateId = 3)), spans)
        // A piece under 10 s is dropped.
        val short = AdBreaks.spans(listOf(sound(100, 405, BreakOffer.NextChime), sound(105, 400, BreakOffer.Skip)), setOf(PaidAd))
        assertEquals(listOf(span(105, 400)), short)
    }

    @Test
    fun nextChimeOffersNeverOverlapEachOther() {
        val spans = AdBreaks.spans(listOf(sound(100, 300, BreakOffer.NextChime), sound(200, 500, BreakOffer.NextChime, templateId = 2)), setOf(PaidAd))
        assertEquals(listOf(span(100, 300, BreakOffer.NextChime), span(300, 500, BreakOffer.NextChime, templateId = 2)), spans)
    }

    @Test
    fun skippedBreaksFromChaptersAndSoundsMergeAsBefore() {
        val spans = AdBreaks.spans(listOf(brk(300, 360), sound(350, 420, BreakOffer.Skip)), setOf(PaidAd))
        // The sound that made the skip longer stays named, so an Undo or "Not an ad" corrects it (PR #37 review).
        assertEquals(listOf(AdSpan(300_000, 420_000, PaidAd, BreakSource.Chapter, templateId = 1)), spans)
    }

    @Test
    fun aSpanNamesEverySoundThatStartedOrLengthenedIt() {
        val spans = AdBreaks.spans(
            listOf(sound(100, 200, BreakOffer.Skip, templateId = 1), sound(150, 260, BreakOffer.Skip, templateId = 2), sound(160, 180, BreakOffer.Skip, templateId = 3)),
            setOf(PaidAd),
        )
        // Sound 3 lay inside and changed nothing: an Undo of this skip doesn't count against it.
        assertEquals(listOf(1L, 2L), spans.single().templateIds)
        assertEquals(1L, spans.single().templateId)
        val chapter = AdBreaks.spans(listOf(brk(300, 360), sound(350, 420, BreakOffer.Skip, templateId = 7)), setOf(PaidAd)).single()
        assertEquals(BreakSource.Chapter, chapter.source)
        assertEquals(listOf(7L), chapter.templateIds)
        // A record's sounds: the first and the rest, each once.
        val record = AdSkipRecord(episodeId = 1, at = 0, startMs = 0, endMs = 1, category = PaidAd, source = BreakSource.Chapter, trigger = AdSkipTrigger.Auto, templateId = 7, templateIds = listOf(7, 8))
        assertEquals(listOf(7L, 8L), record.sounds)
    }

    @Test
    fun aPlanHoldsSoundBreaksToTheLengthAndTheSwitchedOnCategories() {
        val config = AdSkipConfig(AdSkipMode.AutoSkip, setOf(PaidAd))
        val sounds = listOf(
            sound(100, 200, BreakOffer.Skip),
            sound(300, 400, BreakOffer.Skip, category = CreatorAppeal),
            sound(1_150, 1_250, BreakOffer.Skip),
            sound(1_300, 1_400, BreakOffer.Skip),
        )
        assertEquals(listOf(span(100, 200), span(1_150, 1_200)), AdBreaks.plan(emptyList(), sounds, 1_200_000, config))
        // With no length known, nothing is clipped (the creator appeal is still switched off).
        assertEquals(listOf(span(100, 200), span(1_150, 1_250), span(1_300, 1_400)), AdBreaks.plan(emptyList(), sounds, null, config))
        // Clipped under 10 s: dropped.
        assertEquals(emptyList<AdSpan>(), AdBreaks.plan(emptyList(), listOf(sound(1_195, 1_260, BreakOffer.ButtonOnly)), 1_200_000, config))
        assertEquals(emptyList<AdSpan>(), AdBreaks.plan(emptyList(), sounds, 1_200_000, AdSkipConfig(AdSkipMode.Off)))
    }

    @Test
    fun soundBreaksArePlannedWhenStoredChaptersAreOverTheLimit() {
        val chapters = (0 until AdBreaks.MAX_PLANNED_CHAPTERS + 1).map { ch(it.toLong(), "Sponsor") }
        val config = AdSkipConfig(AdSkipMode.AutoSkip)
        assertEquals(listOf(span(1_100, 1_150)), AdBreaks.plan(chapters, listOf(sound(1_100, 1_150, BreakOffer.Skip)), 3_600_000, config))
    }
}
