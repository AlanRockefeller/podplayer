/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import us.dikarya.podplayer.core.data.media.MediaPaths
import us.dikarya.podplayer.core.data.repo.Repositories
import us.dikarya.podplayer.core.model.CapturedSound
import us.dikarya.podplayer.core.model.DecodeProblem
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.model.SoundCaptureResult
import us.dikarya.podplayer.core.model.SoundTemplateRules

/** What "Mark ad sound" calls: the window around [positionMs] in [episodeId], decoded. */
fun interface SoundCapturer {
    suspend fun capture(episodeId: Long, positionMs: Long): SoundCaptureResult
}

/**
 * "Mark ad sound" (M2-S6): decodes the 10 s around a position in a downloaded episode ([SoundTemplateRules.captureWindow])
 * to 16 kHz mono with [PcmReader]'s window, for the waveform the owner trims. Only downloads: [PcmReader] reads files.
 * It runs on an I/O thread rather than [AudioThread], so the owner never waits behind a background scan; the window is
 * at most 10 s and the reader keeps its limits.
 */
class SoundCapture(
    private val repositories: suspend () -> Repositories?,
    private val paths: MediaPaths,
    private val reader: PcmReader,
) : SoundCapturer {
    override suspend fun capture(episodeId: Long, positionMs: Long): SoundCaptureResult {
        val repos = repositories() ?: return SoundCaptureResult.Failed(DecodeProblem.Unreadable)
        val media = repos.media.get(episodeId)
        if (media == null || media.state != DownloadState.Complete) return SoundCaptureResult.NotDownloaded
        val episode = repos.episodes.get(episodeId) ?: return SoundCaptureResult.NotDownloaded
        val window = SoundTemplateRules.captureWindow(positionMs, media.probedDurationMs ?: episode.durationMs)
            ?: return SoundCaptureResult.Failed(DecodeProblem.Unrecognized)
        return withContext(Dispatchers.IO) {
            // Finding the file touches the disk (canonical paths), and the caller may be the UI's scope (CodeRabbit, PR 36).
            val file = paths.resolve(media.relativePath) ?: return@withContext SoundCaptureResult.NotDownloaded
            val job = coroutineContext[Job]
            val limit = SoundTemplateRules.msToSamples(SoundTemplateRules.CAPTURE_MS)
            val pcm = FloatArray(limit)
            var count = 0
            val tap = MonoTap(null) { block, n ->
                val take = minOf(n, limit - count)
                block.copyInto(pcm, count, 0, take)
                count += take
            }
            val result = reader.read(file, tap, cancelled = { job?.isActive == false }, startUs = window.startMs * 1_000, endUs = window.endMs * 1_000)
            when (result) {
                is PcmResult.Failed -> SoundCaptureResult.Failed(result.problem)
                is PcmResult.Done -> if (count < SoundTemplateRules.MIN_SAMPLES) {
                    SoundCaptureResult.Failed(DecodeProblem.Unrecognized)
                } else {
                    SoundCaptureResult.Captured(CapturedSound(episodeId, episode.feedId, result.startUs / 1_000, pcm.copyOf(count)))
                }
            }
        }
    }
}
