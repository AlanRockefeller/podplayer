/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.browse

import androidx.annotation.StringRes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import us.dikarya.podplayer.R
import us.dikarya.podplayer.core.data.repo.StarChange
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.model.Episode
import us.dikarya.podplayer.core.model.Feed
import us.dikarya.podplayer.core.model.MediaFile
import us.dikarya.podplayer.core.model.PlaybackRecord
import us.dikarya.podplayer.playback.PlaybackUiState

/** One episode as a list row or the episode page shows it. Playback fields come from the session only. */
data class EpisodeItem(
    val episode: Episode,
    val showTitle: String?,
    /** The episode's own image, else the show's (both feed-supplied; shown only through the sandbox). */
    val imageUrl: String?,
    val approvedHost: String?,
    val record: PlaybackRecord?,
    val download: MediaFile?,
    val queued: Boolean,
    /** The session's current episode. */
    val loaded: Boolean,
    /** Loaded and set to play (playing or about to). */
    val playing: Boolean,
    /** The session's live position, while [loaded]. */
    val livePositionMs: Long? = null,
) {
    val id: Long get() = episode.id
    val played: Boolean get() = record?.played == true

    /** Played, or listened to at all: lists show it dimmed in its place (owner, 2026-11-18). */
    val started: Boolean get() = played || positionMs > 0
    val durationMs: Long? get() = download?.probedDurationMs ?: episode.durationMs ?: record?.durationMs
    val positionMs: Long get() = livePositionMs ?: record?.positionMs ?: 0
    val downloadState: DownloadState? get() = download?.state
    val downloaded: Boolean get() = download?.state == DownloadState.Complete
    val starred: Boolean get() = episode.starred

    /**
     * The play button's label, the same on Home's Continue card and the episode page: Pause while playing; Resume
     * only for an unfinished episode with a position; else Play, for a played episode too (UI2-7), even where it goes on
     * from its place in a replay (PLAY-3).
     */
    @get:StringRes
    val playLabel: Int
        get() = if (playing) R.string.action_pause else if (positionMs > 0 && !played) R.string.action_resume else R.string.action_play

    /**
     * 0..1 through the episode, or null when it hasn't started, is played, has no known length, or has reached the
     * 98% that counts as played (SPEC §10): no bar or "left" text for the last few seconds.
     */
    val progress: Float?
        get() {
            val duration = durationMs ?: return null
            if (played || duration <= 0 || positionMs <= 0 || PlaybackRecord.countsAsPlayed(positionMs, duration)) return null
            return (positionMs.toFloat() / duration).coerceIn(0f, 1f)
        }

    companion object {
        fun of(
            episode: Episode,
            feed: Feed?,
            record: PlaybackRecord?,
            download: MediaFile?,
            queued: Boolean,
            playback: PlaybackUiState,
        ): EpisodeItem {
            val loaded = playback.episodeId == episode.id
            return EpisodeItem(
                episode = episode,
                showTitle = feed?.title,
                imageUrl = episode.imageUrl ?: feed?.imageUrl,
                approvedHost = feed?.ownerApprovedHost,
                record = record,
                download = download,
                queued = queued,
                loaded = loaded,
                // A player that stopped on an error keeps playWhenReady; it isn't playing (UI2-4).
                playing = loaded && playback.playWhenReady && !playback.failed,
                livePositionMs = if (loaded) playback.positionMs else null,
            )
        }
    }
}

/**
 * What every episode row can do. Playback goes to the session as commands; the rest goes to the library, through
 * [writes]: a failed write is reported on [writeFailures], never a crash (UI2-1).
 */
class EpisodeActions(private val deps: BrowseDeps, private val scope: CoroutineScope) {
    /** Also for the owning view model's own writes, so one message covers the screen. */
    val writes = WriteGuard(deps.log, TAG)

    /** Each write that failed; screens show [WriteFailureBar] (or [StarUndoBar], which includes it). */
    val writeFailures: SharedFlow<Unit> get() = writes.failures

    /** Pauses the playing episode; anything else plays (from its saved position, at the top of the queue). */
    fun togglePlay(item: EpisodeItem) {
        if (item.playing) deps.playback.pause() else deps.playback.playEpisode(item.id)
    }

    /** A timestamp in the notes: this episode, from that spot. */
    fun playAt(episodeId: Long, positionMs: Long) = deps.playback.playEpisode(episodeId, positionMs)

    fun toggleQueue(item: EpisodeItem) {
        writes.launch(scope, "Queue change") {
            val queue = deps.repositories()?.queue ?: return@launch
            if (item.queued) queue.remove(item.id) else queue.add(item.id)
        }
    }

    fun download(episodeId: Long) {
        writes.launch(scope, "Download") { deps.downloads.download(episodeId) }
    }

    fun cancelDownload(episodeId: Long) {
        writes.launch(scope, "Stopping a download") { deps.downloads.cancel(episodeId) }
    }

    fun deleteDownload(episodeId: Long) {
        writes.launch(scope, "Deleting a download") { deps.downloads.delete(episodeId) }
    }

    fun setPlayed(episodeId: Long, played: Boolean) {
        writes.launch(scope, "Marking played") { deps.repositories()?.playback?.setPlayed(episodeId, played) }
    }

    private val starred = MutableSharedFlow<StarChange>(extraBufferCapacity = 8)

    /** Each star or unstar that happened, for the Undo bar ([StarUndoBar]). */
    val starChanges: SharedFlow<StarChange> = starred.asSharedFlow()

    /** Stars or unstars at once, with no confirmation (SPEC §12); the Undo bar offers the way back. */
    fun toggleStar(item: EpisodeItem) {
        writes.launch(scope, "Star") {
            val change = deps.repositories()?.starred?.setStarred(item.id, !item.starred) ?: return@launch
            starred.emit(change)
        }
    }

    fun undoStar(change: StarChange) {
        writes.launch(scope, "Undoing a star") { deps.repositories()?.starred?.undo(change) }
    }

    private companion object {
        const val TAG = "Episode"
    }
}
