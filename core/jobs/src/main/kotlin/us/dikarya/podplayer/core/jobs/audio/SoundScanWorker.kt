/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlin.coroutines.cancellation.CancellationException
import us.dikarya.podplayer.core.data.logs.AppLog

/**
 * M2-S6: searches finished downloads for their show's sounds in the background. One unique chain (APPEND_OR_REPLACE),
 * so scans never run side by side, each run scanning everything still pending; it waits for a battery that isn't low,
 * like the loudness worker (and on the same thread as it). Never fails, so the chain keeps going.
 */
class SoundScanWorker(
    context: Context,
    params: WorkerParameters,
    private val task: SoundScanTask,
    private val log: AppLog? = null,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        task.scanPending { isStopped }
        Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log?.e(TAG, "Searching downloads for sounds stopped on an unexpected error; the next run tries again", e)
        Result.success()
    }

    companion object {
        private const val TAG = "SoundScanWorker"
        const val NAME = "sound-scan"

        /** After a download completes, after a sound is saved, at start-up and with housekeeping. */
        fun enqueue(workManager: WorkManager) {
            val request = OneTimeWorkRequestBuilder<SoundScanWorker>()
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .build()
            workManager.enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }
}
