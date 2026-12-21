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
 * M2-S2: measures finished downloads in the background. One unique chain (APPEND_OR_REPLACE), so measurements never
 * run side by side, and each run measures everything still pending. Waits for a battery that isn't low; it doesn't
 * wait for charging or idle (WorkManager can only require those, and requiring them would leave an episode played
 * soon after its download without levelling: recorded in PROGRESS). Never fails, so the chain keeps going.
 */
class LoudnessWorker(
    context: Context,
    params: WorkerParameters,
    private val task: LoudnessTask,
    private val log: AppLog? = null,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        task.measurePending { isStopped }
        Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log?.e(TAG, "Measuring loudness stopped on an unexpected error; the next run tries again", e)
        Result.success()
    }

    companion object {
        private const val TAG = "LoudnessWorker"
        const val NAME = "loudness"

        /** After a download completes, and at start-up for downloads finished before (or while the app was away). */
        fun enqueue(workManager: WorkManager) {
            val request = OneTimeWorkRequestBuilder<LoudnessWorker>()
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .build()
            workManager.enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }
}
