/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** M2-S6: the mel scale and filter bank against reference values, and the streamed log-mel frames. */
class LogMelTest {
    private val bank = LogMelSpectrogram.BANK

    @Test
    fun theHtkMelScaleAtKnownPoints() {
        assertEquals(0.0, MelScale.hzToMel(0.0), 1e-9)
        // 2595 log10(1 + 700/700) = 2595 log10(2)
        assertEquals(781.1731, MelScale.hzToMel(700.0), 1e-3)
        assertEquals(999.9855, MelScale.hzToMel(1_000.0), 1e-3)
        assertEquals(2_840.0230, MelScale.hzToMel(8_000.0), 1e-3)
        for (hz in listOf(55.0, 440.0, 3_000.0, 7_600.0)) assertEquals(hz, MelScale.melToHz(MelScale.hzToMel(hz)), 1e-6)
    }

    @Test
    fun bandsAreEquallySpacedInMelBetweenTheirLimits() {
        val edges = bank.edgesHz
        assertEquals(LogMelSpectrogram.BANDS + 2, edges.size)
        assertEquals(100.0, edges.first(), 1e-9)
        assertEquals(7_600.0, edges.last(), 1e-6)
        val mels = edges.map { MelScale.hzToMel(it) }
        val step = mels[1] - mels[0]
        for (i in 1 until mels.size) assertEquals(step, mels[i] - mels[i - 1], 1e-6)
        // Reference values worked out separately (Python, the same formula): band 0 peaks at 158.771 Hz, band 13 at
        // 1,458.317 Hz, band 15 at 1,787.083 Hz.
        assertEquals(158.771, edges[1], 1e-3)
        assertEquals(1_458.317, edges[14], 1e-3)
        assertEquals(1_787.083, edges[16], 1e-3)
    }

    @Test
    fun eachBandIsATriangleThatPeaksAtItsCentre() {
        val binHz = 16_000.0 / 512
        for (b in 0 until bank.bands) {
            val weights = (0..256).map { bank.weight(b, it) }
            assertTrue("band $b has weights", weights.any { it > 0f })
            assertTrue(weights.all { it in 0f..1f })
            val peak = weights.indices.maxBy { weights[it] }
            assertEquals("band $b peaks at the bin nearest its centre", bank.edgesHz[b + 1], peak * binHz, binHz)
            // Rises to the peak, then falls.
            for (k in 1..peak) assertTrue(weights[k] >= weights[k - 1])
            for (k in peak + 1..256) assertTrue(weights[k] <= weights[k - 1])
            assertEquals("nothing below its left edge", 0f, bank.weight(b, (bank.edgesHz[b] / binHz).toInt()), 1e-6f)
        }
    }

    @Test
    fun neighbouringBandsAddUpToOneBetweenTheirCentres() {
        val binHz = 16_000.0 / 512
        for (b in 0 until bank.bands - 1) {
            for (k in 0..256) {
                val f = k * binHz
                if (f > bank.edgesHz[b + 1] && f < bank.edgesHz[b + 2]) {
                    assertEquals("bin $k", 1f, bank.weight(b, k) + bank.weight(b + 1, k), 1e-5f)
                }
            }
        }
    }

    @Test
    fun aToneLandsInTheBandAroundIt() {
        val pcm = FloatArray(16_000) { (0.5 * sin(2 * PI * 1_458.0 * it / 16_000)).toFloat() }
        val frames = LogMelSpectrogram.of(pcm)
        assertEquals(LogMelSpectrogram.framesFor(16_000), frames.size)
        assertEquals(49, frames.size)
        val middle = frames[frames.size / 2]
        assertEquals("band 13 is centred on 1,458 Hz", 13, middle.indices.maxBy { middle[it] })
    }

    @Test
    fun silenceIsTheFloorInEveryBand() {
        val frames = LogMelSpectrogram.of(FloatArray(4_000))
        val floor = ln(LogMelSpectrogram.FLOOR.toDouble()).toFloat()
        frames.forEach { f -> f.forEach { assertEquals(floor, it, 1e-4f) } }
    }

    @Test
    fun framesDontDependOnHowTheStreamIsCut() {
        val random = Random(3)
        val pcm = FloatArray(20_000) { random.nextFloat() * 2 - 1 }
        val whole = LogMelSpectrogram.of(pcm)
        val pieces = ArrayList<FloatArray>()
        val s = LogMelSpectrogram { pieces += it }
        var i = 0
        var n = 1
        while (i < pcm.size) {
            val len = minOf(n, pcm.size - i)
            s.add(pcm.copyOfRange(i, i + len), len)
            i += len
            n = n * 3 % 997 + 1
        }
        assertEquals(whole.size, pieces.size)
        for (k in whole.indices) assertArrayEquals(whole[k], pieces[k], 0f)
        assertEquals(whole.size.toLong(), s.frames)
    }

    @Test
    fun badSamplesAreHeldInRange() {
        val pcm = FloatArray(1_024) { if (it % 2 == 0) Float.NaN else Float.POSITIVE_INFINITY }
        LogMelSpectrogram.of(pcm).forEach { f -> f.forEach { assertTrue(it.isFinite()) } }
    }
}
