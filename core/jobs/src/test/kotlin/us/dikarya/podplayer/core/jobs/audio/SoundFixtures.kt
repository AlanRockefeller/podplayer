/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * Synthetic audio for sound-template tests (M2-S6), built in code: a three-note chime, a different chime, noise and a
 * speech-like bed (a pitch-varying pulse train through moving formants, in syllables). 16 kHz mono unless named.
 */
internal object SoundFixtures {
    const val RATE = 16_000

    /** A bell-like note: a few partials (one inharmonic), a 5 ms attack and an exponential decay. */
    private fun note(out: FloatArray, at: Int, hz: Double, seconds: Double, level: Double, rate: Int) {
        val partials = doubleArrayOf(1.0, 2.0, 2.76, 4.07)
        val amps = doubleArrayOf(1.0, 0.5, 0.35, 0.2)
        val n = (seconds * rate).toInt()
        for (i in 0 until n) {
            val idx = at + i
            if (idx !in out.indices) break
            val t = i.toDouble() / rate
            val env = minOf(1.0, t / 0.005) * exp(-t * 4.0)
            var v = 0.0
            for (p in partials.indices) {
                val f = hz * partials[p]
                if (f < rate / 2.0) v += amps[p] * sin(2 * PI * f * t)
            }
            out[idx] += (level * env * v / 2.0).toFloat()
        }
    }

    /** The chime the tests teach: C6, E6, G6 a third of a second apart, 1.5 s in all. */
    fun chime(rate: Int = RATE, level: Double = 0.5): FloatArray {
        val out = FloatArray((1.5 * rate).toInt())
        note(out, 0, 1046.5, 1.5, level, rate)
        note(out, (0.33 * rate).toInt(), 1318.5, 1.17, level, rate)
        note(out, (0.66 * rate).toInt(), 1568.0, 0.84, level, rate)
        return out
    }

    /** Another show's chime: two lower notes going down, a different rhythm. */
    fun otherChime(rate: Int = RATE, level: Double = 0.5): FloatArray {
        val out = FloatArray((1.5 * rate).toInt())
        note(out, 0, 880.0, 1.5, level, rate)
        note(out, (0.5 * rate).toInt(), 659.3, 1.0, level, rate)
        return out
    }

    /** Pinkish noise (white through a one-pole low-pass, mixed with a little white). */
    fun noise(seconds: Double, level: Double, seed: Int, rate: Int = RATE): FloatArray {
        val random = Random(seed)
        var lp = 0.0
        return FloatArray((seconds * rate).toInt()) {
            val w = random.nextDouble(-1.0, 1.0)
            lp = 0.97 * lp + 0.03 * w
            (level * (lp * 4.0 + 0.2 * w)).toFloat()
        }
    }

    private val VOWELS = arrayOf(
        doubleArrayOf(730.0, 1090.0, 2440.0), doubleArrayOf(270.0, 2290.0, 3010.0), doubleArrayOf(300.0, 870.0, 2240.0),
        doubleArrayOf(530.0, 1840.0, 2480.0), doubleArrayOf(570.0, 840.0, 2410.0), doubleArrayOf(440.0, 1020.0, 2240.0),
    )

