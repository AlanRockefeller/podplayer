/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import kotlin.math.log10
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M2-S2: integrated loudness by ITU-R BS.1770-4 with EBU R128 gating, against reference signals (EBU Tech 3341's
 * level and gating cases, built in code) within ±0.5 LU as M2.md asks; most land within 0.1.
 */
class LoudnessMeterTest {
    private fun measure(rate: Int, channels: Int, signal: FloatArray, chunk: Int = 4096): LoudnessMeter {
        val meter = LoudnessMeter(rate, channels)
        val frames = signal.size / channels
        var at = 0
        // Fed in odd-sized pieces, as decoders hand them over.
        while (at < frames) {
            val n = minOf(chunk, frames - at)
            meter.add(signal.copyOfRange(at * channels, (at + n) * channels), n)
            at += n
        }
        return meter
    }

    private fun assertLufs(expected: Double, meter: LoudnessMeter, tolerance: Double = 0.1) {
        val lufs = meter.integratedLufs() ?: throw AssertionError("no value")
        assertEquals(expected, lufs, tolerance)
    }

    @Test
    fun kWeightingAt48kHzMatchesTheStandardsCoefficients() {
        val (shelf, highPass) = LoudnessMeter.kWeighting(48_000)
        // BS.1770-4 Table 1 and Table 2.
        assertEquals(1.53512485958697, shelf.b0, 1e-9)
        assertEquals(-2.69169618940638, shelf.b1, 1e-9)
        assertEquals(1.19839281085285, shelf.b2, 1e-9)
        assertEquals(-1.69065929318241, shelf.a1, 1e-9)
        assertEquals(0.73248077421585, shelf.a2, 1e-9)
        assertEquals(1.0, highPass.b0, 1e-12)
        assertEquals(-2.0, highPass.b1, 1e-12)
        assertEquals(1.0, highPass.b2, 1e-12)
        assertEquals(-1.99004745483398, highPass.a1, 1e-9)
        assertEquals(0.99007225036621, highPass.a2, 1e-9)
    }

    @Test
    fun stereoSineAtMinus23DbfsIsMinus23Lufs() {
        // Tech 3341 case 1.
        assertLufs(-23.0, measure(48_000, 2, TestSignals.sine(48_000, 2, 20.0, -23.0)))
        // Case 2.
        assertLufs(-33.0, measure(48_000, 2, TestSignals.sine(48_000, 2, 20.0, -33.0)))
    }

    @Test
    fun otherSampleRatesGetTheirOwnFilters() {
        for (rate in listOf(44_100, 32_000, 22_050, 16_000, 11_025, 8_000)) {
            assertLufs(-23.0, measure(rate, 2, TestSignals.sine(rate, 2, 20.0, -23.0)), tolerance = 0.3)
        }
        assertLufs(-23.0, measure(96_000, 2, TestSignals.sine(96_000, 2, 10.0, -23.0)))
    }

    @Test
    fun monoIsOneChannelsEnergy() {
        assertLufs(-26.01, measure(44_100, 1, TestSignals.sine(44_100, 1, 20.0, -23.0)))
    }

    @Test
    fun oppositePhaseChannelsDontCancel() {
        // A mono downmix of these would be silence; BS.1770 weights and sums each channel's energy.
        assertLufs(-23.0, measure(48_000, 2, TestSignals.sine(48_000, 2, 20.0, -23.0, invert = setOf(1))))
    }

    @Test
    fun theRelativeGateDropsQuietParts() {
        // Tech 3341 case 3: 10 s at −36, 60 s at −23, 10 s at −36 dBFS.
        assertLufs(-23.0, measure(48_000, 2, TestSignals.sequence(48_000, 2, 10.0 to -36.0, 60.0 to -23.0, 10.0 to -36.0)))
        // Case 4: −72, −36, −23, −36, −72.
        val case4 = TestSignals.sequence(48_000, 2, 10.0 to -72.0, 10.0 to -36.0, 60.0 to -23.0, 10.0 to -36.0, 10.0 to -72.0)
        assertLufs(-23.0, measure(48_000, 2, case4))
    }

