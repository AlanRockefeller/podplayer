/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** M2-S2: the gain loudness levelling applies to a downloaded episode (target − measured, capped). */
class LoudnessGainTest {
    private fun gain(
        lufs: Double?,
        channels: Int = 2,
        enabled: Boolean = true,
        showOff: Boolean = false,
        offsetDb: Float = 0f,
    ): Float? = LoudnessGain.gainDb(lufs, channels, enabled = enabled, showOff = showOff, showOffsetDb = offsetDb)

    @Test
    fun theGainIsTheTargetMinusTheMeasurement() {
        assertEquals(-16.0, LoudnessGain.TARGET_LUFS, 0.0)
        assertEquals(6f, gain(-22.0)!!, 0.001f)
        assertEquals(0f, gain(-16.0)!!, 0.001f)
        assertEquals(-4f, gain(-12.0)!!, 0.001f)
    }

    @Test
    fun aBoostIsCappedAtTenDecibels() {
        assertEquals(10f, gain(-26.0)!!, 0.001f)
        assertEquals(10f, gain(-40.0)!!, 0.001f)
        assertEquals("the show's offset can't push past the cap", 10f, gain(-24.0, offsetDb = 6f)!!, 0.001f)
    }

    @Test
    fun aCutIsCappedTooSoAnAbsurdlyLoudFileIsntSilenced() {
        assertEquals(LoudnessGain.MAX_CUT_DB.toFloat(), gain(5.0)!!, 0.001f)
    }

    @Test
    fun monoCountsThreeDecibelsLouderBecauseThePhonePlaysItOnBothChannels() {
        // BS.1770 sums channels' energy, so the same voice measures 3 LU lower in a mono file than as dual-mono stereo.
        assertEquals(6f - 3.0103f, gain(-22.0, channels = 1)!!, 0.001f)
    }

    @Test
    fun theShowsOffsetIsAddedAndHeldToItsRange() {
        assertEquals(9f, gain(-22.0, offsetDb = 3f)!!, 0.001f)
        assertEquals(0f, gain(-22.0, offsetDb = -6f)!!, 0.001f)
        assertEquals("an offset past the range counts as its edge", 0f, gain(-22.0, offsetDb = -40f)!!, 0.001f)
        assertEquals("NaN counts as no offset", 6f, gain(-22.0, offsetDb = Float.NaN)!!, 0.001f)
        assertEquals(6f, LoudnessGain.clampOffset(Float.POSITIVE_INFINITY), 0f)
        assertEquals(0f, LoudnessGain.clampOffset(Float.NaN), 0f)
    }

    @Test
    fun noGainWithoutAUsableMeasurement() {
        assertNull("not measured, or every block gated out (silence)", gain(null))
        assertNull(gain(Double.NaN))
        assertNull(gain(Double.NEGATIVE_INFINITY))
        assertNull(gain(Double.POSITIVE_INFINITY))
        assertNull("below the absolute gate: not a real measurement", gain(-75.0))
        assertNull("louder than any real file", gain(12.0))
        assertNull("no channels", gain(-20.0, channels = 0))
    }

    @Test
    fun offEitherWayMeansNoGain() {
        assertNull("global switch off", gain(-22.0, enabled = false))
        assertNull("show set to Off", gain(-22.0, showOff = true))
    }
}
