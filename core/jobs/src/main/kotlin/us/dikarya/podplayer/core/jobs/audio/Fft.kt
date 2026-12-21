/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * An in-place radix-2 complex FFT of a fixed power-of-two [size] (M2-S6: our own, plain Kotlin, no native code). Tables
 * are worked out once; [forward] allocates nothing. Forward transform, no scaling: X[k] = sum x[n] e^(-2 pi i k n / N).
 */
class ComplexFft(val size: Int) {
    init {
        require(size >= 2 && size and (size - 1) == 0) { "size must be a power of two" }
    }

    private val cosTable = FloatArray(size / 2) { cos(2 * PI * it / size).toFloat() }
    private val sinTable = FloatArray(size / 2) { (-sin(2 * PI * it / size)).toFloat() }
    private val reversed = IntArray(size).also { rev ->
        val bits = Integer.numberOfTrailingZeros(size)
        for (i in 0 until size) rev[i] = Integer.reverse(i) ushr (32 - bits)
    }

    fun forward(re: FloatArray, im: FloatArray) {
        require(re.size >= size && im.size >= size)
        for (i in 0 until size) {
            val j = reversed[i]
            if (j > i) {
                val tr = re[i]
                re[i] = re[j]
                re[j] = tr
                val ti = im[i]
                im[i] = im[j]
                im[j] = ti
            }
        }
        var half = 1
        while (half < size) {
            val step = size / (half * 2)
            var start = 0
            while (start < size) {
                var k = 0
                for (j in start until start + half) {
                    val wr = cosTable[k]
                    val wi = sinTable[k]
                    val l = j + half
                    val xr = re[l] * wr - im[l] * wi
                    val xi = re[l] * wi + im[l] * wr
                    re[l] = re[j] - xr
                    im[l] = im[j] - xi
                    re[j] += xr
                    im[j] += xi
                    k += step
                }
                start += half * 2
            }
            half *= 2
        }
    }
}

/**
 * The spectrum of a real signal of [size] samples through a complex FFT of half that size (even samples as the real
 * part, odd as the imaginary, then split), so a frame costs about half a full complex transform.
 */
class RealFft(val size: Int) {
    init {
        require(size >= 4 && size and (size - 1) == 0) { "size must be a power of two, at least 4" }
    }

    private val half = size / 2
    private val fft = ComplexFft(half)
    private val zr = FloatArray(half)
    private val zi = FloatArray(half)
    private val wr = FloatArray(half) { cos(2 * PI * it / size).toFloat() }
    private val wi = FloatArray(half) { (-sin(2 * PI * it / size)).toFloat() }

    /** Bins 0..size/2 of the spectrum of [input] (its first [size] samples) into [outRe] and [outIm]. */
    fun spectrum(input: FloatArray, outRe: FloatArray, outIm: FloatArray) {
        transform(input)
        for (k in 0..half) bin(k) { r, i ->
            outRe[k] = r
            outIm[k] = i
        }
    }

    /** |X[k]|^2 for bins 0..size/2 into [out]. */
    fun power(input: FloatArray, out: FloatArray) {
        transform(input)
        for (k in 0..half) bin(k) { r, i -> out[k] = r * r + i * i }
    }

    private fun transform(input: FloatArray) {
        require(input.size >= size)
        for (n in 0 until half) {
            zr[n] = input[2 * n]
            zi[n] = input[2 * n + 1]
        }
        fft.forward(zr, zi)
    }

    /** X[k] = (Z[k] + conj Z[N/2-k]) / 2 - i e^(-2 pi i k / N) (Z[k] - conj Z[N/2-k]) / 2. */
    private inline fun bin(k: Int, out: (Float, Float) -> Unit) {
        val a = if (k == half) 0 else k
        val b = if (k == 0) 0 else half - k
        val ar = zr[a]
        val ai = zi[a]
        val br = zr[b]
        val bi = -zi[b]
        val er = (ar + br) * 0.5f
        val ei = (ai + bi) * 0.5f
        val dr = (ar - br) * 0.5f
        val di = (ai - bi) * 0.5f
        // -i * (dr + i di) = di - i dr, times the twiddle e^(-2 pi i k / N).
        val tr: Float
        val ti: Float
        if (k == half) {
            tr = -1f
            ti = 0f
        } else {
            tr = wr[k]
            ti = wi[k]
        }
        val pr = di
        val pi = -dr
        out(er + pr * tr - pi * ti, ei + pr * ti + pi * tr)
    }
}
