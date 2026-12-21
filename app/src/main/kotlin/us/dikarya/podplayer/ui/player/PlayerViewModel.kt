/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import us.dikarya.podplayer.core.data.repo.Repositories
import us.dikarya.podplayer.core.model.AdBreak
import us.dikarya.podplayer.core.model.AdBreaks
import us.dikarya.podplayer.core.model.AdSkipConfig
import us.dikarya.podplayer.core.model.AdSpan
import us.dikarya.podplayer.core.model.BreakOffer
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.ChapterList
import us.dikarya.podplayer.core.model.PlaybackRecord
import us.dikarya.podplayer.core.model.PlaybackSettings
import us.dikarya.podplayer.playback.AdBreakNotice
import us.dikarya.podplayer.playback.BufferStats
import us.dikarya.podplayer.playback.PlaybackUiState
import us.dikarya.podplayer.playback.SleepUi
import us.dikarya.podplayer.ui.browse.BrowseDeps
import us.dikarya.podplayer.ui.browse.EpisodeActions
import us.dikarya.podplayer.ui.browse.EpisodeItem

/** The full player (SPEC §12). Playback fields are the session's; [item] adds the library's view of the episode. */
data class PlayerUiState(
    val loading: Boolean = true,
    val episodeId: Long? = null,
    val title: String? = null,
    val showTitle: String? = null,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val positionMs: Long = 0,
    /** How far the session has loaded ahead; see [availableFraction]. */
    val bufferedMs: Long = 0,
    /**
     * The engine's length: the longer of the session's and the library's (the download probe's, else the feed's),
     * [PlaybackRecord.lengthForRules], as chapters and marks use it; the saved one while neither is known (the seek bar).
     */
    val durationMs: Long? = null,
    val speed: Float = 1.0f,
    /** The show's own speed, or null when it uses [globalSpeed]. */
    val showSpeed: Float? = null,
    val globalSpeed: Float = 1.0f,
    val skipBackSeconds: Int = PlaybackSettings().skipBackSeconds,
    val skipForwardSeconds: Int = PlaybackSettings().skipForwardSeconds,
    val sleep: SleepUi = SleepUi.Off,
    val item: EpisodeItem? = null,
    /** While buffering; only debug builds show it (`BuildTypeSetup.bufferStatsPanel`). */
    val bufferStats: BufferStats? = null,
    /** The episode stopped on an error (UI2-4): Play is shown, with a plain message; Play tries again. */
    val failed: Boolean = false,
    /** Whether the session can seek in this episode (UI2-8); the seek bar is disabled when it can't. */
    val seekable: Boolean = true,
    /** M2-S1: the chapter list (table-of-contents chapters inside the episode), sorted by start. */
    val chapters: List<Chapter> = emptyList(),
    /** The listed chapter the position is in, if any. */
    val currentChapter: Chapter? = null,
    /** Where chapters start on the seek bar (every chapter inside the episode, after 0). */
    val chapterMarks: List<Long> = emptyList(),
    /**
     * M2-S5: the ad breaks the session would skip (or offer to), drawn on the seek bar: the same rule over the same
     * chapters, length and settings as the session's. Empty while ad skipping is off for this show. M2-S7: sound breaks
     * too while the session plays the download ([PlaybackUiState.playingDownloadOf]), but not an unpaired sound's
     * "Skip to next chime".
     */
    val adBands: List<AdSpan> = emptyList(),
    /** M2-S5: the break playing now that "Skip ad" skips, from the session. */
    val adBreak: AdBreakNotice? = null,
) {
    val remainingMs: Long? get() = durationMs?.let { (it - positionMs).coerceAtLeast(0) }

    /** How much of the seek bar is ready to play (the buffered mark). */
    val availableFraction: Float? get() = availableFraction(positionMs, bufferedMs, durationMs, item?.downloaded == true)
}

/**
 * How much of the episode can play without the network, as a share of [durationMs] (owner, 2026-11-18): all of a
 * download, else what the player has buffered, never behind the position. Null without a length.
 */
