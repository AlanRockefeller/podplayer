/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.model

import kotlin.math.roundToInt

/**
 * M2-S6: sounds the owner teaches ("Mark ad sound"), so the phone can find them again in a show's episodes (layer 2 of
 * ad skipping, ROADMAP M2). A sound is a 1 to 4 s piece of one episode, kept as 16 kHz mono PCM, per show, with the
 * break category it marks and an optional name. Matching finds where it plays in other downloads of the show; what a
 * match does to playback is M2-S7's (break rules), so in M2-S6 a match is only stored and listed.
 */
data class SoundTemplate(
    val id: Long,
    val feedId: Long,
    val category: BreakCategory,
    /** Cleaned by [SoundTemplateRules.cleanName]; null when the owner gave none. */
    val name: String?,
    val lengthMs: Long,
    val createdAt: Long,
    /** The episode it was taken from and where in it, for the owner's reference (no link: the episode may go). */
    val sourceEpisodeId: Long?,
    val sourceStartMs: Long?,
    /** M2-S7: how it marks breaks. */
    val rule: SoundBreakRule = SoundBreakRule(),
    /** M2-S7: the score a match needs, raised by corrections ([SoundCorrections]). */
    val threshold: Float = SoundTemplateRules.DEFAULT_THRESHOLD,
    /** M2-S7: how many skips of its breaks were corrected since it last skipped by itself. */
    val corrections: Int = 0,
    /** M2-S7: since when its breaks wait for "Skip ad" (corrected too often), or null. */
    val buttonOnlySince: Long? = null,
)

/** A sound being saved: [pcm] is 16 kHz mono, -1..1, already trimmed to 1 to 4 s. */
class NewSoundTemplate(
    val feedId: Long,
    val category: BreakCategory,
    val name: String?,
    val pcm: FloatArray,
    val sourceEpisodeId: Long?,
    val sourceStartMs: Long?,
)

/**
 * Where a sound was found in one download: from [startMs] for the sound's length, with the normalized
 * cross-correlation [score] (0 to 1; [SoundTemplateRules.MATCH_THRESHOLD] and up are kept).
 */
data class SoundMatch(val episodeId: Long, val templateId: Long, val startMs: Long, val endMs: Long, val score: Float)

/**
 * One download copy ([completedAt]) searched for one sound: when, how much audio, what it cost in CPU time (the
 * ROADMAP target: under 30 s of background CPU per hour of audio), how many matches, or why it failed.
 */
data class SoundScan(
    val episodeId: Long,
    val templateId: Long,
    val completedAt: Long,
    val scannedAt: Long,
    val audioMs: Long,
    val cpuMs: Long,
    val matches: Int,
    val problem: DecodeProblem?,
)

/** What "Mark ad sound" decoded: the window around the position, 16 kHz mono, starting at [startMs] in the episode. */
class CapturedSound(val episodeId: Long, val feedId: Long, val startMs: Long, val pcm: FloatArray) {
    val lengthMs: Long get() = SoundTemplateRules.samplesToMs(pcm.size)
}

sealed interface SoundCaptureResult {
    class Captured(val sound: CapturedSound) : SoundCaptureResult

    /** Only a downloaded episode can be decoded (PcmReader reads files). */
    data object NotDownloaded : SoundCaptureResult

    data class Failed(val problem: DecodeProblem) : SoundCaptureResult
}

/** A capture window inside an episode, in ms. */
data class CaptureWindow(val startMs: Long, val endMs: Long) {
    val lengthMs: Long get() = endMs - startMs
}

/** The rules for taking, keeping and finding sounds (M2-S6). Plain values, so the UI and the jobs agree. */
object SoundTemplateRules {
    /** The rate sounds are kept and matched at (M2.md: log-mel spectrograms of 16 kHz mono). */
    const val SAMPLE_RATE = 16_000

    /** M2.md: trim to 1 to 4 s. */
    const val MIN_LENGTH_MS = 1_000L
    const val MAX_LENGTH_MS = 4_000L

    /** M2.md: "the last 10 s around the current position": 9 s before it and 1 s after (reaction time). */
    const val CAPTURE_BEFORE_MS = 9_000L
    const val CAPTURE_AFTER_MS = 1_000L
    const val CAPTURE_MS = CAPTURE_BEFORE_MS + CAPTURE_AFTER_MS

    const val MAX_NAME_CHARS = 60

    /** Matching every download against more would cost more CPU than the ROADMAP target allows. */
    const val MAX_TEMPLATES_PER_SHOW = 20

    /**
     * The most of a show's sounds that start breaks. A restored backup can hold more than [MAX_TEMPLATES_PER_SHOW]; the
     * oldest this many start breaks (any can end one). One skip can cover all of these, so a skip's stored sounds are
     * read up to this many too: a correction never misses one that made the skip.
     */
    const val MAX_TEMPLATES_IN_USE = 100

