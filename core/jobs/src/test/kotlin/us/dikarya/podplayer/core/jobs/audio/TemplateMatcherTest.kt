/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import us.dikarya.podplayer.core.jobs.audio.SoundFixtures as F
import us.dikarya.podplayer.core.model.SoundTemplateRules

/**
 * M2-S6: matching a taught sound in synthetic episodes. The sound is cut from one episode (with that episode's own
 * background under and around it, as the owner's trim would be) and found in others: a speech-like bed with a pause
 * where the chime plays, at different volumes and small speed changes, and never where it doesn't play.
 */
class TemplateMatcherTest {
    private val threshold = SoundTemplateRules.MATCH_THRESHOLD
    private val chime = F.chime()

    /** Speech with a pause in the talk around each of [pauses], over quiet noise. */
    private fun bed(seconds: Double, seed: Int, vararg pauses: Double): FloatArray = F.talkWithPauses(seconds, seed, *pauses)

    /** The owner's trim in the first episode: from 0.1 s before the chime to 0.1 s after its 1.5 s. */
    private val taught: TemplatePatch = run {
        val first = F.mixIn(bed(30.0, 1, 10.0), chime, 10.0)
        TemplatePatch.of(1, F.slice(first, 9.9, 11.6))!!
    }

    /** Where the sound starts in an episode whose chime starts at [chimeAt] seconds, in frames. */
    private fun expectedFrame(chimeAt: Double) = ((chimeAt - 0.1) * 1000 / LogMelSpectrogram.HOP_MS)

    private fun assertFoundAt(matches: List<FrameMatch>, vararg chimeAt: Double, minScore: Float = threshold) {
        assertEquals(matches.toString(), chimeAt.size, matches.size)
        for ((m, at) in matches.zip(chimeAt.toList())) {
            // Within two frames (40 ms) of where it was put.
            assertEquals("chime at $at: $matches", expectedFrame(at), m.frame.toDouble(), 2.0)
            assertTrue("chime at $at scored ${m.score}", m.score >= minScore)
        }
    }

    @Test
    fun everyPlayingOfTheChimeIsFoundAtItsPlace() {
        var episode = bed(120.0, 3, 20.007, 61.53, 100.0)
        for (at in listOf(20.007, 61.53, 100.0)) episode = F.mixIn(episode, chime, at)
        val (matches) = F.match(episode, threshold, taught)
        assertFoundAt(matches, 20.007, 61.53, 100.0, minScore = 0.9f)
        assertTrue(matches.all { it.templateId == 1L })
    }

    @Test
    fun aQuieterOrLouderChimeIsFound() {
        for (gain in listOf(0.2, 0.5, 2.0)) {
            val episode = F.mixIn(bed(60.0, 4, 30.0), chime, 30.0, gain)
            val (matches) = F.match(episode, threshold, taught)
            assertFoundAt(matches, 30.0, minScore = 0.85f)
        }
    }

    @Test
    fun aWholeEpisodeAtAnotherLevelScoresTheSame() {
        val episode = F.mixIn(bed(60.0, 5, 30.0), chime, 30.0)
        val (normal) = F.match(episode, threshold, taught)
        val (quiet) = F.match(F.scale(episode, 0.05), threshold, taught)
        assertFoundAt(normal, 30.0, minScore = 0.9f)
        assertFoundAt(quiet, 30.0, minScore = 0.9f)
        assertEquals(normal.single().score, quiet.single().score, 0.03f)
    }

    @Test
    fun smallSpeedChangesStillMatch() {
        for (factor in listOf(0.97, 0.98, 1.02, 1.03)) {
            val episode = F.mixIn(bed(60.0, 6, 30.0), F.speed(chime, factor), 30.0)
            val (matches) = F.match(episode, threshold, taught)
            assertFoundAt(matches, 30.0, minScore = 0.8f)
        }
    }

    @Test
    fun aChimeOverTalkingIsFoundWhenItStandsOut() {
        val episode = F.mixIn(F.add(F.speechLike(60.0, 0.3, 7), F.noise(60.0, 0.01, 107)), chime, 30.0, 2.0)
        val (matches) = F.match(episode, threshold, taught)
        assertFoundAt(matches, 30.0)
    }

    @Test
    fun nothingMatchesWhereTheChimeDoesntPlay() {
        val episodes = mapOf(
            "talk with pauses" to bed(120.0, 8, 30.0, 70.0),
            "another chime in a pause" to F.mixIn(bed(60.0, 9, 30.0), F.otherChime(), 30.0),
            "noise" to F.noise(60.0, 0.1, 10),
            "silence" to FloatArray(F.RATE * 30),
        )
        for ((name, episode) in episodes) {
            val (matches) = F.match(episode, threshold, taught)
            assertEquals(name, emptyList<FrameMatch>(), matches)
            val (all) = F.match(episode, 0.01f, taught)
            val best = all.maxOfOrNull { it.score } ?: 0f
            assertTrue("$name: best score $best", best < 0.45f)
        }
    }