fun availableFraction(positionMs: Long, bufferedMs: Long, durationMs: Long?, downloaded: Boolean): Float? {
    if (durationMs == null || durationMs <= 0) return null
    if (downloaded) return 1f
    val ahead = bufferedMs.coerceAtLeast(positionMs).coerceIn(0, durationMs)
    return ahead.toFloat() / durationMs
}

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerViewModel(private val deps: BrowseDeps) : ViewModel() {
    val actions = EpisodeActions(deps, viewModelScope)

    private class Library(
        val item: EpisodeItem?,
        val showSpeed: Float?,
        val chapters: List<Chapter> = emptyList(),
        val adSkip: AdSkipConfig = AdSkipConfig(),
        val soundBreaks: List<AdBreak> = emptyList(),
    )

    private fun library(repos: Repositories, id: Long?): Flow<Library> {
        if (id == null) return flowOf(Library(null, null))
        return repos.episodes.observe(id).flatMapLatest { episode ->
            if (episode == null) return@flatMapLatest flowOf(Library(null, null))
            combine(
                repos.feeds.feed(episode.feedId),
                repos.playback.record(id),
                repos.media.observe(id),
                repos.queue.entries().map { q -> q.any { it.episodeId == id } }.distinctUntilChanged(),
                repos.feedSettings.speed(episode.feedId),
            ) { feed, record, media, queued, showSpeed ->
                // The playback fields are filled in below from the live session state.
                Library(EpisodeItem.of(episode, feed, record, media, queued, PlaybackUiState(episodeId = id)), showSpeed)
            }.combine(repos.chapters.chosen(id)) { library, chapters -> Library(library.item, library.showSpeed, chapters) }
                .combine(combine(repos.feedSettings.adSkipMode(episode.feedId), deps.settings.adSkip) { show, global -> global.configFor(show) }) { library, adSkip ->
                    Library(library.item, library.showSpeed, library.chapters, adSkip)
                }
                // M2-S7: the breaks the owner's sounds mark in the download, as the session reads them.
                .combine(repos.soundTemplates.breaks(id)) { library, sounds ->
                    Library(library.item, library.showSpeed, library.chapters, library.adSkip, sounds)
                }
        }
    }

    /**
     * Playback comes from the session whether or not the library is open; a closed library (damaged, or closed for a
     * restore) only leaves out its extras, never turns a playing episode into "Nothing is playing" (UI2-9). The
     * same holds while the library is still opening at a cold start.
     */
    val state: StateFlow<PlayerUiState> = deps.library.onStart { emit(null) }.flatMapLatest { repos ->
        val lib = if (repos == null) {
            flowOf(Library(null, null))
        } else {
            deps.playback.state.map { it.episodeId }.distinctUntilChanged().flatMapLatest { library(repos, it) }
        }
        combine(deps.playback.state, lib, deps.settings.playback, deps.playback.adBreak) { playback, library, settings, ad ->
            build(playback, library, settings, ad)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), PlayerUiState())

    private fun build(playback: PlaybackUiState, library: Library, settings: PlaybackSettings, ad: AdBreakNotice?): PlayerUiState {
        val id = playback.episodeId
        // A player that stopped on an error keeps playWhenReady; it isn't playing (UI2-4).
        val playing = playback.playWhenReady && !playback.failed
        val item = library.item?.takeIf { it.id == id }?.copy(
            loaded = true,
            playing = playing,
            livePositionMs = playback.positionMs,
        )
        // The same length the engine's chapter commands and rules use, over the same two lengths, so a chapter shown is
        // one Next can reach and none it reaches is hidden (CodeRabbit review, PR #31).
        // The seek bar falls back to the saved length when neither is known; chapters don't, as the engine doesn't.
        val libraryMs = item?.let { it.download?.probedDurationMs ?: it.episode.durationMs }
        val rulesMs = PlaybackRecord.lengthForRules(playback.durationMs, libraryMs)
        val durationMs = rulesMs ?: item?.durationMs
        val chapters = library.chapters.takeIf { item != null }.orEmpty()
        return PlayerUiState(
            loading = false,
            episodeId = id,
            title = playback.title ?: item?.episode?.title,
            showTitle = playback.showTitle ?: item?.showTitle,
            playing = playing,
            buffering = playback.buffering,
            positionMs = playback.positionMs,
            bufferedMs = playback.bufferedPositionMs,
            durationMs = durationMs,
            speed = playback.speed,
            showSpeed = library.showSpeed.takeIf { item != null },
            globalSpeed = settings.speed,
            skipBackSeconds = settings.skipBackSeconds,
            skipForwardSeconds = settings.skipForwardSeconds,
            sleep = playback.sleep,
            item = item,
            bufferStats = playback.bufferStats,
            failed = playback.failed,
            seekable = playback.seekable,
            chapters = ChapterList.listed(chapters, rulesMs),
            currentChapter = ChapterList.current(chapters, playback.positionMs, rulesMs),
            chapterMarks = ChapterList.marks(chapters, rulesMs),
            // M2-S7: an unpaired sound's "Skip to next chime" is a guess, not a marked break: no band. Sound breaks were
            // found in the download, so they count only while the session plays that file, as its plan has it (Codex
            // review, PR #37): not over a stream whose inserted ads can sit elsewhere.
            adBands = AdBreaks.plan(chapters, library.soundBreaks.takeIf { item != null && playback.playingDownloadOf == id }.orEmpty(), rulesMs, library.adSkip)
                .filter { it.offer != BreakOffer.NextChime },
            adBreak = ad?.takeIf { it.episodeId == id },
        )
    }

    fun connect() = deps.playback.connect()

    /** After an error Play tries again: the session prepares the episode anew (UI2-4). */
    fun togglePlay() {
        val playback = deps.playback.state.value
        if (playback.playWhenReady && !playback.failed) deps.playback.pause() else deps.playback.play()
    }

    fun skipBack() = deps.playback.skipBack()

    fun skipForward() = deps.playback.skipForward()

    /**
     * Held to the episode: a seek bar can't send the session past either end. Nothing is sent while the session
     * can't seek in this stream: it would drop the seek and the thumb would snap back (UI2-8).
     */
    fun seekTo(positionMs: Long) {
        if (!state.value.seekable) return
        val duration = state.value.durationMs
        val target = if (duration != null) positionMs.coerceIn(0, duration) else positionMs.coerceAtLeast(0)
        deps.playback.seekTo(target)
    }

    /**
     * [forShow] false changes the default for every show; true sets this show's own speed. The show is named (the
     * one on screen), so the speed can't land on the next show if playback moves on before the session runs it.
     * While the episode's show isn't known yet (its library row is still being read), a show's speed is not sent:
     * the session would read a missing show as "the one loaded when this runs" (CodeRabbit review, PR #9).
     */
    fun setSpeed(speed: Float, forShow: Boolean) {
        val clamped = PlaybackSettings.clampSpeed(speed)
        if (!forShow) return deps.playback.setSpeed(clamped, forShow = false, feedId = null)
        val feedId = shownFeedId() ?: return
        deps.playback.setSpeed(clamped, forShow = true, feedId = feedId)
    }

    /** The show goes back to the default speed; nothing while the show isn't known yet (see [setSpeed]). */
    fun useDefaultSpeedForShow() {
        val feedId = shownFeedId() ?: return
        deps.playback.setSpeed(null, forShow = true, feedId = feedId)
    }

    private fun shownFeedId(): Long? = state.value.item?.episode?.feedId

    /**
     * M2-S1: chapter commands name the episode on screen, so a late tap can't move another episode. A jump names the
     * episode whose rows were drawn ([episodeId] from the same [PlayerUiState] as [chapter]), not the one shown when
     * the tap is handled: playback may have moved on before the sheet redrew (CodeRabbit review, PR #31).
     */
    fun jumpToChapter(episodeId: Long, chapter: Chapter) {
        deps.playback.jumpToChapter(episodeId, chapter.startMs)
    }

    fun nextChapter() {
        state.value.episodeId?.let(deps.playback::nextChapter)
    }

    fun previousChapter() {
        state.value.episodeId?.let(deps.playback::previousChapter)
    }

    /** M2-S5: skips the break the button was drawn for; the session ignores it once playback has left that break. */
    fun skipAd(notice: AdBreakNotice) = deps.playback.skipAdBreak(notice.episodeId, notice.startMs)

    /** M2-S5: the seek bar is being dragged, or was let go: the session skips nothing meanwhile. */
    fun setScrubbing(active: Boolean) = deps.playback.setScrubbing(active)

    fun sleepAfter(minutes: Int) = deps.playback.sleepAfterMinutes(minutes)

    fun sleepAtEndOfEpisode() = deps.playback.sleepAtEndOfEpisode()

    fun cancelSleep() = deps.playback.cancelSleepTimer()

    private companion object {
        const val STOP_AFTER_MS = 5_000L
    }
}
