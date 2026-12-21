/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tan

/**
 * Integrated loudness by ITU-R BS.1770-4 with the gating of EBU R128 (M2-S2), in plain Kotlin: each channel through
 * the K-weighting filter (derived for the actual sample rate; the standard tabulates 48 kHz), mean square per
 * 400 ms block with 75% overlap, channels weighted and summed (so opposite-phase channels never cancel), blocks
 * below −70 LUFS dropped, then blocks more than 10 LU below the mean of the rest.
 *
 * Memory is fixed whatever the length: block loudness goes into a histogram of 0.01 LU bins that also keeps each
 * bin's exact energy, so only a block within 0.005 LU of the relative gate can be counted on the wrong side.
 * Samples that aren't finite count as silence and every sample is held to ±[MAX_SAMPLE], so hostile PCM can't turn
 * the result into NaN or let one sample outweigh an episode.
 */
class LoudnessMeter(sampleRate: Int, channels: Int) {
    /** One second-order section, normalised so a0 = 1. */
    data class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double)

    private var channels = 0
    private var weights = DoubleArray(0)
    private var shelf = Biquad(1.0, 0.0, 0.0, 0.0, 0.0)
    private var highPass = shelf

    // Per channel: x1, x2, y1, y2 of the shelf, then y1, y2 of the high-pass (its input is the shelf's output).
    private var state = DoubleArray(0)

    private var segmentFrames = 0
    private var segmentEnergy = 0.0
    private var segmentCount = 0
    private val lastEnergies = DoubleArray(SEGMENTS_PER_BLOCK)
    private val lastCounts = IntArray(SEGMENTS_PER_BLOCK)
    private var segmentsSeen = 0

    private val binCounts = LongArray(BINS)
    private val binEnergy = DoubleArray(BINS)

    /** The largest absolute sample value seen (after non-finite samples count as 0). */
    var samplePeak: Float = 0f
        private set

    /** Frames added so far, across format changes. */
    var frames: Long = 0
        private set

    init {
        reconfigure(sampleRate, channels)
    }

    /**
     * The decoder's output format changed mid-stream: new filters, the part-measured block dropped, everything
     * measured so far kept.
     */
    fun reconfigure(sampleRate: Int, channels: Int) {
        require(sampleRate in MIN_RATE..MAX_RATE) { "sample rate $sampleRate" }
        require(channels in 1..MAX_CHANNELS) { "channels $channels" }
        this.channels = channels
        weights = channelWeights(channels)
        kWeighting(sampleRate).let { (s, h) ->
            shelf = s
            highPass = h
        }
        state = DoubleArray(channels * STATE_PER_CHANNEL)
        segmentFrames = Math.round(sampleRate * SEGMENT_SECONDS).toInt().coerceAtLeast(1)
        segmentEnergy = 0.0
        segmentCount = 0
        segmentsSeen = 0
        lastEnergies.fill(0.0)
        lastCounts.fill(0)
    }

    /** Adds [frameCount] frames of interleaved PCM in -1..1 from [samples]. */
    fun add(samples: FloatArray, frameCount: Int) {
        require(frameCount >= 0 && frameCount.toLong() * channels <= samples.size) { "frames $frameCount" }
        val s = shelf
        val h = highPass
        val st = state
        var peak = samplePeak
        var i = 0
        for (frame in 0 until frameCount) {
            var energy = 0.0
            for (c in 0 until channels) {
                var x = samples[i++]
                if (!x.isFinite()) x = 0f
                if (x > MAX_SAMPLE) x = MAX_SAMPLE else if (x < -MAX_SAMPLE) x = -MAX_SAMPLE
                val ax = if (x < 0) -x else x
                if (ax > peak) peak = ax
                val o = c * STATE_PER_CHANNEL
                val xd = x.toDouble()
                val y = s.b0 * xd + s.b1 * st[o] + s.b2 * st[o + 1] - s.a1 * st[o + 2] - s.a2 * st[o + 3]
                st[o + 1] = st[o]
                st[o] = xd
                st[o + 3] = st[o + 2]
                st[o + 2] = y
                // The high-pass's inputs are the shelf's outputs, which are y1/y2 of the shelf above.
                val z = h.b0 * y + h.b1 * st[o + 3] + h.b2 * st[o + 6] - h.a1 * st[o + 4] - h.a2 * st[o + 5]
                st[o + 6] = st[o + 3]
                st[o + 5] = st[o + 4]
                st[o + 4] = z
                energy += weights[c] * z * z
            }
            segmentEnergy += energy
            segmentCount++
            if (segmentCount == segmentFrames) endSegment()
        }
        samplePeak = peak
        frames += frameCount
    }

    private fun endSegment() {
        val slot = segmentsSeen % SEGMENTS_PER_BLOCK
        lastEnergies[slot] = segmentEnergy
        lastCounts[slot] = segmentCount
        segmentsSeen++
        segmentEnergy = 0.0
        segmentCount = 0
        if (segmentsSeen >= SEGMENTS_PER_BLOCK) {
            val energy = lastEnergies.sum() / lastCounts.sum()
            addBlock(energy)
        }
    }

    private fun addBlock(meanSquare: Double) {
        if (meanSquare <= 0.0 || !meanSquare.isFinite()) return
        val loudness = -0.691 + 10 * log10(meanSquare)
        if (loudness < ABSOLUTE_GATE_LUFS) return
        val bin = ((loudness - ABSOLUTE_GATE_LUFS) / BIN_LU).toInt().coerceIn(0, BINS - 1)
        binCounts[bin]++
        binEnergy[bin] += meanSquare
    }

    /** The integrated loudness in LUFS, or null when no block passed the gates (silence, or under 400 ms). */
    fun integratedLufs(): Double? {
        var count = 0L
        var energy = 0.0
        for (b in 0 until BINS) {
            count += binCounts[b]
            energy += binEnergy[b]
        }
        if (count == 0L) return null
        val relativeGate = -0.691 + 10 * log10(energy / count) + RELATIVE_GATE_LU
        count = 0
        energy = 0.0
        for (b in 0 until BINS) {
            val centre = ABSOLUTE_GATE_LUFS + (b + 0.5) * BIN_LU
            if (centre < relativeGate) continue
            count += binCounts[b]
            energy += binEnergy[b]
        }
        if (count == 0L) return null
        return -0.691 + 10 * log10(energy / count)
    }

    companion object {
        const val ABSOLUTE_GATE_LUFS = -70.0
        const val RELATIVE_GATE_LU = -10.0
        const val MIN_RATE = 4_000
        const val MAX_RATE = 384_000
        const val MAX_CHANNELS = 8

        /** Hostile PCM is held to ±4 (12 dB over full scale): louder than any real decoder output. */
        const val MAX_SAMPLE = 4f

        private const val SEGMENT_SECONDS = 0.1
        private const val SEGMENTS_PER_BLOCK = 4
        private const val STATE_PER_CHANNEL = 7
        private const val BIN_LU = 0.01

        // −70 to +10 LUFS; anything louder lands in the last bin with its exact energy.
        private const val BINS = 8_000

        /**
         * BS.1770's channel weights in Android's channel order: 1.0 for front channels, 1.41 for surround, 0 for the
         * LFE (5.1: FL FR FC LFE BL BR; 7.1 adds SL SR). Layouts BS.1770 doesn't name weigh every channel 1.0.
         */
        fun channelWeights(channels: Int): DoubleArray = when (channels) {
            4 -> doubleArrayOf(1.0, 1.0, 1.41, 1.41)
            5 -> doubleArrayOf(1.0, 1.0, 1.0, 1.41, 1.41)
            6 -> doubleArrayOf(1.0, 1.0, 1.0, 0.0, 1.41, 1.41)
            8 -> doubleArrayOf(1.0, 1.0, 1.0, 0.0, 1.41, 1.41, 1.41, 1.41)
            else -> DoubleArray(channels) { 1.0 }
        }

        /**
         * The K-weighting filter for [sampleRate]: the high-shelf "pre-filter" and the RLB high-pass, designed from
         * their analogue prototypes by the bilinear transform. At 48 kHz this reproduces BS.1770-4's tables.
         */
        fun kWeighting(sampleRate: Int): Pair<Biquad, Biquad> {
            val fs = sampleRate.toDouble()
            val shelfF0 = 1681.974450955533
            val shelfGainDb = 3.999843853973347
            val shelfQ = 0.7071752369554196
            var k = tan(PI * shelfF0 / fs)
            val vh = 10.0.pow(shelfGainDb / 20)
            val vb = vh.pow(0.4996667741545416)
            var a0 = 1 + k / shelfQ + k * k
            val shelf = Biquad(
                b0 = (vh + vb * k / shelfQ + k * k) / a0,
                b1 = 2 * (k * k - vh) / a0,
                b2 = (vh - vb * k / shelfQ + k * k) / a0,
                a1 = 2 * (k * k - 1) / a0,
                a2 = (1 - k / shelfQ + k * k) / a0,
            )
            val hpF0 = 38.13547087602444
            val hpQ = 0.5003270373238773
            k = tan(PI * hpF0 / fs)
            a0 = 1 + k / hpQ + k * k
            val highPass = Biquad(
                b0 = 1.0,
                b1 = -2.0,
                b2 = 1.0,
                a1 = 2 * (k * k - 1) / a0,
                a2 = (1 - k / hpQ + k * k) / a0,
            )
            return shelf to highPass
        }
    }
}