    /** Speech-like sound: voiced syllables of 120 to 300 ms with short gaps, pitch drifting 90 to 220 Hz. */
    fun speechLike(seconds: Double, level: Double, seed: Int, rate: Int = RATE): FloatArray {
        val random = Random(seed)
        val n = (seconds * rate).toInt()
        val source = FloatArray(n)
        val env = FloatArray(n)
        var i = 0
        var phase = 0.0
        var f0 = 140.0
        val formants = FloatArray(n * 3)
        while (i < n) {
            val syllable = (random.nextDouble(0.12, 0.30) * rate).toInt()
            val gap = (random.nextDouble(0.02, 0.12) * rate).toInt()
            val vowel = VOWELS[random.nextInt(VOWELS.size)]
            val target = random.nextDouble(90.0, 220.0)
            for (k in 0 until syllable) {
                if (i >= n) break
                f0 += (target - f0) * 0.0005
                phase += f0 / rate
                val pulse = if (phase >= 1.0) {
                    phase -= 1.0
                    1.0
                } else {
                    0.0
                }
                source[i] = (pulse + 0.02 * random.nextDouble(-1.0, 1.0)).toFloat()
                val x = k.toDouble() / syllable
                env[i] = sin(PI * x).toFloat()
                for (f in 0..2) formants[i * 3 + f] = vowel[f].toFloat()
                i++
            }
            for (k in 0 until gap) {
                if (i >= n) break
                source[i] = (0.05 * random.nextDouble(-1.0, 1.0)).toFloat()
                env[i] = 0.3f
                for (f in 0..2) formants[i * 3 + f] = 2500f
                i++
            }
        }
        // Three two-pole resonators in parallel, following the formants.
        val out = FloatArray(n)
        val y1 = DoubleArray(3)
        val y2 = DoubleArray(3)
        val bandwidth = doubleArrayOf(80.0, 100.0, 150.0)
        for (k in 0 until n) {
            var sum = 0.0
            for (f in 0..2) {
                val r = exp(-PI * bandwidth[f] / rate)
                val theta = 2 * PI * formants[k * 3 + f] / rate
                val y = (1 - r) * source[k] + 2 * r * kotlin.math.cos(theta) * y1[f] - r * r * y2[f]
                y2[f] = y1[f]
                y1[f] = y
                sum += y / (f + 1)
            }
            out[k] = (level * 8 * sum * env[k]).toFloat().coerceIn(-1f, 1f)
        }
        return out
    }

    /** Speech with its level faded down for 2 s around each of [pauses] (seconds), over quiet noise: a pause in the talk. */
    fun talkWithPauses(seconds: Double, seed: Int, vararg pauses: Double, rate: Int = RATE): FloatArray {
        val speech = speechLike(seconds, 0.3, seed, rate)
        val fade = rate / 20
        for (at in pauses) {
            val a = ((at - 0.2) * rate).toInt()
            val b = ((at + 1.8) * rate).toInt()
            for (i in a until b) speech[i] *= 1f - minOf(i - a, b - i).coerceAtMost(fade).toFloat() / fade
        }
        return add(speech, noise(seconds, 0.01, seed + 100, rate))
    }

    fun add(vararg parts: FloatArray): FloatArray {
        val out = FloatArray(parts.maxOf { it.size })
        for (p in parts) for (i in p.indices) out[i] += p[i]
        return out
    }

    /** [insert] times [gain] added into a copy of [bed] at [atSeconds]. */
    fun mixIn(bed: FloatArray, insert: FloatArray, atSeconds: Double, gain: Double = 1.0, rate: Int = RATE): FloatArray {
        val out = bed.copyOf()
        val at = (atSeconds * rate).toInt()
        for (i in insert.indices) if (at + i in out.indices) out[at + i] += (insert[i] * gain).toFloat()
        return out
    }

    /** Played [factor] times as fast (pitch and tempo together, as a sped-up file), by linear interpolation. */
    fun speed(signal: FloatArray, factor: Double): FloatArray {
        val n = (signal.size / factor).toInt()
        return FloatArray(n) { i ->
            val pos = i * factor
            val j = pos.toInt()
            val f = (pos - j).toFloat()
            val a = signal[j]
            val b = if (j + 1 < signal.size) signal[j + 1] else a
            a + (b - a) * f
        }
    }

    fun scale(signal: FloatArray, gain: Double): FloatArray = FloatArray(signal.size) { (signal[it] * gain).toFloat() }

    fun slice(signal: FloatArray, fromSeconds: Double, toSeconds: Double, rate: Int = RATE): FloatArray =
        signal.copyOfRange((fromSeconds * rate).toInt(), (toSeconds * rate).toInt())

    /** Frames of a whole signal through a matcher; returns its matches. */
    fun match(episode: FloatArray, threshold: Float, vararg templates: TemplatePatch, maxMatches: Int = 100): Pair<List<FrameMatch>, TemplateMatcher> {
        val matcher = TemplateMatcher(templates.toList(), threshold, maxMatches)
        val spectrogram = LogMelSpectrogram(matcher::add)
        var i = 0
        while (i < episode.size) {
            val n = minOf(4_096, episode.size - i)
            spectrogram.add(episode.copyOfRange(i, i + n), n)
            i += n
        }
        return matcher.finish() to matcher
    }
}
