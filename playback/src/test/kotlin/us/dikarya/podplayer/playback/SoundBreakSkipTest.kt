/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.model.AdBreak
import us.dikarya.podplayer.core.model.AdSkipConfig
import us.dikarya.podplayer.core.model.AdSkipMode
import us.dikarya.podplayer.core.model.AdSkipTrigger
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.BreakOffer
import us.dikarya.podplayer.core.model.BreakSource
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.PositionCause

/**
 * M2-S7: breaks from the owner's sounds in the player, on a real ExoPlayer with fake media and a clock only the test
 * moves ([manualClock]). How matches become breaks is SoundBreaksTest's; here the store hands over the breaks. Sound
 * breaks are found in the download, so they apply only while that file plays (PR #37 review).
 */
@RunWith(AndroidJUnit4::class)
class SoundBreakSkipTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val h = Harness(clock = manualClock())

    private fun file(name: String) = File(tmp.root, name).apply { writeText("audio") }

    @After
    fun tearDown() = h.release()

    private fun adSkips(id: Long) = h.store.positionLog.filter { it.episodeId == id && it.cause == PositionCause.AdSkip }

    private fun at() = h.player.currentPosition

    private fun playUntil(positionMs: Long) = h.advanceUntil { at() >= positionMs }

    private fun untilEpisode(id: Long) = h.advanceUntil { h.player.currentMediaItem?.mediaId == id.toString() }

    private fun playFor(ms: Long) {
        val until = h.clock.elapsedRealtime() + ms
        h.advanceUntil { h.clock.elapsedRealtime() >= until }
    }

    private fun sound(startMs: Long, endMs: Long, offer: BreakOffer = BreakOffer.Skip, templateId: Long = 5) =
        AdBreak(startMs, endMs, BreakCategory.PaidAd, BreakSource.SoundTemplate, 0.9f, templateId, offer)

    /** Episode 1 (20 min, downloaded) with [breaks], in a show set to [mode]. */
    private fun episode(vararg breaks: AdBreak, mode: AdSkipMode = AdSkipMode.AutoSkip) {
        h.store.add(1, durationMs = 1_200_000, file = file("1.mp3"))
        h.store.setSoundBreaks(1, breaks.toList())
        h.store.setAdSkip(1, AdSkipConfig(mode))
        h.store.queue.value = listOf(1)
        h.start()
    }

    @Test
    fun aPairedSoundBreakIsSkippedByItselfAndRecordedWithItsSound() {
        episode(sound(300_000, 391_500))
        h.engine.playEpisode(1, startAtMs = 295_000)
        playUntil(391_500)
        assertEquals(391_500L, adSkips(1).single().toMs)
        val record = h.store.adSkipRecords.single()
        assertEquals(BreakSource.SoundTemplate, record.source)
        assertEquals(5L, record.templateId)
        assertEquals(AdSkipTrigger.Auto, record.trigger)
        assertEquals(SkipKind.Ad, h.engine.skipNotice.value!!.kind)
    }

    @Test
    fun undoingASoundSkipMarksItsRecordSoTheStoreCanCorrectTheSound() {
        episode(sound(300_000, 391_500))
        h.engine.playEpisode(1, startAtMs = 295_000)
        playUntil(391_500)
        h.engine.undoSkip(h.engine.skipNotice.value!!.serial)
        idle()
        assertEquals(300_000L, at())
        assertEquals(listOf(h.store.adSkipRecords.single().id), h.store.undoneAdSkips)
    }

    @Test
    fun anUnpairedSoundOffersSkipToTheNextChimeAndNeverSkipsByItself() {
        episode(sound(300_000, 420_000, BreakOffer.NextChime))
        h.engine.playEpisode(1, startAtMs = 295_000)
        playUntil(310_000)
        assertTrue("played on: ${at()}", adSkips(1).isEmpty())
        val notice = h.engine.adBreak.value!!
        assertEquals(AdBreakNotice(1, 300_000, 420_000, BreakCategory.PaidAd, BreakOffer.NextChime), notice)
        h.engine.skipAdBreak(1, notice.startMs)
        idle()
        assertEquals("at the next chime", 420_000L, at())
        val record = h.store.adSkipRecords.single()
        assertEquals(AdSkipTrigger.Button, record.trigger)
        assertEquals(5L, record.templateId)
        assertEquals(SkipKind.Ad, h.engine.skipNotice.value!!.kind)
    }

    @Test
    fun aSoundSwitchedToTheButtonWaitsForSkipAdInAutoSkipMode() {
        episode(sound(300_000, 391_500, BreakOffer.ButtonOnly))
        h.engine.playEpisode(1, startAtMs = 295_000)
        playUntil(305_000)
        assertTrue(adSkips(1).isEmpty())
        assertEquals(BreakOffer.ButtonOnly, h.engine.adBreak.value!!.offer)
        h.engine.skipAdBreak(1, 300_000)
        idle()
        assertEquals(391_500L, at())
    }

    @Test
    fun skipButtonModeOffersEverySoundBreakAndModeOffNone() {
        episode(sound(300_000, 391_500), sound(600_000, 700_000, BreakOffer.NextChime), mode = AdSkipMode.SkipButton)
        h.engine.playEpisode(1, startAtMs = 299_000)
        playUntil(301_000)
        assertEquals(BreakOffer.Skip, h.engine.adBreak.value!!.offer)
        h.store.setAdSkip(1, AdSkipConfig(AdSkipMode.Off))
        idle()
        assertNull(h.engine.adBreak.value)
        h.engine.sessionPlayer.seekTo(605_000)
        idle()
        playFor(2_000)
        assertNull(h.engine.adBreak.value)
        assertTrue(adSkips(1).isEmpty())
    }

    @Test
    fun aSoundBreakAtTheStartOfTheNextEpisodeIsKnownBeforeItStarts() {
        h.store.add(1, durationMs = 20_000, feedId = 1)
        h.store.add(2, durationMs = 1_200_000, feedId = 2, file = file("2.mp3"))
        h.store.setSoundBreaks(2, listOf(sound(0, 31_500)))
        h.store.setAdSkip(2, AdSkipConfig(AdSkipMode.AutoSkip))
        h.store.queue.value = listOf(1, 2)
        h.start()
        h.engine.playEpisode(1)
        untilEpisode(2)
        idle()
        assertTrue("episode 2 after its pre-roll: ${at()}", at() in 31_500..31_800)
        assertEquals(31_500L, adSkips(2).single().toMs)
    }

    @Test
    fun soundBreaksThatAppearWhilePlaybackIsInsideOneDontJump() {
        episode()
        h.engine.playEpisode(1, startAtMs = 300_000)
        playUntil(310_000)
        h.store.setSoundBreaks(1, listOf(sound(300_000, 391_500)))
        idle()
        playUntil(320_000)
        assertTrue("that break plays: ${at()}", adSkips(1).isEmpty())
        assertEquals("with Skip ad to skip it", 300_000L, h.engine.adBreak.value?.startMs)
    }

    @Test
    fun aBreakGoneBeforePlaybackReachesItIsNotSkipped() {
        // A correction raised the threshold, so the store's breaks changed.
        episode(sound(300_000, 391_500))
        h.engine.playEpisode(1, startAtMs = 280_000)
        playUntil(285_000)
        h.store.setSoundBreaks(1, emptyList())
        idle()
        playUntil(310_000)
        assertTrue(adSkips(1).isEmpty())
    }

    @Test
    fun chapterAndSoundBreaksSkipTogether() {
        h.store.add(1, durationMs = 1_200_000, file = file("1.mp3"))
        h.store.setChapters(1, listOf(Chapter(0, title = "Hello"), Chapter(300_000, title = "Sponsor"), Chapter(360_000, title = "Back")))
        h.store.setSoundBreaks(1, listOf(sound(355_000, 420_000)))
        h.store.setAdSkip(1, AdSkipConfig(AdSkipMode.AutoSkip))
        h.start()
        h.engine.playEpisode(1, startAtMs = 298_000)
        playUntil(420_000)
        assertEquals("one jump over both", listOf(420_000L), adSkips(1).map { it.toMs })
        // The sound made the skip longer, so its record names it: an Undo or "Not an ad" corrects it (PR #37 review).
        assertEquals(5L, h.store.adSkipRecords.single().templateId)
        assertEquals(listOf(5L), h.store.adSkipRecords.single().templateIds)
    }

    // --- Review of PR #37 ---

    @Test
    fun aStreamNeverUsesTheSoundBreaksOfItsDownload() {
        // The stream can carry other inserted ads than the download the sounds were found in.
        h.store.add(1, durationMs = 1_200_000)
        h.store.setSoundBreaks(1, listOf(sound(300_000, 391_500)))
        h.store.setAdSkip(1, AdSkipConfig(AdSkipMode.AutoSkip))
        h.start()
        h.engine.playEpisode(1, startAtMs = 295_000)
        playUntil(310_000)
        assertNull("no Skip ad either", h.engine.adBreak.value)
        assertNull("screens are told no download plays (no sound bands)", h.engine.playingDownloadOf.value)
        playUntil(392_000)
        assertTrue("played on: ${at()}", adSkips(1).isEmpty())
    }

    @Test
    fun aDownloadThatFinishesWhileItsStreamPlaysAddsItsSoundBreaksOnlyOnceTheFilePlays() {
        h.store.add(1, durationMs = 1_200_000)
        h.store.setAdSkip(1, AdSkipConfig(AdSkipMode.AutoSkip))
        h.start()
        h.engine.playEpisode(1, startAtMs = 280_000)
        playUntil(285_000)
        // The download finishes and is searched while the stream plays on (no switch mid-play).
        h.store.add(1, durationMs = 1_200_000, file = file("1.mp3"))
        h.store.setSoundBreaks(1, listOf(sound(300_000, 391_500), sound(600_000, 691_500)))
        idle()
        playUntil(310_000)
        assertTrue("the stream plays on: ${at()}", adSkips(1).isEmpty())
        assertNull(h.engine.adBreak.value)
        assertNull("the stream plays", h.engine.playingDownloadOf.value)
        // A pause switches to the file inside the first break: that break plays (no jump), with Skip ad.
        h.engine.sessionPlayer.pause()
        idle()
        assertTrue(1L to true in h.sources.created)
        assertEquals("screens are told the file plays", 1L, h.engine.playingDownloadOf.value)
        h.engine.sessionPlayer.play()
        idle()
        playUntil(320_000)
        assertTrue("no jump where the file took over: ${at()}", adSkips(1).isEmpty())
        assertEquals(300_000L, h.engine.adBreak.value?.startMs)
        // From the file, the next break is skipped by itself.
        playUntil(691_500)
        assertEquals(listOf(691_500L), adSkips(1).map { it.toMs })
    }

    @Test
    fun aFileThatFailsFallsBackToTheStreamWithoutItsSoundBreaks() {
        h.store.add(1, durationMs = 1_200_000, file = file("1.mp3"))
        h.store.setSoundBreaks(1, listOf(sound(300_000, 391_500)))
        h.store.setAdSkip(1, AdSkipConfig(AdSkipMode.AutoSkip))
        h.sources.brokenFiles += 1L
        h.start()
        h.engine.playEpisode(1, startAtMs = 295_000)
        idle()
        idle()
        h.advanceUntil { 1L to false in h.sources.created }
        playUntil(392_000)
        assertTrue(h.store.positionLog.any { it.cause == PositionCause.FallBackToStream })
        assertTrue("the stream plays on: ${at()}", adSkips(1).isEmpty())
        assertNull("screens are told the stream plays", h.engine.playingDownloadOf.value)
    }

    /** Episode 1 streams from its start; at 2 s it pauses and its finished download takes over. */
    private fun fileTakesOverEarly() {
        h.store.add(1, durationMs = 1_200_000)
        h.store.setAdSkip(1, AdSkipConfig(AdSkipMode.AutoSkip))
        h.start()
        h.engine.playEpisode(1)
        playUntil(2_000)
        h.engine.sessionPlayer.pause()
        idle()
    }

    private fun downloaded() {
        h.store.add(1, durationMs = 1_200_000, file = file("1.mp3"))
        idle()
        assertEquals("the file took over", 1L, h.engine.playingDownloadOf.value)
    }

    @Test
    fun aFileThatTakesOverInsideAPreRollInTheFirstSecondsPlaysIt() {
        fileTakesOverEarly()
        h.store.setSoundBreaks(1, listOf(sound(0, 31_500)))
        downloaded()
        assertTrue("within the grace for late chapters: ${at()}", at() in 1L until PlaybackEngine.LATE_START_GRACE_MS)
        assertEquals("Skip ad is offered", 0L, h.engine.adBreak.value?.startMs)
        h.engine.sessionPlayer.play()
        idle()
        playUntil(8_000)
        assertTrue("no jump where the file took over: ${at()}", adSkips(1).isEmpty())
        assertEquals(0L, h.engine.adBreak.value?.startMs)
    }

    @Test
    fun soundBreaksThatComeJustAfterTheFileTookOverDontJumpEither() {
        fileTakesOverEarly()
        downloaded()
        h.engine.sessionPlayer.play()
        idle()
        playUntil(3_000)
        // Room delivers the matches a moment after the file started playing.
        h.store.setSoundBreaks(1, listOf(sound(0, 31_500)))
        idle()
        assertTrue("within the grace for late chapters: ${at()}", at() < PlaybackEngine.LATE_START_GRACE_MS)
        playUntil(8_000)
        assertTrue("no jump: ${at()}", adSkips(1).isEmpty())
        assertEquals(0L, h.engine.adBreak.value?.startMs)
    }

    @Test
    fun aFileThatTakesOverBeforeTheEpisodeStartedStillSkipsItsPreRoll() {
        h.store.add(1, durationMs = 1_200_000)
        h.store.setAdSkip(1, AdSkipConfig(AdSkipMode.AutoSkip))
        h.store.queue.value = listOf(1)
        h.start()
        idle()
        assertEquals("waiting at its start", "1", h.player.currentMediaItem?.mediaId)
        assertEquals(0L, at())
        downloaded()
        h.store.setSoundBreaks(1, listOf(sound(0, 31_500)))
        idle()
        h.engine.sessionPlayer.play()
        playUntil(31_500)
        assertEquals(listOf(31_500L), adSkips(1).map { it.toMs })
    }

    @Test
    fun chaptersThatComeEarlyStillSkipTheirPreRollAfterTheFileTookOver() {
        fileTakesOverEarly()
        downloaded()
        h.engine.sessionPlayer.play()
        idle()
        h.store.setChapters(1, listOf(Chapter(0, title = "Sponsor"), Chapter(40_000, title = "Hello")))
        playUntil(40_000)
        assertEquals(listOf(40_000L), adSkips(1).map { it.toMs })
    }

    @Test
    fun aChapterPreRollWaitingToBeSkippedStillIsWhenTheFileTakesOver() {
        fileTakesOverEarly()
        // They came while paused in the first seconds, so the break is skipped when playback goes on, file or stream.
        h.store.setChapters(1, listOf(Chapter(0, title = "Sponsor"), Chapter(40_000, title = "Hello")))
        idle()
        downloaded()
        h.engine.sessionPlayer.play()
        playUntil(40_000)
        assertEquals(listOf(40_000L), adSkips(1).map { it.toMs })
    }

    @Test
    fun aSoundPreRollWhereTheFileTookOverPlaysThoughAChapterMarksItToo() {
        // PR #38 review: whichever comes first, the chapters or the sound breaks.
        fileTakesOverEarly()
        h.store.setChapters(1, listOf(Chapter(0, title = "Sponsor"), Chapter(40_000, title = "Hello")))
        idle()
        downloaded()
        h.store.setSoundBreaks(1, listOf(sound(0, 31_500)))
        idle()
        h.engine.sessionPlayer.play()
        idle()
        playUntil(8_000)
        assertTrue("no jump where the file took over: ${at()}", adSkips(1).isEmpty())
        assertEquals("with Skip ad", 0L, h.engine.adBreak.value?.startMs)
    }

    @Test
    fun aSoundThatOnlyOffersTheNextChimeLeavesAnEarlyChapterItsSkip() {
        fileTakesOverEarly()
        h.store.setChapters(1, listOf(Chapter(0, title = "Sponsor"), Chapter(40_000, title = "Hello")))
        h.store.setSoundBreaks(1, listOf(sound(0, 60_000, BreakOffer.NextChime)))
        downloaded()
        h.engine.sessionPlayer.play()
        playUntil(40_000)
        assertEquals(listOf(40_000L), adSkips(1).map { it.toMs })
    }

    @Test
    fun aCorrectionThatRemovesTheNextEpisodesPreRollIsFollowedBeforeItStarts() {
        h.store.add(1, durationMs = 60_000, feedId = 1)
        h.store.add(2, durationMs = 1_200_000, feedId = 2, file = file("2.mp3"))
        h.store.setSoundBreaks(2, listOf(sound(0, 31_500)))
        h.store.setAdSkip(2, AdSkipConfig(AdSkipMode.AutoSkip))
        h.store.queue.value = listOf(1, 2)
        h.store.soundBreaksLater = true
        h.start()
        h.engine.playEpisode(1)
        // Past the 98% mark, whose queue change reads episode 2's breaks again.
        playUntil(59_000)
        idle()
        // In episode 1's last second, an Undo elsewhere raises the sound's threshold: episode 2's pre-roll is gone.
        h.store.setSoundBreaks(2, emptyList())
        idle()
        untilEpisode(2)
        idle()
        assertTrue("episode 2 plays its start: ${at()}", adSkips(2).isEmpty())
        assertTrue(at() < 31_500)
    }
}
