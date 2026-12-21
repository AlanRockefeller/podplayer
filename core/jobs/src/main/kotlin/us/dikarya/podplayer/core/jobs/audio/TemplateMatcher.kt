/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import kotlin.math.sqrt

/**
 * A sound's log-mel patch, ready to match (M2-S6): its frames flattened and made zero-mean, so the normalized
 * cross-correlation ignores a level difference (a louder copy adds a constant to every log value). [id] names the
 * sound; [lengthMs] is its real length (the patch covers its whole frames).
 */
class TemplatePatch(val id: Long, frames: Array<FloatArray>, val lengthMs: Long) {
    val frameCount: Int = frames.size
    val bands: Int = frames.firstOrNull()?.size ?: 0
    internal val values: FloatArray
    internal val norm: Double

    init {
        require(frameCount >= MIN_FRAMES && bands > 0 && frames.all { it.size == bands }) { "a sound needs at least $MIN_FRAMES frames" }
        val flat = FloatArray(frameCount * bands)
        var sum = 0.0
        for (t in 0 until frameCount) for (b in 0 until bands) {
            val v = frames[t][b]
            flat[t * bands + b] = v
            sum += v
        }
        val mean = (sum / flat.size).toFloat()
        var sq = 0.0
        for (i in flat.indices) {
            flat[i] -= mean
            sq += flat[i].toDouble() * flat[i]
        }
        values = flat
        norm = sqrt(sq)
    }

    /** A patch with no variance (silence) can't be matched; the matcher scores it 0 everywhere. */
    val matchable: Boolean get() = norm > MIN_NORM

    companion object {
        /** Under 1 s gives 49 frames; this only refuses what can't be a sound. */
        const val MIN_FRAMES = 10
        internal const val MIN_NORM = 1e-3

        /** The patch of [pcm] (16 kHz mono), or null when it is too short to be one. */
        fun of(id: Long, pcm: FloatArray): TemplatePatch? {
            val frames = LogMelSpectrogram.of(pcm)
            if (frames.size < MIN_FRAMES) return null
            return TemplatePatch(id, frames, pcm.size * 1000L / LogMelSpectrogram.SAMPLE_RATE)
        }
    }
}

/** One match: [frame] is the episode frame where the sound starts (frame * HOP_MS ms). */
data class FrameMatch(val templateId: Long, val frame: Long, val score: Float)

/**
 * Normalized cross-correlation of each [TemplatePatch] against an episode's log-mel frames as they stream past (M2-S6):
 * for every frame position p where a whole patch fits, score(p) = sum(P' * E) / (|P'| * sqrt(sum((E - mean E)^2)))
 * over the patch's frames and bands, P' being the zero-mean patch (so the episode's mean needn't come off the
 * numerator). The window's sum and sum of squares are kept running, so each position costs one dot product.
 *
 * A match is the best score at or above [threshold] in a run of positions; a run ends once a position a whole sound
 * length past the best one is reached, so one playing of a sound is one match and two can't be closer than its length.
 * At most [maxMatches] per sound are kept (the best ones). Memory: the last frames of the longest sound.
 */
class TemplateMatcher(
    private val templates: List<TemplatePatch>,
    private val threshold: Float,
    private val maxMatches: Int,
) {
    private val bands = templates.firstOrNull()?.bands ?: LogMelSpectrogram.BANDS
    private val capacity = (templates.maxOfOrNull { it.frameCount } ?: 1) + 1
    private val ring = Array(capacity) { FloatArray(bands) }
    private val frameSum = DoubleArray(capacity)
    private val frameSq = DoubleArray(capacity)
    private val states = templates.map { State(it) }

    /** Frames seen so far. */
    var frames = 0L
        private set

    /** Multiply-adds spent on dot products, for tests that bound the work without a clock. */
    var multiplyAdds = 0L
        private set

    init {
        require(templates.all { it.bands == bands }) { "every sound needs the same bands" }
    }

    private inner class State(val patch: TemplatePatch) {
        var windowSum = 0.0
        var windowSq = 0.0
        var bestFrame = -1L
        var bestScore = 0f
        val found = ArrayList<FrameMatch>()
    }

    fun add(frame: FloatArray) {
        require(frame.size == bands)
        val slot = (frames % capacity).toInt()
        var s = 0.0
        var q = 0.0
        val row = ring[slot]
        for (b in 0 until bands) {
            val v = frame[b]
            row[b] = v
            s += v
            q += v.toDouble() * v
        }
        frameSum[slot] = s
        frameSq[slot] = q
        val index = frames
        frames++
        for (state in states) step(state, index)
    }

    private fun step(state: State, newest: Long) {
        val patch = state.patch
        val length = patch.frameCount
        state.windowSum += frameSum[(newest % capacity).toInt()]
        state.windowSq += frameSq[(newest % capacity).toInt()]
        if (newest >= length) {
            val leaving = ((newest - length) % capacity).toInt()
            state.windowSum -= frameSum[leaving]
            state.windowSq -= frameSq[leaving]
        }
        if (newest + 1 < length) return
        val start = newest + 1 - length
        // A pending best that a whole sound length has passed is final.
        if (state.bestFrame >= 0 && start - state.bestFrame >= length) finishRun(state)
        if (!patch.matchable) return
        val n = length * bands
        val variance = state.windowSq - state.windowSum * state.windowSum / n
        if (variance <= MIN_VARIANCE * n) return
        var dot = 0.0
        val values = patch.values
        for (t in 0 until length) {
            val row = ring[((start + t) % capacity).toInt()]
            val base = t * bands
            var acc = 0f
            for (b in 0 until bands) acc += values[base + b] * row[b]
            dot += acc
        }
        multiplyAdds += n
        val score = (dot / (patch.norm * sqrt(variance))).toFloat()
        if (score >= threshold && score > state.bestScore) {
            state.bestScore = score
            state.bestFrame = start
        }
    }

    private fun finishRun(state: State) {
        state.found += FrameMatch(state.patch.id, state.bestFrame, state.bestScore)
        if (state.found.size > maxMatches) state.found.remove(state.found.minBy { it.score })
        state.bestFrame = -1
        state.bestScore = 0f
    }

    /** The end of the episode: pending bests are final. Returns every sound's matches in time order. */
    fun finish(): List<FrameMatch> {
        for (state in states) if (state.bestFrame >= 0) finishRun(state)
        return states.flatMap { it.found.sortedBy { m -> m.frame } }
    }

    companion object {
        /** Below this variance per value the window is silence or nearly: no score. */
        private const val MIN_VARIANCE = 1e-4
    }
}
