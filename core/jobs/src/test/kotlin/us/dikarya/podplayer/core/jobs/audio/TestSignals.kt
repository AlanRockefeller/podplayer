/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

/** Reference signals built in code (no binary fixtures): sines at a level in dBFS, per channel, interleaved. */
internal object TestSignals {
    fun amplitude(dbfs: Double): Double = 10.0.pow(dbfs / 20.0)

    /** [seconds] of a [hz] sine at [dbfs] peak on every channel; [invert] channels get the opposite phase. */
    fun sine(
        rate: Int,
        channels: Int,
        seconds: Double,
        dbfs: Double,
        hz: Double = 1000.0,
        invert: Set<Int> = emptySet(),
        startFrame: Long = 0,
    ): FloatArray {
        val frames = (rate * seconds).toInt()
        val a = amplitude(dbfs)
        val out = FloatArray(frames * channels)
        for (i in 0 until frames) {
            val v = (a * sin(2 * PI * hz * (startFrame + i) / rate)).toFloat()
            for (c in 0 until channels) out[i * channels + c] = if (c in invert) -v else v
        }
        return out
    }

    fun silence(rate: Int, channels: Int, seconds: Double): FloatArray = FloatArray((rate * seconds).toInt() * channels)

    /** Segments of 1 kHz sine at the given (seconds, dBFS) pairs, phase continuous, as EBU Tech 3341 describes them. */
    fun sequence(rate: Int, channels: Int, vararg parts: Pair<Double, Double>): FloatArray {
        var start = 0L
        val pieces = parts.map { (seconds, dbfs) ->
            sine(rate, channels, seconds, dbfs, startFrame = start).also { start += (rate * seconds).toLong() }
        }
        val out = FloatArray(pieces.sumOf { it.size })
        var at = 0
        for (p in pieces) {
            p.copyInto(out, at)
            at += p.size
        }
        return out
    }
}
