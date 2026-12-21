/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

/**
 * A [PcmSink] that also derives the 16 kHz mono stream for sound templates (M2-S6) from the same PCM, so one decode
 * serves both. [downstream] still gets the PCM in the source's channels and rate.
 */
class MonoTap(private val downstream: PcmSink?, private val emit: (FloatArray, Int) -> Unit) : PcmSink {
    private var resampler: MonoResampler? = null

    override fun format(sampleRate: Int, channels: Int) {
        resampler?.finish(emit)
        resampler = MonoResampler(sampleRate, channels)
        downstream?.format(sampleRate, channels)
    }

    override fun pcm(samples: FloatArray, frames: Int) {
        resampler?.add(samples, frames, emit)
        downstream?.pcm(samples, frames)
    }

    override fun pcm(samples: FloatArray, frames: Int, startUs: Long) {
        resampler?.add(samples, frames, emit)
        downstream?.pcm(samples, frames, startUs)
    }

    override fun end() {
        resampler?.finish(emit)
        resampler = null
        downstream?.end()
    }
}
