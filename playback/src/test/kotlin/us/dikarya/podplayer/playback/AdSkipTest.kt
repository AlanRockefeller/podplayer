/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.model.AdBreaks
import us.dikarya.podplayer.core.model.AdSkipConfig
import us.dikarya.podplayer.core.model.AdSkipMode
import us.dikarya.podplayer.core.model.AdSkipTrigger
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.BreakSource
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.PlaybackSettings
import us.dikarya.podplayer.core.model.PositionCause
import us.dikarya.podplayer.core.model.ShowSkips

/**
 * M2-S5: every rule of ad skipping (modes, publisher ad chapters, Undo, seeking into a break, scrubbing) on a real
 * ExoPlayer with fake media, on a clock only the test moves ([manualClock]).
 */
@RunWith(AndroidJUnit4::class)
class AdSkipTest {
    private val h = Harness(clock = manualClock())

    @After
    fun tearDown() = h.release()

    private fun log(id: Long) = h.store.positionLog.filter { it.episodeId == id }

    private fun causes(id: Long) = log(id).map { it.cause }

    private fun adSkips(id: Long) = log(id).filter { it.cause == PositionCause.AdSkip }

    /** The episode's logged jumps as (cause, from, to). */
    private fun jumps(id: Long) = log(id).map { Triple(it.cause, it.fromMs, it.toMs) }

    private fun offer() = h.engine.skipNotice.value

    private fun at() = h.player.currentPosition

    private fun playUntil(positionMs: Long) = h.advanceUntil { at() >= positionMs }

    private fun untilEpisode(id: Long) = h.advanceUntil { h.player.currentMediaItem?.mediaId == id.toString() }

    /** Plays on for [ms] of fake time. */
    private fun playFor(ms: Long) {
        val until = h.clock.elapsedRealtime() + ms
        h.advanceUntil { h.clock.elapsedRealtime() >= until }
    }

    /** Within one tick of [ms]: the engine checks for breaks on each tick. */
    private fun nearTick(ms: Long) = ms..(ms + PlaybackEngine.TICK_MS + STEP_MS)

    private fun auto(feedId: Long = 1) = h.store.setAdSkip(feedId, AdSkipConfig(AdSkipMode.AutoSkip))

    /** Episode 1 (20 min): a sponsor break 5:00-6:32 and an ad 10:00-11:00, in a show set to [mode]. */
    private fun twoBreaks(mode: AdSkipMode = AdSkipMode.AutoSkip, savedMs: Long = 0) {
        h.store.add(1, durationMs = 1_200_000)
        h.store.setChapters(
            1,
            listOf(
                Chapter(0, title = "Hello"), Chapter(300_000, title = "Sponsor: Acme"), Chapter(392_000, title = "Interview"),
                Chapter(600_000, title = "Ad"), Chapter(660_000, title = "Part two"),
            ),
        )
        h.store.setAdSkip(1, AdSkipConfig(mode))
        if (savedMs > 0) h.store.positions[1] = savedMs
        h.store.queue.value = listOf(1)
        h.start()
    }

    // --- Auto-skip ---

    @Test
    fun autoSkipJumpsToTheBreaksEndLogsItRecordsItAndOffersUndo() {
        twoBreaks()
        h.engine.playEpisode(1, startAtMs = 295_000)
        playUntil(392_000)
        val skip = adSkips(1).single()
        assertTrue("skipped where the break starts: ${skip.fromMs}", skip.fromMs in nearTick(300_000))
        assertEquals(392_000L, skip.toMs)
        val offered = offer()!!
        assertEquals(SkipKind.Ad, offered.kind)
        assertEquals(1L, offered.episodeId)
        assertEquals(392_000L - skip.fromMs, offered.skippedMs)
        val record = h.store.adSkipRecords.single()
        assertEquals(1L, record.episodeId)
        assertEquals(300_000L to 392_000L, record.startMs to record.endMs)
        assertEquals(BreakCategory.PaidAd, record.category)
        assertEquals(BreakSource.Chapter, record.source)
        assertEquals(AdSkipTrigger.Auto, record.trigger)
        assertTrue(h.player.playWhenReady)
        assertNull("nothing to press while it skips by itself", h.engine.adBreak.value)
    }

    @Test
    fun undoReturnsToTheBreaksStartAndTheBreakPlaysForTheRestOfTheEpisode() {
        twoBreaks()
        h.engine.playEpisode(1, startAtMs = 295_000)
        playUntil(392_000)
        h.engine.undoSkip(offer()!!.serial)
        idle()
        assertEquals(300_000L, at())
        assertEquals(300_000L, log(1).last { it.cause == PositionCause.UndoSkip }.toMs)
        assertNull(offer())
        assertEquals(listOf(h.store.adSkipRecords.single().id), h.store.undoneAdSkips)
        assertTrue(h.player.playWhenReady)
        playUntil(301_000)
        assertNull("an undone break shows no button", h.engine.adBreak.value)
        // Seek away and come back: still off for this episode.
        h.engine.sessionPlayer.seekTo(296_000)
        idle()
        playUntil(303_000)
        assertTrue("plays through the undone break: ${at()}", at() in 303_000..304_000)
        assertEquals(1, adSkips(1).size)
    }

