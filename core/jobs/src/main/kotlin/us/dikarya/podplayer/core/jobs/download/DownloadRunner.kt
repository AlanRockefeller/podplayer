/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.download

import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import us.dikarya.podplayer.core.data.db.DownloadEvent
import us.dikarya.podplayer.core.data.logs.AppLog
import us.dikarya.podplayer.core.data.media.MediaPaths
import us.dikarya.podplayer.core.data.repo.CleanUpCandidate
import us.dikarya.podplayer.core.data.repo.LogRepository
import us.dikarya.podplayer.core.data.repo.Repositories
import us.dikarya.podplayer.core.jobs.Messages
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.model.Episode
import us.dikarya.podplayer.core.model.EpisodeActionKind
import us.dikarya.podplayer.core.model.MediaFile
import us.dikarya.podplayer.core.net.AddressPolicy
import us.dikarya.podplayer.core.net.NetError
import us.dikarya.podplayer.core.net.NetLimits
import us.dikarya.podplayer.core.net.UrlCheck
import us.dikarya.podplayer.core.net.UrlPolicy
import us.dikarya.podplayer.core.net.Validators
import us.dikarya.podplayer.core.net.download.DownloadRequest
import us.dikarya.podplayer.core.net.download.DownloadResult
import us.dikarya.podplayer.core.net.download.DownloadSink
import us.dikarya.podplayer.core.net.download.FileDownloadSink
import us.dikarya.podplayer.core.net.download.RangeDownloader

sealed interface DownloadOutcome {
    data object Completed : DownloadOutcome

    data object AlreadyComplete : DownloadOutcome

    /** The episode, or its queued download, no longer exists. Nothing to do. */
    data object Gone : DownloadOutcome

    /**
     * Worth trying again later (network, server trouble); the partial file is kept. [failures] counts the real
     * transfer failures since the download was last queued, this one included; null when this one isn't a transfer
     * failure (an unexpected error), and the worker then counts its runs instead.
     */
    data class Retry(val message: String, val failures: Int? = null) : DownloadOutcome

    /** Trying again won't help without a change (refused address, not audio, storage limit, disk full). */
    data class Failed(val message: String) : DownloadOutcome
}

/** Why a running download was stopped, for the log. */
enum class StopCause {
    /** The owner cancelled it. */
    Owner,

    /** Android 15+ ended the foreground service after its daily `dataSync` allowance (`onTimeout`). */
    ForegroundTimeout,

    /** Anything else: constraints no longer met, the system needed resources, the app was updated. */
    System,
}

/** One download, as the worker runs it; [DownloadRunner] in the app, a fake in worker tests. */
fun interface DownloadTask {
    suspend fun run(episodeId: Long, onProgress: (bytes: Long, total: Long?) -> Unit, stopCause: () -> StopCause): DownloadOutcome

    /** The worker stopped retrying. The partial file stays, so downloading again resumes it. */
    suspend fun gaveUp(episodeId: Long, attempts: Int) = Unit
}

/** A mutex per key: a download and a delete of the same episode never overlap. */
class KeyedLocks {
    private val locks = ConcurrentHashMap<Long, Mutex>()

    suspend fun <T> withLock(key: Long, block: suspend () -> T): T = locks.getOrPut(key) { Mutex() }.withLock { block() }

    /** Runs [block] under [key]'s lock if it is free now; null, without waiting, if it isn't. */
    suspend fun <T> tryWithLock(key: Long, block: suspend () -> T): T? {
        val mutex = locks.getOrPut(key) { Mutex() }
        if (!mutex.tryLock()) return null
        try {
            return block()
        } finally {
            mutex.unlock()
        }
    }
}

/**
 * The storage cap across downloads that run at the same time (SPEC §9). Each running download's bytes on disk are
 * counted live; the downloads not running count with the bytes the database records for them, read again whenever
 * one starts or ends. A write that would take the total over the cap is refused.
 */
internal class StorageLedger {
    private val mutex = Mutex()

    /** Guarded by `this`, like [resting], so [take] never sees one updated without the other. */
    private val running = HashMap<Long, AtomicLong>()

    /** Bytes of the downloads not running, as the database had them at the last start or end. */
    private var resting = 0L

