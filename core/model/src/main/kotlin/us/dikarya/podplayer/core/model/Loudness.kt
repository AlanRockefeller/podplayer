/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.model

import kotlin.math.log10

/**
 * Loudness levelling (M2-S2): a downloaded episode is measured once (ITU-R BS.1770 integrated loudness with EBU R128
 * gating), and playback applies [gainDb] to bring it to [TARGET_LUFS]. Streams are never levelled.
 */
object LoudnessGain {
    /**
     * The level every downloaded episode is brought to: −16 LUFS, the podcast level Apple and AES TD1008 recommend for
     * mobile listening (M2.md names none; recorded in PROGRESS).
     */
    const val TARGET_LUFS = -16.0

    /** M2.md: at most +10 dB, with a peak limiter so nothing clips. */
    const val MAX_BOOST_DB = 10.0

    /** A file measured absurdly loud is turned down at most this much, so a bad measurement can't silence it. */
    const val MAX_CUT_DB = -20.0

    /** A show's own offset, on top of the levelling (the show page offers −6 to +6 dB). */
    const val MIN_OFFSET_DB = -6f
    const val MAX_OFFSET_DB = 6f

    /**
     * A mono file plays on both channels, so it sounds as loud as dual-mono stereo, which measures 10·log10(2) dB more
     * than the mono file: BS.1770 sums the channels' energy. The stored measurement stays BS.1770's own.
     */
    val MONO_COMPENSATION_DB: Double = 10.0 * log10(2.0)

    /** Below the absolute gate nothing is measured; above this no real file measures. Outside: not a measurement. */
    const val MIN_PLAUSIBLE_LUFS = -70.0
    const val MAX_PLAUSIBLE_LUFS = 10.0

    /**
     * The gain in dB for an episode measured at [measuredLufs] with [channels] channels, or null when none applies:
     * levelling is off ([enabled] false, or the show is set to Off), or there is no usable measurement.
     */
    fun gainDb(measuredLufs: Double?, channels: Int, enabled: Boolean, showOff: Boolean, showOffsetDb: Float): Float? {
        if (!enabled || showOff) return null
        if (measuredLufs == null || !measuredLufs.isFinite()) return null
        if (measuredLufs < MIN_PLAUSIBLE_LUFS || measuredLufs > MAX_PLAUSIBLE_LUFS) return null
        if (channels < 1) return null
        val heard = if (channels == 1) measuredLufs + MONO_COMPENSATION_DB else measuredLufs
        val gain = TARGET_LUFS - heard + clampOffset(showOffsetDb)
        return gain.coerceIn(MAX_CUT_DB, MAX_BOOST_DB).toFloat()
    }

    /** NaN is no offset; anything else is held to [MIN_OFFSET_DB]..[MAX_OFFSET_DB]. */
    fun clampOffset(offsetDb: Float): Float = if (offsetDb.isNaN()) 0f else offsetDb.coerceIn(MIN_OFFSET_DB, MAX_OFFSET_DB)
}

/**
 * One finished download's measurement (M2-S2). [completedAt] names the download measured: a file downloaded again is
 * measured again. [integratedLufs] is null when every block was gated out (silence) or decoding failed ([problem]).
 * [peakHeapBytes] is approximate (the app's heap; a platform codec's memory is in its own process).
 */
data class LoudnessMeasurement(
    val episodeId: Long,
    val completedAt: Long,
    val integratedLufs: Double?,
    val samplePeak: Float?,
    val channels: Int,
    val sampleRate: Int,
    val durationMs: Long,
    val decodeMs: Long,
    val peakHeapBytes: Long,
    val decoder: String?,
    val problem: DecodeProblem?,
    val measuredAt: Long,
)

/** A show's own loudness setting (M2-S2): levelled (default) with an offset, or Off. */
data class ShowLoudness(val off: Boolean = false, val offsetDb: Float = 0f)

/** Why a downloaded file couldn't be decoded to PCM (M2-S2). Stored by name: renaming one needs a migration. */
enum class DecodeProblem {
    /** The file couldn't be opened or read. */
    Unreadable,

    /** No extractor recognised it, or the one that did found no audio data in it. */
    Unrecognized,

    /** Recognised, but no audio track. */
    NotAudio,

    /** The phone has no decoder for its audio format. */
    NoDecoder,

    /** The decoder refused the audio, failed part-way or gave nothing back. */
    DecoderFailed,

    /** Over the byte limit, or one part of it too large to hold. */
    TooLarge,

    /** More decoded audio than the duration limit. */
    TooLong,

    /** The time limit ran out first. */
    TooSlow,

    /** It asked for more memory than the app has. */
    OutOfMemory,

    /** Stopped on purpose (the work was cancelled). */
    Cancelled,
}
