/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** M2-S3: a show's intro and outro skips, and where they apply in an episode. */
class SkipRulesTest {
    @Test
    fun eachSkipIsHeldToZeroToFiveMinutes() {
        assertEquals(ShowSkips(0, 300), ShowSkips(-5, 10_000).normalized())
        assertEquals(ShowSkips(45, 0), ShowSkips(45, Int.MIN_VALUE).normalized())
        assertEquals(300, ShowSkips.MAX_SECONDS)
        assertEquals(30_000L, ShowSkips(30, 0).introMs)
        assertEquals(90_000L, ShowSkips(0, 90).outroMs)
        // Read from a backup that holds anything: still within range when used.
        assertEquals(300_000L, ShowSkips(9_999, 9_999).introMs)
        assertEquals(0L, ShowSkips(-1, -1).outroMs)
    }

    @Test
    fun theIntroEndsWhereTheEpisodeStartsInstead() {
        assertEquals(30_000L, SkipRules.introEnd(ShowSkips(30, 0), lengthMs = 3_600_000))
        assertEquals(30_000L, SkipRules.introEnd(ShowSkips(30, 60), lengthMs = 3_600_000))
    }

    @Test
    fun noIntroSkipWhenItIsOff() {
        assertNull(SkipRules.introEnd(ShowSkips(0, 60), lengthMs = 3_600_000))
        assertNull(SkipRules.introEnd(ShowSkips(), lengthMs = null))
    }

    @Test
    fun anIntroIsSkippedEvenWhenTheLengthIsUnknown() {
        assertEquals(45_000L, SkipRules.introEnd(ShowSkips(45, 60), lengthMs = null))
        assertEquals(45_000L, SkipRules.introEnd(ShowSkips(45, 60), lengthMs = 0))
    }

    @Test
    fun theOutroStartsItsLengthBeforeTheEnd() {
        assertEquals(3_540_000L, SkipRules.outroStart(ShowSkips(30, 60), lengthMs = 3_600_000))
        assertEquals(3_540_000L, SkipRules.outroStart(ShowSkips(0, 60), lengthMs = 3_600_000))
    }

    @Test
    fun noOutroSkipWhenItIsOffOrTheLengthIsUnknown() {
        assertNull(SkipRules.outroStart(ShowSkips(30, 0), lengthMs = 3_600_000))
        assertNull("a stream of unknown length has no known end", SkipRules.outroStart(ShowSkips(30, 60), lengthMs = null))
        assertNull(SkipRules.outroStart(ShowSkips(30, 60), lengthMs = 0))
        assertNull(SkipRules.outroStart(ShowSkips(30, 60), lengthMs = -1))
    }

    @Test
    fun windowsThatOverlapSkipNothing() {
        // A 80 s episode with 60 s skipped at each end: they overlap, so neither applies.
        val skips = ShowSkips(60, 60)
        assertNull(SkipRules.introEnd(skips, lengthMs = 80_000))
        assertNull(SkipRules.outroStart(skips, lengthMs = 80_000))
        // Touching windows leave nothing to hear: no skip either.
        assertNull(SkipRules.introEnd(skips, lengthMs = 120_000))
        assertNull(SkipRules.outroStart(skips, lengthMs = 120_000))
        // One second between them: both apply.
        assertEquals(60_000L, SkipRules.introEnd(skips, lengthMs = 121_000))
        assertEquals(61_000L, SkipRules.outroStart(skips, lengthMs = 121_000))
    }

    @Test
    fun aSkipLongerThanTheEpisodeSkipsNothing() {
        assertNull(SkipRules.introEnd(ShowSkips(60, 0), lengthMs = 50_000))
        assertNull(SkipRules.introEnd(ShowSkips(60, 0), lengthMs = 60_000))
        assertNull(SkipRules.outroStart(ShowSkips(0, 60), lengthMs = 50_000))
        assertNull(SkipRules.outroStart(ShowSkips(0, 60), lengthMs = 60_000))
    }
}
