/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import android.os.Process
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import us.dikarya.podplayer.core.data.logs.AppLog
import us.dikarya.podplayer.core.data.media.MediaPaths
import us.dikarya.podplayer.core.data.repo.LoudnessJob
import us.dikarya.podplayer.core.data.repo.Repositories
import us.dikarya.podplayer.core.model.DecodeProblem
import us.dikarya.podplayer.core.model.LoudnessMeasurement

/** What [LoudnessWorker] runs: measure every finished download not yet measured; returns how many were stored. */
fun interface LoudnessTask {
    suspend fun measurePending(stopped: () -> Boolean): Int
}

/**
 * Measures finished downloads (M2-S2): decodes each with [PcmReader] into a BS.1770 [LoudnessMeter] and stores the
 * result with that download. One file at a time (the whole app), on one thread at background priority, so playback
 * and the screens keep the CPU. No per-episode lock is held while decoding: the result is stored only if the same
 * download is still on the phone (the repository checks), so a deletion or a new download simply wins.
 *
 * Every outcome is stored except a stop on purpose, so a file that can't be decoded isn't tried again (the
 * Developer screen says why) and one that was stopped is measured next time.
 */
class LoudnessMeasurer(
    private val repositories: suspend () -> Repositories?,
    private val paths: MediaPaths,
    private val reader: PcmReader,
    private val log: AppLog,
    private val clock: () -> Long = System::currentTimeMillis,
    private val dispatcher: CoroutineDispatcher = backgroundThread,
) : LoudnessTask {
    private val mutex = Mutex()

    override suspend fun measurePending(stopped: () -> Boolean): Int = mutex.withLock {
        val repos = repositories() ?: return@withLock 0
        val tried = HashSet<LoudnessJob>()
        var stored = 0
        while (!stopped()) {
            val job = repos.loudness.pending().firstOrNull { it !in tried } ?: break
            tried += job
            val measurement = withContext(dispatcher) { measure(job, stopped) } ?: break
            if (repos.loudness.store(measurement)) {
                stored++
                log.i(TAG, describe(measurement))
            }
        }
        stored
    }

    suspend fun measurePending(): Int = measurePending { false }

    /** Null when stopped on purpose (nothing to store). */
    private fun measure(job: LoudnessJob, stopped: () -> Boolean): LoudnessMeasurement? {
        val file: File? = paths.resolve(job.relativePath)
        var meter: LoudnessMeter? = null
        val sink = object : PcmSink {
            override fun format(sampleRate: Int, channels: Int) {
                meter = meter?.apply { reconfigure(sampleRate, channels) } ?: LoudnessMeter(sampleRate, channels)
            }

            override fun pcm(samples: FloatArray, frames: Int) {
                meter?.add(samples, frames)
            }
        }
        val result = if (file == null) PcmResult.Failed(DecodeProblem.Unreadable) else reader.read(file, sink, stopped)
        fun base(problem: DecodeProblem?) = LoudnessMeasurement(
            episodeId = job.episodeId,
            completedAt = job.completedAt,
            integratedLufs = null,
            samplePeak = null,
            channels = 0,
            sampleRate = 0,
            durationMs = 0,
            decodeMs = 0,
            peakHeapBytes = 0,
            decoder = null,
            problem = problem,
            measuredAt = clock(),
        )
        return when (result) {
            is PcmResult.Failed -> if (result.problem == DecodeProblem.Cancelled) {
                null
            } else {
                base(result.problem).copy(decoder = result.decoder, decodeMs = result.wallMs)
            }
            is PcmResult.Done -> base(null).copy(
                integratedLufs = meter?.integratedLufs(),
                samplePeak = meter?.samplePeak,
                channels = result.channels,
                sampleRate = result.sampleRate,
                durationMs = result.durationMs,
                decodeMs = result.wallMs,
                peakHeapBytes = result.peakHeapBytes,
                decoder = result.decoder,
            )
        }
    }

    private fun describe(m: LoudnessMeasurement): String {
        val what = when {
            m.problem != null -> "couldn't be measured (${m.problem})"
            m.integratedLufs == null -> "has no measurable loudness (silent)"
            else -> String.format(Locale.US, "measured %.1f LUFS", m.integratedLufs)
        }
        val speed = if (m.decodeMs > 0 && m.durationMs > 0) String.format(Locale.US, ", %.0f× real time", m.durationMs.toDouble() / m.decodeMs) else ""
        return "Episode ${m.episodeId} $what in ${m.decodeMs} ms$speed (${m.decoder ?: "no decoder"})"
    }

    companion object {
        private const val TAG = "Loudness"

        /** One thread for every measurement, at background priority (low-priority work, M2.md). */
        private val backgroundThread: CoroutineDispatcher by lazy {
            Executors.newSingleThreadExecutor { runnable ->
                Thread({
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                    runnable.run()
                }, "loudness").apply { isDaemon = true }
            }.asCoroutineDispatcher()
        }
    }
}
