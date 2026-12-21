/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

@file:OptIn(UnstableApi::class)

package us.dikarya.podplayer.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The loudness gain, in dB, of each episode in the player (M2-S2), kept by the engine from each episode's
 * measurement, its show's setting and the global switch. Read on the audio thread, written on the main thread.
 */
class LoudnessGains {
    private val gains = ConcurrentHashMap<Long, Float>()

    /** [gainDb] null: no levelling for this episode (none measured, or levelling is off). */
    fun set(episodeId: Long, gainDb: Float?) {
        if (gainDb == null || !gainDb.isFinite()) gains.remove(episodeId) else gains[episodeId] = gainDb
    }

    fun gainDb(episodeId: Long): Float? = gains[episodeId]

    /** Forgets every episode but [ids] (those no longer in the player). */
    fun retainOnly(ids: Set<Long>) {
        gains.keys.retainAll(ids)
    }
}

/**
 * Loudness levelling in the ExoPlayer audio sink (M2-S2). Always active on 16-bit and float PCM, so turning levelling
 * on or off mid-episode never reconfigures or flushes the sink: the gain ramps over [RAMP_SECONDS] instead.
 *
 * The gain follows the episode whose samples are being processed, not the one the player shows: the sink names the
 * new stream (period → item → [ItemSource]) when it starts it, which for a queued episode is while the previous one
 * is still audible. Only items playing from a downloaded file get a gain; streams and part-downloads get none
 * (M2.md). While the gain is above 0 dB a peak limiter (instant attack, [RELEASE_SECONDS] release, channels linked)
 * keeps every sample at or below [CEILING], so a boost never clips.
 */
class LoudnessProcessor(private val gains: LoudnessGains) : BaseAudioProcessor() {
    /** The file episode being processed; null for a stream (or nothing known yet). */
    @Volatile
    private var episodeId: Long? = null

    private var current = 1f
    private var rampTarget = 1f
    private var rampDelta = 0f
    private var rampFrames = 1f
    private var limiter = 1f
    private var releaseCoefficient = 0f
    private val period = Timeline.Period()
    private val window = Timeline.Window()

    /** Called with each new stream's episode (null: a stream) and the frames processed before it. For tests. */
    @Volatile
    internal var onStream: ((episodeId: Long?, framesBefore: Long) -> Unit)? = null

    private var framesProcessed = 0L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        val rate = inputAudioFormat.sampleRate.coerceAtLeast(1)
        rampFrames = (RAMP_SECONDS * rate).coerceAtLeast(1f)
        releaseCoefficient = (1 - exp(-1.0 / (RELEASE_SECONDS * rate))).toFloat()
        return inputAudioFormat
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        val timeline = streamMetadata.timeline
        val uid = streamMetadata.periodUid
        // A flush for a seek carries no stream: the same episode goes on.
        if (uid != null && !timeline.isEmpty) {
            val source = try {
                val index = timeline.getPeriodByUid(uid, period).windowIndex
                ItemSource.of(timeline.getWindow(index, window).mediaItem)
            } catch (_: RuntimeException) {
                null
            }
            episodeId = source?.takeIf { it.file != null }?.episodeId
            onStream?.invoke(episodeId, framesProcessed)
            // A new episode starts at its own gain: there's nothing before it to ramp from.
            current = target()
            rampTarget = current
            limiter = 1f
        }
    }

    override fun onReset() {
        episodeId = null
        current = 1f
        rampTarget = 1f
        limiter = 1f
    }

    private fun target(): Float {
        val id = episodeId ?: return 1f
        val db = gains.gainDb(id) ?: return 1f
        return 10f.pow(db / 20f)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        val channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        val isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        val bytesPerSample = if (isFloat) 4 else 2
        val frames = remaining / (bytesPerSample * channels)
        framesProcessed += frames
        val out = replaceOutputBuffer(frames * bytesPerSample * channels).order(ByteOrder.nativeOrder())
        val input = inputBuffer.order(ByteOrder.nativeOrder())
        val target = target()
        if (target != rampTarget) {
            // Linear over RAMP_SECONDS from what is audible now: the limiter's hold is folded into the gain, so the
            // ramp alone leads to the new gain and the limiter's 150 ms release doesn't drag on after it (switching
            // off while the limiter holds left the sound turned down well past the ramp). A peak during the ramp
            // can still engage the limiter; once not boosting it lets go within one more ramp's time.
            current *= limiter
            limiter = 1f
            rampTarget = target
            rampDelta = (target - current) / rampFrames
        }
        val samples = FloatArray(channels)
        for (f in 0 until frames) {
            if (current != rampTarget) {
                current += rampDelta
                if ((rampDelta > 0 && current >= rampTarget) || (rampDelta <= 0 && current <= rampTarget)) current = rampTarget
            }
            var peak = 0f
            for (c in 0 until channels) {
                val x = if (isFloat) input.getFloat() else input.getShort() / 32768f
                samples[c] = x
                val a = abs(x * current)
                if (a > peak) peak = a
            }
            // The limiter acts only while boosting (or ramping towards a boost, which may start below 0 dB once a held
            // limiter is folded into the gain): at 0 dB or below the input's own peaks are left as they are.
            val boosting = current > 1f || rampTarget > 1f
            val needed = if (boosting && peak > CEILING) CEILING / peak else 1f
            limiter = when {
                needed < limiter -> needed
                // Not boosting: there is nothing to hold back, so let go within one ramp's time.
                !boosting -> minOf(1f, limiter + 1f / rampFrames)
                else -> minOf(needed, limiter + (1f - limiter) * releaseCoefficient)
            }
            if (limiter > 0.99999f && needed == 1f) limiter = 1f
            val g = current * limiter
            for (c in 0 until channels) {
                val y = samples[c] * g
                if (isFloat) {
                    out.putFloat(y)
                } else {
                    out.putShort((y * 32768f).roundToInt().coerceIn(-32768, 32767).toShort())
                }
            }
        }
        // Bytes of a part frame (never sent by Media3) are consumed unchanged in count.
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    companion object {
        /** −1 dBFS: headroom for the decoder-to-DAC path and lossy re-encoding over Bluetooth. */
        val CEILING: Float = 10f.pow(-1f / 20f)
        const val RAMP_SECONDS = 0.05f
        const val RELEASE_SECONDS = 0.15f
    }
}