    @Test
    fun undoTwiceDoesNothingTheSecondTimeAndTheNextBreakStillSkips() {
        twoBreaks()
        h.engine.playEpisode(1, startAtMs = 295_000)
        playUntil(392_000)
        val serial = offer()!!.serial
        h.engine.undoSkip(serial)
        idle()
        playUntil(302_000)
        h.engine.undoSkip(serial)
        idle()
        assertTrue("the second Undo moved nothing: ${at()}", at() in 302_000..302_100)
        assertEquals(1, log(1).count { it.cause == PositionCause.UndoSkip })
        h.engine.sessionPlayer.seekTo(598_000)
        idle()
        playUntil(660_000)
        assertEquals(listOf(392_000L, 660_000L), adSkips(1).map { it.toMs })
    }

    @Test
    fun adjacentBreaksAreSkippedInOneJump() {
        h.store.add(1, durationMs = 1_200_000)
        h.store.setChapters(1, listOf(Chapter(0, title = "Hello"), Chapter(300_000, title = "Sponsor"), Chapter(360_000, title = "Promo"), Chapter(420_000, title = "Back")))
        auto()
        h.start()
        h.engine.playEpisode(1, startAtMs = 298_000)
        playUntil(420_000)
        assertEquals(listOf(420_000L), adSkips(1).map { it.toMs })
    }

    @Test
    fun ourOwnJumpNeverChainsIntoTheNextSpan() {
        // Every chapter is "Sponsor": spans stop at 10 minutes, and a jump that lands on the next one plays it.
        h.store.add(1, durationMs = 2_400_000)
        h.store.setChapters(1, (0 until 8).map { Chapter(it * 300_000L, title = "Sponsor") })
        auto()
        h.start()
        h.engine.playEpisode(1)
        idle()
        assertEquals(600_000L, at())
        playUntil(605_000)
        assertEquals("one jump of 10 minutes, then it plays", listOf(600_000L), adSkips(1).map { it.toMs })
        val button = h.engine.adBreak.value!!
        assertEquals(600_000L to 1_200_000L, button.startMs to button.endMs)
    }

    // --- Where a break is ---

    @Test
    fun aBreakAtTheStartIsSkippedWhenTheEpisodeStartsFromTheBeginning() {
        h.store.add(1, durationMs = 1_200_000)
        h.store.setChapters(1, listOf(Chapter(0, title = "Pre-roll"), Chapter(30_000, title = "Show")))
        auto()
        h.start()
        h.engine.playEpisode(1)
        idle()
        assertEquals(30_000L, at())
        assertEquals(0L to 30_000L, adSkips(1).single().let { it.fromMs to it.toMs })
        assertEquals(SkipKind.Ad, offer()!!.kind)
    }

    @Test
    fun aBreakAtTheStartOfAnEpisodeWaitingPausedIsSkippedWhenItStarts() {
        h.store.add(1, durationMs = 1_200_000)
        h.store.setChapters(1, listOf(Chapter(0, title = "Pre-roll"), Chapter(30_000, title = "Show")))
        auto()
        h.store.current = 1
        h.store.queue.value = listOf(1)
        h.start()
        assertEquals(0L, at())
        assertNull("no skip and no button while it waits", h.engine.adBreak.value)
        assertTrue(adSkips(1).isEmpty())
        h.engine.sessionPlayer.play()
        idle()
        assertEquals(30_000L, at())
    }

    @Test
    fun anIntroSkipThatLandsInABreakSkipsTheBreakAndItsUndoGoesBackToTheStart() {
        h.store.add(1, durationMs = 1_200_000)
        h.store.setChapters(1, listOf(Chapter(0, title = "Pre-roll"), Chapter(45_000, title = "Show")))
        h.store.setSkips(1, ShowSkips(introSeconds = 10))
        auto()
        h.start()
        h.engine.playEpisode(1)
        idle()
        assertEquals(45_000L, at())
        assertEquals(listOf(Triple(PositionCause.SkipIntro, 0L, 10_000L), Triple(PositionCause.AdSkip, 10_000L, 45_000L)), jumps(1))
        val offered = offer()!!
        assertEquals("one offer, the ad's", SkipKind.Ad, offered.kind)
        h.engine.undoSkip(offered.serial)
        idle()
        assertEquals(0L, at())
        playUntil(2_000)
        assertTrue(at() < 10_000)
    }