    /**
     * [id] starts with [onDisk] bytes already there. Returns its live counter. [recorded] (episode id → bytes the
     * database records) is read first: nothing is registered until the ledger changes in one step, so a start
     * cancelled during the read leaves nothing behind.
     */
    suspend fun enter(recorded: suspend () -> Map<Long, Long>, id: Long, onDisk: Long): AtomicLong = mutex.withLock {
        val all = recorded()
        val counter = AtomicLong(onDisk)
        synchronized(this) {
            running[id] = counter
            resting = restingOf(all)
        }
        counter
    }

    /**
     * [id] ended; its record now holds what it left on disk. Its live count is swapped for that record in one
     * step, so no write in between sees its bytes counted nowhere.
     */
    suspend fun leave(recorded: suspend () -> Map<Long, Long>, id: Long) = mutex.withLock {
        val all = recorded()
        synchronized(this) {
            running.remove(id)
            resting = restingOf(all)
        }
    }

    /**
     * Adds [count] bytes to [counter] if all downloads together stay within [cap]. If not, returns false and
     * [counter] gives its bytes back: the refused download fails and its file is deleted, so the others go on.
     */
    fun take(counter: AtomicLong, count: Long, cap: Long): Boolean = synchronized(this) {
        if (resting + running.values.sumOf { it.get() } + count > cap) {
            counter.set(0)
            return false
        }
        counter.addAndGet(count)
        true
    }

    private fun restingOf(all: Map<Long, Long>): Long = all.filterKeys { it !in running }.values.sum()
}

/**
 * Downloads one episode (SPEC §9, LESSONS "Downloads"): through the gated engine with the feed's address
 * policy, into a generated path in app-private storage, resuming a partial file with `Range` + `If-Range`.
 * The storage cap is the engine's byte limit. A finished transfer only becomes [DownloadState.Complete] when
 * the Media3 probe recognises audio and reads its duration; the declared length and MIME type are ignored.
 * Every step goes into the download log, redacted.
 */
