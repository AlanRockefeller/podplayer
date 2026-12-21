/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** M2-S6: our FFT against hand-worked values and a direct DFT. */
class FftTest {
    /** X[k] = sum x[n] e^(-2 pi i k n / N), in doubles. */
    private fun dft(re: DoubleArray, im: DoubleArray): Pair<DoubleArray, DoubleArray> {
        val n = re.size
        val outRe = DoubleArray(n)
        val outIm = DoubleArray(n)
        for (k in 0 until n) for (t in 0 until n) {
            val a = -2 * PI * k * t / n
            outRe[k] += re[t] * cos(a) - im[t] * sin(a)
            outIm[k] += re[t] * sin(a) + im[t] * cos(a)
        }
        return outRe to outIm
    }

    @Test
    fun fourPointsByHand() {
        val re = floatArrayOf(1f, 2f, 3f, 4f)
        val im = FloatArray(4)
        ComplexFft(4).forward(re, im)
        // [10, -2+2i, -2, -2-2i]
        assertEquals(listOf(10f, -2f, -2f, -2f), re.toList())
        assertEquals(listOf(0f, 2f, 0f, -2f), im.toList())
    }

    @Test
    fun anImpulseIsFlatAndAConstantIsOneBin() {
        val re = FloatArray(16).also { it[0] = 1f }
        val im = FloatArray(16)
        ComplexFft(16).forward(re, im)
        re.forEach { assertEquals(1f, it, 1e-6f) }
        im.forEach { assertEquals(0f, it, 1e-6f) }
        val c = FloatArray(16) { 0.5f }
        val ci = FloatArray(16)
        ComplexFft(16).forward(c, ci)
        assertEquals(8f, c[0], 1e-5f)
        for (k in 1 until 16) assertEquals(0f, sqrt(c[k] * c[k] + ci[k] * ci[k]), 1e-5f)
    }

    @Test
    fun aComplexTransformMatchesTheDirectDft() {
        val random = Random(7)
        for (n in listOf(2, 8, 64, 256)) {
            val re = DoubleArray(n) { random.nextDouble(-1.0, 1.0) }
            val im = DoubleArray(n) { random.nextDouble(-1.0, 1.0) }
            val (er, ei) = dft(re, im)
            val fr = FloatArray(n) { re[it].toFloat() }
            val fi = FloatArray(n) { im[it].toFloat() }
            ComplexFft(n).forward(fr, fi)
            for (k in 0 until n) {
                assertEquals("n=$n re[$k]", er[k], fr[k].toDouble(), 1e-4 * n)
                assertEquals("n=$n im[$k]", ei[k], fi[k].toDouble(), 1e-4 * n)
            }
        }
    }

    @Test
    fun aRealTransformMatchesTheDirectDft() {
        val random = Random(11)
        for (n in listOf(4, 16, 512)) {
            val x = DoubleArray(n) { random.nextDouble(-1.0, 1.0) }
            val (er, ei) = dft(x, DoubleArray(n))
            val outRe = FloatArray(n / 2 + 1)
            val outIm = FloatArray(n / 2 + 1)
            val power = FloatArray(n / 2 + 1)
            val input = FloatArray(n) { x[it].toFloat() }
            val fft = RealFft(n)
            fft.spectrum(input, outRe, outIm)
            fft.power(input, power)
            for (k in 0..n / 2) {
                assertEquals("n=$n re[$k]", er[k], outRe[k].toDouble(), 1e-4 * n)
                assertEquals("n=$n im[$k]", ei[k], outIm[k].toDouble(), 1e-4 * n)
                assertEquals("n=$n power[$k]", er[k] * er[k] + ei[k] * ei[k], power[k].toDouble(), 1e-3 * n * n)
            }
        }
    }

    @Test
    fun aSineAtABinCentreIsHalfTheSizeThere() {
        val n = 512
        val input = FloatArray(n) { cos(2 * PI * 32 * it / n).toFloat() }
        val power = FloatArray(n / 2 + 1)
        RealFft(n).power(input, power)
        assertEquals(256.0, sqrt(power[32].toDouble()), 1e-3)
        for (k in power.indices) if (k != 32) assertEquals("bin $k", 0.0, sqrt(power[k].toDouble()), 1e-3)
    }

    @Test
    fun sizesMustBePowersOfTwo() {
        assertThrows(IllegalArgumentException::class.java) { ComplexFft(12) }
        assertThrows(IllegalArgumentException::class.java) { ComplexFft(1) }
        assertThrows(IllegalArgumentException::class.java) { RealFft(2) }
    }
}
