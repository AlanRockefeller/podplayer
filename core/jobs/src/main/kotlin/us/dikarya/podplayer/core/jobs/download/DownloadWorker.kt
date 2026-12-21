/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.download

import android.content.Context
import android.annotation.SuppressLint
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import us.dikarya.podplayer.core.data.logs.AppLog
import us.dikarya.podplayer.core.jobs.DownloadNotifications

/**
 * One episode's download as WorkManager work (SPEC §9).
 *
 * Owner-started downloads run as a foreground service of type `dataSync` with a progress notification. If
 * Android refuses the foreground service (the app is in the background, or on Android 15+ the daily
 * `dataSync` allowance is used up), the download carries on as ordinary background work, which Android may
 * stop and WorkManager resumes later, from the bytes already on disk.
 *
 * Android 15+ `onTimeout`: WorkManager's foreground service handles the system callback and stops this worker
 * with [WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT]. The runner then stops writing, saves the partial
 * file as paused and logs why, and WorkManager reschedules the work.
 */
class DownloadWorker(
    context: Context,
    params: WorkerParameters,
    private val task: DownloadTask,
    private val notifications: DownloadNotifications,
    private val log: AppLog? = null,
) : CoroutineWorker(context, params) {
    private val episodeId: Long get() = inputData.getLong(KEY_EPISODE, -1)
    private val title: String? get() = inputData.getString(KEY_TITLE)

    /** SPEC §9: auto-downloads run as background work; the owner didn't start them. */
    private val foreground: Boolean get() = !inputData.getBoolean(KEY_AUTO, false)

    override suspend fun doWork(): Result {
        val id = episodeId
        if (id <= 0) return Result.failure()
        if (foreground) goForeground(notifications.foregroundInfo(this.id, id, title, 0, null))
        val progress = AtomicReference<Pair<Long, Long?>?>(null)
        val outcome = try {
            coroutineScope {
                val updater = launch {
                    var shown: Pair<Long, Long?>? = null
                    while (true) {
                        delay(PROGRESS_UPDATE_MS)
                        val now = progress.get()
                        if (now != null && now != shown) {
                            shown = now
                            setProgress(workDataOf(KEY_BYTES to now.first, KEY_TOTAL to (now.second ?: -1L)))
                            if (foreground) goForeground(notifications.foregroundInfo(this@DownloadWorker.id, id, title, now.first, now.second))
                        }
                    }
                }
                try {
                    task.run(id, { bytes, total -> progress.set(bytes to total) }, ::currentStopCause)
                } finally {
                    updater.cancel()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            unexpected(id, e)
        } catch (e: OutOfMemoryError) {
            // A hostile file's declared sizes can ask for more memory than there is (JOBS-2). The allocation failed,
            // so nothing is held; uncaught, WorkManager would fail the work silently.
            unexpected(id, e)
        }
        return when (outcome) {
            DownloadOutcome.Completed, DownloadOutcome.AlreadyComplete, DownloadOutcome.Gone -> Result.success()
            is DownloadOutcome.Failed -> Result.failure()
            is DownloadOutcome.Retry -> {
                // Real transfer failures as the runner counts them; WorkManager's run count also counts restarts after
                // Android stopped the work (JOBS-4), so it is only the fallback for errors the runner didn't count,
                // and the hard ceiling for failures the download log no longer holds (MAX_RUNS).
                val runs = runAttemptCount + 1
                val failures = outcome.failures ?: runs
                if (failures >= MAX_ATTEMPTS || runs >= MAX_RUNS) {
                    task.gaveUp(id, if (failures >= MAX_ATTEMPTS) failures else runs)
                    Result.failure()
                } else {
                    Result.retry()
                }
            }
        }
    }

    /** Not a failure the runner expects (a database or disk error, say): logged, then retried like a dropped transfer. */
    private fun unexpected(episodeId: Long, error: Throwable): DownloadOutcome {
        log?.e(TAG, "Episode $episodeId: the download stopped on an unexpected error; it will be tried again", error)
        return DownloadOutcome.Retry("unexpected error")
    }

    /** Used for expedited work on Android 11 and older; downloads aren't expedited, but this keeps it safe. */
    override suspend fun getForegroundInfo(): ForegroundInfo = notifications.foregroundInfo(id, episodeId, title, 0, null)

    private suspend fun goForeground(info: ForegroundInfo) {
        try {
            setForeground(info)
        } catch (_: IllegalStateException) {
            // Not allowed now (for example the app went to the background); continue as background work.
        }
    }

    // getStopReason() is marked API 31, but in WorkManager 2.12 it only reads WorkManager's own field, which it sets
    // on every API level (STOP_REASON_CANCELLED_BY_APP on a cancel). Below 31, ignoring it logged the owner's
    // Cancel as a system stop (JOBS-6).
    @SuppressLint("NewApi")
    private fun currentStopCause(): StopCause = stopCauseFor(stopReason)

    companion object {
        const val KEY_EPISODE = "episode"
        const val KEY_TITLE = "title"
        const val KEY_AUTO = "auto"
        const val KEY_BYTES = "bytes"
        const val KEY_TOTAL = "total"
        /**
         * A dropped transfer is tried again, resuming from the bytes on disk, for about a day before it gives up:
         * backoff starts at [Downloads.BACKOFF_SECONDS] and doubles up to WorkManager's 5-hour ceiling (1, 2, 4 …
         * 256 minutes, then 5 hours), about 23 hours over 12 retries. Waiting for a network doesn't count as an
         * attempt, and neither does a restart after Android stopped the work: only real transfer failures count,
         * as the runner reports them in [DownloadOutcome.Retry.failures] (JOBS-4). Owner, 2026-12-01: "rather than
         * telling the user that it failed, we should retry" (was 5, about 15 minutes).
         */
        const val MAX_ATTEMPTS = 13

        /**
         * The hard ceiling on runs (WorkManager's runAttemptCount, which counts restarts after Android stopped the
         * work too), whatever the failure count says. The runner counts failures in the download log, which keeps
         * 1,000 rows across all episodes: with many downloads retrying, an episode's older failures are trimmed and
         * its count could stay below [MAX_ATTEMPTS] forever, retrying without end (Codex, PR #27). Four times
         * [MAX_ATTEMPTS]: a stopped download restarts at once once its backoff has passed, so with the 10-minute
         * background limit this is about 8 hours of transfer time, far beyond what an episode needs. Giving up keeps
         * the bytes; downloading again resumes.
         */
        const val MAX_RUNS = 4 * MAX_ATTEMPTS
        private const val PROGRESS_UPDATE_MS = 1_000L
        private const val TAG = "DownloadWorker"

        fun stopCauseFor(reason: Int): StopCause = when (reason) {
            WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT -> StopCause.ForegroundTimeout
            WorkInfo.STOP_REASON_CANCELLED_BY_APP -> StopCause.Owner
            else -> StopCause.System
        }
    }
}
