/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SPEC §10 (owner, 2026-11-15): reaching 98% of an episode counts as played. */
class PlayedRuleTest {
    @Test
    fun ninetyEightPercentIsTheBoundary() {
        assertFalse(PlaybackRecord.countsAsPlayed(97_999, 100_000))
        assertTrue(PlaybackRecord.countsAsPlayed(98_000, 100_000))
        assertTrue(PlaybackRecord.countsAsPlayed(100_000, 100_000))
        assertTrue("past the end still counts", PlaybackRecord.countsAsPlayed(120_000, 100_000))
    }

    @Test
    fun anUnknownOrZeroLengthNeverCounts() {
        assertFalse(PlaybackRecord.countsAsPlayed(5_000, null))
        assertFalse(PlaybackRecord.countsAsPlayed(0, 0))
        assertFalse(PlaybackRecord.countsAsPlayed(5_000, -1))
    }

    /**
     * Where Play picks an episode up (PLAY-3; owner, 2026-12-24). Marking played sets the position to 0, so a played
     * episode with a place before 98% is being played again; at the end, or with no length to tell, it starts over.
     */
    @Test
    fun aReplayKeepsItsPlaceAndAFinishedEpisodeStartsOver() {
        fun resume(positionMs: Long, durationMs: Long?, played: Boolean) = PlaybackRecord(1, positionMs, durationMs, played, 0).resumeMs
        assertEquals("a replay", 1_636_836L, resume(1_636_836, 2_230_778, played = true))
        assertEquals("just marked", 0L, resume(0, 2_230_778, played = true))
        assertEquals("played to the end", 0L, resume(1_953_413, 1_953_405, played = true))
        assertEquals("past 98%", 0L, resume(98_000, 100_000, played = true))
        assertEquals("just before", 97_999L, resume(97_999, 100_000, played = true))
        assertEquals("no length", 0L, resume(5_000, null, played = true))
        assertEquals("a length that can't be", 0L, resume(5_000, 0, played = true))
        assertEquals("not played", 5_000L, resume(5_000, null, played = false))
        assertEquals("not played, near the end", 99_000L, resume(99_000, 100_000, played = false))
    }

    /**
     * The length the rules, the playback engine and the player screen all use (CodeRabbit review, PR #31): the longer
     * of the player's and the library's, ignoring one that isn't positive.
     */
    @Test
    fun theLengthForRulesIsTheLongerKnownOne() {
        assertEquals(1_800_000L, PlaybackRecord.lengthForRules(1_200_000, 1_800_000))
        assertEquals(2_400_000L, PlaybackRecord.lengthForRules(2_400_000, 1_800_000))
        assertEquals(1_200_000L, PlaybackRecord.lengthForRules(1_200_000, null))
        assertEquals(1_800_000L, PlaybackRecord.lengthForRules(null, 1_800_000))
        assertEquals(1_800_000L, PlaybackRecord.lengthForRules(0, 1_800_000))
        assertEquals(1_200_000L, PlaybackRecord.lengthForRules(1_200_000, -5))
        assertNull(PlaybackRecord.lengthForRules(null, null))
        assertNull(PlaybackRecord.lengthForRules(0, 0))
    }
}
