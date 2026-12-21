/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.episode

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import us.dikarya.podplayer.core.feed.notes.NotesProblem
import us.dikarya.podplayer.core.feed.notes.NotesResult
import us.dikarya.podplayer.core.feed.notes.RichText
import us.dikarya.podplayer.core.feed.notes.ShowNotes
import us.dikarya.podplayer.core.model.FundingLink
import us.dikarya.podplayer.ui.browse.BrowseDeps
import us.dikarya.podplayer.ui.browse.EpisodeActions
import us.dikarya.podplayer.ui.browse.EpisodeItem
import us.dikarya.podplayer.ui.browse.ShareLink
import us.dikarya.podplayer.ui.browse.ShareLinks

sealed interface NotesState {
    data object Loading : NotesState

    data class Ready(val text: RichText) : NotesState

    /** Over the sanitizer's limits: a plain message instead (CLAUDE.md: reject, log why). */
    data class Rejected(val problem: NotesProblem) : NotesState
}

data class EpisodeUiState(
    val loading: Boolean = true,
    val gone: Boolean = false,
    /** The library isn't open (damaged, or closed for a restore): not the same as the episode being gone (UI2-9). */
    val libraryClosed: Boolean = false,
    val item: EpisodeItem? = null,
    val notes: NotesState = NotesState.Loading,
    val online: Boolean = true,
    /** So a waiting download can say it waits for Wi-Fi rather than just showing "Stop". */
    val downloadsWifiOnly: Boolean = true,
    /** What Copy link and Share use; null when the feed names no web page (`ShareLinks`). */
    val share: ShareLink? = null,
    /** M2-S7: the show's `podcast:funding` links, cleaned (http/https only, titles capped). */
    val funding: List<FundingLink> = emptyList(),
)

/** An episode's page (SPEC §12). Notes are sanitized off the main thread, with the episode's length for timestamps. */
@OptIn(ExperimentalCoroutinesApi::class)
class EpisodeViewModel(private val deps: BrowseDeps, private val episodeId: Long) : ViewModel() {
    val actions = EpisodeActions(deps, viewModelScope)

    init {
        // M2-S1: opening an episode loads its chapters (if due), so they are there when it plays.
        deps.loadChapters(episodeId)
    }

    val state: StateFlow<EpisodeUiState> = deps.withRepositories(EpisodeUiState(loading = false, libraryClosed = true)) { repos ->
        val episode = repos.episodes.observe(episodeId)
        // Room re-emits the row on any write to the episodes table (any show's refresh, a star): the notes follow
        // only their own fields, outside the per-row rebuild, so they don't flash to a spinner or get sanitized
        // again while the owner reads them (UI2-6).
        //
        // Timestamps past the episode's end aren't links. A downloaded file's probed length beats the feed's, which
        // can be wrong or 0 (FEED-7); without one, the feed's is used.
        val probedMs = repos.media.observe(episodeId).map { file -> file?.probedDurationMs?.takeIf { it > 0 } }.distinctUntilChanged()
        val notes = combine(episode.filterNotNull(), probedMs) { e, probed -> e.notes to (probed ?: e.durationMs) }
            .distinctUntilChanged()
            .mapLatest { (html, duration) -> sanitize(html, duration) }
            .flowOn(Dispatchers.Default)
            .onStart { emit(NotesState.Loading) }
        val item = episode.flatMapLatest { e ->
            if (e == null) return@flatMapLatest flowOf(null)
            combine(
                repos.feeds.feed(e.feedId),
                repos.playback.record(episodeId),
                repos.media.observe(episodeId),
                repos.queue.entries().map { q -> q.any { it.episodeId == episodeId } }.distinctUntilChanged(),
                deps.playback.state,
            ) { feed, record, media, queued, playback ->
                EpisodeItem.of(e, feed, record, media, queued, playback) to ShareLinks.episode(e, feed)
            }.combine(repos.feeds.funding(e.feedId)) { (i, share), funding -> Shown(i, share, funding) }
        }
        combine(item, notes, deps.online, deps.settings.downloadsWifiOnly) { shown, n, online, wifiOnly ->
            if (shown == null) return@combine EpisodeUiState(loading = false, gone = true)
            EpisodeUiState(loading = false, item = shown.item, notes = n, online = online, downloadsWifiOnly = wifiOnly, share = shown.share, funding = shown.funding)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), EpisodeUiState())

    private data class Shown(val item: EpisodeItem, val share: ShareLink?, val funding: List<FundingLink>)

    /** A timestamp in the notes (SPEC §5): this episode from there, through the session. */
    fun playAt(positionMs: Long) = actions.playAt(episodeId, positionMs)

    private fun sanitize(html: String?, durationMs: Long?): NotesState = when (val result = ShowNotes.sanitize(html, durationMs)) {
        is NotesResult.Ok -> NotesState.Ready(result.text)
        is NotesResult.Rejected -> {
            deps.log.w(TAG, "Episode $episodeId: show notes refused (${result.problem})")
            NotesState.Rejected(result.problem)
        }
    }

    private companion object {
        const val STOP_AFTER_MS = 5_000L
        const val TAG = "Notes"
    }
}
