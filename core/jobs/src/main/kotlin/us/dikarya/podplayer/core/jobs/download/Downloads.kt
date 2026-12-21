/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.download

import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.model.Episode
import us.dikarya.podplayer.core.data.logs.AppLog
import us.dikarya.podplayer.core.data.media.MediaPaths
import us.dikarya.podplayer.core.data.repo.Repositories
import us.dikarya.podplayer.core.jobs.DownloadNotifications

/**
 * What the app calls to download, stop and delete episodes (SPEC §9). Each episode's download is unique
 * WorkManager work: asking again while it waits or runs changes nothing.
 */
class Downloads(
    private val workManager: () -> WorkManager,
    private val repositories: suspend () -> Repositories?,
    private val wifiOnly: suspend () -> Boolean,
    /** Auto-downloads' own network rule (SPEC §9), separate from [wifiOnly]. */
    private val autoWifiOnly: suspend () -> Boolean,
    private val runner: DownloadRunner,
    private val paths: MediaPaths,
    private val log: AppLog,
) {
    /**
     * Queues a download. An owner-started one waits for Wi-Fi (an unmetered network) when the Wi-Fi-only setting
     * is on, which is the default, and runs in the foreground. An [auto] one (SPEC §9: the owner didn't start it)
     * follows the auto-download network setting and runs as background work. The owner asking for an episode
     * whose auto-download is still waiting turns it into the owner's download, same work id. Returns false if
     * there is nothing to download.
     *
     * Reading the network setting and queuing the work hold the same lock as [applyNetworkSetting], so a setting
     * changed in between is applied to this download too, instead of running before the work exists. Recording
     * the download ([DownloadRunner.queue]) happens before that lock: it waits for the episode's own lock, which a
     * running transfer holds, and nothing else may wait behind that.
     *
     * Once the download is recorded, its work is submitted even if the caller is cancelled meanwhile: a record
     * left Queued without work would never run, and an auto-download isn't asked for again (CodeRabbit, PR #9).
     */
    suspend fun enqueue(episodeId: Long, auto: Boolean = false): Boolean {
        val episode = repositories()?.episodes?.get(episodeId) ?: return false
        // Its show is being unsubscribed ([removeFeed]): nothing of it may be queued meanwhile (JOBS-8).
        if (episode.feedId in removing) return false
        if (!runner.queue(episodeId)) return false
        return withContext(NonCancellable) { applying.withLock { submit(episode, auto) } }
    }

    private suspend fun submit(episode: Episode, auto: Boolean): Boolean {
        val episodeId = episode.id
        if (!auto) {
            val waitingAuto = waitingWork(episodeId)?.takeIf { TAG_AUTO in it.tags }
            if (waitingAuto != null) {
                val result = withContext(Dispatchers.IO) { workManager().updateWork(request(episode, wifiOnly(), waitingAuto.id, auto = false)).get() }
                if (result != WorkManager.UpdateResult.NOT_APPLIED) return true
            }
        }
        val network = if (auto) autoWifiOnly() else wifiOnly()
        workManager().enqueueUniqueWork(workName(episodeId), ExistingWorkPolicy.KEEP, request(episode, network, id = null, auto = auto))
        return true
    }

    private suspend fun waitingWork(episodeId: Long): WorkInfo? =
        withContext(Dispatchers.IO) { workManager().getWorkInfosForUniqueWork(workName(episodeId)).get() }
            .firstOrNull { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }

    /** Work that will still run: waiting, or running now (a new rule then applies to its next attempt). */
    private suspend fun unfinishedWork(episodeId: Long): WorkInfo? =
        withContext(Dispatchers.IO) { workManager().getWorkInfosForUniqueWork(workName(episodeId)).get() }
            .firstOrNull { !it.state.isFinished }

    /**
     * Moves every download that is still waiting to the current network settings (the owner changed one, or a
     * restore did): owner downloads to the Wi-Fi-only setting, auto-downloads to their own. Each keeps its
     * WorkManager id and its record, so nothing restarts or loses its place. A download already running finishes
     * on the network it has; the new rule applies if it has to run again. Returns how many waiting downloads were
     * updated.
     *
     * One at a time, each reading the settings once it holds the lock: every setting change is written before
     * its apply starts, so the last apply to run always sees the newest settings, and a slower, older one (the
     * one at startup) can't overwrite them with what it read earlier.
     */
    suspend fun applyNetworkSetting(): Int = applying.withLock { applyNetworkSettingNow() }

    private val applying = Mutex()

    private suspend fun applyNetworkSettingNow(): Int {
        val repos = repositories() ?: return 0
        val wifiOnly = wifiOnly()
        val autoWifiOnly = autoWifiOnly()
        // Paused too: a transfer that dropped is Paused while its work waits to retry. The work's own state keeps
        // finished (stopped, given up) downloads out.
        val waiting = repos.media.observeAll().first().filter {
            it.state == DownloadState.Queued || it.state == DownloadState.Downloading || it.state == DownloadState.Paused
        }
        var updated = 0
        var updatedAuto = 0
        for (file in waiting) {
            val episode = repos.episodes.get(file.episodeId) ?: continue
            val info = unfinishedWork(file.episodeId) ?: continue
            val auto = TAG_AUTO in info.tags
            val request = request(episode, if (auto) autoWifiOnly else wifiOnly, info.id, auto)
            val result = withContext(Dispatchers.IO) { workManager().updateWork(request).get() }
            if (result != WorkManager.UpdateResult.NOT_APPLIED) if (auto) updatedAuto++ else updated++
        }
        if (updated > 0) log.i(TAG, networkSettingMessage(updated, wifiOnly))
        if (updatedAuto > 0) log.i(TAG, "Auto-downloads: " + networkSettingMessage(updatedAuto, autoWifiOnly))
        return updated + updatedAuto
    }

    /**
     * At start-up: a record left Downloading with no transfer behind it (the process died mid-transfer, or an older
     * build left it so) would show a frozen ring (JOBS-1). Each one whose work isn't running is repaired: Paused with
     * the bytes on disk, back to Queued when nothing is on disk and its work still waits, or cleared when neither.
     * Only Downloading records: a Queued one may be a download whose work is about to be submitted ([enqueue]
     * records it first). A transfer holding the episode's lock is left to its worker, without waiting for it.
     * Returns how many were repaired.
     */
    suspend fun repairInterrupted(): Int = applying.withLock {
        val repos = repositories() ?: return@withLock 0
        val stuck = repos.media.observeAll().first().filter { it.state == DownloadState.Downloading }
        var repaired = 0
        for (file in stuck) {
            val work = unfinishedWork(file.episodeId)
            if (work?.state == WorkInfo.State.RUNNING) continue
            if (runner.repairInterrupted(file.episodeId, workWaiting = work != null)) repaired++
        }
        if (repaired > 0) log.i(TAG, "$repaired downloads left as running by an earlier run were repaired")
        repaired
    }

    private fun request(episode: Episode, wifiOnly: Boolean, id: UUID?, auto: Boolean): OneTimeWorkRequest {
        val network = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        return OneTimeWorkRequestBuilder<DownloadWorker>()
            .apply { if (id != null) setId(id) }
            .setInputData(
                workDataOf(
                    DownloadWorker.KEY_EPISODE to episode.id,
                    DownloadWorker.KEY_TITLE to DownloadNotifications.clean(episode.title),
                    DownloadWorker.KEY_AUTO to auto,
                ),
            )
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag(TAG_ALL)
            .addTag(feedTag(episode.feedId))
            .apply { if (auto) addTag(TAG_AUTO) }
            .build()
    }

    /**
     * Stops a download; the bytes so far are kept, and downloading again resumes. A running one records the stop
     * through its worker; one that isn't running is cleared here, or its record would stay "Queued" or "Downloading"
     * with nothing to run it (JOBS-1). The cancel is awaited first, so the work can't start once this has looked.
     */
    suspend fun cancel(episodeId: Long) {
        withContext(Dispatchers.IO) { workManager().cancelUniqueWork(workName(episodeId)).result.get() }
        runner.stoppedBeforeStart(episodeId)
    }

    /** Stops the download if it runs, then removes the file and its record. */
    suspend fun delete(episodeId: Long) {
        workManager().cancelUniqueWork(workName(episodeId))
        runner.delete(episodeId)
    }

    /**
     * Unsubscribes: stops the feed's downloads and deletes them, removes the feed, whose rows cascade (PROGRESS
     * "Later", S5), and only then deletes its media folder. From the start, [enqueue] refuses the show's episodes, for
     * the owner and for an auto-download pass that read the show before it went (JOBS-8). One that got past that check
     * just before is still handled: its work is cancelled once more after the feed is gone, and a transfer already
     * running deletes its own file when it finds its episode gone.
     *
     * The refusal is kept in memory, not in the database: `feeds.subscribed = 0` already means a show kept aside,
     * whose episodes the owner may download, and an unsubscribe doesn't outlive the process.
     */
    suspend fun removeFeed(feedId: Long) {
        val repos = repositories() ?: return
        removing += feedId
        try {
            cancelFeedWork(feedId)
            for (file in repos.media.forFeed(feedId)) runner.delete(file.episodeId)
            repos.feeds.unsubscribe(feedId)
            cancelFeedWork(feedId)
            withContext(Dispatchers.IO) {
                paths.resolve("${MediaPaths.MEDIA_DIR}/$feedId")?.deleteRecursively()
            }
        } finally {
            removing -= feedId
        }
        log.i(TAG, "Feed $feedId removed with its downloads")
    }

    /** Shows [removeFeed] is removing now. */
    private val removing: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    private suspend fun cancelFeedWork(feedId: Long) {
        withContext(Dispatchers.IO) { workManager().cancelAllWorkByTag(feedTag(feedId)).result.get() }
    }

    companion object {
        /** The app-log line after a Wi-Fi-only change moved [count] waiting downloads. */
        fun networkSettingMessage(count: Int, wifiOnly: Boolean): String = if (count == 1) {
            "1 waiting download now ${if (wifiOnly) "waits for Wi-Fi" else "uses any network"}"
        } else {
            "$count waiting downloads now ${if (wifiOnly) "wait for Wi-Fi" else "use any network"}"
        }

        const val TAG = "Downloads"
        const val TAG_ALL = "download"

        /** Auto-downloads (SPEC §9): background work on their own network rule. */
        const val TAG_AUTO = "download-auto"
        const val BACKOFF_SECONDS = 60L

        fun workName(episodeId: Long) = "download-$episodeId"

        fun feedTag(feedId: Long) = "download-feed-$feedId"
    }
}
