/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.show

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import us.dikarya.podplayer.core.data.repo.Repositories
import us.dikarya.podplayer.core.feed.notes.NotesResult
import us.dikarya.podplayer.core.feed.notes.RichText
import us.dikarya.podplayer.core.feed.notes.ShowNotes
import us.dikarya.podplayer.core.model.Episode
import us.dikarya.podplayer.core.model.Feed
import us.dikarya.podplayer.core.model.MediaFile
import us.dikarya.podplayer.core.model.PlaybackRecord
import us.dikarya.podplayer.core.model.AdSkipMode
import us.dikarya.podplayer.core.model.PlaybackSettings
import us.dikarya.podplayer.core.model.ShowLoudness
import us.dikarya.podplayer.core.model.ShowSkips
import us.dikarya.podplayer.core.model.SoundBreakRule
import us.dikarya.podplayer.core.model.SoundTemplate
import us.dikarya.podplayer.playback.PlaybackUiState
import us.dikarya.podplayer.ui.browse.BrowseDeps
import us.dikarya.podplayer.ui.browse.EpisodeActions
import us.dikarya.podplayer.ui.browse.EpisodeItem

data class ShowUiState(
    val loading: Boolean = true,
    /** Unsubscribed, or never existed: the screen goes back. */
    val gone: Boolean = false,
    val feed: Feed? = null,
    /** The show's description, sanitized (SPEC §5); null while it is prepared or when there is none. */
    val description: RichText? = null,
    val episodes: List<EpisodeItem> = emptyList(),
    val newestFirst: Boolean = true,
    /** Only the starred episodes are listed (SPEC §12). */
    val starredOnly: Boolean = false,
    /** One of this show's episodes is the session's, whether or not the filter lists it. */
    val loadedHere: Boolean = false,
    /** The show's own speed, or null for the global one. */
    val showSpeed: Float? = null,
    val globalSpeed: Float = 1.0f,
    /** SPEC §9 "Download new episodes" for this show. */
    val autoDownload: Boolean = false,
    val online: Boolean = true,
    /** M2-S2: the show's Loudness setting (Off, or an offset from the common level). */
    val loudness: ShowLoudness = ShowLoudness(),
    /** M2-S3: the show's intro and outro skips. */
    val skips: ShowSkips = ShowSkips(),
    /** M2-S5: the show's own ad-skip mode, or null for [defaultAdSkipMode]. */
    val adSkipMode: AdSkipMode? = null,
    val defaultAdSkipMode: AdSkipMode = AdSkipMode.Off,
)

/** A show's page (SPEC §12): its episodes, sort, per-show speed, refresh and unsubscribe. */
@OptIn(ExperimentalCoroutinesApi::class)
class ShowViewModel(private val deps: BrowseDeps, private val feedId: Long) : ViewModel() {
    val actions = EpisodeActions(deps, viewModelScope)
    private val newestFirst = MutableStateFlow(true)
    private val starredOnly = MutableStateFlow(false)
    private val unsubscribed = MutableStateFlow(false)

    private class Header(
        val feed: Feed?,
        val description: RichText?,
        val showSpeed: Float?,
        val global: PlaybackSettings,
        val autoDownload: Boolean,
        val loudness: ShowLoudness,
        val skips: ShowSkips,
        val adSkipMode: AdSkipMode?,
        val defaultAdSkipMode: AdSkipMode,
    )

    private class ShowPrefs(val auto: Boolean, val loudness: ShowLoudness, val skips: ShowSkips, val adSkipMode: AdSkipMode?, val defaultAdSkipMode: AdSkipMode)

