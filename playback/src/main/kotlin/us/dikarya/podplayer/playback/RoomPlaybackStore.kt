/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import us.dikarya.podplayer.core.data.DataLayer
import us.dikarya.podplayer.core.data.logs.AppLog
import us.dikarya.podplayer.core.data.repo.CorrectionResult
import us.dikarya.podplayer.core.data.repo.Repositories
import us.dikarya.podplayer.core.model.AdBreak
import us.dikarya.podplayer.core.model.AdSkipConfig
import us.dikarya.podplayer.core.model.AdSkipRecord
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.model.EpisodeActionKind
import us.dikarya.podplayer.core.model.LoudnessGain
import us.dikarya.podplayer.core.model.MediaFile
import us.dikarya.podplayer.core.model.PlaybackSettings
import us.dikarya.podplayer.core.model.PositionChange
import us.dikarya.podplayer.core.model.ShowSkips
import us.dikarya.podplayer.core.net.scrubUrls

/**
 * The [PlaybackStore] over the app's database and settings. When the library couldn't be opened (damaged, see
 * DataLayer), it behaves as an empty library: nothing plays, nothing crashes.
 *
 * [artwork] returns a content URI of a sandbox-produced cache file, or null (SPEC §6); it never fetches.
 * [fetchArtwork] fetches through the gate and the sandbox first (with the feed's owner-approved host), then does
 * the same.
 */
