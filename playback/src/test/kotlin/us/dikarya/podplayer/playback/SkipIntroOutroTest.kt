/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import androidx.media3.common.Player
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper.run
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.model.PositionCause
import us.dikarya.podplayer.core.model.ShowSkips

/**
 * M2-S3 and LESSONS "Playback rewrite" (intro skipping broke in another app's rewrite): every rule of the intro and
 * outro skips, and their Undo, on a real ExoPlayer with fake media. The fake clock runs by itself while a test waits,
 * so positions are checked in ranges and an Undo is sent as soon as the state it needs is reached.
 */
@RunWith(AndroidJUnit4::class)
class SkipIntroOutroTest {
    private val h = Harness()

    @After
    fun tearDown() = h.release()

    private fun log(id: Long) = h.store.positionLog.filter { it.episodeId == id }

    private fun causes(id: Long) = log(id).map { it.cause }

    private fun offer() = h.engine.skipNotice.value

    private fun untilEpisode(id: Long) = waitUntil { h.player.currentMediaItem?.mediaId == id.toString() }

    /**
     * The player is between [fromMs] and [toMs], plus [DRIFT_MS]: the fake clock runs on while a busy machine (a full
     * `check` runs many test JVMs) gets to the assertion. Exact starts are checked in the position log instead.
     */
    private fun assertAt(what: String, fromMs: Long, toMs: Long) {
        val at = h.player.currentPosition
        assertTrue("$what: at $at, expected $fromMs..$toMs", at in fromMs..(toMs + DRIFT_MS))
    }

    /** Where episode [id] started when it followed the one before (its NextEpisode entry). */
    private fun startedAt(id: Long): Long = log(id).last { it.cause == PositionCause.NextEpisode }.toMs

    // --- Intro ---

    @Test
    fun anEpisodeThatStartsFromTheBeginningSkipsItsIntro() {
        h.store.add(1)
        h.store.setSkips(1, ShowSkips(introSeconds = 30))
        h.start()
        h.engine.playEpisode(1)
        idle()
        assertAt("after the intro", 30_000, 32_000)
        val skip = log(1).single { it.cause == PositionCause.SkipIntro }
        assertEquals(0L, skip.fromMs)
        assertEquals(30_000L, skip.toMs)
        assertEquals(SkipOffer(SkipKind.Intro, 1, offer()!!.serial), offer())
        assertTrue(h.player.playWhenReady)
    }

    @Test
    fun aResumeNeverSkipsTheIntro() {
        h.store.add(1)
        h.store.positions[1] = 12_000
        h.store.setSkips(1, ShowSkips(introSeconds = 30))
        h.start()
        h.engine.playEpisode(1)
        idle()
        assertAt("at its saved position", 12_000, 14_000)
        assertFalse(PositionCause.SkipIntro in causes(1))
        assertNull(offer())
    }

    @Test
    fun aSeekToTheStartNeverSkipsTheIntro() {
        h.store.add(1)
        h.store.setSkips(1, ShowSkips(introSeconds = 30))
        h.start()
        h.engine.playEpisode(1)
        run(h.player).untilPositionAtLeast(32_000)
        h.engine.sessionPlayer.seekTo(0)
        idle()
        assertAt("back at the start", 0, 2_000)
        assertEquals(1, causes(1).count { it == PositionCause.SkipIntro })
    }

    @Test
    fun anEpisodeWaitingAtItsStartSkipsTheIntroOnlyWhenItStartsPlaying() {
        h.store.add(1)
        h.store.setSkips(1, ShowSkips(introSeconds = 30))
        h.store.current = 1
        h.store.queue.value = listOf(1)
        h.start()
        // Loaded paused at 0 (a restart): nothing skipped yet, and no Undo running out while nobody listens.
        assertEquals(0L, h.player.currentPosition)
        assertNull(offer())
        h.engine.sessionPlayer.play()
        idle()
        assertAt("after the intro", 30_000, 32_000)
        assertEquals(SkipKind.Intro, offer()!!.kind)
    }

    @Test
    fun aSeekToTheStartBeforePlayingMeansNoSkip() {
        h.store.add(1)
        h.store.setSkips(1, ShowSkips(introSeconds = 30))
        h.store.current = 1
        h.start()
        h.engine.sessionPlayer.seekTo(0)
        idle()
        h.engine.sessionPlayer.play()
        idle()
        assertAt("from the start, as asked", 0, 2_000)
        assertFalse(PositionCause.SkipIntro in causes(1))
    }

