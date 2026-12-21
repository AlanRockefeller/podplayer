/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow

/** The HTK mel scale: mel = 2595 log10(1 + f / 700). */
object MelScale {
    fun hzToMel(hz: Double): Double = 2595.0 * log10(1.0 + hz / 700.0)

    fun melToHz(mel: Double): Double = 700.0 * (10.0.pow(mel / 2595.0) - 1.0)
}

/**
 * Triangular filters equally spaced on the mel scale from [minHz] to [maxHz], over the power spectrum of a
 * [fftSize]-point FFT at [sampleRate] (bins 0..fftSize/2). Band b rises from edge b to 1 at edge b+1 and falls to 0 at
 * edge b+2 (HTK style, peak 1, no area normalisation). Each band keeps only its non-zero weights.
 */
class MelFilterBank(
    val sampleRate: Int,
    val fftSize: Int,
    val bands: Int,
    val minHz: Double,
    val maxHz: Double,
) {
    init {
        require(bands >= 1 && minHz >= 0 && maxHz > minHz && maxHz <= sampleRate / 2.0)
    }

    /** bands + 2 edges in Hz; band b's centre is edgesHz[b + 1]. */
    val edgesHz: DoubleArray = run {
        val lo = MelScale.hzToMel(minHz)
        val hi = MelScale.hzToMel(maxHz)
        DoubleArray(bands + 2) { MelScale.melToHz(lo + (hi - lo) * it / (bands + 1)) }
    }

    private val first = IntArray(bands)
    private val weights: Array<FloatArray>

    init {
        val binHz = sampleRate.toDouble() / fftSize
        weights = Array(bands) { b ->
            val left = edgesHz[b]
            val centre = edgesHz[b + 1]
            val right = edgesHz[b + 2]
            val from = kotlin.math.ceil(left / binHz).toInt().coerceAtLeast(0)
            val to = kotlin.math.floor(right / binHz).toInt().coerceAtMost(fftSize / 2)
            first[b] = from
            FloatArray((to - from + 1).coerceAtLeast(0)) { i ->
                val f = (from + i) * binHz
                val w = if (f <= centre) (f - left) / (centre - left) else (right - f) / (right - centre)
                w.coerceIn(0.0, 1.0).toFloat()
            }
        }
    }

    /** Band b's weight for FFT bin [bin]. */
    fun weight(band: Int, bin: Int): Float {
        val i = bin - first[band]
        val w = weights[band]
        return if (i in w.indices) w[i] else 0f
    }

    /** Mel band energies of [power] (bins 0..fftSize/2) into [out]. */
    fun apply(power: FloatArray, out: FloatArray) {
        for (b in 0 until bands) {
            val w = weights[b]
            val f = first[b]
            var sum = 0f
            for (i in w.indices) sum += w[i] * power[f + i]
            out[b] = sum
        }
    }
}

/**
 * Log-mel frames of the 16 kHz mono stream (M2-S6), streamed: [add] takes samples in any block size and [emit] gets
 * one frame of [BANDS] values per [HOP] samples once [WINDOW] samples are there. Frame k covers samples
 * k*HOP ..< k*HOP + WINDOW, so it starts at k * [HOP_MS] ms. Memory is fixed (one window and the FFT's scratch).
 */
class LogMelSpectrogram(private val emit: (FloatArray) -> Unit) {
    private val buffer = FloatArray(WINDOW)
    private var buffered = 0
    private val frame = FloatArray(WINDOW)
    private val power = FloatArray(WINDOW / 2 + 1)
    private val mel = FloatArray(BANDS)
    private val fft = RealFft(WINDOW)

    /** Frames emitted so far. */
    var frames = 0L
        private set

    /** Adds [count] samples of [samples]; each frame that completes goes to emit at once. */
    fun add(samples: FloatArray, count: Int) {
        var i = 0
        while (i < count) {
            val n = minOf(count - i, WINDOW - buffered)
            samples.copyInto(buffer, buffered, i, i + n)
            buffered += n
            i += n
            if (buffered == WINDOW) {
                compute()
                buffer.copyInto(buffer, 0, HOP, WINDOW)
                buffered = WINDOW - HOP
            }
        }
    }

    private fun compute() {
        for (n in 0 until WINDOW) {
            val x = buffer[n]
            frame[n] = (if (x.isNaN()) 0f else x.coerceIn(-1f, 1f)) * HANN[n]
        }
        fft.power(frame, power)
        BANK.apply(power, mel)
        val out = FloatArray(BANDS)
        for (b in 0 until BANDS) out[b] = ln(mel[b] + FLOOR).toFloat()
        frames++
        emit(out)
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        /** 32 ms. */
        const val WINDOW = 512
        /** 20 ms: 50 frames a second. */
        const val HOP = 320
        const val HOP_MS = 20L
        const val BANDS = 32
        const val MIN_HZ = 100.0
        const val MAX_HZ = 7_600.0

        /**
         * Added to each band's energy before the log, so silence is a constant (no variance, never a match) and hiss
         * near silence isn't blown up: a 1 kHz sine at -80 dBFS gives about this much energy in its band.
         */
        const val FLOOR = 1e-4f

        val BANK = MelFilterBank(SAMPLE_RATE, WINDOW, BANDS, MIN_HZ, MAX_HZ)

        private val HANN = FloatArray(WINDOW) { (0.5 - 0.5 * kotlin.math.cos(2 * Math.PI * it / WINDOW)).toFloat() }

        /** Every frame of [pcm] (16 kHz mono), for a sound's own patch. */
        fun of(pcm: FloatArray): Array<FloatArray> {
            val out = ArrayList<FloatArray>()
            LogMelSpectrogram { out += it }.add(pcm, pcm.size)
            return out.toTypedArray()
        }

        /** How many frames [samples] samples give. */
        fun framesFor(samples: Int): Int = if (samples < WINDOW) 0 else (samples - WINDOW) / HOP + 1
    }
}