    @Test
    fun theAbsoluteGateDropsSilence() {
        // Silence around a tone doesn't pull the value down (Tech 3341 case 5-style: gated silence).
        val rate = 48_000
        val tone = TestSignals.sine(rate, 2, 20.0, -20.0)
        val quiet = TestSignals.silence(rate, 2, 30.0)
        assertLufs(-20.0, measure(rate, 2, quiet + tone + quiet))
    }

    @Test
    fun allSilenceHasNoValueNotMinusInfinity() {
        assertNull(measure(48_000, 2, TestSignals.silence(48_000, 2, 10.0)).integratedLufs())
        assertNull("below the absolute gate", measure(48_000, 2, TestSignals.sine(48_000, 2, 10.0, -80.0)).integratedLufs())
        assertNull("shorter than one 400 ms block", measure(48_000, 2, TestSignals.sine(48_000, 2, 0.3, -20.0)).integratedLufs())
        assertNull("nothing at all", LoudnessMeter(48_000, 2).integratedLufs())
    }

    @Test
    fun surroundChannelsAreWeightedAndLfeLeftOut() {
        val rate = 48_000
        // 5.1 in Android's order: FL FR FC LFE BL BR. A tone on the LFE alone measures nothing.
        val lfeOnly = FloatArray(rate * 10 * 6)
        val tone = TestSignals.sine(rate, 1, 10.0, -20.0)
        for (i in tone.indices) lfeOnly[i * 6 + 3] = tone[i]
        assertNull(measure(rate, 6, lfeOnly).integratedLufs())
        // On a surround channel it counts 1.41 times (+1.5 dB).
        val surround = FloatArray(rate * 10 * 6)
        for (i in tone.indices) surround[i * 6 + 4] = tone[i]
        assertLufs(-23.01 + 1.49, measure(rate, 6, surround))
    }

    @Test
    fun theSamplePeakIsKept() {
        val meter = measure(48_000, 2, TestSignals.sine(48_000, 2, 2.0, -6.0))
        assertEquals(TestSignals.amplitude(-6.0), meter.samplePeak.toDouble(), 1e-3)
        assertEquals(96_000L, meter.frames)
    }

    @Test
    fun aFormatChangeKeepsTheBlocksMeasuredSoFar() {
        val meter = LoudnessMeter(44_100, 2)
        val first = TestSignals.sine(44_100, 2, 20.0, -20.0)
        meter.add(first, first.size / 2)
        meter.reconfigure(48_000, 1)
        val second = TestSignals.sine(48_000, 1, 20.0, -23.0)
        meter.add(second, second.size)
        // −20 LUFS, then −26 LUFS (mono −23 dBFS), 20 s each: both pass the relative gate (about −32 LU), so the result
        // is their energy mean, −22.0 LUFS. Dropping either half gives −26 or −20.
        val expected = 10 * log10((10.0.pow(-20.0 / 10) + 10.0.pow(-26.01 / 10)) / 2)
        assertLufs(expected, meter, tolerance = 0.15)
    }

    @Test
    fun hostileSamplesDontPoisonTheResult() {
        val rate = 48_000
        val signal = TestSignals.sine(rate, 2, 20.0, -23.0)
        signal[1000] = Float.NaN
        signal[2000] = Float.POSITIVE_INFINITY
        signal[3000] = 1e30f
        val lufs = measure(rate, 2, signal).integratedLufs()
        assertTrue("finite: $lufs", lufs != null && lufs.isFinite())
        assertEquals(-23.0, lufs!!, 0.5)
    }

    @Test(expected = IllegalArgumentException::class)
    fun aSillyFormatIsRefused() {
        LoudnessMeter(0, 2)
    }
}