    @Test
    fun aLooseTrimWithTalkAroundTheChimeStillWorks() {
        val first = F.mixIn(bed(30.0, 1, 10.0), chime, 10.0)
        val loose = TemplatePatch.of(2, F.slice(first, 9.0, 12.5))!!
        val episode = F.mixIn(bed(90.0, 11, 45.0), chime, 45.0)
        val (matches) = F.match(episode, threshold, loose)
        assertEquals(1, matches.size)
        assertEquals((45.0 - 1.0) * 50, matches.single().frame.toDouble(), 2.0)
        val (none) = F.match(bed(90.0, 12, 45.0), threshold, loose)
        assertEquals(emptyList<FrameMatch>(), none)
    }

    @Test
    fun twoSoundsAreEachFoundOnlyWhereTheyPlay() {
        val other = TemplatePatch.of(2, F.slice(F.mixIn(bed(30.0, 13, 10.0), F.otherChime(), 10.0), 9.9, 11.6))!!
        var episode = bed(90.0, 14, 20.0, 60.0)
        episode = F.mixIn(episode, chime, 20.0)
        episode = F.mixIn(episode, F.otherChime(), 60.0)
        val (matches) = F.match(episode, threshold, taught, other)
        assertEquals(matches.toString(), 2, matches.size)
        assertEquals(expectedFrame(20.0), matches.single { it.templateId == 1L }.frame.toDouble(), 2.0)
        assertEquals(expectedFrame(60.0), matches.single { it.templateId == 2L }.frame.toDouble(), 2.0)
    }

    @Test
    fun aSoundEverywhereKeepsOnlyTheBestMatches() {
        // 150 chimes 2 s apart, louder and louder: the 100 kept are the best-scoring, in time order.
        var episode = F.noise(310.0, 0.01, 15)
        for (i in 0 until 150) episode = F.mixIn(episode, chime, 1.0 + 2.0 * i, 0.02 + i * 0.01)
        val (matches) = F.match(episode, 0.3f, taught, maxMatches = 100)
        assertEquals(100, matches.size)
        assertEquals(matches.sortedBy { it.frame }, matches)
        val (all) = F.match(episode, 0.3f, taught, maxMatches = 1_000)
        assertEquals(all.sortedByDescending { it.score }.take(100).map { it.frame }.sorted(), matches.map { it.frame })
    }

    @Test
    fun oneSoundIsOneMatchAndMatchesAreNeverCloserThanItsLength() {
        var episode = F.noise(60.0, 0.01, 16)
        for (at in listOf(10.0, 12.0, 30.0)) episode = F.mixIn(episode, chime, at)
        val (matches) = F.match(episode, threshold, taught)
        for ((a, b) in matches.zipWithNext()) assertTrue(b.frame - a.frame >= taught.frameCount)
        assertTrue(matches.any { kotlin.math.abs(it.frame - expectedFrame(30.0)) <= 2 })
    }

    @Test
    fun theWorkIsOneDotProductPerFrameAndSound() {
        // Counted, not timed: (frames - sound frames + 1) positions, each sound frames x bands multiply-adds.
        val episode = F.noise(60.0, 0.1, 17)
        val (_, matcher) = F.match(episode, threshold, taught)
        val frames = LogMelSpectrogram.framesFor(episode.size).toLong()
        assertEquals(frames, matcher.frames)
        val perPosition = taught.frameCount.toLong() * LogMelSpectrogram.BANDS
        assertEquals((frames - taught.frameCount + 1) * perPosition, matcher.multiplyAdds)
        // The ROADMAP budget's share: a 4 s sound over an hour is about 1.15 billion multiply-adds.
        val longest = LogMelSpectrogram.framesFor(SoundTemplateRules.MAX_SAMPLES).toLong()
        val hour = 3_600_000L / LogMelSpectrogram.HOP_MS
        assertTrue((hour - longest + 1) * longest * LogMelSpectrogram.BANDS < 1_200_000_000L)
    }

    @Test
    fun silenceSkipsTheWork() {
        val (_, matcher) = F.match(FloatArray(F.RATE * 20), threshold, taught)
        assertEquals(0L, matcher.multiplyAdds)
    }

    @Test
    fun aSilentOrTooShortSoundIsNoPatch() {
        assertNull(TemplatePatch.of(1, FloatArray(3_000)))
        val silent = TemplatePatch.of(1, FloatArray(F.RATE))!!
        assertFalse(silent.matchable)
        val (matches) = F.match(F.mixIn(bed(30.0, 18, 10.0), chime, 10.0), 0.01f, silent)
        assertEquals(emptyList<FrameMatch>(), matches)
    }

    @Test
    fun aFourSecondSoundHasItsFramesAndLength() {
        val patch = TemplatePatch.of(3, FloatArray(SoundTemplateRules.MAX_SAMPLES) { (it % 50) / 50f })!!
        assertEquals(199, patch.frameCount)
        assertEquals(4_000L, patch.lengthMs)
    }
}