class RoomPlaybackStore(
    private val data: DataLayer,
    private val log: AppLog,
    private val fetchArtwork: suspend (url: String?, approvedHost: String?) -> Uri? = { _, _ -> null },
    private val artwork: suspend (url: String?) -> Uri?,
    /** Loads an episode's chapters (the app's ChapterLoader); never throws but cancellation. */
    private val loadChapters: suspend (episodeId: Long) -> Unit = {},
) : PlaybackStore {
    private suspend fun repos(): Repositories? = data.awaitRepositories()

    override suspend fun fetchArtwork(id: Long): Uri? {
        val repos = repos() ?: return null
        val episode = repos.episodes.get(id) ?: return null
        val feed = repos.feeds.get(episode.feedId)
        return fetchArtwork(episode.imageUrl ?: feed?.imageUrl, feed?.ownerApprovedHost)
    }

    override suspend fun episode(id: Long): PlayableEpisode? {
        val repos = repos() ?: return null
        val episode = repos.episodes.get(id) ?: return null
        val feed = repos.feeds.get(episode.feedId)
        val media = repos.media.get(id)
        val file = if (media?.state == DownloadState.Complete) {
            withContext(Dispatchers.IO) { data.paths.resolve(media.relativePath)?.takeIf { it.isFile } }
        } else {
            null
        }
        val partial = if (file == null && media != null && media.state != DownloadState.Complete) partialDownload(repos, media) else null
        return PlayableEpisode(
            id = id,
            feedId = episode.feedId,
            title = episode.title,
            showTitle = feed?.title,
            streamUrl = episode.enclosure.url,
            localFile = file,
            approvedHost = feed?.ownerApprovedHost,
            artworkUri = artwork(episode.imageUrl ?: feed?.imageUrl),
            durationMs = media?.probedDurationMs ?: episode.durationMs,
            partial = partial,
        )
    }

    override fun episodeExists(id: Long): Flow<Boolean> = flow {
        val repos = repos() ?: return@flow emit(false)
        emitAll(repos.episodes.observe(id).map { it != null }.distinctUntilChanged())
    }

    /**
     * The part of the episode a download has on the phone (waiting, running, paused or given up), if the stream can
     * carry on after it: some bytes, and a validator the server can confirm the file with (`If-Range`). Without
     * one there is no way to know the server's file is the same, so the episode just streams.
     */
    private suspend fun partialDownload(repos: Repositories, media: MediaFile): PartialDownload? {
        if (media.bytesDownloaded <= 0) return null
        val ifRange = repos.media.validators(media.episodeId).ifRangeValue ?: return null
        return withContext(Dispatchers.IO) {
            val file = data.paths.resolve(media.relativePath)?.takeIf { it.isFile } ?: return@withContext null
            val bytes = file.length().takeIf { it > 0 } ?: return@withContext null
            PartialDownload(file, ifRange, media.totalBytes, bytes)
        }
    }

    override suspend fun startPosition(id: Long): Long {
        val repos = repos() ?: return 0
        val record = repos.playback.get(id) ?: return 0
        if (record.durationMs != null) return record.resumeMs
        // Marked played before it was ever played: the length is the library's, as in [episode] (Codex review, PR #46).
        return record.copy(durationMs = repos.media.get(id)?.probedDurationMs ?: repos.episodes.get(id)?.durationMs).resumeMs
    }

    override suspend fun savePosition(id: Long, positionMs: Long, durationMs: Long?, unlessPlayed: Boolean) {
        repos()?.playback?.savePosition(id, positionMs, durationMs, unlessPlayed)
    }

    override suspend fun markPlayed(id: Long) {
        repos()?.playback?.setPlayed(id, true)
    }

    override suspend fun markUnplayed(id: Long) {
        repos()?.playback?.setPlayed(id, false)
    }

    override suspend fun playedNow(id: Long): Boolean = repos()?.playback?.get(id)?.played ?: false

    override fun queue(): Flow<List<Long>> = flow {
        val repos = repos() ?: return@flow emit(emptyList())
        emitAll(repos.queue.entries().map { entries -> entries.map { it.episodeId } }.distinctUntilChanged())
    }

    override suspend fun putAtQueueHead(id: Long) {
        repos()?.queue?.add(id, index = 0)
    }

    override suspend fun addToQueue(id: Long) {
        repos()?.queue?.appendIfAbsent(id)
    }

    override suspend fun removeFromQueue(id: Long) {
        repos()?.queue?.remove(id)
    }

    /**
     * Read once the library has opened (or failed to): applying a restore clears this phone's loaded episode before
     * the library is reported ready, because its id belongs to the replaced library (BAK-8). Read earlier, the old id
     * would win over the restored Up Next.
     */
    override suspend fun currentEpisodeId(): Long? {
        repos()
        return data.device.currentEpisodeId()
    }

    override suspend fun setCurrentEpisodeId(id: Long?) = data.device.setCurrentEpisodeId(id)

    override fun settings(): Flow<PlaybackSettings> = data.settings.playback

    override suspend fun showSpeed(feedId: Long): Float? = repos()?.feedSettings?.speed(feedId)?.first()

    override suspend fun setShowSpeed(feedId: Long, speed: Float?) {
        repos()?.feedSettings?.setSpeed(feedId, speed)
    }

    override suspend fun setGlobalSpeed(speed: Float) = data.settings.setPlaybackSpeed(speed)

    override fun downloaded(): Flow<Set<Long>> = flow {
        val repos = repos() ?: return@flow emit(emptySet())
        emitAll(
            repos.media.observeAll()
                .map { files -> files.filter { it.state == DownloadState.Complete }.map { it.episodeId }.toSet() }
                .distinctUntilChanged(),
        )
    }

    override suspend fun logPosition(change: PositionChange) {
        repos()?.logs?.addPosition(change)
    }

    override suspend fun appendAction(id: Long, kind: EpisodeActionKind, positionMs: Long?, durationMs: Long?) {
        repos()?.actions?.append(id, kind, positionMs, durationMs)
    }

    override fun log(message: String) = log.i(TAG, scrubUrls(message))

    override fun chapters(id: Long): Flow<List<Chapter>> = flow {
        val repos = repos() ?: return@flow emit(emptyList())
        emitAll(repos.chapters.chosen(id))
    }

    override suspend fun loadChapters(id: Long) = loadChapters.invoke(id)

    override fun loudnessGainDb(id: Long): Flow<Float?> = flow {
        val repos = repos() ?: return@flow emit(null)
        val feedId = repos.episodes.get(id)?.feedId ?: return@flow emit(null)
        val gains = combine(repos.loudness.observe(id), repos.feedSettings.loudness(feedId), data.settings.levelLoudness) { measured, show, on ->
            LoudnessGain.gainDb(measured?.integratedLufs, measured?.channels ?: 0, on, show.off, show.offsetDb)
        }
        emitAll(gains.distinctUntilChanged())
    }

    override fun skips(id: Long): Flow<ShowSkips> = flow {
        val repos = repos() ?: return@flow emit(ShowSkips())
        val feedId = repos.episodes.get(id)?.feedId ?: return@flow emit(ShowSkips())
        emitAll(repos.feedSettings.skips(feedId))
    }

    override fun adSkip(id: Long): Flow<AdSkipConfig> = flow {
        val repos = repos() ?: return@flow emit(AdSkipConfig())
        val feedId = repos.episodes.get(id)?.feedId ?: return@flow emit(AdSkipConfig())
        val config = combine(repos.feedSettings.adSkipMode(feedId), data.settings.adSkip) { show, global -> global.configFor(show) }
        emitAll(config.distinctUntilChanged())
    }

    override suspend fun recordAdSkip(skip: AdSkipRecord): Long? = repos()?.logs?.addAdSkip(skip)

    override suspend fun markAdSkipUndone(recordId: Long) {
        val repos = repos() ?: return
        repos.logs.markAdSkipUndone(recordId)
        // M2-S7: an Undo of a sound's skip is a correction (once per skip): that sound's threshold rises.
        when (val result = repos.soundTemplates.correctSkip(recordId)) {
            is CorrectionResult.Counted -> for (sound in listOf(result) + result.others) {
                log(
                    "Ad skip $recordId undone: sound ${sound.templateId} now needs ${sound.threshold} (${sound.corrections} corrections)" +
                        if (sound.switchedToButton) "; its breaks now wait for Skip ad" else "",
                )
            }
            else -> Unit
        }
    }

    override fun soundBreaks(id: Long): Flow<List<AdBreak>> = flow {
        val repos = repos() ?: return@flow emit(emptyList())
        emitAll(repos.soundTemplates.breaks(id))
    }

    private companion object {
        const val TAG = "Playback"
    }
}
