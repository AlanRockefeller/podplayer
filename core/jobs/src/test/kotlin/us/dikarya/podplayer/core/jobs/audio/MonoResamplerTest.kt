/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** M2-S2: the 16 kHz mono stream sound templates (M2-S6) are matched on, derived from the decoded PCM. */
class MonoResamplerTest {
    private fun resample(rate: Int, channels: Int, signal: FloatArray, chunk: Int = 1000): FloatArray {
        val out = ArrayList<Float>()
        val r = MonoResampler(rate, channels)
        val frames = signal.size / channels
        var at = 0
        while (at < frames) {
            val n = minOf(chunk, frames - at)
            r.add(signal.copyOfRange(at * channels, (at + n) * channels), n) { block, count -> for (i in 0 until count) out += block[i] }
            at += n
        }
        r.finish { block, count -> for (i in 0 until count) out += block[i] }
        return out.toFloatArray()
    }

    private fun rms(x: FloatArray, from: Int, to: Int): Double = sqrt((from until to).sumOf { x[it].toDouble() * x[it] } / (to - from))

    private fun zeroCrossings(x: FloatArray, from: Int, to: Int): Int = (from + 1 until to).count { (x[it - 1] < 0) != (x[it] < 0) }

    @Test
    fun aToneKeepsItsPitchAndLevel() {
        // 44,099 Hz has 16,000 filter phases: the interpolated path.
        for ((rate, channels) in listOf(44_100 to 2, 48_000 to 1, 22_050 to 2, 8_000 to 1, 44_099 to 1)) {
            val out = resample(rate, channels, TestSignals.sine(rate, channels, 2.0, -6.0, hz = 1000.0))
            assertEquals("length at $rate Hz", 32_000.0, out.size.toDouble(), 2.0)
            // Away from the edges: 1 kHz at 16 kHz is 2 crossings per 16 samples, and the RMS of a −6 dBFS sine.
            val crossings = zeroCrossings(out, 4000, 28_000)
            assertEquals("pitch at $rate Hz", 3000.0, crossings.toDouble(), 3.0)
            assertEquals("level at $rate Hz", TestSignals.amplitude(-6.0) / sqrt(2.0), rms(out, 4000, 28_000), 0.01)
        }
    }

    @Test
    fun soundAboveEightKilohertzIsFilteredOut() {
        val out = resample(44_100, 1, TestSignals.sine(44_100, 1, 2.0, 0.0, hz = 11_000.0))
        val db = 20 * log10(rms(out, 4000, 28_000) / (1 / sqrt(2.0)))
        assertTrue("11 kHz must not fold back into the 16 kHz stream: $db dB", db < -40)
    }

    @Test
    fun channelsAreAveraged() {
        val left = TestSignals.sine(48_000, 1, 1.0, -6.0)
        val stereo = FloatArray(left.size * 2)
        for (i in left.indices) stereo[i * 2] = left[i]
        val out = resample(48_000, 2, stereo)
        assertEquals(TestSignals.amplitude(-12.0) / sqrt(2.0), rms(out, 2000, 14_000), 0.01)
    }

    @Test
    fun sixteenKilohertzMonoPassesThroughUnchanged() {
        val input = TestSignals.sine(16_000, 1, 1.0, -6.0, hz = 440.0)
        val out = resample(16_000, 1, input)
        assertEquals(input.size, out.size)
        for (i in 100 until input.size - 100) assertTrue(abs(input[i] - out[i]) < 1e-3f)
    }

    @Test
    fun theOutputIsTheFiltersWhateverTheBlocks() {
        // Worked out here straight from the definition: the average of the channels through the same Kaiser-windowed sinc.
        val random = Random(5)
        for ((rate, channels) in listOf(44_100 to 2, 48_000 to 1, 24_000 to 6, 11_025 to 2, 16_000 to 2)) {
            val frames = rate / 4
            val signal = FloatArray(frames * channels) { random.nextFloat() - 0.5f }
            val mono = DoubleArray(frames) { f -> (0 until channels).sumOf { signal[f * channels + it].toDouble() } / channels }
            val out = resample(rate, channels, signal)
            for (n in out.indices step 37) {
                val expected = if (rate == 16_000) mono[n] else sinc(mono, rate, n * rate / 16_000.0)
                assertEquals("sample $n at $rate Hz", expected, out[n].toDouble(), 2e-4)
            }
            for (chunk in listOf(1, 7, 4_096, 9_999)) {
                val other = resample(rate, channels, signal, chunk)
                assertTrue("$rate Hz in blocks of $chunk", out.contentEquals(other))
            }
        }
    }

    private fun sinc(mono: DoubleArray, rate: Int, at: Double): Double {
        val cutoff = if (rate > 16_000) 0.92 * 16_000 / rate else 1.0
        val half = (16 / cutoff).toInt() + 1
        fun bessel(x: Double): Double {
            var sum = 1.0
            var term = 1.0
            for (k in 1..60) {
                term *= (x / (2 * k)) * (x / (2 * k))
                sum += term
            }
            return sum
        }
        var acc = 0.0
        for (i in (at - half).toInt()..(at + half).toInt() + 1) {
            val d = abs(i - at)
            if (i !in mono.indices || d >= half) continue
            val t = PI * cutoff * d
            acc += mono[i] * cutoff * (if (t == 0.0) 1.0 else sin(t) / t) * bessel(8.0 * sqrt(1 - (d / half) * (d / half))) / bessel(8.0)
        }
        return acc
    }

    @Test
    fun nonFiniteSamplesBecomeSilenceNotNaN() {
        val input = TestSignals.sine(44_100, 1, 1.0, -6.0)
        input[500] = Float.NaN
        input[600] = Float.POSITIVE_INFINITY
        val out = resample(44_100, 1, input)
        assertTrue(out.all { it.isFinite() && abs(it) <= 2f })
    }
}
