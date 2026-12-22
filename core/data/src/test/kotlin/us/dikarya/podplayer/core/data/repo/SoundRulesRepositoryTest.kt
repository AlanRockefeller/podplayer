/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.data.repo

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.data.FEED_URL
import us.dikarya.podplayer.core.data.TestClock
import us.dikarya.podplayer.core.data.db.PodDatabase
import us.dikarya.podplayer.core.data.episode
import us.dikarya.podplayer.core.data.openDatabase
import us.dikarya.podplayer.core.data.parsedFeed
import us.dikarya.podplayer.core.model.AdBreak
import us.dikarya.podplayer.core.model.AdBreaks
import us.dikarya.podplayer.core.model.AdSkipRecord
import us.dikarya.podplayer.core.model.AdSkipTrigger
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.BreakOffer
import us.dikarya.podplayer.core.model.BreakSource
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.model.MediaFile
import us.dikarya.podplayer.core.model.NewSoundTemplate
import us.dikarya.podplayer.core.model.SoundBreakRule
import us.dikarya.podplayer.core.model.SoundCorrections
import us.dikarya.podplayer.core.model.SoundMatch
import us.dikarya.podplayer.core.model.SoundRuleKind
import us.dikarya.podplayer.core.model.SoundTemplateRules

/** M2-S7: each sound's break rule, the breaks a download's matches make, and corrections (stored, so backed up). */
@RunWith(AndroidJUnit4::class)
class SoundRulesRepositoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val clock = TestClock()
    private lateinit var db: PodDatabase
    private lateinit var repos: Repositories
    private var feedId = 0L
    private var otherFeed = 0L
    private var one = 0L

    private fun open() {
        db = openDatabase(File(tmp.root, "test.db"))
        repos = Repositories(db, clock) { "device-1" }
    }

    @Before
    fun setUp() = runBlocking {
        open()
        feedId = (repos.feeds.subscribe(FEED_URL, false) as SubscribeResult.Subscribed).feedId
        otherFeed = (repos.feeds.subscribe("https://other.example.com/rss", false) as SubscribeResult.Subscribed).feedId
        repos.feeds.applyRefresh(feedId, parsedFeed(listOf(episode(1))))
        one = repos.episodes.forFeed(feedId).first().single().id
    }

    @After
    fun tearDown() = db.close()

    private val sounds get() = repos.soundTemplates

    private fun pcm() = FloatArray(24_000) { (it % 100) / 100f - 0.5f }

    private suspend fun added(name: String, show: Long = feedId): Long =
        (sounds.add(NewSoundTemplate(show, BreakCategory.PaidAd, name, pcm(), null, null)) as AddSoundResult.Added).id

    private suspend fun complete(at: Long) {
        if (repos.media.get(one) == null) repos.media.upsert(MediaFile(one, "media/1/a.mp3", DownloadState.Downloading, 0, null, null, null))
        repos.media.markComplete(one, 1_000, 3_600_000, "audio/mpeg", at)
    }

    private suspend fun found(template: Long, vararg startsS: Int, score: Float = 0.9f) {
        val job = sounds.pendingScans().single { it.episodeId == one }
        sounds.storeScan(
            job,
            listOf(SoundScanOutcome(template, startsS.map { SoundMatch(one, template, it * 1000L, it * 1000L + 1_500, score) }, 3_600_000, 1, null)),
        )
    }

    private suspend fun skipOf(template: Long?): Long = repos.logs.addAdSkip(
        AdSkipRecord(
            episodeId = one,
            at = 0,
            startMs = 60_000,
            endMs = 151_500,
            category = BreakCategory.PaidAd,
            source = if (template == null) BreakSource.Chapter else BreakSource.SoundTemplate,
            trigger = AdSkipTrigger.Auto,
            templateId = template,
        ),
    )

    // --- Rules ---

    @Test
    fun aNewSoundHasNoRuleTheFirstThresholdAndNoCorrections() = runBlocking {
        val a = sounds.get(added("a"))!!
        assertEquals(SoundBreakRule(), a.rule)
        assertEquals(SoundTemplateRules.MATCH_THRESHOLD, a.threshold)
        assertEquals(0, a.corrections)
        assertNull(a.buttonOnlySince)
    }

    @Test
    fun eachRuleIsSavedAndReadBack() = runBlocking {
        val a = added("a")
        val b = added("b")
        assertTrue(sounds.setRule(a, SoundBreakRule(SoundRuleKind.StartAndEnd)))
        assertEquals(SoundBreakRule(SoundRuleKind.StartAndEnd), sounds.get(a)!!.rule)
        assertTrue(sounds.setRule(a, SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = b)))
        assertEquals(SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = b), sounds.forShow(feedId).first().first { it.id == a }.rule)
        assertTrue(sounds.setRule(a, SoundBreakRule(SoundRuleKind.UntilNextOrMinutes, minutes = 4)))
        assertEquals(SoundBreakRule(SoundRuleKind.UntilNextOrMinutes, minutes = 4), sounds.get(a)!!.rule)
        assertTrue(sounds.setRule(a, SoundBreakRule()))
        assertEquals(SoundBreakRule(), sounds.get(a)!!.rule)
    }

    @Test
    fun anEndSoundMustBeAnotherSoundOfTheSameShow() = runBlocking {
        val a = added("a")
        val elsewhere = added("x", show = otherFeed)
        assertTrue("its own end is start and end", sounds.setRule(a, SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = a)))
        assertEquals(SoundBreakRule(SoundRuleKind.StartAndEnd), sounds.get(a)!!.rule)
        assertFalse(sounds.setRule(a, SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = elsewhere)))
        assertFalse(sounds.setRule(a, SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = 9_999)))
        assertFalse(sounds.setRule(a, SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = null)))
        assertFalse(sounds.setRule(9_999, SoundBreakRule(SoundRuleKind.StartAndEnd)))
        assertEquals("unchanged by the refusals", SoundBreakRule(SoundRuleKind.StartAndEnd), sounds.get(a)!!.rule)
    }

    @Test
    fun minutesMustBeOneToTen() = runBlocking {
        val a = added("a")
        assertFalse(sounds.setRule(a, SoundBreakRule(SoundRuleKind.UntilNextOrMinutes, minutes = 0)))
        assertFalse(sounds.setRule(a, SoundBreakRule(SoundRuleKind.UntilNextOrMinutes, minutes = 11)))
        assertFalse(sounds.setRule(a, SoundBreakRule(SoundRuleKind.UntilNextOrMinutes, minutes = null)))
        assertTrue(sounds.setRule(a, SoundBreakRule(SoundRuleKind.UntilNextOrMinutes, minutes = 1)))
        assertTrue(sounds.setRule(a, SoundBreakRule(SoundRuleKind.UntilNextOrMinutes, minutes = 10)))
    }

    @Test
    fun deletingASoundClearsTheRulesThatEndedAtIt() = runBlocking {
        val a = added("a")
        val b = added("b")
        sounds.setRule(a, SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = b))
        assertTrue(sounds.delete(b))
        assertEquals(SoundBreakRule(), sounds.get(a)!!.rule)
    }

    @Test
    fun damagedStoredValuesReadSafely() = runBlocking {
        val a = added("a")
        db.openHelper.writableDatabase.execSQL("UPDATE sound_templates SET rule = 'Gremlins', threshold = 7.5, corrections = -3 WHERE id = $a")
        val read = sounds.get(a)!!
        assertEquals(SoundRuleKind.None, read.rule.kind)
        assertEquals(SoundCorrections.MAX_THRESHOLD, read.threshold)
        assertEquals(0, read.corrections)
    }

    // --- Breaks ---

    @Test
    fun breaksFollowTheDownloadsMatchesTheRulesAndTheThresholds() = runBlocking {
        complete(at = 10)
        val a = added("a")
        val b = added("b")
        found(a, 60, 400)
        found(b, 150)
        assertEquals(
            "no rules: Skip to next chime",
            listOf(BreakOffer.NextChime, BreakOffer.NextChime),
            sounds.breaks(one).first().map { it.offer },
        )
        sounds.setRule(a, SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = b))
        assertEquals(
            listOf(AdBreak(60_000, 151_500, BreakCategory.PaidAd, BreakSource.SoundTemplate, 0.9f, a, BreakOffer.Skip)),
            sounds.breaks(one).first(),
        )
        // Downloaded again: the earlier copy's matches are never used.
        complete(at = 20)
        assertEquals(emptyList<AdBreak>(), sounds.breaks(one).first())
        assertEquals(emptyList<AdBreak>(), sounds.breaks(9_999).first())
    }

    // --- Corrections ---

    @Test
    fun aCorrectionRaisesTheSoundsThresholdOncePerSkip() = runBlocking {
        val a = added("a")
        val skip = skipOf(a)
        clock.now = 77_000
        val result = sounds.correctSkip(skip)
        assertEquals(CorrectionResult.Counted(a, 0.65f, 1, switchedToButton = false), result)
        val sound = sounds.get(a)!!
        assertEquals(0.65f, sound.threshold)
        assertEquals(1, sound.corrections)
        assertEquals(77_000L, repos.logs.adSkips(10).first().single().correctedAt)
        assertEquals(a, repos.logs.adSkips(10).first().single().templateId)
        // An Undo and then "Not an ad" on the same skip count once.
        assertEquals(CorrectionResult.AlreadyCounted, sounds.correctSkip(skip))
        assertEquals(0.65f, sounds.get(a)!!.threshold)
    }

    @Test
    fun threeCorrectionsSwitchTheSoundToTheButtonAndTheOwnerCanSwitchItBack() = runBlocking {
        val a = added("a")
        sounds.correctSkip(skipOf(a))
        sounds.correctSkip(skipOf(a))
        clock.now = 90_000
        assertEquals(CorrectionResult.Counted(a, 0.75f, 3, switchedToButton = true), sounds.correctSkip(skipOf(a)))
        assertEquals(90_000L, sounds.get(a)!!.buttonOnlySince)
        // A fourth keeps the first switch's time.
        clock.now = 95_000
        assertEquals(CorrectionResult.Counted(a, 0.8f, 4, switchedToButton = false), sounds.correctSkip(skipOf(a)))
        assertEquals(90_000L, sounds.get(a)!!.buttonOnlySince)
        assertTrue(sounds.skipByItselfAgain(a))
        val back = sounds.get(a)!!
        assertNull(back.buttonOnlySince)
        assertEquals(0, back.corrections)
        assertEquals("the raised threshold stays", 0.8f, back.threshold)
        assertFalse(sounds.skipByItselfAgain(9_999))
    }

    @Test
    fun aSkipThatCoveredSeveralSoundsCorrectsEachOnce() = runBlocking {
        // PR #37 review: a chapter break that sound a made longer, joined by sound b's break, skipped as one.
        val a = added("a")
        val b = added("b")
        val skip = repos.logs.addAdSkip(
            AdSkipRecord(
                episodeId = one, at = 0, startMs = 300_000, endMs = 480_000, category = BreakCategory.PaidAd, source = BreakSource.Chapter,
                trigger = AdSkipTrigger.Auto, templateId = a, templateIds = listOf(a, b),
            ),
        )
        val stored = repos.logs.adSkips(10).first().single()
        assertEquals(a, stored.templateId)
        assertEquals(listOf(a, b), stored.sounds)
        val result = sounds.correctSkip(skip)
        assertEquals(CorrectionResult.Counted(a, 0.65f, 1, switchedToButton = false, others = listOf(CorrectionResult.Counted(b, 0.65f, 1, false))), result)
        assertEquals(0.65f, sounds.get(b)!!.threshold)
        assertEquals(CorrectionResult.AlreadyCounted, sounds.correctSkip(skip))
        assertEquals(1, sounds.get(a)!!.corrections)
        assertEquals(1, sounds.get(b)!!.corrections)
        // One of them deleted since: the other still counts.
        val again = repos.logs.addAdSkip(
            AdSkipRecord(
                episodeId = one, at = 0, startMs = 600_000, endMs = 700_000, category = BreakCategory.PaidAd, source = BreakSource.SoundTemplate,
                trigger = AdSkipTrigger.Auto, templateId = a, templateIds = listOf(a, b),
            ),
        )
        sounds.delete(a)
        assertEquals(CorrectionResult.Counted(b, 0.7f, 2, false), sounds.correctSkip(again))
    }

    @Test
    fun aSkipOfMoreSoundsThanAShowCanBeTaughtCorrectsEveryOne() = runBlocking {
        // A restored backup can hold more sounds for a show than add() allows; their overlapping breaks skip as one.
        val taught = List(SoundTemplateRules.MAX_TEMPLATES_PER_SHOW) { added("s$it") }
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO sound_templates (feedId, category, name, pcm, lengthMs, createdAt, rule, threshold, corrections) " +
                "SELECT feedId, category, 'restored', pcm, lengthMs, createdAt, rule, threshold, corrections FROM sound_templates WHERE id = ${taught[0]}",
        )
        val all = sounds.forShow(feedId).first().map { it.id }
        assertEquals(SoundTemplateRules.MAX_TEMPLATES_PER_SHOW + 1, all.size)
        complete(at = 100)
        for (id in all) assertTrue(sounds.setRule(id, SoundBreakRule(SoundRuleKind.StartAndEnd)))
        val job = sounds.pendingScans().single { it.episodeId == one }
        // 21 breaks of 30 s, one every 20 s.
        sounds.storeScan(
            job,
            all.mapIndexed { i, id ->
                val at = i * 20_000L
                SoundScanOutcome(id, listOf(SoundMatch(one, id, at, at + 1_500, 0.9f), SoundMatch(one, id, at + 28_500, at + 30_000, 0.9f)), 3_600_000, 1, null)
            },
        )
        val span = AdBreaks.spans(sounds.breaks(one).first(), setOf(BreakCategory.PaidAd)).single()
        assertEquals("one skip over every sound's break", all.toSet(), span.templateIds.toSet())
        val skip = repos.logs.addAdSkip(
            AdSkipRecord(
                episodeId = one, at = 0, startMs = span.startMs, endMs = span.endMs, category = span.category, source = span.source,
                trigger = AdSkipTrigger.Auto, templateId = span.templateId, templateIds = span.templateIds,
            ),
        )
        assertEquals(span.templateIds, repos.logs.adSkips(10).first().single().sounds)
        assertTrue(sounds.correctSkip(skip) is CorrectionResult.Counted)
        assertEquals("each counted once", List(all.size) { 1 }, all.map { sounds.get(it)!!.corrections })
    }

    @Test
    fun onlyAsManySoundsAsASkipCanStoreMarkBreaks() = runBlocking {
        val first = added("s")
        val limit = SoundTemplateRules.MAX_TEMPLATES_IN_USE
        repeat(limit) {
            db.openHelper.writableDatabase.execSQL(
                "INSERT INTO sound_templates (feedId, category, name, pcm, lengthMs, createdAt, rule, threshold, corrections) " +
                    "SELECT feedId, category, name, pcm, lengthMs, createdAt, rule, threshold, corrections FROM sound_templates WHERE id = $first",
            )
        }
        val all = sounds.forShow(feedId).first().map { it.id }
        assertEquals(limit + 1, all.size)
        complete(at = 100)
        for (id in all) assertTrue(sounds.setRule(id, SoundBreakRule(SoundRuleKind.StartAndEnd)))
        val job = sounds.pendingScans().single { it.episodeId == one }
        sounds.storeScan(
            job,
            all.map { id -> SoundScanOutcome(id, listOf(SoundMatch(one, id, 0, 1_500, 0.9f), SoundMatch(one, id, 28_500, 30_000, 0.9f)), 3_600_000, 1, null) },
        )
        assertEquals("the oldest ones", all.take(limit), sounds.breaks(one).first().map { it.templateId })

        // The newest still ends an older sound's break (PR #38 review): without it, that break would run on 10 minutes.
        val newest = all.last()
        assertTrue(sounds.setRule(first, SoundBreakRule(SoundRuleKind.UntilNextOrMinutes, minutes = 10)))
        assertTrue(sounds.setRule(newest, SoundBreakRule()))
        sounds.storeScan(
            job,
            all.map { id ->
                val at = mapOf(first to 60_000L, newest to 90_000L)[id]
                SoundScanOutcome(id, listOfNotNull(at?.let { SoundMatch(one, id, it, it + 1_500, 0.9f) }), 3_600_000, 1, null)
            },
        )
        assertEquals(listOf(60_000L to 91_500L), sounds.breaks(one).first().map { it.startMs to it.endMs })
        assertTrue(sounds.setRule(first, SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = newest)))
        assertEquals(listOf(60_000L to 91_500L), sounds.breaks(one).first().map { it.startMs to it.endMs })
    }

    @Test
    fun storedSoundIdsAreReadWithLimits() {
        assertEquals(listOf(5L, 6L), SoundIds.decode("5,6,5"))
        assertEquals(listOf(6L), SoundIds.decode(" x,,-3,0, 6 ,99999999999999999999"))
        assertEquals(emptyList<Long>(), SoundIds.decode(null))
        assertEquals((1L..SoundTemplateRules.MAX_TEMPLATES_IN_USE.toLong()).toList(), SoundIds.decode((1..500).joinToString(",")))
        assertEquals(null, SoundIds.encode(emptyList()))
        assertEquals("5,6", SoundIds.encode(listOf(5, 6, 5)))
    }

    @Test
    fun theThresholdStopsRisingAtItsLimit() = runBlocking {
        val a = added("a")
        repeat(12) { sounds.correctSkip(skipOf(a)) }
        assertEquals(SoundCorrections.MAX_THRESHOLD, sounds.get(a)!!.threshold)
    }

    @Test
    fun aChapterSkipAGoneSoundOrAnUnknownSkipRaisesNothing() = runBlocking {
        assertEquals(CorrectionResult.NotASound, sounds.correctSkip(skipOf(null)))
        assertNull(repos.logs.adSkips(10).first().single().correctedAt)
        val gone = added("gone")
        val skip = skipOf(gone)
        sounds.delete(gone)
        assertEquals(CorrectionResult.SoundGone, sounds.correctSkip(skip))
        assertEquals("counted, so it isn't offered again", clock.now, repos.logs.adSkips(10).first().first { it.id == skip }.correctedAt)
        assertEquals(CorrectionResult.NoRecord, sounds.correctSkip(9_999))
    }

    @Test
    fun aRaisedThresholdLeavesWeakMatchesOutOfTheBreaks() = runBlocking {
        complete(at = 10)
        val a = added("a")
        sounds.setRule(a, SoundBreakRule(SoundRuleKind.StartAndEnd))
        found(a, 60, 150, score = 0.62f)
        assertEquals(1, sounds.breaks(one).first().size)
        sounds.correctSkip(skipOf(a))
        assertEquals(emptyList<AdBreak>(), sounds.breaks(one).first())
    }

    @Test
    fun rulesAndCorrectionsArePersisted() = runBlocking {
        val a = added("a")
        sounds.setRule(a, SoundBreakRule(SoundRuleKind.UntilNextOrMinutes, minutes = 3))
        repeat(3) { sounds.correctSkip(skipOf(a)) }
        db.close()
        open()
        val back = sounds.get(a)!!
        assertEquals(SoundBreakRule(SoundRuleKind.UntilNextOrMinutes, minutes = 3), back.rule)
        assertEquals(0.75f, back.threshold)
        assertEquals(3, back.corrections)
        assertEquals(clock.now, back.buttonOnlySince)
    }
}