    private fun header(repos: Repositories) = combine(
        repos.feeds.feed(feedId),
        repos.feeds.feed(feedId).map { it?.description }.distinctUntilChanged()
            .mapLatest { html -> (ShowNotes.sanitize(html) as? NotesResult.Ok)?.text?.takeIf { it.text.isNotBlank() } }
            .flowOn(Dispatchers.Default),
        repos.feedSettings.speed(feedId),
        deps.settings.playback,
        combine(
            repos.feedSettings.autoDownload(feedId),
            repos.feedSettings.loudness(feedId),
            repos.feedSettings.skips(feedId),
            repos.feedSettings.adSkipMode(feedId),
            deps.settings.adSkip.map { it.defaultMode }.distinctUntilChanged(),
            ::ShowPrefs,
        ),
    ) { feed, description, speed, global, prefs ->
        Header(feed, description, speed, global, prefs.auto, prefs.loudness, prefs.skips, prefs.adSkipMode, prefs.defaultAdSkipMode)
    }

    val state: StateFlow<ShowUiState> = deps.withRepositories(ShowUiState(loading = false, gone = true)) { repos ->
        val rows = combine(
            repos.episodes.forFeed(feedId),
            repos.playback.recordsForFeed(feedId),
            repos.media.observeAll(),
            repos.queue.entries(),
            deps.playback.state,
        ) { episodes, records, media, queue, playback -> Rows(episodes, records, media.associateBy { it.episodeId }, queue.mapTo(HashSet()) { it.episodeId }, playback) }
        val view = combine(newestFirst, starredOnly) { newest, onlyStarred -> newest to onlyStarred }
        combine(header(repos), rows, view, deps.online, unsubscribed) { header, rows, (newest, onlyStarred), online, gone ->
            val feed = header.feed
            val items = rows.episodes.asSequence()
                .filter { !onlyStarred || it.starred }
                .map { e -> EpisodeItem.of(e, feed, rows.records[e.id], rows.media[e.id], e.id in rows.queued, rows.playback) }
                .toList()
            ShowUiState(
                loading = false,
                gone = gone || feed == null,
                feed = feed,
                description = header.description,
                episodes = if (newest) items else items.asReversed(),
                newestFirst = newest,
                starredOnly = onlyStarred,
                loadedHere = rows.playback.episodeId != null && rows.episodes.any { it.id == rows.playback.episodeId },
                showSpeed = header.showSpeed,
                globalSpeed = header.global.speed,
                autoDownload = header.autoDownload,
                online = online,
                loudness = header.loudness,
                skips = header.skips,
                adSkipMode = header.adSkipMode,
                defaultAdSkipMode = header.defaultAdSkipMode,
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), ShowUiState())

    private class Rows(
        val episodes: List<Episode>,
        val records: Map<Long, PlaybackRecord>,
        val media: Map<Long, MediaFile>,
        val queued: Set<Long>,
        val playback: PlaybackUiState,
    )

    fun toggleSort() = newestFirst.update { !it }

    fun toggleStarredOnly() = starredOnly.update { !it }

    /**
     * [speed] null goes back to the global speed. While one of this show's episodes is loaded, the session sets it
     * (it applies it at once and stores it); otherwise it is stored for the show's next episode.
     */
    fun setShowSpeed(speed: Float?) {
        if (state.value.loadedHere) {
            // Named, so it can't land on the next show if playback moves on before the session runs it.
            deps.playback.setSpeed(speed?.let(PlaybackSettings::clampSpeed), forShow = true, feedId = feedId)
        } else {
            actions.writes.launch(viewModelScope, "Show speed") { deps.repositories()?.feedSettings?.setSpeed(feedId, speed) }
        }
    }

    /**
     * M2-S2: Off, or an offset in dB from the common level, for this show's downloaded episodes. Playback follows the
     * stored setting by itself (a playing episode ramps to its new gain).
     */
    fun setLoudness(setting: ShowLoudness) {
        actions.writes.launch(viewModelScope, "Show loudness") { deps.repositories()?.feedSettings?.setLoudness(feedId, setting) }
    }

    /**
     * M2-S3: the seconds skipped at the start of this show's episodes when they start from the beginning (0: none,
     * up to 5 min). Playback reads the stored setting by itself.
     */
    fun setIntroSkip(seconds: Int) = changeSkips { it.copy(introSeconds = seconds) }

    /** M2-S3: the seconds before the end where this show's episodes count as ended (0: none, up to 5 min). */
    fun setOutroSkip(seconds: Int) = changeSkips { it.copy(outroSeconds = seconds) }

    /** M2-S5: this show's ad-skip mode; null goes back to the default in Settings. Playback follows the stored setting. */
    fun setAdSkipMode(mode: AdSkipMode?) {
        actions.writes.launch(viewModelScope, "Show ad skipping") { deps.repositories()?.feedSettings?.setAdSkipMode(feedId, mode) }
    }

    private fun changeSkips(change: (ShowSkips) -> ShowSkips) {
        actions.writes.launch(viewModelScope, "Show skips") { deps.repositories()?.feedSettings?.updateSkips(feedId, change) }
    }

    /** On: episodes published from now on are downloaded after each refresh (SPEC §9); the back catalogue isn't. */
    fun setAutoDownload(on: Boolean) {
        actions.writes.launch(viewModelScope, "Download new episodes") { deps.repositories()?.feedSettings?.setAutoDownload(feedId, on) }
    }

    /** M2-S6: the sounds taught for this show ("Mark ad sound" on the player), oldest first. */
    val sounds: StateFlow<List<SoundTemplate>> = deps.withRepositories(emptyList()) { it.soundTemplates.forShow(feedId) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), emptyList())

