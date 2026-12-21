/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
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
 * outro skips, and their Undo, on a real ExoPlayer with fake media. The fake clock moves only when a test plays on
 * ([manualClock]), so every check reads the state at a known fake time, however busy the machine is.
 */
@RunWith(AndroidJUnit4::class)
class SkipIntroOutroTest {
    private val h = Harness(clock = manualClock())

    @After
    fun tearDown() = h.release()

    private fun log(id: Long) = h.store.positionLog.filter { it.episodeId == id }

    private fun causes(id: Long) = log(id).map { it.cause }

    private fun offer() = h.engine.skipNotice.value

    private fun untilEpisode(id: Long) = h.advanceUntil { h.player.currentMediaItem?.mediaId == id.toString() }

    /** Plays the loaded episode on until it is at least at [positionMs]. */
    private fun playUntil(positionMs: Long) = h.advanceUntil { h.player.currentPosition >= positionMs }

    /** Plays on until the player pauses (a last episode's end, the end-of-episode sleep timer). */
    private fun untilPaused() = h.advanceUntil { !h.player.playWhenReady }

    /** The player is between [fromMs] and [toMs]. */
    private fun assertAt(what: String, fromMs: Long, toMs: Long) {
        val at = h.player.currentPosition
        assertTrue("$what: at $at, expected $fromMs..$toMs", at in fromMs..toMs)
    }

