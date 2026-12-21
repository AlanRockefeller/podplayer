/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import us.dikarya.podplayer.core.data.repo.DismissAllCutoff
import us.dikarya.podplayer.core.data.repo.Dismissal
import us.dikarya.podplayer.core.data.repo.NewEpisodesList
import us.dikarya.podplayer.core.data.repo.Repositories
import us.dikarya.podplayer.core.model.Episode
import us.dikarya.podplayer.core.model.Feed
import us.dikarya.podplayer.ui.browse.BrowseDeps
import us.dikarya.podplayer.ui.browse.EpisodeActions
import us.dikarya.podplayer.ui.browse.EpisodeItem

data class HomeUiState(
    val loading: Boolean = true,
    val libraryClosed: Boolean = false,
    /** The session's episode, else the last one started and not finished. */
    val continueItem: EpisodeItem? = null,
    val newEpisodes: List<EpisodeItem> = emptyList(),
    val shows: List<Feed> = emptyList(),
    /** Newest starred first; Home shows the row only when this isn't empty (SPEC §12). */
    val starred: List<EpisodeItem> = emptyList(),
    val online: Boolean = true,
    /** Older episodes exist beyond [newEpisodes]; Home asks for them as the list nears its end. */
    val canLoadMore: Boolean = false,
    /**
     * What "Dismiss all" takes when tapped over this [newEpisodes] (read with it, its ids exactly those rows); null
     * when the list is empty.
     */
    val dismissAllCutoff: DismissAllCutoff? = null,
) {
    val noShows: Boolean get() = !loading && shows.isEmpty()

    /** Nothing at all to show. With no show subscribed, a kept-aside episode can still be on Continue or Starred. */
    val empty: Boolean get() = noShows && continueItem == null && starred.isEmpty()
}

/** Home (SPEC §12). Playback is read from the session's state and changed only by commands. */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModel(private val deps: BrowseDeps) : ViewModel() {
    val actions = EpisodeActions(deps, viewModelScope)

    private class Library(
        val feeds: List<Feed>,
        val latest: NewEpisodesList,
        val inProgress: Episode?,
        val loaded: Episode?,
        val starred: List<Episode>,
    )

    /** How many new episodes Home lists; grows a page at a time as the owner scrolls. */
    private val shown = MutableStateFlow(PAGE)

    /**
     * Lists one more page of older episodes. Only once the page asked for before is on screen: several
     * rows near the end can each ask, and they must not fetch more than one page between them.
     */
    fun loadMore() {
        val listed = state.value
        if (!listed.canLoadMore) return
        val onScreen = listed.newEpisodes.size
        shown.compareAndSet(onScreen, onScreen + PAGE)
    }

    private fun library(repos: Repositories, shown: Int) = combine(
        // Every show, kept-aside ones too: the Continue card and Starred can hold their episodes.
        repos.feeds.allFeeds(),
        // One more than listed tells whether older episodes exist.
        repos.newEpisodes.list(shown + 1),
        repos.playback.inProgress(1).map { it.firstOrNull() },
        deps.playback.state.map { it.episodeId }.distinctUntilChanged()
            .flatMapLatest { id -> if (id == null) flowOf(null) else repos.episodes.observe(id) },
        repos.starred.starred(limit = STARRED),
    ) { feeds, latest, inProgress, loaded, starred -> Library(feeds, latest, inProgress, loaded, starred) }

    val state: StateFlow<HomeUiState> = deps.withRepositories(HomeUiState(loading = false, libraryClosed = true)) { repos ->
        shown.flatMapLatest { count -> library(repos, count).map { count to it } }.flatMapLatest { (count, lib) ->
            val continueEpisode = lib.loaded ?: lib.inProgress
            val ids = (lib.latest.episodes.map { it.id } + listOfNotNull(continueEpisode?.id) + lib.starred.map { it.id }).distinct()
            combine(
                repos.playback.records(ids),
                repos.media.observeAll(),
                repos.queue.entries(),
                deps.playback.state,
                deps.online,
            ) { records, media, queue, playback, online ->
                val feeds = lib.feeds.associateBy { it.id }
                val downloads = media.associateBy { it.episodeId }
                val queued = queue.mapTo(HashSet()) { it.episodeId }
                fun item(e: Episode) = EpisodeItem.of(e, feeds[e.feedId], records[e.id], downloads[e.id], e.id in queued, playback)
                HomeUiState(
                    loading = false,
                    continueItem = continueEpisode?.let(::item),
                    // Started and played episodes stay in their place, shown dimmed (owner, 2026-11-18).
                    newEpisodes = lib.latest.episodes.take(count).map(::item),
                    // More candidates than listed: the database holds older ones.
                    canLoadMore = lib.latest.episodes.size > count,
                    // The ids of the rows drawn, not the extra one read to tell whether more exist.
                    dismissAllCutoff = lib.latest.dismissAllCutoff?.let { it.copy(listedIds = it.listedIds.take(count)) },
                    shows = lib.feeds.filter { it.subscribed },
                    starred = lib.starred.map(::item),
                    online = online,
                )
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), HomeUiState())

    private val dismissed = MutableSharedFlow<Dismissal>(extraBufferCapacity = 8)

    /** Each dismissal from New episodes, for the Undo snackbar (M2-S4). */
    val dismissals: SharedFlow<Dismissal> = dismissed.asSharedFlow()

    /**
     * Takes an episode out of New episodes (M2-S4); it stays in its show as it was. Completes with false when nothing
     * was dismissed (the write failed and was reported, or the library is closed), so a swiped row can come back.
     */
    fun dismiss(episodeId: Long): Deferred<Boolean> = viewModelScope.async {
        var done = false
        actions.writes.run("Dismiss") {
            val dismissal = deps.repositories()?.newEpisodes?.dismiss(episodeId)
            // Null also when it was dismissed already: its row is going either way.
            done = dismissal != null
            dismissal?.let { dismissed.emit(it) }
        }
        done
    }

    /**
     * "Dismiss all": every episode in New episodes from the top row on screen down, older pages not yet loaded
     * included. [cutoff] is the [HomeUiState.dismissAllCutoff] the button was drawn with, not the state at tap time:
     * an episode stored after that list was read (a refresh between drawing and the tap) isn't dismissed unseen.
     */
    fun dismissAll(cutoff: DismissAllCutoff) {
        actions.writes.launch(viewModelScope, "Dismiss all") {
            deps.repositories()?.newEpisodes?.dismissAll(cutoff)?.let { dismissed.emit(it) }
        }
    }

    /** Puts back exactly what [dismissal] took. */
    fun undoDismiss(dismissal: Dismissal) {
        actions.writes.launch(viewModelScope, "Undoing a dismissal") { deps.repositories()?.newEpisodes?.undo(dismissal) }
    }

    fun refresh() = deps.refresh(null)

    /** The refresh [refresh] asked for is running (pull-to-refresh's spinner). */
    val refreshing: Flow<Boolean> = deps.refreshRunning(null)

    companion object {
        /** New episodes per page. */
        const val PAGE = 30
        private const val STARRED = 12
        private const val STOP_AFTER_MS = 5_000L
    }
}