    /** Two jumps of ours in one player callback (intro, then the pre-roll it lands in) each keep their own cause. */
    @Test
    fun anIntroAndAPreRollSkippedWhenAWaitingEpisodeStartsAreLoggedEachWithItsCause() {
        h.store.add(1, durationMs = 1_200_000)
        h.store.setChapters(1, listOf(Chapter(0, title = "Pre-roll"), Chapter(45_000, title = "Show")))
        h.store.setSkips(1, ShowSkips(introSeconds = 10))
        auto()
        h.store.current = 1
        h.store.queue.value = listOf(1)
        h.start()
        h.engine.sessionPlayer.play()
        idle()
        assertEquals(45_000L, at())
        assertEquals(listOf(Triple(PositionCause.SkipIntro, 0L, 10_000L), Triple(PositionCause.AdSkip, 10_000L, 45_000L)), jumps(1))
    }

    @Test
    fun anIntroAndAPreRollOfTheNextEpisodeAreLoggedEachWithItsCause() {
        h.store.add(1, durationMs = 20_000, feedId = 1)
        h.store.add(2, durationMs = 1_200_000, feedId = 2)
        h.store.setChapters(2, listOf(Chapter(0, title = "Pre-roll"), Chapter(45_000, title = "Show")))
        h.store.setSkips(2, ShowSkips(introSeconds = 10))
        auto(feedId = 2)
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1)
        untilEpisode(2)
        idle()
        val logged = jumps(2).filter { it.first != PositionCause.NextEpisode }
        // The move to the next episode can be reported a moment into it (M2-S3): the intro skip starts there.
        assertEquals(listOf(PositionCause.SkipIntro to 10_000L, PositionCause.AdSkip to 45_000L), logged.map { it.first to it.third })
        assertTrue(logged.first().second < PlaybackEngine.FROM_START_MS)
        assertEquals(10_000L, logged.last().second)
    }

    /** Chapters fetched in the first seconds of an episode started from its beginning still skip a pre-roll. */
    @Test
    fun chaptersThatArriveInTheFirstSecondsStillSkipAPreRoll() {
        h.store.add(1, durationMs = 1_200_000)
        auto()
        h.start()
        h.engine.playEpisode(1)
        playUntil(2_000)
        h.store.setChapters(1, listOf(Chapter(0, title = "Pre-roll"), Chapter(30_000, title = "Show")))
        playUntil(30_100)
        val skip = adSkips(1).single()
        assertTrue("skipped where the chapters came: ${skip.fromMs}", skip.fromMs in 2_000L..3_000L)
        assertEquals(30_000L, skip.toMs)
    }

    @Test
    fun chaptersThatArriveLaterIntoAPreRollLetItPlay() {
        h.store.add(1, durationMs = 1_200_000)
        auto()
        h.start()
        h.engine.playEpisode(1)
        playUntil(PlaybackEngine.LATE_START_GRACE_MS + 1_000)
        h.store.setChapters(1, listOf(Chapter(0, title = "Pre-roll"), Chapter(30_000, title = "Show")))
        playUntil(12_000)
        assertTrue(adSkips(1).isEmpty())
        assertEquals("the button is there to skip it", 0L, h.engine.adBreak.value?.startMs)
    }

    /** A rewind after a long pause is ours: one that lands back in a skipped break skips it again. */
    @Test
    fun aRewindAfterAPauseIntoASkippedBreakSkipsItAgain() {
        h.store.settings.value = PlaybackSettings(rewindAfterPause = true, rewindSeconds = 30, rewindAfterPauseMinutes = 10)
        twoBreaks()
        h.engine.playEpisode(1, startAtMs = 295_000)
        playUntil(395_000)
        h.engine.sessionPlayer.pause()
        idle()
        h.clock.advanceTime(20 * 60_000)
        h.engine.sessionPlayer.play()
        idle()
        assertEquals(listOf(392_000L, 392_000L), adSkips(1).map { it.toMs })
        assertEquals(PositionCause.RewindAfterPause, log(1).last { it.cause != PositionCause.AdSkip }.cause)
    }

    /** UI2-8: a stream the player can't seek in would start over at a jump: no skip and no button there. */
    @Test
    fun aStreamThatCantSeekSkipsNothingAndShowsNoButton() {
        h.sources.unseekable += 1L
        twoBreaks()
        h.engine.playEpisode(1, startAtMs = 295_000)
        playUntil(305_000)
        assertTrue(adSkips(1).isEmpty())
        assertNull(h.engine.adBreak.value)
        h.engine.skipAdBreak(1, 300_000)
        idle()
        assertTrue(adSkips(1).isEmpty())
        assertTrue(h.store.adSkipRecords.isEmpty())
    }

    @Test
    fun theNextEpisodesBreakAtTheStartIsSkippedWhenItFollows() {
        h.store.add(1, durationMs = 20_000, feedId = 1)
        h.store.add(2, durationMs = 1_200_000, feedId = 2)
        h.store.setChapters(2, listOf(Chapter(0, title = "Sponsor"), Chapter(30_000, title = "Show")))
        auto(feedId = 2)
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1)
        untilEpisode(2)
        idle()
        assertTrue("episode 2 after its pre-roll: ${at()}", at() in 30_000..30_300)
        assertTrue(1L in h.store.played)
        assertEquals(30_000L, adSkips(2).single().toMs)
    }

    @Test
    fun aResumeInsideABreakPlaysIt() {
        twoBreaks(savedMs = 320_000)
        h.engine.playEpisode(1)
        idle()
        assertEquals(320_000L, at())
        playUntil(330_000)
        assertTrue(adSkips(1).isEmpty())
        assertEquals("the button is there to skip it", 300_000L, h.engine.adBreak.value?.startMs)
    }

    @Test
    fun aBreakThatRunsToTheEndEndsTheEpisodeAndTheNextOneStarts() {
        h.store.add(1, durationMs = 120_000, feedId = 1)
        h.store.add(2, feedId = 2)
        h.store.setChapters(1, listOf(Chapter(0, title = "Show"), Chapter(90_000, title = "Sponsors")))
        auto()
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1, startAtMs = 85_000)
        untilEpisode(2)
        assertTrue("counts as played", 1L in h.store.played)
        assertEquals(listOf(2L), h.store.queue.value)
        assertTrue(h.player.playWhenReady)
        assertTrue(adSkips(1).single().fromMs in nearTick(90_000))
        val offered = offer()!!
        assertEquals(SkipOffer(SkipKind.Ad, 1, offered.serial, offered.skippedMs), offered)
        assertEquals(1, h.store.adSkipRecords.size)
        // Undo: back in episode 1 at the break's start, unplayed, first in Up Next; the break then plays.
        h.engine.undoSkip(offered.serial)
        idle()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertEquals(90_000L, at())
        assertFalse(1L in h.store.played)
        assertEquals(listOf(1L, 2L), h.store.queue.value)
        playUntil(95_000)
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertEquals(1, adSkips(1).size)
        assertEquals(listOf(h.store.adSkipRecords.single().id), h.store.undoneAdSkips)
    }

    @Test
    fun aBreakThatRunsToTheEndOfTheLastEpisodeStopsThere() {
        h.store.add(1, durationMs = 120_000)
        h.store.setChapters(1, listOf(Chapter(0, title = "Show"), Chapter(90_000, title = "Sponsors")))
        auto()
        h.store.queue.value = listOf(1)
        h.start()
        h.engine.playEpisode(1, startAtMs = 85_000)
        h.advanceUntil { !h.player.playWhenReady }
        assertTrue(1L in h.store.played)
        assertEquals(Player.STATE_ENDED, h.player.playbackState)
        assertEquals(SkipKind.Ad, offer()!!.kind)
    }

    @Test
    fun aBreakThatRunsIntoTheOutroEndsTheEpisode() {
        h.store.add(1, durationMs = 120_000, feedId = 1)
        h.store.add(2, feedId = 2)
        h.store.setChapters(1, listOf(Chapter(0, title = "Show"), Chapter(80_000, title = "Ad"), Chapter(105_000, title = "Goodbye")))
        h.store.setSkips(1, ShowSkips(outroSeconds = 20))
        auto()
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1, startAtMs = 75_000)
        untilEpisode(2)
        assertTrue(1L in h.store.played)
        assertTrue(adSkips(1).single().fromMs in nearTick(80_000))
        assertFalse("one skip, the ad's", PositionCause.SkipOutro in causes(1))
    }

    @Test
    fun theEndOfEpisodeSleepTimerStopsAtABreakThatRunsToTheEnd() {
        h.store.add(1, durationMs = 120_000, feedId = 1)
        h.store.add(2, feedId = 2)
        h.store.setChapters(1, listOf(Chapter(0, title = "Show"), Chapter(90_000, title = "Sponsors")))
        auto()
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1, startAtMs = 85_000)
        idle()
        h.engine.sleepAtEndOfEpisode()
        h.advanceUntil { !h.player.playWhenReady }
        assertEquals(SleepTimerState.Off, h.engine.sleepTimer.value)
        assertTrue(1L in h.store.played)
        assertEquals("2", h.player.currentMediaItem!!.mediaId)
    }

    @Test
    fun aSkipPastNinetyEightPercentAndItsUndoPutBackTheMark() {
        h.store.add(1, durationMs = 600_000)
        h.store.setChapters(1, listOf(Chapter(0, title = "Show"), Chapter(560_000, title = "Ad"), Chapter(595_000, title = "Bye")))
        auto()
        h.store.queue.value = listOf(1)
        h.start()
        h.engine.playEpisode(1, startAtMs = 558_000)
        playUntil(595_500)
        assertTrue("the jump crossed 98%", 1L in h.store.played)
        h.engine.undoSkip(offer()!!.serial)
        idle()
        assertEquals(560_000L, at())
        playUntil(561_000)
        assertFalse("unplayed again, so it resumes", 1L in h.store.played)
    }

    @Test
    fun breaksShorterThanTenSecondsOrLongerThanTenMinutesAreIgnored() {
        h.store.add(1, durationMs = 1_800_000)
        h.store.setChapters(
            1,
            listOf(Chapter(0, title = "Show"), Chapter(100_000, title = "Ad"), Chapter(109_000, title = "Show"), Chapter(200_000, title = "Ad"), Chapter(861_000, title = "Show")),
        )
        auto()
        h.start()
        h.engine.playEpisode(1, startAtMs = 98_000)
        playUntil(112_000)
        h.engine.sessionPlayer.seekTo(198_000)
        idle()
        playUntil(203_000)
        assertTrue(adSkips(1).isEmpty())
        assertNull(h.engine.adBreak.value)
    }

    // --- Seeking ---

    @Test
    fun seekingIntoABreakPlaysItAndTheNextBreakStillSkips() {
        twoBreaks()
        h.engine.playEpisode(1, startAtMs = 100_000)
        idle()
        h.engine.sessionPlayer.seekTo(385_000)
        idle()
        playUntil(393_000)
        assertTrue(adSkips(1).isEmpty())
        h.engine.sessionPlayer.seekTo(598_000)
        idle()
        playUntil(660_000)
        assertEquals(listOf(660_000L), adSkips(1).map { it.toMs })
    }

    @Test
    fun aSeekAcrossABreakSkipsNothingAndOneOutOfItMakesItSkipAgain() {
        twoBreaks()
        h.engine.playEpisode(1, startAtMs = 290_000)
        idle()
        h.engine.sessionPlayer.seekTo(400_000)
        idle()
        playUntil(401_000)
        assertTrue(adSkips(1).isEmpty())
        // Into the break (it plays), out of it, then back before it: it skips again.
        h.engine.sessionPlayer.seekTo(320_000)
        idle()
        playUntil(321_000)
        assertTrue(adSkips(1).isEmpty())
        h.engine.sessionPlayer.seekTo(296_000)
        idle()
        playUntil(392_000)
        assertEquals(listOf(392_000L), adSkips(1).map { it.toMs })
    }

    @Test
    fun aChapterJumpOrSkipBackIntoABreakPlaysIt() {
        twoBreaks()
        h.engine.playEpisode(1, startAtMs = 100_000)
        idle()
        h.engine.jumpToChapter(1, 300_000)
        idle()
        playUntil(302_000)
        assertTrue(adSkips(1).isEmpty())
        h.engine.sessionPlayer.seekTo(400_000)
        idle()
        h.engine.skipBack()
        idle()
        playUntil(387_000)
        assertTrue(adSkips(1).isEmpty())
    }

    @Test
    fun chaptersOrAModeThatArriveInsideABreakDoNotJump() {
        h.store.add(1, durationMs = 1_200_000)
        auto()
        h.start()
        h.engine.playEpisode(1, startAtMs = 0)
        h.engine.sessionPlayer.seekTo(305_000)
        idle()
        h.engine.sessionPlayer.seekTo(296_000)
        idle()
        playUntil(305_000)
        h.store.setChapters(1, listOf(Chapter(0, title = "Hello"), Chapter(300_000, title = "Sponsor"), Chapter(392_000, title = "Interview"), Chapter(600_000, title = "Ad"), Chapter(660_000, title = "Back")))
        playUntil(310_000)
        assertTrue("arrived inside the break: it plays", adSkips(1).isEmpty())
        h.engine.sessionPlayer.seekTo(598_000)
        idle()
        playUntil(660_000)
        assertEquals(listOf(660_000L), adSkips(1).map { it.toMs })
    }

    @Test
    fun aModeTurnedOnInsideABreakDoesNotJump() {
        twoBreaks(mode = AdSkipMode.Off)
        h.engine.playEpisode(1, startAtMs = 295_000)
        playUntil(305_000)
        auto()
        playUntil(310_000)
        assertTrue(adSkips(1).isEmpty())
    }

    // --- Modes ---

    @Test
    fun modeOffNeverSkipsShowsNoButtonAndRecordsNothingWhileIntroAndOutroStillWork() {
        h.store.add(1, durationMs = 420_000, feedId = 1)
        h.store.add(2, feedId = 2)
        h.store.setChapters(1, listOf(Chapter(0, title = "Pre-roll"), Chapter(30_000, title = "Show"), Chapter(300_000, title = "Sponsor"), Chapter(392_000, title = "Bye")))
        h.store.setSkips(1, ShowSkips(introSeconds = 10, outroSeconds = 20))
        h.store.setAdSkip(1, AdSkipConfig(AdSkipMode.Off))
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1)
        idle()
        assertEquals("the intro skip still applies", 10_000L, at())
        playUntil(31_000)
        h.engine.sessionPlayer.seekTo(296_000)
        idle()
        playUntil(310_000)
        assertNull(h.engine.adBreak.value)
        untilEpisode(2)
        assertTrue("the outro skip still applies", PositionCause.SkipOutro in causes(1))
        assertTrue(adSkips(1).isEmpty())
        assertTrue(h.store.adSkipRecords.isEmpty())
    }

    @Test
    fun skipButtonModeShowsTheButtonForTheLengthOfTheBreakAndSkipsNothingByItself() {
        twoBreaks(mode = AdSkipMode.SkipButton)
        h.engine.playEpisode(1, startAtMs = 298_000)
        idle()
        assertNull(h.engine.adBreak.value)
        playUntil(300_500)
        assertEquals(AdBreakNotice(1, 300_000, 392_000, BreakCategory.PaidAd), h.engine.adBreak.value)
        h.engine.sessionPlayer.seekTo(390_000)
        idle()
        assertNotNull(h.engine.adBreak.value)
        playUntil(392_500)
        assertNull("gone when the break ends", h.engine.adBreak.value)
        assertTrue(adSkips(1).isEmpty())
    }

    @Test
    fun theSkipButtonSkipsWithUndoAndAStaleTapDoesNothing() {
        twoBreaks(mode = AdSkipMode.SkipButton)
        h.engine.playEpisode(1, startAtMs = 298_000)
        playUntil(301_000)
        h.engine.skipAdBreak(1, startMs = 600_000)
        h.engine.skipAdBreak(2, startMs = 300_000)
        idle()
        assertTrue("other breaks and episodes: nothing", adSkips(1).isEmpty())
        h.engine.skipAdBreak(1, startMs = 300_000)
        idle()
        assertEquals(392_000L, at())
        assertEquals(SkipKind.Ad, offer()!!.kind)
        assertEquals(AdSkipTrigger.Button, h.store.adSkipRecords.single().trigger)
        assertNull(h.engine.adBreak.value)
        h.engine.undoSkip(offer()!!.serial)
        idle()
        assertEquals(300_000L, at())
    }

    @Test
    fun theSkipButtonWorksWhilePausedAndPlayStaysAsItWas() {
        // Loaded paused where it was left, as after a restart.
        twoBreaks(mode = AdSkipMode.SkipButton, savedMs = 320_000)
        assertEquals(320_000L, at())
        assertEquals(300_000L, h.engine.adBreak.value?.startMs)
        h.engine.skipAdBreak(1, 300_000)
        idle()
        assertEquals(392_000L, at())
        assertFalse(h.player.playWhenReady)
    }

    // --- Scrubbing ---

    @Test
    fun nothingIsSkippedWhileTheOwnerScrubs() {
        twoBreaks()
        h.engine.playEpisode(1, startAtMs = 297_000)
        idle()
        h.engine.setScrubbing(true)
        playUntil(305_000)
        assertTrue(adSkips(1).isEmpty())
        h.engine.setScrubbing(false)
        playFor(500)
        assertEquals(listOf(392_000L), adSkips(1).map { it.toMs })
    }

    @Test
    fun aScrubThatIsNeverReleasedStopsHoldingSkipsAfterThirtySeconds() {
        twoBreaks()
        h.engine.playEpisode(1, startAtMs = 297_000)
        idle()
        val from = at()
        h.engine.setScrubbing(true)
        playUntil(320_000)
        assertTrue(adSkips(1).isEmpty())
        playUntil(392_000)
        val skip = adSkips(1).single()
        val held = from + PlaybackEngine.SCRUB_HOLD_MS
        assertTrue("skipped once the hold ran out: ${skip.fromMs}", skip.fromMs in (held - PlaybackEngine.TICK_MS)..(held + PlaybackEngine.TICK_MS + STEP_MS))
    }

    @Test
    fun theOutroIsNotSkippedWhileTheOwnerScrubs() {
        h.store.add(1, durationMs = 60_000, feedId = 1)
        h.store.add(2, feedId = 2)
        h.store.setSkips(1, ShowSkips(outroSeconds = 20))
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1, startAtMs = 38_000)
        idle()
        h.engine.setScrubbing(true)
        playUntil(42_000)
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertFalse(PositionCause.SkipOutro in causes(1))
        h.engine.setScrubbing(false)
    }

    // --- Review fixes (PR #35) ---

    /**
     * An outro skip that moves into an episode whose pre-roll is auto-skipped offers one Undo, the outro's; that Undo
     * also switches the pre-roll off for the next episode and marks its record undone (CodeRabbit, PR #35).
     */
    @Test
    fun undoingAnOutroSkipAlsoUndoesTheNextEpisodesPreRollSkip() {
        h.store.add(1, durationMs = 60_000, feedId = 1)
        h.store.add(2, durationMs = 1_200_000, feedId = 2)
        h.store.setSkips(1, ShowSkips(outroSeconds = 20))
        h.store.setChapters(2, listOf(Chapter(0, title = "Sponsor"), Chapter(30_000, title = "Show")))
        auto(feedId = 2)
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1, startAtMs = 38_000)
        untilEpisode(2)
        idle()
        assertTrue("episode 2 after its pre-roll: ${at()}", at() in 30_000..30_300)
        val offered = offer()!!
        assertEquals("one offer, the outro's", SkipKind.Outro, offered.kind)
        assertEquals(1, h.store.adSkipRecords.size)
        h.engine.undoSkip(offered.serial)
        idle()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertEquals("the pre-roll's record shows the Undo", listOf(h.store.adSkipRecords.single().id), h.store.undoneAdSkips)
        // Episode 1 plays to its end (its outro now plays), and episode 2 starts again at 0:00: its pre-roll plays.
        untilEpisode(2)
        playFor(2_000)
        assertTrue("the pre-roll plays: ${at()}", at() < 10_000)
        assertEquals(1, adSkips(2).size)
        assertEquals(1, h.store.adSkipRecords.size)
    }

    /**
     * Playback that passes the outro's start while the owner holds the seek bar (no skip then) still ends the episode
     * there once the hold ends: the crossing is measured from the last position the hold didn't suppress (PR #35).
     */
    @Test
    fun theOutroCrossedDuringAScrubHoldIsSkippedOnceTheHoldEnds() {
        h.store.add(1, durationMs = 60_000, feedId = 1)
        h.store.add(2, feedId = 2)
        h.store.setSkips(1, ShowSkips(outroSeconds = 20))
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1, startAtMs = 38_000)
        idle()
        h.engine.setScrubbing(true)
        playUntil(42_000)
        assertEquals("held: no outro skip yet", "1", h.player.currentMediaItem!!.mediaId)
        h.engine.setScrubbing(false)
        playFor(PlaybackEngine.TICK_MS + STEP_MS)
        assertEquals("ended at the outro once the hold ended", "2", h.player.currentMediaItem!!.mediaId)
        assertTrue(PositionCause.SkipOutro in causes(1))
        assertEquals(SkipKind.Outro, offer()!!.kind)
    }

    /** The scrub's own seek into the outro still plays it, though playback crossed nothing before (PR #35). */
    @Test
    fun aScrubReleasedInsideTheOutroPlaysIt() {
        h.store.add(1, durationMs = 60_000, feedId = 1)
        h.store.add(2, feedId = 2)
        h.store.setSkips(1, ShowSkips(outroSeconds = 20))
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1, startAtMs = 30_000)
        idle()
        h.engine.setScrubbing(true)
        playUntil(32_000)
        // As our seek bar lets go: the seek, then the end of the scrub.
        h.engine.sessionPlayer.seekTo(45_000)
        h.engine.setScrubbing(false)
        playUntil(47_000)
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertFalse(PositionCause.SkipOutro in causes(1))
    }

    /**
     * Playback that crossed the outro's start during a hold, then a scrub released inside the outro: the owner's seek
     * wins, and the outro plays (PR #35).
     */
    @Test
    fun aScrubReleasedInsideTheOutroAfterPlaybackCrossedItDuringTheHoldPlaysIt() {
        h.store.add(1, durationMs = 60_000, feedId = 1)
        h.store.add(2, feedId = 2)
        h.store.setSkips(1, ShowSkips(outroSeconds = 20))
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1, startAtMs = 38_000)
        idle()
        h.engine.setScrubbing(true)
        playUntil(42_000)
        h.engine.sessionPlayer.seekTo(50_000)
        h.engine.setScrubbing(false)
        playUntil(52_000)
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertFalse(PositionCause.SkipOutro in causes(1))
    }

    /**
     * Ad breaks have no such gap: a break playback passed entirely during a (renewed) hold has played, and nothing
     * jumps back to it when the hold ends (PR #35).
     */
    @Test
    fun aBreakPassedDuringAScrubHoldIsNotSkippedAfterwards() {
        twoBreaks()
        h.engine.playEpisode(1, startAtMs = 597_000)
        idle()
        h.engine.setScrubbing(true)
        playUntil(620_000)
        h.engine.setScrubbing(true)
        playUntil(645_000)
        h.engine.setScrubbing(true)
        playUntil(662_000)
        h.engine.setScrubbing(false)
        playFor(1_000)
        assertTrue(adSkips(1).isEmpty())
        assertTrue("played on: ${at()}", at() in 662_000..664_000)
    }

    /**
     * An ending skip made inside a player callback: Play on an episode paused in its first seconds, inside a break that
     * runs into its outro, after Auto-skip was turned on there. Media3 reports the move to the next episode only after
     * that callback; the next episode's pre-roll skip still joins the ending skip's single Undo, which puts both back
     * (PR #35).
     */
    @Test
    fun anEndingSkipMadeInsideAPlayerCallbackKeepsItsUndoOverTheNextPreRoll() {
        h.store.add(1, durationMs = 120_000, feedId = 1)
        h.store.add(2, durationMs = 1_200_000, feedId = 2)
        h.store.setChapters(1, listOf(Chapter(0, title = "Ad"), Chapter(90_000, title = "Show")))
        h.store.setSkips(1, ShowSkips(outroSeconds = 30))
        h.store.setChapters(2, listOf(Chapter(0, title = "Sponsor"), Chapter(30_000, title = "Show")))
        auto(feedId = 2)
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1)
        playUntil(1_000)
        h.engine.sessionPlayer.pause()
        idle()
        // Turned on while paused in the first seconds: the break there is skipped when playback starts.
        auto(feedId = 1)
        idle()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        // Play arrives as a player callback (onPlayWhenReadyChanged), which makes the ending skip.
        h.engine.sessionPlayer.play()
        idle()
        assertEquals("2", h.player.currentMediaItem!!.mediaId)
        assertTrue("episode 2 after its pre-roll: ${at()}", at() in 30_000..30_300)
        assertEquals(2, h.store.adSkipRecords.size)
        val offered = offer()!!
        assertEquals("one offer, the ending skip's", 1L, offered.episodeId)
        assertEquals(SkipKind.Ad, offered.kind)
        h.engine.undoSkip(offered.serial)
        idle()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertEquals("back at the break's start", 0L, at())
        assertEquals("both records show the Undo", h.store.adSkipRecords.map { it.id }.toSet(), h.store.undoneAdSkips.toSet())
    }

    /**
     * A skip whose record can't be written is still made and offered (playback unchanged); the record is kept and
     * written by the next write, with its Undo, so Settings › Logs › Skips still lists it (PR #35).
     */
    @Test
    fun aSkipWhoseRecordFailsIsRecordedByALaterWriteWithItsUndo() {
        twoBreaks()
        h.store.failAdSkipRecords = 1
        h.engine.playEpisode(1, startAtMs = 295_000)
        playUntil(392_000)
        assertEquals(392_000L, adSkips(1).single().toMs)
        val offered = offer()!!
        assertEquals(SkipKind.Ad, offered.kind)
        assertTrue(h.store.adSkipRecords.isEmpty())
        assertTrue(h.store.logLines.toString(), h.store.logLines.any { "wasn't recorded" in it })
        h.engine.undoSkip(offered.serial)
        idle()
        assertEquals(300_000L, at())
        // The Undo's jump saves the position; that write stores the kept record, then its Undo.
        val record = h.store.adSkipRecords.single()
        assertEquals(300_000L to 392_000L, record.startMs to record.endMs)
        assertEquals(AdSkipTrigger.Auto, record.trigger)
        assertEquals(listOf(record.id), h.store.undoneAdSkips)
    }

    /** Records that keep failing are kept up to a limit; the oldest beyond it are dropped, and the log says so. */
    @Test
    fun failedSkipRecordsAreKeptUpToALimit() {
        twoBreaks(mode = AdSkipMode.SkipButton)
        h.store.failAdSkipRecords = Int.MAX_VALUE
        val skips = PlaybackEngine.MAX_UNRECORDED_AD_SKIPS + 3
        repeat(skips) {
            h.engine.sessionPlayer.seekTo(301_000)
            idle()
            h.engine.skipAdBreak(1, 300_000)
            idle()
        }
        assertEquals(skips, adSkips(1).size)
        assertTrue(h.store.adSkipRecords.isEmpty())
        assertTrue(h.store.logLines.toString(), h.store.logLines.any { "dropped" in it })
        h.store.failAdSkipRecords = 0
        h.engine.sessionPlayer.seekTo(320_000)
        idle()
        assertEquals(PlaybackEngine.MAX_UNRECORDED_AD_SKIPS, h.store.adSkipRecords.size)
        assertTrue(h.store.adSkipRecords.all { it.trigger == AdSkipTrigger.Button })
    }

    /** Stored chapters past every chapter limit (a restored backup) plan no breaks, quickly, and the log says why. */
    @Test
    fun storedChaptersPastTheLimitPlanNoBreaks() {
        h.store.add(1, durationMs = 1_200_000)
        h.store.setChapters(1, List(5_000) { Chapter(300_000, title = "Ad") } + Chapter(392_000, title = "Show"))
        auto()
        h.store.queue.value = listOf(1)
        h.start()
        h.engine.playEpisode(1, startAtMs = 297_000)
        idle()
        playUntil(305_000)
        assertTrue(adSkips(1).isEmpty())
        assertNull(h.engine.adBreak.value)
        assertTrue(h.store.logLines.toString(), h.store.logLines.any { "over the limit of ${AdBreaks.MAX_PLANNED_CHAPTERS}" in it })
    }
}