    /** Within one tick of [ms]: the engine checks for the outro on each tick. */
    private fun nearTick(ms: Long) = ms..(ms + PlaybackEngine.TICK_MS + STEP_MS)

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
        assertAt("after the intro", 30_000, 30_000)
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
        assertAt("at its saved position", 12_000, 12_000)
        assertFalse(PositionCause.SkipIntro in causes(1))
        assertNull(offer())
    }

    @Test
    fun aSeekToTheStartNeverSkipsTheIntro() {
        h.store.add(1)
        h.store.setSkips(1, ShowSkips(introSeconds = 30))
        h.start()
        h.engine.playEpisode(1)
        playUntil(32_000)
        h.engine.sessionPlayer.seekTo(0)
        idle()
        assertAt("back at the start", 0, 0)
        playUntil(2_000)
        assertTrue(h.player.currentPosition < 30_000)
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
        assertAt("after the intro", 30_000, 30_000)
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
        playUntil(2_000)
        assertAt("from the start, as asked", 2_000, 2_000 + STEP_MS)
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
        assertAt("episode 2 after its intro", 30_000, 30_000)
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
        assertAt("episode 2 where it was left", 34_000, 34_000)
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
        playUntil(30_000 + PlaybackEngine.UNDO_MS - 1_000)
        assertNotNull("still offered after 9 s", offer())
        playUntil(30_000 + PlaybackEngine.UNDO_MS + 1_000)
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
        assertAt("back at 0:00", 0, 0)
        assertNull(offer())
        val undo = log(1).single { it.cause == PositionCause.UndoSkip }
        assertEquals(0L, undo.toMs)
        assertTrue(h.player.playWhenReady)
        // Not skipped again: it plays on from the start.
        playUntil(5_000)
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
        assertAt("still after the intro", 30_000, 30_000)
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
        assertAt("episode 2 where it was left", 5_000, 5_000)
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
        assertAt("from the start", 0, 0)
        playUntil(75_000)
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
        playUntil(45_000)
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
        playUntil(45_000)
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

    @Test
    fun theOutroEndsTheEpisodeEarlyAndTheNextOneStarts() {
        outroSetup(alsoQueued = listOf(3))
        h.engine.playEpisode(1)
        untilEpisode(2)
        assertTrue("skipped where the outro starts: ${skipPoint()}", skipPoint() in nearTick(40_000))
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
        untilPaused()
        assertTrue(skipPoint() in nearTick(40_000))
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
        playUntil(56_000)
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertFalse(PositionCause.SkipOutro in causes(1))
    }

    @Test
    fun theEndOfEpisodeSleepTimerStopsAtTheOutro() {
        outroSetup(nextSavedMs = 34_000)
        h.engine.playEpisode(1)
        idle()
        h.engine.sleepAtEndOfEpisode()
        untilPaused()
        assertTrue(skipPoint() in nearTick(40_000))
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
        playUntil(3_000)
        val serial = offer()!!.serial
        h.engine.undoSkip(serial)
        idle()
        val at = skipPoint()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertAt("back where the skip happened", at, at)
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
        assertEquals(1, causes(1).count { it == PositionCause.SkipOutro })
        assertTrue(1L in h.store.played)
        assertTrue("episode 2 from where it was before the skip: ${startedAt(2)}", startedAt(2) < 1_000)
    }

    @Test
    fun undoKeepsTheStartedEpisodesEarlierPosition() {
        outroSetup(nextSavedMs = 34_000)
        h.engine.playEpisode(1)
        untilEpisode(2)
        playUntil(37_000)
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
        assertTrue(skipPoint() in nearTick(1_190_000))
        h.engine.undoSkip(offer()!!.serial)
        idle()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertAt("back where the skip happened", skipPoint(), skipPoint())
        assertTrue("it was played before the skip, so it stays played", 1L in h.store.played)
        assertEquals(listOf(1L, 2L), h.store.queue.value)
    }

    @Test
    fun afterTenSecondsTheUndoIsGoneAndTheNewEpisodePlaysOn() {
        outroSetup(alsoQueued = listOf(3))
        h.engine.playEpisode(1)
        untilEpisode(2)
        val serial = offer()!!.serial
        playUntil(PlaybackEngine.UNDO_MS + 1_000)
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
        untilPaused()
        h.engine.undoSkip(offer()!!.serial)
        idle()
        val at = skipPoint()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertAt("back where the skip happened", at, at)
        assertTrue("it was playing when the skip ended it", h.player.playWhenReady)
        assertFalse(1L in h.store.played)
        assertEquals(listOf(1L), h.store.queue.value)
        untilPaused()
        assertEquals("it plays to its real end", 1, causes(1).count { it == PositionCause.SkipOutro })
        assertTrue(1L in h.store.played)
    }

    @Test
    fun anOutroSkipIntoAShowWithAnIntroSkipOffersTheOutrosUndo() {
        outroSetup(nextIntro = 30)
        h.engine.playEpisode(1)
        untilEpisode(2)
        assertAt("episode 2 after its intro", 30_000, 30_000)
        assertTrue(PositionCause.SkipIntro in causes(2))
        assertEquals("one Undo, for the outro, which undoes both", SkipOffer(SkipKind.Outro, 1, offer()!!.serial), offer())
        h.engine.undoSkip(offer()!!.serial)
        idle()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertEquals(0L, h.store.positions[2] ?: 0L)
        assertEquals(listOf(1L, 2L), h.store.queue.value)
    }

    // --- Review fixes (PR #33) ---

    @Test
    fun undoOfAnOutroSkipPastTheFeedsLengthGoesBackToTheSkip() {
        // Codex and CodeRabbit: the feed says 30 s, the file is 60 s. The outro (20 s) is cut from the longer length,
        // at 0:40, past the feed's end; Undo must come back there, not at the feed's 0:30.
        h.store.add(1, durationMs = 30_000, feedId = 2)
        h.sources.playerDurations[1] = 60_000
        h.store.add(2, feedId = 3)
        h.store.setSkips(2, ShowSkips(outroSeconds = 20))
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1)
        untilEpisode(2)
        val at = skipPoint()
        assertTrue("skipped where the outro starts: $at", at in nearTick(40_000))
        h.engine.undoSkip(offer()!!.serial)
        idle()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertAt("back where the skip happened", at, at)
        assertEquals("its position is the skip's", at, h.store.positions[1])
        assertEquals(at, log(1).last { it.cause == PositionCause.UndoSkip }.toMs)
    }

    @Test
    fun aPauseWhileUndoReloadsTheEpisodeWins() {
        // CodeRabbit: Undo reloads the skipped episode after its writes land; a Pause meanwhile must not be undone.
        outroSetup()
        h.engine.playEpisode(1)
        untilEpisode(2)
        playUntil(3_000)
        val writesHeld = CompletableDeferred<Unit>()
        h.store.beforeSave = { id, _ -> if (id == 1L) writesHeld.await() }
        h.engine.undoSkip(offer()!!.serial)
        idle()
        h.engine.sessionPlayer.pause()
        idle()
        h.store.beforeSave = { _, _ -> }
        writesHeld.complete(Unit)
        idle()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertFalse("the later Pause wins", h.player.playWhenReady)
        assertEquals(listOf(1L, 2L), h.store.queue.value)
    }

    @Test
    fun aSavedPositionJustPastTheStartIsAResume() {
        // CodeRabbit: half a second in is still a resume; only a start at 0:00 skips the intro.
        h.store.add(1)
        h.store.positions[1] = 500
        h.store.setSkips(1, ShowSkips(introSeconds = 30))
        h.start()
        h.engine.playEpisode(1)
        idle()
        assertAt("at its saved position", 500, 500)
        playUntil(2_000)
        assertTrue(h.player.currentPosition < 30_000)
        assertFalse(PositionCause.SkipIntro in causes(1))
        assertNull(offer())
    }

    @Test
    fun aNextEpisodeSavedJustPastItsStartResumes() {
        h.store.add(1, durationMs = 20_000, feedId = 1)
        h.store.add(2, feedId = 2)
        h.store.positions[2] = 500
        h.store.setSkips(2, ShowSkips(introSeconds = 30))
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1)
        untilEpisode(2)
        assertEquals("episode 2 where it was left", 500L, startedAt(2))
        playUntil(2_000)
        assertTrue(h.player.currentPosition < 30_000)
        assertFalse(PositionCause.SkipIntro in causes(2))
    }

    @Test
    fun undoPutsBackTheStartedEpisodesPlayedMarkToo() {
        // CodeRabbit: episode 2 was left 1 s before its 98% mark; the outro skip starts it there and it crosses 98%
        // before Undo. Undo puts back its position and its unplayed mark, so it resumes there later.
        h.store.add(1, durationMs = 60_000, feedId = 2)
        h.store.add(2, durationMs = 1_200_000, feedId = 3)
        h.store.positions[2] = 1_175_000
        h.store.setSkips(2, ShowSkips(outroSeconds = 20))
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1)
        untilEpisode(2)
        playUntil(1_177_000)
        assertTrue("past 98%: played", 2L in h.store.played)
        h.engine.undoSkip(offer()!!.serial)
        idle()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertFalse("episode 2 unplayed, as before the skip", 2L in h.store.played)
        assertEquals(1_175_000L, h.store.positions[2])
        // Episode 1 plays to its end; episode 2 then resumes where it was before the skip.
        untilEpisode(2)
        assertEquals(1_175_000L, startedAt(2))
    }

    @Test
    fun aControllersSeekToTheStartOfTheNextEpisodePlaysItsIntro() {
        // CodeRabbit: an explicit seek to 0:00 plays the intro, also into another item (a controller's seekTo(1, 0)).
        h.store.add(1, feedId = 1)
        h.store.add(2, feedId = 2)
        h.store.setSkips(2, ShowSkips(introSeconds = 30))
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1)
        playUntil(5_000)
        h.engine.sessionPlayer.seekTo(1, 0)
        idle()
        assertEquals("2", h.player.currentMediaItem!!.mediaId)
        playUntil(2_000)
        assertTrue("from 0:00, as asked: ${h.player.currentPosition}", h.player.currentPosition < 30_000)
        assertFalse(PositionCause.SkipIntro in causes(2))
        assertNull(offer())
    }

    @Test
    fun aControllersMoveToTheNextEpisodeWithoutAPositionStillSkipsItsIntro() {
        // The default-position path (a car's "next item") starts a never-started episode from the top: its intro is skipped.
        h.store.add(1, feedId = 1)
        h.store.add(2, feedId = 2)
        h.store.setSkips(2, ShowSkips(introSeconds = 30))
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1)
        playUntil(5_000)
        h.engine.sessionPlayer.seekToDefaultPosition(1)
        idle()
        assertEquals("2", h.player.currentMediaItem!!.mediaId)
        assertAt("after the intro", 30_000, 30_000)
        assertEquals(SkipOffer(SkipKind.Intro, 2, offer()!!.serial), offer())
    }

    @Test
    fun theStartedEpisodeCrossingNinetyEightPercentWhileUndoWaitsStaysUnplayed() {
        // CodeRabbit (second pass): while Undo waits for its writes, episode 2 plays on and crosses 98%; that mark must
        // not land after Undo has put back its earlier position and unplayed mark.
        h.store.add(1, durationMs = 60_000, feedId = 2)
        h.store.add(2, durationMs = 1_200_000, feedId = 3)
        h.store.positions[2] = 1_175_000
        h.store.setSkips(2, ShowSkips(outroSeconds = 20))
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1)
        untilEpisode(2)
        val writesHeld = CompletableDeferred<Unit>()
        h.store.beforeSave = { id, _ -> if (id == 1L) writesHeld.await() }
        h.engine.undoSkip(offer()!!.serial)
        idle()
        playUntil(1_177_000)
        h.store.beforeSave = { _, _ -> }
        writesHeld.complete(Unit)
        idle()
        assertEquals("1", h.player.currentMediaItem!!.mediaId)
        assertFalse("episode 2 unplayed, as before the skip", 2L in h.store.played)
        untilEpisode(2)
        assertEquals("episode 2 resumes where it was before the skip", 1_175_000L, startedAt(2))
    }
}