    /** M2-S6: forgets a sound and what was found with it. */
    fun deleteSound(id: Long) {
        actions.writes.launch(viewModelScope, "Delete sound") { deps.repositories()?.soundTemplates?.delete(id) }
    }

    /** M2-S7: a sound's break rule (the repository refuses an end sound of another show and minutes outside 1 to 10). */
    fun setSoundRule(id: Long, rule: SoundBreakRule) {
        actions.writes.launch(viewModelScope, "Set sound rule") { deps.repositories()?.soundTemplates?.setRule(id, rule) }
    }

    /** M2-S7: a sound switched to the button (corrected too often) skips by itself again. */
    fun skipSoundByItselfAgain(id: Long) {
        actions.writes.launch(viewModelScope, "Sound skips again") { deps.repositories()?.soundTemplates?.skipByItselfAgain(id) }
    }

    fun refresh() = deps.refresh(feedId)

    /** The refresh [refresh] asked for is running (pull-to-refresh's spinner). */
    val refreshing: kotlinx.coroutines.flow.Flow<Boolean> = deps.refreshRunning(feedId)

    /**
     * The last unsubscribe failed; the page stays, says so and offers to try again. Each failure has its own
     * number, so a retry that fails again is reported again even if the screen never saw the retry's null.
     */
    val unsubscribeFailed: StateFlow<Int?> get() = failedToUnsubscribe

    private val failedToUnsubscribe = MutableStateFlow<Int?>(null)
    private val failures = AtomicInteger(0)
    private val unsubscribing = AtomicBoolean(false)

    /**
     * The page goes back only once the show is removed. If removal fails part way, the show is still there and
     * [unsubscribeFailed] says so; trying again is safe (whatever was already deleted is skipped).
     */
    fun unsubscribe() {
        if (!unsubscribing.compareAndSet(false, true)) return
        failedToUnsubscribe.value = null
        viewModelScope.launch {
            try {
                deps.downloads.unsubscribe(feedId)
                unsubscribed.value = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                deps.log.w(TAG, "Unsubscribing from show $feedId failed", e)
                failedToUnsubscribe.value = failures.incrementAndGet()
            } finally {
                unsubscribing.set(false)
            }
        }
    }

    /** Failure [id] was reported; a newer one stays. */
    fun unsubscribeFailureShown(id: Int) {
        failedToUnsubscribe.compareAndSet(id, null)
    }

    /**
     * A show kept aside from a preview (SPEC §12) becomes a subscription, keeping what was played; the page stays
     * and shows it subscribed. Never owner-typed: the address came from a search result.
     */
    fun subscribe() {
        val feed = state.value.feed?.takeIf { !it.subscribed } ?: return
        actions.writes.launch(viewModelScope, "Subscribing") { deps.subscriptions.subscribe(feed.url, ownerTyped = false) }
    }

    private companion object {
        const val STOP_AFTER_MS = 5_000L
        const val TAG = "Show"
    }
}