    /** One sound in one episode: more than this is a hostile or broken file, or a sound that is everywhere. */
    const val MAX_MATCHES_PER_SCAN = 100

    /**
     * The normalized cross-correlation from which a search keeps a match; it marks a break from [DEFAULT_THRESHOLD] up.
     * Tuned on the synthetic episodes in TemplateMatcherTest: the chime in a pause scores about 0.92 and up from -14 dB
     * to +6 dB, about 0.87 at 3 % faster or slower, and about 0.75 over continuing talk; speech-like audio, noise and
     * another chime stay near 0.3 (the tests require under 0.45). Real shows score higher than that where the sound
     * isn't. The Developer screen lists every match kept, with its score.
     */
    const val MATCH_THRESHOLD = 0.6f

    /**
     * The score a new sound's matches need to mark a break. From 44 repeating clips of five public shows (2026-12-24,
     * docs/PROGRESS.md): it keeps 112 of 118 true matches and 42 of 1,428 false ones.
     */
    const val DEFAULT_THRESHOLD = 0.8f

    val MIN_SAMPLES: Int = msToSamples(MIN_LENGTH_MS)
    val MAX_SAMPLES: Int = msToSamples(MAX_LENGTH_MS)

    fun msToSamples(ms: Long): Int = (ms * SAMPLE_RATE / 1000).toInt()

    fun samplesToMs(samples: Int): Long = samples * 1000L / SAMPLE_RATE

    /**
     * The 10 s taken around [positionMs] in an episode of [lengthMs] (null or not positive: unknown): 9 s before and
     * 1 s after, moved to fit inside the episode. Null when not even [MIN_LENGTH_MS] fits.
     */
    fun captureWindow(positionMs: Long, lengthMs: Long?): CaptureWindow? {
        val length = lengthMs?.takeIf { it > 0 }
        val position = if (length != null) positionMs.coerceIn(0, length) else positionMs.coerceAtLeast(0)
        var start = (position - CAPTURE_BEFORE_MS).coerceAtLeast(0)
        var end = start + CAPTURE_MS
        if (length != null && end > length) {
            end = length
            start = (end - CAPTURE_MS).coerceAtLeast(0)
        }
        return CaptureWindow(start, end).takeIf { it.lengthMs >= MIN_LENGTH_MS }
    }

    /**
     * The trim from [startMs] to [endMs] inside a capture of [captureMs], held to it and to 1 to 4 s: a range longer
     * than 4 s keeps its start, one shorter than 1 s grows forwards (or backwards at the end). Null when the capture
     * itself is under 1 s.
     */
    fun trim(startMs: Long, endMs: Long, captureMs: Long): CaptureWindow? {
        if (captureMs < MIN_LENGTH_MS) return null
        var start = minOf(startMs, endMs).coerceIn(0, captureMs)
        var end = maxOf(startMs, endMs).coerceIn(0, captureMs)
        if (end - start > MAX_LENGTH_MS) end = start + MAX_LENGTH_MS
        if (end - start < MIN_LENGTH_MS) {
            end = (start + MIN_LENGTH_MS).coerceAtMost(captureMs)
            start = end - MIN_LENGTH_MS
        }
        return CaptureWindow(start, end)
    }

    /** Control characters out, runs of white space as one space, at most [MAX_NAME_CHARS] characters; blank is null. */
    fun cleanName(raw: String?): String? = CleanText.label(raw, MAX_NAME_CHARS)
}

/** A sound's PCM as stored: 16-bit little-endian mono at [SoundTemplateRules.SAMPLE_RATE]. */
object SoundPcm {
    fun encode(pcm: FloatArray): ByteArray {
        val out = ByteArray(pcm.size * 2)
        for (i in pcm.indices) {
            val x = pcm[i]
            val v = if (x.isNaN()) 0 else (x.coerceIn(-1f, 1f) * 32767f).roundToInt()
            out[2 * i] = v.toByte()
            out[2 * i + 1] = (v shr 8).toByte()
        }
        return out
    }

    /** The samples, or null when [bytes] can't be a sound (odd size, under 1 s or over 4 s): a damaged row is skipped. */
    fun decode(bytes: ByteArray?): FloatArray? {
        if (bytes == null || bytes.size % 2 != 0) return null
        val n = bytes.size / 2
        if (n < SoundTemplateRules.MIN_SAMPLES || n > SoundTemplateRules.MAX_SAMPLES) return null
        return FloatArray(n) { i ->
            val v = (bytes[2 * i].toInt() and 0xFF) or (bytes[2 * i + 1].toInt() shl 8)
            v.toShort() / 32768f
        }
    }
}