class DownloadRunner(
    private val repositories: suspend () -> Repositories?,
    private val paths: MediaPaths,
    private val storageCap: suspend () -> Long,
    private val engine: RangeDownloader,
    private val probe: AudioProbe,
    private val log: AppLog,
    private val locks: KeyedLocks,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sinkFactory: (File) -> DownloadSink = ::FileDownloadSink,
    /** After a download is complete and recorded (M2-S1: its file's chapters). Failures are logged, never fatal. */
    private val onComplete: suspend (Long) -> Unit = {},
) : DownloadTask {
    private val ledger = StorageLedger()

    /**
     * Records that the owner wants this episode downloaded. Returns false when there is nothing to queue:
     * an unknown episode, or a download that is already complete.
     */
    suspend fun queue(episodeId: Long): Boolean {
        // Already waiting or running: answer now. A running transfer holds the episode's lock until it ends, and
        // neither the owner's tap nor an auto-download pass should wait for that. Checked again under the lock.
        val state = repositories()?.media?.get(episodeId)?.state
        if (state == DownloadState.Queued || state == DownloadState.Downloading) return true
        return queueLocked(episodeId)
    }

    private suspend fun queueLocked(episodeId: Long): Boolean = locks.withLock(episodeId) {
        val repos = repositories() ?: return@withLock false
        val episode = repos.episodes.get(episodeId) ?: return@withLock false
        val existing = repos.media.get(episodeId)
        if (existing?.state == DownloadState.Complete) return@withLock false
        // Already waiting or running: leave its record alone (the unique work keeps the one in progress).
        if (existing?.state == DownloadState.Queued || existing?.state == DownloadState.Downloading) return@withLock true
        val path = existing?.relativePath ?: paths.relativePathFor(episode.feedId, episode.id, extensionHint(episode))
        // Recorded and reported in full once begun, so the caller always learns of a Queued record and submits its
        // work (Downloads.enqueue).
        withContext(NonCancellable) {
            repos.media.upsert(
                MediaFile(episodeId, path, DownloadState.Queued, existing?.bytesDownloaded ?: 0, existing?.totalBytes, null, null),
                clock(),
            )
            repos.logs.addDownload(episodeId, DownloadEvent.Queued, null)
        }
        true
    }

    override suspend fun run(episodeId: Long, onProgress: (Long, Long?) -> Unit, stopCause: () -> StopCause): DownloadOutcome =
        locks.withLock(episodeId) {
            val repos = repositories() ?: return@withLock DownloadOutcome.Retry("The library isn't open.")
            val episode = repos.episodes.get(episodeId) ?: return@withLock DownloadOutcome.Gone
            val record = repos.media.get(episodeId) ?: return@withLock DownloadOutcome.Gone
            if (record.state == DownloadState.Complete) return@withLock DownloadOutcome.AlreadyComplete
            val file = paths.resolve(record.relativePath)
                ?: return@withLock fail(repos, episodeId, record, null, "The download's file name isn't safe, so it was refused.")
            Attempt(repos, episode, record, file, onProgress, stopCause).run()
        }

    suspend fun run(episodeId: Long): DownloadOutcome = run(episodeId, { _, _ -> }, { StopCause.System })

    override suspend fun gaveUp(episodeId: Long, attempts: Int) = locks.withLock(episodeId) {
        val repos = repositories() ?: return@withLock
        val record = repos.media.get(episodeId)?.takeIf { it.state != DownloadState.Complete } ?: return@withLock
        repos.media.upsert(record.copy(state = DownloadState.Failed), clock())
        repos.logs.addDownload(episodeId, DownloadEvent.Failed, "Gave up after $attempts attempts over about a day. Download again to resume.")
    }

    /**
     * The owner stopped a download whose worker isn't running it now (it was waiting for Wi-Fi or its turn), so no
     * worker is there to record it. With nothing downloaded the episode goes back to "not downloaded"; with part of
     * the file it becomes Paused and can be resumed. A download that is running is left to its worker, which records
     * the stop itself: it holds this lock until it has, so a record still Downloading once the lock is ours has no
     * transfer behind it (the process died mid-transfer and its work was waiting to run again, JOBS-1). Its bytes
     * are the file's, since the last progress save lags behind.
     */
    suspend fun stoppedBeforeStart(episodeId: Long) = locks.withLock(episodeId) {
        val repos = repositories() ?: return@withLock
        val record = repos.media.get(episodeId) ?: return@withLock
        if (record.state != DownloadState.Queued && record.state != DownloadState.Downloading) return@withLock
        val file = paths.resolve(record.relativePath)
        val bytes = if (record.state == DownloadState.Downloading) {
            withContext(Dispatchers.IO) { file?.takeIf { it.isFile }?.length() ?: 0L }
        } else {
            record.bytesDownloaded
        }
        if (bytes == 0L) {
            withContext(Dispatchers.IO) { file?.delete() }
            repos.media.delete(episodeId)
        } else {
            repos.media.upsert(record.copy(state = DownloadState.Paused, bytesDownloaded = bytes))
        }
        repos.logs.addDownload(episodeId, DownloadEvent.Cancelled, null)
    }

    /** Removes the file and the record (SPEC §9 "delete"). Waits for a running download of it to stop first. */

    /**
     * [Downloads.repairInterrupted]: [episodeId]'s record says Downloading but no worker runs it. Done only if its
     * lock is free (a transfer holds it while it runs) and the record still says so; returns whether it was.
     */
    suspend fun repairInterrupted(episodeId: Long, workWaiting: Boolean): Boolean = locks.tryWithLock(episodeId) {
        val repos = repositories() ?: return@tryWithLock false
        val record = repos.media.get(episodeId)?.takeIf { it.state == DownloadState.Downloading } ?: return@tryWithLock false
        val file = paths.resolve(record.relativePath)
        val bytes = withContext(Dispatchers.IO) { file?.takeIf { it.isFile }?.length() ?: 0L }
        when {
            bytes > 0 -> repos.media.upsert(record.copy(state = DownloadState.Paused, bytesDownloaded = bytes), clock())
            workWaiting -> repos.media.upsert(record.copy(state = DownloadState.Queued, bytesDownloaded = 0), clock())
            else -> {
                withContext(Dispatchers.IO) { file?.delete() }
                repos.media.delete(episodeId)
            }
        }
        val kept = if (bytes > 0) " ${Messages.mib(bytes)} kept." else ""
        // Cancelled, like any stop: Interrupted rows count as failures towards giving up (failuresSinceQueued), and
        // a process killed mid-transfer is not one (JOBS-4).
        repos.logs.addDownload(episodeId, DownloadEvent.Cancelled, "The app was closed while this downloaded.$kept")
        true
    } ?: false

    suspend fun delete(episodeId: Long) = locks.withLock(episodeId) {
        val repos = repositories() ?: return@withLock
        val record = repos.media.get(episodeId) ?: return@withLock
        withContext(Dispatchers.IO) { paths.resolve(record.relativePath)?.delete() }
        repos.media.delete(episodeId)
        repos.logs.addDownload(episodeId, DownloadEvent.Deleted, null)
        if (record.state == DownloadState.Complete) repos.actions.append(episodeId, EpisodeActionKind.Deleted, null, null)
    }

    /**
     * Clean-up (SPEC §9): deletes [episodeId]'s finished download if [reason] still gives a reason once the
     * per-episode lock is held, so it can't race a download of the same episode. [reason] sees the download as it
     * is then; null keeps it. Every deletion goes in the download log with its reason. Returns true if deleted.
     */
    suspend fun cleanUp(
        episodeId: Long,
        cancelWork: suspend (Long) -> Unit = {},
        reason: suspend (CleanUpCandidate) -> String?,
    ): Boolean = locks.withLock(episodeId) {
        val repos = repositories() ?: return@withLock false
        val candidate = repos.downloadRules.cleanUpCandidate(episodeId) ?: return@withLock false
        val why = reason(candidate) ?: return@withLock false
        val record = repos.media.get(episodeId) ?: return@withLock false
        // A part-download's retry may still be waiting; it goes first, while this lock keeps it from starting.
        if (candidate.partial) cancelWork(episodeId)
        withContext(Dispatchers.IO) { paths.resolve(record.relativePath)?.delete() }
        repos.media.delete(episodeId)
        val logged = if (candidate.partial) "Part-downloaded (${Messages.mib(record.bytesDownloaded)}): $why" else why
        repos.logs.addDownload(episodeId, DownloadEvent.Deleted, logged)
        // As delete(): only a finished download was ever announced as downloaded.
        if (record.state == DownloadState.Complete) repos.actions.append(episodeId, EpisodeActionKind.Deleted, null, null)
        log.i(TAG, "Episode $episodeId deleted by clean-up: $logged")
        true
    }

    private inner class Attempt(
        val repos: Repositories,
        val episode: Episode,
        val record: MediaFile,
        val file: File,
        val onProgress: (Long, Long?) -> Unit,
        val stopCause: () -> StopCause,
    ) {
        val id = episode.id
        val bytesOnDisk = AtomicLong(0)
        val totalBytes = AtomicReference<Long?>(record.totalBytes)

        /** This transfer's bytes on disk, counted against the cap together with every other running download. */
        private var counted = AtomicLong(0)
        private var capBytes = Long.MAX_VALUE

        /** Set when a write was refused because all running downloads together would pass the cap. */
        @Volatile
        private var capReached = false

        /**
         * The transfer writes through this one rather than the runner's: the same sinks, but each write first takes
         * its bytes from what the storage cap leaves for all running downloads together.
         */
        private val sinkFactory: (File) -> DownloadSink = { CappedSink(this@DownloadRunner.sinkFactory(it)) }

        private inner class CappedSink(private val inner: DownloadSink) : DownloadSink {
            override fun length(): Long = inner.length()

            override fun truncate() {
                inner.truncate()
                counted.set(0)
            }

            override fun write(bytes: ByteArray, offset: Int, count: Int) {
                if (!ledger.take(counted, count.toLong(), capBytes)) {
                    capReached = true
                    throw IOException("all running downloads together would pass the storage limit")
                }
                inner.write(bytes, offset, count)
            }

            override fun close() = inner.close()
        }

        suspend fun run(): DownloadOutcome {
            capBytes = storageCap()
            val onDisk = withContext(Dispatchers.IO) { if (file.isFile) file.length() else 0L }
            val recorded: suspend () -> Map<Long, Long> = {
                repos.media.observeAll().first().associate { it.episodeId to it.bytesDownloaded }
            }
            counted = ledger.enter(recorded, id, onDisk)
            try {
                return try {
                    transfer()
                } catch (_: EpisodeGone) {
                    withContext(NonCancellable) { removeOrphan() }
                    DownloadOutcome.Gone
                } catch (e: Throwable) {
                    withContext(NonCancellable) { endedEarly(e) }
                    throw e
                }
            } finally {
                withContext(NonCancellable) { ledger.leave(recorded, id) }
            }
        }

        /**
         * The attempt ended without recording how: stopped (cancelled) or an unexpected error, anywhere after the
         * record became Downloading, during the transfer, the probe or the bookkeeping after it. Left Downloading,
         * the record would show a frozen ring with no work behind it (JOBS-1), so it becomes Paused with the bytes
         * on disk. A record that already says how it ended (Complete, Failed, Paused) is left alone. An episode
         * removed meanwhile (its show unsubscribed) leaves no file behind (JOBS-8).
         */
        private suspend fun endedEarly(e: Throwable) {
            try {
                if (repos.episodes.get(id) == null) {
                    removeOrphan()
                    return
                }
                if (repos.media.get(id)?.state != DownloadState.Downloading) return
                if (e is CancellationException) {
                    stopped()
                } else {
                    val bytes = withContext(Dispatchers.IO) { if (file.isFile) file.length() else 0L }
                    save(DownloadState.Paused, bytes, totalBytes.get())
                    repos.logs.addDownload(
                        id,
                        DownloadEvent.Interrupted,
                        "An unexpected error stopped the download (${e.javaClass.simpleName}). It will be tried again from ${Messages.mib(bytes)}.",
                    )
                }
            } catch (inner: Exception) {
                log.e(TAG, "Episode $id: couldn't record how the download ended", inner)
            }
        }

        /** The episode is gone (its show was unsubscribed while it downloaded): nothing may keep its bytes. */
        private suspend fun removeOrphan() {
            withContext(Dispatchers.IO) {
                file.delete()
                // The show's folder, once empty: unsubscribing deleted it, and this download may have made it again.
                file.parentFile?.delete()
            }
            log.i(TAG, "Episode $id was removed while it downloaded; its file was deleted")
        }

        private suspend fun transfer(): DownloadOutcome {
            val url = when (val check = UrlPolicy.checkFeedUrl(episode.enclosure.url)) {
                is UrlCheck.Allowed -> check.url
                is UrlCheck.Rejected -> return fail(repos, id, record, file, "The episode's address isn't one this app can use (${check.problem.name}).")
            }
            val feed = repos.feeds.get(episode.feedId) ?: return DownloadOutcome.Gone
            val policy = feed.ownerApprovedHost?.let { AddressPolicy.approvingHosts(it) } ?: AddressPolicy.Default

            val cap = storageCap()
            val budget = cap - repos.media.usedBytes(exceptEpisodeId = id)
            val partial = withContext(Dispatchers.IO) {
                file.parentFile?.mkdirs()
                if (file.isFile) file.length() else 0L
            }
            if (budget <= 0 || budget < partial) return fail(repos, id, record, file, Messages.storageCap(cap))

            val validators = repos.media.validators(id).takeUnless { it.isEmpty }
            save(DownloadState.Downloading, partial, record.totalBytes)
            if (partial > 0 && validators != null) {
                repos.logs.addDownload(id, DownloadEvent.Resumed, "Resuming from ${Messages.mib(partial)}.")
            } else {
                repos.logs.addDownload(id, DownloadEvent.Started, null)
            }

            // The size on record came from the engine's own Content-Length or Content-Range for the bytes on disk,
            // never from the feed. A resumed 206 naming another size is from a changed file (NET-1).
            val request = DownloadRequest(
                url,
                policy,
                validators,
                maxBytes = budget.coerceAtMost(NetLimits.MEDIA_MAX_BYTES),
                expectedTotal = record.totalBytes.takeIf { partial > 0 },
            )
            bytesOnDisk.set(partial)
            // The validators of the bytes on disk, saved when the download is stopped so the next one resumes.
            val checkpoint = AtomicReference<Validators?>(null)
            val result = try {
                coroutineScope {
                    // The database shows progress too, once a second.
                    val saver = launch {
                        while (true) {
                            delay(PROGRESS_SAVE_MS)
                            save(DownloadState.Downloading, bytesOnDisk.get(), totalBytes.get())
                        }
                    }
                    try {
                        val onCheckpoint: (Validators) -> Unit = {
                            checkpoint.set(it)
                            // A new file started (from zero): the old size was the bytes thrown away. A new file sent
                            // without a length must not keep it, or the next resume would refuse its pieces (NET-1).
                            totalBytes.set(null)
                        }
                        engine.download(request, sinkFactory(file), onCheckpoint) { bytes, total ->
                            bytesOnDisk.set(bytes)
                            if (total != null) totalBytes.set(total)
                            onProgress(bytes, total)
                        }
                    } finally {
                        saver.cancel()
                    }
                }
            } catch (e: CancellationException) {
                // The stop itself is recorded by endedEarly(), which covers the whole attempt.
                withContext(NonCancellable) { checkpoint.get()?.let { repos.media.saveValidators(id, it) } }
                throw e
            }
            return when (result) {
                is DownloadResult.Complete -> finished(result, url)
                is DownloadResult.Failed -> failed(result, cap)
            }
        }

        private suspend fun finished(result: DownloadResult.Complete, url: HttpUrl): DownloadOutcome {
            repos.media.saveValidators(id, result.validators)
            result.restart?.let { repos.logs.addDownload(id, DownloadEvent.Restarted, Messages.restart(it)) }
            return when (val probed = withContext(Dispatchers.IO) { probe.probe(file) }) {
                is ProbeResult.Rejected -> fail(repos, id, record, file, Messages.probe(probed.problem))
                is ProbeResult.Audio -> {
                    val now = clock()
                    repos.media.markComplete(id, result.bytes, probed.durationMs, probed.mimeType, now)
                    // The record went with its episode while this one downloaded (JOBS-8): the update found no row.
                    if (repos.media.get(id)?.state != DownloadState.Complete) throw EpisodeGone()
                    repos.logs.addDownload(
                        id,
                        DownloadEvent.Completed,
                        "${Messages.mib(result.bytes)}, ${minutes(probed.durationMs)} of ${probed.mimeType ?: "audio"}" +
                            (if (result.redirects.hops.isEmpty()) "" else ", after ${result.redirects.hops.size} redirects") +
                            " from ${url.host}.",
                    )
                    repos.actions.append(id, EpisodeActionKind.Downloaded, null, probed.durationMs)
                    log.i(TAG, "Episode $id downloaded: ${result.bytes} bytes, ${probed.durationMs} ms")
                    try {
                        onComplete(id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.e(TAG, "Episode $id: the work after its download failed", e)
                    }
                    DownloadOutcome.Completed
                }
            }
        }

        private suspend fun failed(result: DownloadResult.Failed, cap: Long): DownloadOutcome {
            result.restart?.let { repos.logs.addDownload(id, DownloadEvent.Restarted, Messages.restart(it)) }
            val error = result.error
            val message = when {
                error is NetError.TooLarge && error.limitBytes < NetLimits.MEDIA_MAX_BYTES -> Messages.storageCap(cap)
                error is NetError.Storage && capReached -> Messages.storageCap(cap)
                else -> Messages.net(error)
            }
            val permanent = when (error) {
                is NetError.Storage, is NetError.TooLarge, is NetError.BlockedAddress, is NetError.InvalidUrl,
                is NetError.BadRedirect, is NetError.TooManyRedirects -> true
                is NetError.HttpStatus -> error.code in 400..499 && error.code != 408 && error.code != 429
                NetError.TimedOut, NetError.Stalled, is NetError.Network -> false
            }
            // Retrying won't finish it, so the partial file only takes space (a full disk most of all).
            if (permanent) return fail(repos, id, record, file, message)
            repos.media.saveValidators(id, result.validators)
            save(DownloadState.Paused, result.bytesOnDisk, totalBytes.get())
            // Interrupted, not Failed: the app doesn't announce it (owner, 2026-12-01: failure messages stacked up
            // for downloads that were only going to be retried).
            repos.logs.addDownload(id, DownloadEvent.Interrupted, "$message It will be tried again from ${Messages.mib(result.bytesOnDisk)}.")
            log.w(TAG, "Episode $id download interrupted: $message")
            return DownloadOutcome.Retry(message, failuresSinceQueued())
        }

        /**
         * The real transfer failures since the download was last queued: its Interrupted rows in the download log
         * after its last Queued row. WorkManager's run count also counts every restart after Android stopped the
         * work (the 10-minute background limit, constraint changes, process kills), which aren't failures (JOBS-4):
         * stops are logged as Cancelled. An unexpected error that stopped an attempt (endedEarly) is logged as
         * Interrupted too, deliberately: it is a failure, and it will be retried. The log keeps
         * [LogRepository.KEEP_ROWS] rows across all episodes, so reading that many sees every row there is; older rows
         * may have been trimmed, so the count can be low, and the worker's [DownloadWorker.MAX_RUNS] bounds that.
         */
        private suspend fun failuresSinceQueued(): Int =
            repos.logs.downloadLog(id, LogRepository.KEEP_ROWS).first()
                .takeWhile { it.event != DownloadEvent.Queued }
                .count { it.event == DownloadEvent.Interrupted }

        private suspend fun stopped() {
            val bytes = if (file.isFile) file.length() else 0L
            save(DownloadState.Paused, bytes, totalBytes.get())
            val why = when (stopCause()) {
                StopCause.Owner -> "You stopped the download."
                StopCause.ForegroundTimeout ->
                    "Android's 6-hour daily limit for foreground downloads ran out; the download continues later in the background."
                StopCause.System -> "Android stopped the download for now; it continues later."
            }
            repos.logs.addDownload(id, DownloadEvent.Cancelled, "$why ${Messages.mib(bytes)} kept.")
        }

        /** Throws [EpisodeGone] when the write failed because the episode went (its record can't exist without it). */
        private suspend fun save(state: DownloadState, bytes: Long, total: Long?) {
            try {
                repos.media.upsert(MediaFile(id, record.relativePath, state, bytes, total, null, null), clock())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (withContext(NonCancellable) { repos.episodes.get(id) } == null) throw EpisodeGone()
                throw e
            }
        }
    }

    /** The episode was removed while it downloaded; the attempt deletes its file and ends as [DownloadOutcome.Gone]. */
    private class EpisodeGone : RuntimeException()

    /** Marks the download failed and deletes [file] (null when its path was unsafe), so it takes no space. */
    private suspend fun fail(repos: Repositories, id: Long, record: MediaFile, file: File?, message: String): DownloadOutcome {
        if (file != null) withContext(Dispatchers.IO) { file.delete() }
        repos.media.upsert(MediaFile(id, record.relativePath, DownloadState.Failed, 0, record.totalBytes, null, null), clock())
        repos.logs.addDownload(id, DownloadEvent.Failed, message)
        log.w(TAG, "Episode $id download failed: $message")
        return DownloadOutcome.Failed(message)
    }

    private fun minutes(ms: Long): String {
        val totalSeconds = ms / 1000
        return "%d:%02d".format(java.util.Locale.ROOT, totalSeconds / 60, totalSeconds % 60)
    }

    internal companion object {
        const val TAG = "Download"
        /** Progress rings read the database; the app glides each ring over one of these intervals. */
        const val PROGRESS_SAVE_MS = 1_000L

        private val typeExtensions = mapOf(
            "audio/mpeg" to "mp3", "audio/mp3" to "mp3", "audio/mpeg3" to "mp3", "audio/x-mpeg" to "mp3",
            "audio/mp4" to "m4a", "audio/x-m4a" to "m4a", "audio/m4a" to "m4a", "audio/aac" to "aac",
            "audio/x-aac" to "aac", "audio/ogg" to "ogg", "audio/opus" to "opus", "audio/flac" to "flac",
            "audio/x-flac" to "flac", "audio/wav" to "wav", "audio/x-wav" to "wav",
        )

        /** A hint only (SPEC §9: declared types are often wrong); playback sniffs the content anyway. */
        fun extensionHint(episode: Episode): String? {
            typeExtensions[episode.enclosure.type?.lowercase()?.substringBefore(';')?.trim()]?.let { return it }
            val path = UrlPolicy.checkFeedUrl(episode.enclosure.url).let { (it as? UrlCheck.Allowed)?.url?.encodedPath }
            return path?.substringAfterLast('/')?.substringAfterLast('.', "")?.lowercase()?.takeIf { it in MediaPaths.EXTENSIONS }
        }
    }
}