    @Test
    fun theNextEpisodeSkipsItsIntroWhenThePreviousOneEnds() {
        h.store.add(1, durationMs = 20_000, feedId = 1)
        h.store.add(2, feedId = 2)
        h.store.setSkips(2, ShowSkips(introSeconds = 30))
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1)
        untilEpisode(2)
        idle()
        assertAt("episode 2 after its intro", 30_000, 32_000)
        assertTrue(1L in h.store.played)
        val two = causes(2)
        assertTrue("$two", PositionCause.NextEpisode in two && PositionCause.SkipIntro in two)
        assertFalse("the skip is logged as itself, not as a seek: $two", PositionCause.Seek in two)
        assertEquals(SkipOffer(SkipKind.Intro, 2, offer()!!.serial), offer())
    }

    @Test
    fun theNextEpisodeStartedBeforeResumesWithoutSkipping() {
        h.store.add(1, durationMs = 20_000, feedId = 1)
        h.store.add(2, feedId = 2)
        h.store.positions[2] = 34_000
        h.store.setSkips(2, ShowSkips(introSeconds = 30))
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1)
        untilEpisode(2)
        idle()
        assertAt("episode 2 where it was left", 34_000, 36_000)
        assertFalse(PositionCause.SkipIntro in causes(2))
    }

    @Test
    fun theUndoOfferEndsAfterTenSeconds() {
        h.store.add(1)
        h.store.setSkips(1, ShowSkips(introSeconds = 30))
        h.start()
        h.engine.playEpisode(1)
        idle()
        assertNotNull(offer())
        run(h.player).untilPositionAtLeast(30_000 + PlaybackEngine.UNDO_MS + 1_000)
        idle()
        assertNull(offer())
    }

    @Test
    fun undoOfAnIntroSkipGoesBackToTheStart() {
        h.store.add(1)
        h.store.setSkips(1, ShowSkips(introSeconds = 30))
        h.start()
        h.engine.playEpisode(1)
        idle()
        h.engine.undoSkip(offer()!!.serial)
        idle()
        assertAt("back at 0:00", 0, 2_000)
        assertNull(offer())
        val undo = log(1).single { it.cause == PositionCause.UndoSkip }
        assertEquals(0L, undo.toMs)
        assertTrue(h.player.playWhenReady)
        // Not skipped again: it plays on from the start.
        run(h.player).untilPositionAtLeast(5_000)
        assertTrue(h.player.currentPosition < 30_000)
        assertEquals(1, causes(1).count { it == PositionCause.SkipIntro })
    }

    @Test
    fun anUndoForAnotherOfferChangesNothing() {
        h.store.add(1)
        h.store.setSkips(1, ShowSkips(introSeconds = 30))
        h.start()
        h.engine.playEpisode(1)
        idle()
        val serial = offer()!!.serial
        h.engine.undoSkip(serial + 1)
        idle()
        assertTrue(h.player.currentPosition >= 30_000)
        assertEquals(serial, offer()!!.serial)
    }

    @Test
    fun choosingAnotherEpisodeEndsTheOffer() {
        h.store.add(1)
        h.store.add(2)
        h.store.setSkips(1, ShowSkips(introSeconds = 30))
        h.store.positions[2] = 5_000
        h.start()
        h.engine.playEpisode(1)
        idle()
        val serial = offer()!!.serial
        h.engine.playEpisode(2)
        idle()
        assertNull(offer())
        h.engine.undoSkip(serial)
        idle()
        assertEquals("2", h.player.currentMediaItem!!.mediaId)
        assertTrue(h.player.currentPosition >= 5_000)
    }

    // --- Short episodes and unknown lengths ---

    @Test
    fun skipWindowsThatOverlapSkipNothing() {
        h.store.add(1, durationMs = 80_000, feedId = 2)
        h.store.setSkips(2, ShowSkips(introSeconds = 60, outroSeconds = 60))
        h.store.queue.value = listOf(1)
        h.start()
        h.engine.playEpisode(1)
        idle()
        assertAt("from the start", 0, 2_000)
        run(h.player).untilPositionAtLeast(75_000)
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertTrue(h.player.playWhenReady)
        assertFalse(PositionCause.SkipIntro in causes(1) || PositionCause.SkipOutro in causes(1))
        assertNull(offer())
    }

    @Test
    fun aStreamOfUnknownLengthHasNoOutroSkip() {
        h.store.add(1, durationMs = null)
        h.sources.unknownLength += 1L
        h.store.setSkips(1, ShowSkips(outroSeconds = 20))
        h.store.queue.value = listOf(1)
        h.start()
        h.engine.playEpisode(1)
        // The fake stream holds a minute of samples; were it skipped 20 s before a guessed end, it would stop here.
        run(h.player).untilPositionAtLeast(45_000)
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertTrue(h.player.playWhenReady)
        assertFalse(PositionCause.SkipOutro in causes(1))
        assertFalse(1L in h.store.played)
    }

    @Test
    fun aLengthOnlyTheFeedClaimsNeverCutsAudio() {
        // The player hasn't learnt the length; the library's (from the feed) says 60 s. No outro skip on that alone.
        h.store.add(1, durationMs = 60_000)
        h.sources.unknownLength += 1L
        h.store.setSkips(1, ShowSkips(outroSeconds = 20))
        h.store.queue.value = listOf(1)
        h.start()
        h.engine.playEpisode(1)
        run(h.player).untilPositionAtLeast(45_000)
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertFalse(PositionCause.SkipOutro in causes(1))
    }

    // --- Outro ---

    /** Episode 1 (60 s) skips its last 20 s; episode 2, of another show, follows in Up Next. */
    private fun outroSetup(nextSavedMs: Long = 0, nextIntro: Int = 0, alsoQueued: List<Long> = emptyList()) {
        h.store.add(1, durationMs = 60_000, feedId = 2)
        h.store.add(2, feedId = 3)
        alsoQueued.forEach { h.store.add(it, feedId = 1) }
        h.store.setSkips(2, ShowSkips(outroSeconds = 20))
        h.store.setSkips(3, ShowSkips(introSeconds = nextIntro))
        if (nextSavedMs > 0) h.store.positions[2] = nextSavedMs
        h.store.queue.value = listOf(1L, 2L) + alsoQueued
        h.start()
    }

    private fun skipPoint(): Long = log(1).single { it.cause == PositionCause.SkipOutro }.fromMs

    private companion object {
        const val DRIFT_MS = 4_000L
    }

    @Test
    fun theOutroEndsTheEpisodeEarlyAndTheNextOneStarts() {
        outroSetup(alsoQueued = listOf(3))
        h.engine.playEpisode(1)
        untilEpisode(2)
        idle()
        assertTrue("skipped where the outro starts: ${skipPoint()}", skipPoint() in 40_000..(41_500 + DRIFT_MS))
        assertTrue("counts as played", 1L in h.store.played)
        assertEquals(listOf(2L, 3L), h.store.queue.value)
        assertEquals(2L, h.store.current)
        assertTrue(h.player.playWhenReady)
        assertTrue("episode 2 from its start: ${startedAt(2)}", startedAt(2) < 1_000)
        assertEquals(SkipOffer(SkipKind.Outro, 1, offer()!!.serial), offer())
    }

    @Test
    fun theLastEpisodeEndsAtItsOutro() {
        h.store.add(1, durationMs = 60_000)
        h.store.setSkips(1, ShowSkips(outroSeconds = 20))
        h.store.queue.value = listOf(1)
        h.start()
        h.engine.playEpisode(1)
        run(h.player).untilPlayWhenReadyIs(false)
        idle()
        assertTrue(skipPoint() in 40_000..(41_500 + DRIFT_MS))
        assertTrue(1L in h.store.played)
        assertEquals(emptyList<Long>(), h.store.queue.value)
        assertEquals(Player.STATE_ENDED, h.player.playbackState)
        assertEquals(SkipKind.Outro, offer()!!.kind)
    }

    @Test
    fun aSeekIntoTheOutroPlaysIt() {
        outroSetup()
        h.engine.playEpisode(1)
        idle()
        h.engine.sessionPlayer.seekTo(50_000)
        run(h.player).untilPositionAtLeast(56_000)
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertFalse(PositionCause.SkipOutro in causes(1))
    }

    @Test
    fun theEndOfEpisodeSleepTimerStopsAtTheOutro() {
        outroSetup(nextSavedMs = 34_000)
        h.engine.playEpisode(1)
        idle()
        h.engine.sleepAtEndOfEpisode()
        run(h.player).untilPlayWhenReadyIs(false)
        idle()
        assertTrue(skipPoint() in 40_000..(41_500 + DRIFT_MS))
        assertEquals("2", h.player.currentMediaItem!!.mediaId)
        assertEquals(34_000L, h.player.currentPosition)
        assertFalse(h.player.playWhenReady)
        assertEquals(SleepTimerState.Off, h.engine.sleepTimer.value)
        assertTrue(1L in h.store.played)
        assertFalse(h.player.pauseAtEndOfMediaItems)
    }

    @Test
    fun undoOfAnOutroSkipBringsTheSkippedEpisodeBack() {
        outroSetup(alsoQueued = listOf(3))
        h.engine.playEpisode(1)
        untilEpisode(2)
        run(h.player).untilPositionAtLeast(3_000)
        val serial = offer()!!.serial
        h.engine.undoSkip(serial)
        idle()
        val at = skipPoint()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertTrue("back where the skip happened ($at): ${h.player.currentPosition}", h.player.currentPosition in at..(at + 2_000 + DRIFT_MS))
        assertTrue(h.player.playWhenReady)
        assertFalse("its played mark as it was before the skip", 1L in h.store.played)
        assertEquals("back at the head of Up Next, the started one next", listOf(1L, 2L, 3L), h.store.queue.value)
        assertEquals("episode 2 back at the position it had before", 0L, h.store.positions[2] ?: 0L)
        assertEquals(1L, h.store.current)
        assertEquals("2", h.player.getMediaItemAt(1).mediaId)
        assertNull(offer())
        assertEquals(at, log(1).last { it.cause == PositionCause.UndoSkip }.toMs)
        // It isn't skipped again: it plays to its real end, and episode 2 starts from where it was.
        untilEpisode(2)
        idle()
        assertEquals(1, causes(1).count { it == PositionCause.SkipOutro })
        assertTrue(1L in h.store.played)
        assertTrue("episode 2 from where it was before the skip: ${startedAt(2)}", startedAt(2) < 1_000)
    }

    @Test
    fun undoKeepsTheStartedEpisodesEarlierPosition() {
        outroSetup(nextSavedMs = 34_000)
        h.engine.playEpisode(1)
        untilEpisode(2)
        run(h.player).untilPositionAtLeast(37_000)
        h.engine.undoSkip(offer()!!.serial)
        idle()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertEquals(34_000L, h.store.positions[2])
        assertEquals(listOf(1L, 2L), h.store.queue.value)
    }

    @Test
    fun undoOfAnOutroSkipPastNinetyEightPercentKeepsItPlayed() {
        // Resumed near the end of a 20-minute episode: 98% (19:36) comes before the outro (19:50), as it does for
        // any episode over 50 times the outro's length.
        h.store.add(1, durationMs = 1_200_000, feedId = 2)
        h.store.add(2, feedId = 3)
        h.store.positions[1] = 1_170_000
        h.store.setSkips(2, ShowSkips(outroSeconds = 10))
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1)
        untilEpisode(2)
        idle()
        assertTrue(skipPoint() in 1_190_000..(1_191_500 + DRIFT_MS))
        h.engine.undoSkip(offer()!!.serial)
        idle()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertTrue(h.player.currentPosition >= skipPoint())
        assertTrue("it was played before the skip, so it stays played", 1L in h.store.played)
        assertEquals(listOf(1L, 2L), h.store.queue.value)
    }

    @Test
    fun afterTenSecondsTheUndoIsGoneAndTheNewEpisodePlaysOn() {
        outroSetup(alsoQueued = listOf(3))
        h.engine.playEpisode(1)
        untilEpisode(2)
        val serial = offer()!!.serial
        run(h.player).untilPositionAtLeast(PlaybackEngine.UNDO_MS + 1_000)
        idle()
        assertNull(offer())
        h.engine.undoSkip(serial)
        idle()
        assertEquals("2", h.player.currentMediaItem!!.mediaId)
        assertTrue(h.player.playWhenReady)
        assertTrue(h.player.currentPosition >= PlaybackEngine.UNDO_MS)
        assertTrue(1L in h.store.played)
        assertEquals(listOf(2L, 3L), h.store.queue.value)
        assertFalse(PositionCause.UndoSkip in causes(1))
    }

    @Test
    fun undoOfTheLastEpisodesOutroPlaysItOnFromThere() {
        h.store.add(1, durationMs = 60_000)
        h.store.setSkips(1, ShowSkips(outroSeconds = 20))
        h.store.queue.value = listOf(1)
        h.start()
        h.engine.playEpisode(1)
        run(h.player).untilPlayWhenReadyIs(false)
        idle()
        h.engine.undoSkip(offer()!!.serial)
        idle()
        val at = skipPoint()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertTrue(h.player.currentPosition in at..(at + 2_000 + DRIFT_MS))
        assertTrue("it was playing when the skip ended it", h.player.playWhenReady)
        assertFalse(1L in h.store.played)
        assertEquals(listOf(1L), h.store.queue.value)
        run(h.player).untilPlayWhenReadyIs(false)
        idle()
        assertEquals("it plays to its real end", 1, causes(1).count { it == PositionCause.SkipOutro })
        assertTrue(1L in h.store.played)
    }

    @Test
    fun anOutroSkipIntoAShowWithAnIntroSkipOffersTheOutrosUndo() {
        outroSetup(nextIntro = 30)
        h.engine.playEpisode(1)
        untilEpisode(2)
        idle()
        assertAt("episode 2 after its intro", 30_000, 32_000)
        assertTrue(PositionCause.SkipIntro in causes(2))
        assertEquals("one Undo, for the outro, which undoes both", SkipOffer(SkipKind.Outro, 1, offer()!!.serial), offer())
        h.engine.undoSkip(offer()!!.serial)
        idle()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertEquals(0L, h.store.positions[2] ?: 0L)
        assertEquals(listOf(1L, 2L), h.store.queue.value)
    }
}
