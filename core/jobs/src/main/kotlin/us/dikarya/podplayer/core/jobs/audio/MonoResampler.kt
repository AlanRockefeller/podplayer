/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Turns decoded PCM into the 16 kHz mono stream sound templates are matched on (M2-S6): channels averaged, then
 * band-limited resampling with a Kaiser-windowed sinc (cut-off just under 8 kHz when going down, so nothing above it
 * folds back). Common rates (44.1, 48, 22.05, 32 kHz, ...) need few distinct filter phases, which are worked out once;
 * odd rates fall back to interpolating a finely sampled kernel. Memory is fixed: a short history of input and one
 * output block. Plain Kotlin.
 *
 * A mono mix lets opposite-phase channels cancel; that's fine for templates (a jingle is the same on both channels)
 * and why loudness is measured on the channels themselves instead ([LoudnessMeter]).
 */
class MonoResampler(
    private val inputRate: Int,
    private val channels: Int,
    private val outputRate: Int = TEMPLATE_RATE,
) {
    init {
        require(inputRate in 1_000..384_000 && channels in 1..8 && outputRate in 1_000..384_000)
    }

    private val passThrough = inputRate == outputRate

    /** Cut-off as a fraction of the input's Nyquist frequency. */
    private val cutoff = if (outputRate < inputRate) CUTOFF_MARGIN * outputRate / inputRate else 1.0

    /** Kernel half-width in input samples; each output sums 2 × this many inputs. */
    private val halfWidth = (ZERO_CROSSINGS / cutoff).toInt() + 1
    private val taps = 2 * halfWidth
    private val gcd = gcd(inputRate, outputRate)
    private val phases = outputRate / gcd
    private val step = inputRate / gcd
    private val table = if (passThrough) DoubleArray(0) else buildTable()

    /** taps × phases coefficients, or null for odd rates (then [table] is interpolated per output). */
    private val bank: FloatArray? = if (!passThrough && phases <= MAX_PHASES) buildBank() else null

    // History starts with halfWidth zeros, so the first outputs need no bounds checks.
    private var history = FloatArray(4 * taps + BLOCK)
    private var historyStart = -halfWidth.toLong()
    private var historyLength = halfWidth
    private var inputFrames = 0L
    private var outputIndex = 0L
    private val out = FloatArray(BLOCK)
    private var outCount = 0

    /** Adds [frames] interleaved frames; [emit] gets each full block of output (the array is reused). */
    fun add(samples: FloatArray, frames: Int, emit: (FloatArray, Int) -> Unit) {
        var done = 0
        while (done < frames) {
            if (passThrough) {
                val n = minOf(frames - done, BLOCK - outCount)
                mix(samples, done, n, out, outCount)
                outCount += n
                emitIfFull(emit)
                done += n
            } else {
                makeRoom()
                val n = minOf(frames - done, history.size - historyLength)
                mix(samples, done, n, history, historyLength)
                historyLength += n
                produce(emit, final = false)
                done += n
            }
        }
        inputFrames += frames
    }

    /**
     * The channel average of [count] frames of [samples] from frame [from] on, into [to] at [at]. Every decoded sample
     * goes through here, so it is a plain loop over local values: sample by sample through the history it took over half
     * of a sound search's own time on the phone (2026-12-23).
     */
    private fun mix(samples: FloatArray, from: Int, count: Int, to: FloatArray, at: Int) {
        val channels = channels
        val scale = 1f / channels
        var i = from * channels
        for (f in at until at + count) {
            var sum = 0f
            for (c in 0 until channels) {
                val x = samples[i++]
                sum += if (x >= -LoudnessMeter.MAX_SAMPLE && x <= LoudnessMeter.MAX_SAMPLE) x else clean(x)
            }
            to[f] = sum * scale
        }
    }

    private fun emitIfFull(emit: (FloatArray, Int) -> Unit) {
        if (outCount == BLOCK) {
            emit(out, outCount)
            outCount = 0
        }
    }

    /** The input ended: the rest of the output, then the last part block. */
    fun finish(emit: (FloatArray, Int) -> Unit) {
        if (!passThrough) {
            val real = inputFrames
            repeat(halfWidth + 1) {
                makeRoom()
                history[historyLength++] = 0f
            }
            produce(emit, final = true, realInput = real)
        }
        if (outCount > 0) emit(out, outCount)
        outCount = 0
    }

    /** Makes room in the history for one more input at least. */
    private fun makeRoom() {
        if (historyLength == history.size) {
            // Keep what the kernel still needs (from the first input of the next output), drop the rest.
            val firstNeeded = outputIndex * step / phases - halfWidth + 1
            val drop = (firstNeeded - historyStart).toInt().coerceIn(0, historyLength)
            history.copyInto(history, 0, drop, historyLength)
            historyStart += drop
            historyLength -= drop
            if (historyLength == history.size) history = history.copyOf(history.size * 2)
        }
    }

    private fun produce(emit: (FloatArray, Int) -> Unit, final: Boolean, realInput: Long = 0) {
        val totalOutputs = if (final) (realInput * outputRate + inputRate - 1) / inputRate else Long.MAX_VALUE
        val available = historyStart + historyLength
        val bank = bank
        while (outputIndex < totalOutputs) {
            val pos = outputIndex * step
            val whole = pos / phases
            val phase = (pos % phases).toInt()
            if (whole + halfWidth >= available) break
            val base = (whole - halfWidth + 1 - historyStart).toInt()
            var acc = 0f
            if (bank != null) {
                acc = dot(history, base, bank, phase * taps, taps)
            } else {
                val frac = phase.toDouble() / phases
                for (k in 0 until taps) acc += history[base + k] * kernel(abs((k - halfWidth + 1) - frac)).toFloat()
            }
            out[outCount++] = acc
            outputIndex++
            emitIfFull(emit)
        }
    }

    /**
     * The sum of [count] products. Four sums side by side, so a multiply-add needn't wait for the one before, each over
     * its own quarter: indices of the form start + k let the runtime check the bounds once per loop. Of five ways
     * tried on the phone this was the fastest or level with it, on its fast and slow cores (2026-12-23).
     */
    private fun dot(a: FloatArray, aFrom: Int, b: FloatArray, bFrom: Int, count: Int): Float {
        val quarter = count / 4
        val a1 = aFrom + quarter
        val a2 = a1 + quarter
        val a3 = a2 + quarter
        val b1 = bFrom + quarter
        val b2 = b1 + quarter
        val b3 = b2 + quarter
        var s0 = 0f
        var s1 = 0f
        var s2 = 0f
        var s3 = 0f
        for (k in 0 until quarter) {
            s0 += a[aFrom + k] * b[bFrom + k]
            s1 += a[a1 + k] * b[b1 + k]
            s2 += a[a2 + k] * b[b2 + k]
            s3 += a[a3 + k] * b[b3 + k]
        }
        for (k in quarter * 4 until count) s0 += a[aFrom + k] * b[bFrom + k]
        return s0 + s1 + s2 + s3
    }

    private fun buildBank(): FloatArray = FloatArray(phases * taps) { i ->
        val phase = i / taps
        val k = i % taps
        kernel(abs((k - halfWidth + 1) - phase.toDouble() / phases)).toFloat()
    }

    private fun kernel(distance: Double): Double {
        val pos = distance * TABLE_STEPS
        val i = pos.toInt()
        if (i >= table.size - 1) return 0.0
        val f = pos - i
        return table[i] + (table[i + 1] - table[i]) * f
    }

    private fun buildTable(): DoubleArray = DoubleArray(halfWidth * TABLE_STEPS + 2) { i ->
        val x = i.toDouble() / TABLE_STEPS
        if (x >= halfWidth) {
            0.0
        } else {
            val t = cutoff * x
            val sinc = if (t == 0.0) 1.0 else sin(PI * t) / (PI * t)
            val r = x / halfWidth
            cutoff * sinc * besselI0(KAISER_BETA * sqrt(1 - r * r)) / besselI0(KAISER_BETA)
        }
    }

    private fun clean(x: Float): Float = when {
        x.isNaN() -> 0f
        x > LoudnessMeter.MAX_SAMPLE -> LoudnessMeter.MAX_SAMPLE
        x < -LoudnessMeter.MAX_SAMPLE -> -LoudnessMeter.MAX_SAMPLE
        else -> x
    }

    companion object {
        const val TEMPLATE_RATE = 16_000
        const val BLOCK = 4_096
        private const val CUTOFF_MARGIN = 0.92
        private const val ZERO_CROSSINGS = 16
        private const val TABLE_STEPS = 512
        private const val KAISER_BETA = 8.0

        /** 44.1 kHz needs 160 phases, 11.025 kHz 640; more than this and the kernel is interpolated instead. */
        private const val MAX_PHASES = 1_024

        private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

        private fun besselI0(x: Double): Double {
            var sum = 1.0
            var term = 1.0
            var k = 1
            while (term > 1e-12 * sum) {
                val h = x / (2 * k)
                term *= h * h
                sum += term
                k++
            }
            return sum
        }
    }
}
