/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

@file:OptIn(UnstableApi::class)

package us.dikarya.podplayer.playback

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.Clock
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.session.MediaSession
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import us.dikarya.podplayer.core.model.AdBreak
import us.dikarya.podplayer.core.model.AdBreaks
import us.dikarya.podplayer.core.model.AdSkipConfig
import us.dikarya.podplayer.core.model.AdSkipMode
import us.dikarya.podplayer.core.model.AdSkipRecord
import us.dikarya.podplayer.core.model.AdSkipTrigger
import us.dikarya.podplayer.core.model.AdSpan
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.BreakOffer
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.ChapterList
import us.dikarya.podplayer.core.model.EpisodeActionKind
import us.dikarya.podplayer.core.model.PlaybackRecord
import us.dikarya.podplayer.core.model.PlaybackSettings
import us.dikarya.podplayer.core.model.PositionCause
import us.dikarya.podplayer.core.model.PositionChange
import us.dikarya.podplayer.core.model.ShowSkips
import us.dikarya.podplayer.core.model.SkipRules

/** The service-owned sleep timer (SPEC §10). */
sealed interface SleepTimerState {
    data object Off : SleepTimerState

    /**
     * Pauses after [remainingMs] more of listening, fading out over the last 10 seconds. It counts only while audio
     * plays: a pause (a phone call) doesn't use it up. Updated once a second.
     */
    data class Minutes(val remainingMs: Long) : SleepTimerState

    data object EndOfEpisode : SleepTimerState
}

/** M2-S3: which skip an Undo offer is for (M2-S5: an ad break too). */
enum class SkipKind { Intro, Outro, Ad }

/**
 * A skip the owner can undo for [PlaybackEngine.UNDO_MS] ("Skipped intro · Undo"): [episodeId] is the episode the
 * skip happened in; [serial] tells one offer from the next, so an old snackbar can't undo a newer skip. [skippedMs]
 * is how much an ad skip left out ("Skipped 1:32 · Undo"); 0 for the others.
 */
data class SkipOffer(val kind: SkipKind, val episodeId: Long, val serial: Long, val skippedMs: Long = 0)

/**
 * M2-S5: the ad break playing now that "Skip ad" would skip: in Skip button mode, or in Auto-skip mode when the owner
 * chose to hear it (a seek into it). Never one the owner undid. M2-S7: [offer] says how it is offered: a break of a sound
 * switched to the button ([BreakOffer.ButtonOnly]) and an unpaired sound's "Skip to next chime" ([BreakOffer.NextChime],
 * to [endMs], where the next sound starts) are offered in Auto-skip mode too.
 */
data class AdBreakNotice(
    val episodeId: Long,
    val startMs: Long,
    val endMs: Long,
    val category: BreakCategory,
    val offer: BreakOffer = BreakOffer.Skip,
)

/**
 * CLAUDE.md: never lose a position. Position writes land in the order they were made: each is its own transaction,
 * and a slow earlier one landing after a later one would put an old position back (CodeRabbit review, PR #14).
 * The last write of a service that ends runs on in the process scope; a service started right after must read
 * positions after it lands, or it loads the one saved before. One per process, shared by its engines.
 */
class SaveHandoff {
    private var last: Job? = null

    /** Runs [write] on [on] once every write submitted before it has finished (or was cancelled). */
    internal fun submit(on: CoroutineScope, write: suspend () -> Unit): Job = synchronized(this) {
        val before = last
        on.launch {
            before?.join()
            write()
        }.also { last = it }
    }

    internal suspend fun await() {
        synchronized(this) { last }?.join()
    }
}

/** LESSONS "Position jumps": a move larger than this, with no event explaining it, is logged. */
internal object JumpDetector {
    const val TOLERANCE_MS = 2_000L

    fun isUnexplained(fromMs: Long, elapsedMs: Long, toMs: Long, speed: Float): Boolean =
        abs(toMs - (fromMs + (elapsedMs * speed).toLong())) > TOLERANCE_MS
}

/**
 * Playback rules on top of one ExoPlayer (SPEC §10, CLAUDE.md "Playback"). The player is the source of truth
 * for playback state; the database queue is the source of truth for Up Next, and the player only ever holds the
 * current episode at index 0 plus the next one.
 *
 * Everything here runs on the player's application thread (the main thread). [scope] runs on it too.
 * [persistScope] outlives the service, so the last position write on release isn't cancelled with it.
 */
class PlaybackEngine(
    private val player: ExoPlayer,
    private val store: PlaybackStore,
    private val scope: CoroutineScope,
    private val clock: Clock,
    private val persistScope: CoroutineScope = scope,
    /**
     * How many audio buffers the renderer has handed to the output so far, or null when unknown; [SilenceWatch]
     * reads it. Tests whose fake media holds a single sample pass `{ null }`.
     */
    private val renderedAudioBuffers: () -> Int? = { player.audioDecoderCounters?.apply { ensureUpdated() }?.renderedOutputBufferCount },
    /** Shared by the engines of one process, so a new one reads positions after the last one's final write. */
    private val handoff: SaveHandoff = SaveHandoff(),
    /** M2-S2: the gains the player's loudness stage reads, kept here for every episode in the player. */
    private val loudness: LoudnessGains? = null,
) {
    /** The player the session exposes: commands from controllers go through here. */
    val sessionPlayer: PodPlayer = PodPlayer(player, this)

    var playGate: PlayGate = PlayGate { null }

    /** The controller whose request is being handled (the session's), or null for our own calls. */
    var currentController: () -> MediaSession.ControllerInfo? = { null }

    /**
     * Called on the main thread when a stream that dropped (or was cut short) starts loading again, at most once
     * per [RECONNECT_NOTICE_GAP_MS]. The service shows a brief notice.
     */
    var onStreamReconnecting: () -> Unit = {}

    /**
     * Called on the main thread when our URL or address policy refused the episode's stream, with the reason in
     * plain words (a host at most, never the URL). The service shows a brief notice.
     */
    var onPlaybackRefused: (String) -> Unit = {}

    private var lastReconnectNoticeAt: Long? = null

    private val loads = object : AnalyticsListener {
        override fun onLoadStarted(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData, retryCount: Int) {
            if (retryCount < 1) return
            val scheme = loadEventInfo.dataSpec.uri.scheme
            if (scheme != "http" && scheme != "https") return
            val now = clock.elapsedRealtime()
            lastReconnectNoticeAt?.let { if (now - it < RECONNECT_NOTICE_GAP_MS) return }
            lastReconnectNoticeAt = now
            // Never the URL: it may carry a private token (CLAUDE.md).
            store.log("Episode ${currentId ?: "?"}: the stream dropped; reconnecting (attempt $retryCount)")
            onStreamReconnecting()
        }
    }

    private val sleep = MutableStateFlow<SleepTimerState>(SleepTimerState.Off)
    val sleepTimer: StateFlow<SleepTimerState> = sleep

    internal var settings = PlaybackSettings()
        private set

    private val handler = clock.createHandler(player.applicationLooper, null)
    private val playlist = Mutex()
    private var started = false
    private var released = false
    private var ticking = false
    private var sleepRemainingMs = 0L
    private var sleepCountedAt = 0L
    private var sleepCounting = false

    /** The episode loaded in the player, as a Flow, so the engine notices it leaving the library (DATA-5). */
    private val loaded = MutableStateFlow<Long?>(null)

    /** The episodes in the player (the loaded one and the next), for their loudness gains. */
    private val inPlayer = MutableStateFlow<Set<Long>>(emptySet())

    private var currentId: Long? = null
        set(value) {
            field = value
            loaded.value = value
        }
    private var currentFeedId: Long? = null

    /** The loaded episode's length as the library knows it (probed or from the feed), for [durationForRules]. */
    private var currentKnownMs: Long? = null

    /**
     * The playlist's next episode and its saved position, read when it was put there: the move to it happens on
     * the player's thread without a chance to ask the store, and it must start where it was left.
     */
    private var nextSaved: Pair<Long, Long>? = null

    private val silence = SilenceWatch()

    /** Where a silent episode was last loaded again (episode, position): a second silence there pauses instead. */
    private var silentReloadAt: Pair<Long, Long>? = null

    /** Controllers connected to the session (cars, the notification, our screens), for the log. */
    private var controllersConnected = 0

    /**
     * PROGRESS "Later": the system once listed 98 controllers on our session after ~15 h, and nothing tried on the
     * phone made the count grow. Each one that connects or leaves is logged by package (an app name, nothing
     * private) with the running count, so the owner's logs show who piles up.
     */
    fun controllerConnected(packageName: String) {
        controllersConnected++
        store.log("Controller connected: $packageName ($controllersConnected connected)")
    }

    fun controllerLeft(packageName: String) {
        controllersConnected = (controllersConnected - 1).coerceAtLeast(0)
        store.log("Controller left: $packageName ($controllersConnected connected)")
    }
    private var markedPlayed = false

    /**
     * Episode [id] as it was loaded, and where it is known to be: its stored position, or the end it was played to.
     * Null for a position that isn't stored yet. [at] is read and written only in the ordered writes ([handoff]).
     */
    private class Place(val id: Long, var at: Long?)

    /** Of the loaded episode: whether it has moved since, see [submitPosition]. */
    private var place: Place? = null
    private var switchToFilePending = false
    private val brokenFiles = mutableSetOf<Long>()

    /** The finished downloads last seen: one that finishes again (a new file) is no longer in [brokenFiles]. */
    private var lastDownloaded: Set<Long> = emptySet()

    /**
     * Where an output or decoder failure on a downloaded file last made the engine prepare the same file again
     * (episode, position): a second failure there falls back to the stream instead of trying again and again.
     */
    private var outputRetryAt: Pair<Long, Long>? = null

    /** True while we replace the playlist ourselves, so the resulting events aren't mistaken for user actions. */
    private var rebuilding = false

    /** Set when the end-of-episode timer moved us to the next item. */
    private var advancingAfterPause = false
    /**
     * The causes of our own seeks, in order, each taken by the next position discontinuity. A queue: two seeks made in
     * one player callback (an intro skip, then the ad break it lands in) report their discontinuities only afterwards.
     */
    private val pendingCauses = ArrayDeque<PositionCause>()
    private var lastSaveAt = 0L
    private var pausedAt: Long? = null
    private var sample: Sample? = null

    private class Sample(val positionMs: Long, val at: Long, val speed: Float)

    /** The loaded episode's chapters (M2-S1), sorted by start; empty when it has none or nothing is loaded. */
    private var chapters: List<Chapter> = emptyList()

    /** The next episode's length as the library knows it, read with [nextSaved], for the rules once it starts. */
    private var nextKnown: Pair<Long, Long?>? = null

    /** M2-S3: each show's skips for the episodes in the player (the loaded one and the next), kept current. */
    private val skipsById = mutableMapOf<Long, ShowSkips>()

    /** The loaded episode while it waits at its start to be played: its intro is skipped when it starts. */
    private var introArmed: Long? = null

    /** The loaded episode whose outro an Undo put back: it isn't skipped again while it stays loaded. */
    private var outroKeptFor: Long? = null

    /** True while an outro skip moves to the next episode: an intro skip there offers no Undo of its own. */
    private var skippingOutro = false

    /**
     * The Undo of the outro skip that is moving to the next episode now (while [skippingOutro]). Both stay set until
     * that move's transition is handled: inside a player callback, Media3 reports it only after the callback returns.
     */
    private var movingUndo: OutroUndo? = null

    /**
     * While a scrub hold suppresses the outro skip: the position of the last tick it didn't suppress, from which the
     * crossing of the outro's start is checked once the hold ends. Cleared by any jump (the owner's scrub landing in
     * the outro plays it) and when another episode loads.
     */
    private var outroFromMs: Long? = null

    /** An episode whose saved position an Undo is setting back: not saved from where the player has it meanwhile. */
    private var holdSavesOf: Long? = null

    /** M2-S5: each show's ad-skip settings for the episodes in the player (the loaded one and the next), kept current. */
    private val adConfigById = mutableMapOf<Long, AdSkipConfig>()

    /** M2-S5: the stored chapters of the episodes in the player, read before each reaches it, so a break at 0:00 is known. */
    private val adChaptersById = mutableMapOf<Long, List<Chapter>>()

    /** M2-S7: the sound breaks of the episodes in the player (from stored matches), read ahead like the chapters. */
    private val adSoundsById = mutableMapOf<Long, List<AdBreak>>()

    /** Breaks the owner undid, by episode (their starts), while the service runs; the newest episodes are kept. */
    private val adDisabled = object : LinkedHashMap<Long, MutableSet<Long>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, MutableSet<Long>>?) = size > MAX_DISABLED_EPISODES
    }

    /**
     * Where playback of the loaded episode last landed by a seek, a resume or a chosen start (or a jump of our own): the
     * break there plays ("seeking into a break plays it"). Null when it started from its beginning or played on.
     */
    private var landedAt: Long? = null

    /**
     * The loaded episode's download took over from its stream after playback had started: from then on, a sound break that
     * appears where playback is plays, in the first seconds too ([adInputsChanged]).
     */
    private var tookOver = false

    /** While the owner's finger is on our seek bar, no ad or outro skip; it ends on its own at this time. */
    private var scrubbingUntil: Long? = null

    private val adNow = MutableStateFlow<AdBreakNotice?>(null)

    /** M2-S5: the break "Skip ad" would skip now, if any. */
    val adBreak: StateFlow<AdBreakNotice?> = adNow

    private val downloadNow = MutableStateFlow<Long?>(null)

    /**
     * PR #37 review: the episode whose download plays now ([playingDownload]), or null while streaming; the plan uses
     * sound breaks only then, and screens band them only then (Codex review), from this rather than a guess of their own.
     */
    val playingDownloadOf: StateFlow<Long?> = downloadNow

    private class PlanInputs(
        val id: Long,
        val chapters: List<Chapter>,
        val sounds: List<AdBreak>,
        val fromFile: Boolean,
        val lengthMs: Long?,
        val config: AdSkipConfig,
    )

    /** The episodes whose ad-skip inputs were last read ahead (see rememberAds): kept while the player catches up. */
    private var adPinned: Set<Long> = emptySet()

    private var planFor: PlanInputs? = null
    private var plan: List<AdSpan> = emptyList()

    private val offer = MutableStateFlow<SkipOffer?>(null)

    /** The skip the owner can undo now, if any (M2-S3); gone after [UNDO_MS], or when another episode loads. */
    val skipNotice: StateFlow<SkipOffer?> = offer
    private var pendingUndo: PendingUndo? = null
    private var lastSerial = 0L

    private sealed interface PendingUndo {
        val serial: Long

        /** The episode that must still be loaded for this Undo to apply. */
        val loaded: Long
    }

    private class IntroUndo(override val serial: Long, val episode: Long) : PendingUndo {
        override val loaded: Long get() = episode
    }

    private class OutroUndo(
        override val serial: Long,
        val skipped: Long,
        val atMs: Long,
        override val loaded: Long,
        /** The episode that started after the skip, and the position it had before. */
        val next: Long?,
        val nextBeforeMs: Long,
        /** The 98% rule had marked it played during this load. */
        val markedInLoad: Boolean,
        /** Playing when the skip ended it (the last episode in Up Next pauses at its end). */
        val wasPlaying: Boolean,
    ) : PendingUndo {
        /** Its played mark just before the skip, read in order with the writes its end makes. */
        @Volatile
        var playedBefore: Boolean? = null

        /** [next]'s played mark before it started: it may cross 98% while Undo is offered (PR #33 review). */
        @Volatile
        var nextPlayedBefore: Boolean? = null

        /** M2-S5: the start of the ad break that ended the episode (Undo switches it off), or null for an outro. */
        var adSpanStart: Long? = null

        /** M2-S5: the ad skip's record, for Settings › Logs (null for an outro). */
        var record: SkipRecord? = null

        /**
         * M2-S5: a pre-roll of [next] skipped while this skip moved to it (it offers no Undo of its own): this Undo
         * switches that break off too and marks its record undone (PR #35 review).
         */
        var nextAd: AdUndo? = null
    }

    /** M2-S5: an ad break skipped within the episode. */
    private class AdUndo(
        override val serial: Long,
        val episode: Long,
        val spanStart: Long,
        /** Whether the 98% rule had marked it played in this load before the jump. */
        val markedBefore: Boolean,
    ) : PendingUndo {
        override val loaded: Long get() = episode

        /** Its played mark just before the jump, read in order with the writes the jump makes. */
        @Volatile
        var playedBefore: Boolean? = null

        /** Its record, for Settings › Logs. */
        var record: SkipRecord? = null
    }

    /**
     * M2-S5: one ad skip's record for Settings › Logs: the id the store gave it once written, and whether its Undo came
     * before that. Read and written only in the ordered writes ([handoff]).
     */
    private class SkipRecord(val record: AdSkipRecord) {
        @Volatile
        var id: Long? = null

        @Volatile
        var undone = false
    }

    /**
     * M2-S5: records whose write failed (PR #35 review: every skip is recorded), oldest first, at most
     * [MAX_UNRECORDED_AD_SKIPS]; each later write of a record, an Undo or a position tries them again first. Touched
     * only in the ordered writes ([handoff]), one at a time.
     */
    private val unrecorded = ArrayDeque<SkipRecord>()

    fun start() {
        check(!started) { "start() once" }
        started = true
        player.addListener(listener)
        player.addAnalyticsListener(loads)
        scope.launch { store.settings().collect(::onSettings) }
        scope.launch { store.downloaded().collect(::onDownloaded) }
        scope.launch {
            playlist.withLock { restore() }
            store.queue().collect { reconcile() }
        }
        // The queue and the downloads don't change when the show of a loaded but unqueued episode is unsubscribed
        // (DATA-5): its own row going away unloads it. Reconciling runs apart, since it changes what is loaded and
        // so restarts this watch.
        scope.launch {
            loaded.collectLatest { id ->
                if (id != null) {
                    store.episodeExists(id).first { !it }
                    scope.launch { reconcile() }
                }
            }
        }
        // M2-S2: the gain of each episode in the player, kept up to date as it changes. The sink picks the gain per
        // episode itself (LoudnessProcessor), so nothing here waits for the transition; load() waits (briefly) for
        // the loaded episode's first value, so its first sample already has it.
        loudness?.let { gains ->
            scope.launch {
                inPlayer.collectLatest { ids ->
                    gains.retainOnly(ids)
                    coroutineScope {
                        for (id in ids) {
                            launch {
                                store.loudnessGainDb(id)
                                    .catch { e ->
                                        if (e is CancellationException) throw e
                                        store.log("Episode $id: no loudness gain (${e.javaClass.simpleName})")
                                        emit(null)
                                    }
                                    .collect { gains.set(id, it) }
                            }
                        }
                    }
                }
            }
        }
        // M2-S3: the skips of each episode in the player, kept current (the owner may change them while listening).
        // load() and reconcile() read the first value before an episode reaches the player, so none starts without.
        scope.launch {
            inPlayer.collectLatest { ids ->
                skipsById.keys.retainAll(ids)
                coroutineScope {
                    for (id in ids) {
                        launch {
                            store.skips(id)
                                .catch { e ->
                                    if (e is CancellationException) throw e
                                    store.log("Episode $id: no skip settings (${e.javaClass.simpleName})")
                                    emit(ShowSkips())
                                }
                                .collect { skipsById[id] = it }
                        }
                    }
                }
            }
        }
        // M2-S5: the ad-skip settings of each episode in the player, kept current like the skips.
        scope.launch {
            inPlayer.collectLatest { ids ->
                adConfigById.keys.retainAll(ids + adPinned)
                coroutineScope {
                    for (id in ids) {
                        launch {
                            store.adSkip(id)
                                .catch { e ->
                                    if (e is CancellationException) throw e
                                    store.log("Episode $id: no ad-skip settings (${e.javaClass.simpleName})")
                                    emit(AdSkipConfig())
                                }
                                .collect { config ->
                                    val old = adConfigById.put(id, config)
                                    if (old != config) adInputsChanged(id)
                                }
                        }
                    }
                }
            }
        }
        // M2-S1: the loaded episode's chapters, loaded when it loads (never the next one's: no bulk fetches).
        scope.launch {
            loaded.collectLatest { id ->
                chapters = emptyList()
                updateChapter()
                if (id == null) return@collectLatest
                // Beside the stored chapters, not before them: a slow or failing chapters host holds nothing up.
                launch {
                    try {
                        store.loadChapters(id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        store.log("Episode $id: loading chapters failed (${e.javaClass.simpleName})")
                    }
                }
                store.chapters(id).collect { list ->
                    chapters = list
                    updateChapter()
                    // M2-S5: the ad breaks follow the stored chapters; ones that come while inside a break don't jump.
                    if (currentId == id && adChaptersById.put(id, list) != list) adInputsChanged(id)
                }
            }
        }
        // M2-S7: the sound breaks of each episode in the player follow its matches and its show's rules (a correction, a
        // new rule, a search that just finished); like late chapters, ones that come while inside a break don't jump. The
        // next episode's too, not only the loaded one's (PR #37 review): a correction that removes its pre-roll is known
        // before it starts. load() and reconcile() still read the first value before an episode reaches the player.
        scope.launch {
            inPlayer.collectLatest { ids ->
                adSoundsById.keys.retainAll(ids + adPinned)
                coroutineScope {
                    for (id in ids) {
                        launch {
                            store.soundBreaks(id)
                                .catch { e ->
                                    if (e is CancellationException) throw e
                                    store.log("Episode $id: no sound breaks (${e.javaClass.simpleName})")
                                    emit(emptyList())
                                }
                                .collect { list -> if (adSoundsById.put(id, list) != list) adInputsChanged(id) }
                        }
                    }
                }
            }
        }
    }

    /** Ends the engine; the position is saved first (CLAUDE.md: on service destroy). */
    fun release() {
        if (released) return
        persist(persistScope)
        released = true
        handler.removeCallbacksAndMessages(null)
        player.removeListener(listener)
        player.removeAnalyticsListener(loads)
        sleep.value = SleepTimerState.Off
        clearUndo()
        adNow.value = null
        downloadNow.value = null
    }

    // --- Commands ---

    /**
     * Plays [id], putting it at the top of the queue: from [startAtMs] when given (a timestamp in its show notes),
     * else from its saved position. The episode already loaded isn't reloaded, so it never jumps back to its
     * last save. Unknown ids change nothing.
     */
    fun playEpisode(id: Long, startAtMs: Long? = null) {
        scope.launch {
            playlist.withLock {
                if (store.episode(id) == null) {
                    store.log("Can't play episode $id: it isn't in the library")
                    return@withLock
                }
                // Owner, 2026-11-18: "if I listen to one podcast, then switch to another, I don't want the first one
                // to be in the queue; if I switch out, I probably lost interest". So an episode you started and leave
                // goes out of the queue; one only waiting there (loaded at 0, never listened to) stays. Its position
                // is saved by load(), so it resumes if picked up again.
                val leaving = currentId?.takeIf { it != id && player.mediaItemCount > 0 && player.currentPosition > 0 }
                if (leaving != null) store.removeFromQueue(leaving)
                store.putAtQueueHead(id)
                val start = startAtMs?.coerceAtLeast(0)
                if (id == currentId && player.mediaItemCount > 0) {
                    if (start != null) seekWithCause(clampToDuration(start), PositionCause.Seek) else {
                        restartIfEnded()
                        maybeRewindAfterPause()
                    }
                    if (player.playbackState == Player.STATE_IDLE) player.prepare()
                    player.playWhenReady = true
                } else {
                    load(id, play = true, startAtMs = start)
                }
            }
        }
    }

    private fun clampToDuration(positionMs: Long): Long {
        val duration = durationForRules()
        return if (duration != null) positionMs.coerceAtMost(duration) else positionMs
    }

    /**
     * The episode's length for our rules (98% played, holding skips and timestamps to the episode, chapters, the
     * stored length): the longer of the player's and the library's, [PlaybackRecord.lengthForRules], which the player
     * screen uses too (PLAY-4; CodeRabbit review, PR #31).
     */
    private fun durationForRules(): Long? =
        PlaybackRecord.lengthForRules(player.duration.takeIf { it != C.TIME_UNSET }, currentKnownMs)

    // --- Chapters (M2-S1). From our screens only; a list or button for another episode than the loaded one does nothing.

    /** Jumps to [startMs] in episode [episodeId]. Valid in every player state; logged with cause Chapter. */
    fun jumpToChapter(episodeId: Long, startMs: Long) {
        if (!isLoaded(episodeId, "jump to a chapter")) return
        seekWithCause(clampToDuration(startMs.coerceAtLeast(0)), PositionCause.Chapter)
    }

    /** The next listed chapter of [episodeId], if there is one after the position. */
    fun nextChapter(episodeId: Long) {
        if (!isLoaded(episodeId, "go to the next chapter")) return
        val next = ChapterList.next(chapters, player.currentPosition, durationForRules()) ?: return
        seekWithCause(next.startMs, PositionCause.Chapter)
    }

    /** The start of the current chapter, or the one before when just past a start ([ChapterList.previous]). */
    fun previousChapter(episodeId: Long) {
        if (!isLoaded(episodeId, "go to the previous chapter")) return
        val previous = ChapterList.previous(chapters, player.currentPosition, durationForRules()) ?: return
        seekWithCause(previous.startMs, PositionCause.Chapter)
    }

    private fun isLoaded(episodeId: Long, what: String): Boolean {
        if (episodeId == currentId && player.mediaItemCount > 0) return true
        store.log("Ignored a request to $what of episode $episodeId: it isn't the one loaded")
        return false
    }

    /** Shows the current chapter's title in the session's metadata (notification, lock screen, car). */
    private fun updateChapter() {
        val title = if (chapters.isEmpty() || player.mediaItemCount == 0) {
            null
        } else {
            ChapterList.current(chapters, player.currentPosition, durationForRules())?.title
        }
        sessionPlayer.showChapter(title)
    }

    fun skipBack() {
        if (player.mediaItemCount == 0) return
        seekWithCause((player.currentPosition - settings.skipBackSeconds * 1000L).coerceAtLeast(0), PositionCause.SkipBack)
    }

    fun skipForward() {
        if (player.mediaItemCount == 0) return
        seekWithCause(forwardSkipTarget(player.currentPosition, settings.skipForwardSeconds * 1000L, durationForRules()), PositionCause.SkipForward)
    }

    /**
     * [speed] null clears the show's own speed. [forShow] false sets the global default. [feedId] names the show
     * the speed is for; null means the loaded episode's show, as it is when this runs.
     */
    fun setSpeed(speed: Float?, forShow: Boolean, feedId: Long? = null) {
        scope.launch {
            val feed = feedId ?: currentFeedId
            if (forShow) {
                if (feed != null) store.setShowSpeed(feed, speed?.let(PlaybackSettings::clampSpeed))
            } else {
                store.setGlobalSpeed(speed ?: 1.0f)
            }
            applySpeed()
        }
    }

    fun sleepAfterMinutes(minutes: Int) {
        cancelSleepTimer()
        sleepRemainingMs = minutes.coerceIn(MIN_SLEEP_MINUTES, MAX_SLEEP_MINUTES) * 60_000L
        sleepCountedAt = clock.elapsedRealtime()
        sleepCounting = player.isPlaying
        sleep.value = SleepTimerState.Minutes(sleepRemainingMs)
    }

    fun sleepAtEndOfEpisode() {
        cancelSleepTimer()
        sleep.value = SleepTimerState.EndOfEpisode
        player.pauseAtEndOfMediaItems = true
    }

    fun cancelSleepTimer() {
        sleep.value = SleepTimerState.Off
        player.pauseAtEndOfMediaItems = false
        player.volume = 1.0f
    }

    /**
     * For playback resumption after the service or process died: the current episode, else the queue head. A last
     * position write still landing from the engine before this one is waited for.
     */
    suspend fun resumptionItems(): MediaSession.MediaItemsWithStartPosition? {
        handoff.await()
        val queue = store.queue().first()
        val id = startingEpisodeId(queue) ?: return null
        val episode = store.episode(id) ?: return null
        val next = queue.firstOrNull { it != id }?.let { store.episode(it) }
        rememberSkips(episode.id, next?.id)
        rememberAds(listOfNotNull(episode.id, next?.id))
        awaitGain(episode)
        return MediaSession.MediaItemsWithStartPosition(
            listOfNotNull(itemFor(episode), next?.let(::itemFor)),
            0,
            store.startPosition(id),
        )
    }

    /**
     * A controller chose episode [id] (a car's or Android Auto's list): that episode from its saved position,
     * then the queue's next. Null for an unknown id.
     */
    suspend fun itemsStartingWith(id: Long?): MediaSession.MediaItemsWithStartPosition? {
        // A save still on its way may be this episode's own (CodeRabbit, PR #46).
        handoff.await()
        val episode = id?.let { store.episode(it) } ?: return null
        val next = store.queue().first().firstOrNull { it != id }?.let { store.episode(it) }
        val start = store.startPosition(episode.id)
        if (start > 0) logPosition(episode.id, 0, start, PositionCause.Restore)
        rememberSkips(episode.id, next?.id)
        rememberAds(listOfNotNull(episode.id, next?.id))
        awaitGain(episode)
        return MediaSession.MediaItemsWithStartPosition(listOfNotNull(itemFor(episode), next?.let(::itemFor)), 0, start)
    }

    /** Items for ids a controller asked for, built from the library. URIs a controller sends are never used. */
    suspend fun itemsFor(ids: List<String>): List<MediaItem> =
        ids.mapNotNull { it.toLongOrNull() }.mapNotNull { store.episode(it) }.map(::itemFor)

    /**
     * Episodes a controller added to the player's playlist (PodPlayer's add calls). They go to the end of the
     * database queue, the source of truth for Up Next (CLAUDE.md), and the player follows it; an episode already
     * queued stays where it is.
     */
    internal fun addToQueue(items: List<MediaItem>) {
        val ids = items.mapNotNull { it.mediaId.toLongOrNull() }.distinct()
        scope.launch {
            for (id in ids) {
                if (store.episode(id) != null) store.addToQueue(id)
            }
        }
    }

    /** The episode last loaded on this phone if it's still in the library (its show may be gone), else [queue]'s head. */
    private suspend fun startingEpisodeId(queue: List<Long>): Long? =
        store.currentEpisodeId()?.takeIf { store.episode(it) != null } ?: queue.firstOrNull()

    // --- Called by PodPlayer for controller requests ---

    /** Counts a controller's Pauses, so a Play still loading its episode knows a later Pause overrode it. */
    private var pauseRequests = 0

    internal fun requestPause() {
        pauseRequests++
        player.playWhenReady = false
    }

    internal fun requestPlay() {
        val controller = currentController()
        playGate.ignoreReason(controller)?.let { reason ->
            store.log("Ignored Play from ${controller?.packageName}: $reason")
            return
        }
        if (player.mediaItemCount == 0) {
            val pausesBefore = pauseRequests
            scope.launch {
                playlist.withLock {
                    val id = startingEpisodeId(store.queue().first()) ?: return@withLock
                    load(id, play = true, pausesBefore = pausesBefore)
                }
            }
            return
        }
        restartIfEnded()
        maybeRewindAfterPause()
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.playWhenReady = true
    }

    /**
     * A controller's playlist edit that the player doesn't take (PodPlayer, PLAY-1): the database queue is the
     * source of truth for Up Next, and the player holds only the loaded episode and the next. Logged by package.
     */
    internal fun ignorePlaylistEdit(what: String) {
        store.log("Ignored a playlist edit from ${currentController()?.packageName ?: "a controller"}: $what")
    }

    /**
     * A controller moved to item [index] of the playlist without a position (PLAY-2): the next episode starts at
     * its saved position. The loaded episode (index 0) stays where it is: a car's queue list asks for its default
     * position when the playing episode is tapped, and that must not start it over.
     */
    internal fun requestSeekToItem(index: Int) {
        if (index == player.currentMediaItemIndex || index !in 0 until player.mediaItemCount) return
        val id = player.getMediaItemAt(index).mediaId.toLongOrNull()
        player.seekTo(index, nextSaved?.takeIf { it.first == id }?.second ?: 0)
    }

    /** The episode a controller's seek to an explicit position moves into: its intro isn't skipped (M2-S3). */
    private var seekedInto: Long? = null

    /**
     * A controller moved to item [index] at [positionMs] (PLAY-2: an explicit position is kept). An explicit 0:00 is
     * where the owner wants to start, so that episode plays its intro, as a seek to 0:00 within an episode does (PR #33
     * review). The move to the default position ([requestSeekToItem]) still skips a never-started episode's intro.
     */
    internal fun requestSeekTo(index: Int, positionMs: Long) {
        if (index in 0 until player.mediaItemCount && index != player.currentMediaItemIndex) {
            seekedInto = player.getMediaItemAt(index).mediaId.toLongOrNull()
        }
        player.seekTo(index, positionMs)
    }

    internal fun requestSeek(positionMs: Long) {
        if (player.mediaItemCount == 0) return
        seekWithCause(positionMs.coerceAtLeast(0), PositionCause.Seek)
    }

    // --- Loading and the queue projection ---

    private suspend fun restore() {
        if (player.mediaItemCount > 0) return
        val id = startingEpisodeId(store.queue().first()) ?: return
        load(id, play = false)
    }

    /**
     * Replaces the playlist with [id] and the next queued episode, at [startAtMs] or else the saved position. Call
     * with [playlist] held.
     */
    private suspend fun load(
        id: Long,
        play: Boolean,
        startAtMs: Long? = null,
        pausesBefore: Int? = null,
        /** The cause logged for [startAtMs]: a timestamp is a seek; Undo of an outro skip is UndoSkip (M2-S3). */
        startCause: PositionCause = PositionCause.Seek,
        /** Whether the 98% rule counts the episode as marked already (Undo puts back an episode marked played). */
        playedMark: Boolean = false,
        /**
         * [startAtMs] is where the player itself was (Undo of an outro skip): kept as it is. A feed's length can be
         * shorter than the file, and the outro is cut from the longer one (PR #33 review).
         */
        observedStart: Boolean = false,
    ): Boolean {
        // The engine before this one (a service that just ended) may still be writing its last position.
        handoff.await()
        val episode = store.episode(id) ?: return false
        val saved = store.startPosition(id)
        val known = episode.durationMs?.takeIf { it > 0 }
        var start = startAtMs?.let { if (known != null && !observedStart) it.coerceAtMost(known) else it } ?: saved
        val next = store.queue().first().firstOrNull { it != id }?.let { store.episode(it) }
        nextSaved = next?.let { it.id to store.startPosition(it.id) }
        nextKnown = next?.let { it.id to it.durationMs }
        rememberSkips(id, next?.id)
        rememberAds(listOfNotNull(id, next?.id))
        // A measured download plays at its gain from its first sample (M2-S2): the last suspension before the player
        // gets the item, so nothing between here and setMediaItems can drop the value again.
        awaitGain(episode)
        if (released) return false
        if (currentId != null && currentId != id) persist()
        // The new id and the new item together, with no suspension between: a Pause in between would save the old
        // episode's position under the new id. The durable id follows once the player holds the episode.
        adopt(episode.id, episode.feedId)
        seekedInto = null
        currentKnownMs = episode.durationMs
        markedPlayed = playedMark
        // A controller's Pause that came while this loaded overrides the Play that asked for it.
        val playing = play && (pausesBefore == null || pausesBefore == pauseRequests)
        // M2-S3: loaded at its start (a chosen position never is), it skips its intro when it starts: now if it plays.
        armIntro(id, if (startAtMs != null) Long.MAX_VALUE else start)
        val introTo = if (playing && introArmed == id) SkipRules.introEnd(skipsById[id] ?: ShowSkips(), known) else null
        if (playing) introArmed = null
        if (introTo != null) start = introTo
        // M2-S5: a chosen start or a resume lands where the owner wants to listen: a break there plays.
        landedAt = if (introTo == null && (startAtMs != null || start > 0)) start else null
        tookOver = false
        // A start that isn't the stored position counts as saved once its write below is done (CodeRabbit, PR #46).
        place = Place(id, start.takeIf { introTo == null && startAtMs == null })
        rebuilding = true
        try {
            player.setMediaItems(listOfNotNull(itemFor(episode), next?.let(::itemFor)), 0, start)
            if (playing) {
                player.prepare()
                player.playWhenReady = true
                // The listener skips our own rebuilds, so the start is recorded here (PLAY-8).
                scope.launch { store.appendAction(id, EpisodeActionKind.Play, start, null) }
            }
        } finally {
            rebuilding = false
        }
        lastSaveAt = clock.elapsedRealtime()
        resample()
        if (introTo != null) {
            logPosition(id, 0, introTo, PositionCause.SkipIntro)
            submitPosition(persistScope, id, introTo, null, ended = false)
            offerUndo(IntroUndo(++lastSerial, id), SkipKind.Intro, id)
        } else if (startAtMs != null) {
            logPosition(id, saved, start, startCause)
            submitPosition(persistScope, id, start, null, ended = false)
        } else if (start > 0) {
            logPosition(id, 0, start, PositionCause.Restore)
        }
        store.setCurrentEpisodeId(id)
        // M2-S5: a break where it starts (0:00 too) is skipped now if it plays, else when it starts.
        if (playing) maybeSkipAd() else updateAdNotice()
        applySpeed()
        updateWakeMode()
        fetchMissingArtwork(episode)
        return true
    }

    /**
     * Puts [episode]'s gain in [loudness] before its file is prepared, by us ([load]) or by a controller (the items
     * from [resumptionItems] and [itemsStartingWith]). The collector in [start] keeps gains current, but
     * asynchronously, and may not have answered for an episode loaded just now. Waits at most [LOUDNESS_WAIT_MS]: a
     * store that doesn't answer delays playback that long and no longer (the collector sets the gain when it comes).
     */
    private suspend fun awaitGain(episode: PlayableEpisode) {
        val gains = loudness ?: return
        // Only a downloaded file gets a gain (itemFor plays one unless it failed this session).
        if (episode.localFile == null || episode.id in brokenFiles) return
        val id = episode.id
        try {
            val answered = withTimeoutOrNull(LOUDNESS_WAIT_MS) {
                gains.set(id, store.loudnessGainDb(id).first())
                true
            }
            if (answered == null) store.log("Episode $id: no loudness gain within $LOUDNESS_WAIT_MS ms; playing, it follows when ready")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            store.log("Episode $id: no loudness gain (${e.javaClass.simpleName})")
        }
    }

    /**
     * The lock screen and notification show artwork from sandbox cache files only (SPEC §6). An episode whose
     * image was never shown in the app has none cached, so fetch it now and add it to the playing item's
     * metadata. The source accepts the new item in place, so the audio isn't touched.
     */
    private fun fetchMissingArtwork(episode: PlayableEpisode) {
        if (episode.artworkUri != null) return
        val id = episode.id
        scope.launch {
            val uri = store.fetchArtwork(id) ?: return@launch
            playlist.withLock {
                if (released || currentId != id || player.mediaItemCount == 0) return@withLock
                val item = player.getMediaItemAt(0)
                if (item.mediaId != id.toString() || item.mediaMetadata.artworkUri != null) return@withLock
                val updated = item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setArtworkUri(uri).build()).build()
                rebuilding = true
                try {
                    player.replaceMediaItem(0, updated)
                } finally {
                    rebuilding = false
                }
            }
        }
    }

    /** Keeps index 1 equal to the first queued episode that isn't playing, from its file when it has one. */
    private suspend fun reconcile() {
        playlist.withLock {
            if (released) return
            val current = currentId
            if (current == null) {
                // Nothing loaded and something queued: load the queue head, paused, so it shows as up next.
                val head = store.queue().first().firstOrNull()
                if (player.mediaItemCount == 0 && head != null) load(head, play = false)
                return
            }
            if (store.episode(current) == null) {
                // The loaded episode left the library (its show was unsubscribed, 2026-11-18): it leaves the player,
                // and the queue's head loads paused, as after a restart.
                rebuilding = true
                try {
                    player.playWhenReady = false
                    player.clearMediaItems()
                } finally {
                    rebuilding = false
                }
                currentId = null
                currentFeedId = null
                nextSaved = null
                store.setCurrentEpisodeId(null)
                store.queue().first().firstOrNull()?.let { load(it, play = false) }
                return
            }
            val wantedId = store.queue().first().firstOrNull { it != current }
            val wantedSaved = wantedId?.let { it to store.startPosition(it) }
            val wantedEpisode = wantedId?.let { store.episode(it) }
            val wanted = wantedEpisode?.let(::itemFor)
            val wantedSkips = wantedId?.let { firstSkips(it) }
            val wantedAds = wantedId?.let { Triple(firstAdConfig(it), firstChapters(it), firstSoundBreaks(it)) }
            // The episode may have ended during the lookups; the saved position changes only with the item it is for.
            if (released || currentId != current || player.mediaItemCount == 0) return
            nextSaved = wantedSaved
            nextKnown = wantedEpisode?.let { it.id to it.durationMs }
            if (wantedId != null && wantedSkips != null) skipsById[wantedId] = wantedSkips
            if (wantedId != null && wantedAds != null) {
                adPinned = setOf(current, wantedId)
                adChaptersById.keys.retainAll(adPinned)
                adSoundsById.keys.retainAll(adPinned)
                adConfigById[wantedId] = wantedAds.first
                adChaptersById[wantedId] = wantedAds.second
                adSoundsById[wantedId] = wantedAds.third
            }
            val existing = if (player.mediaItemCount > 1) player.getMediaItemAt(1) else null
            if (sameSource(existing, wanted) && player.mediaItemCount <= 2) return
            rebuilding = true
            try {
                if (player.mediaItemCount > 1) player.removeMediaItems(1, player.mediaItemCount)
                if (wanted != null) player.addMediaItem(wanted)
            } finally {
                rebuilding = false
            }
        }
    }

    private fun sameSource(a: MediaItem?, b: MediaItem?): Boolean {
        val one = ItemSource.of(a)
        val two = ItemSource.of(b)
        return a?.mediaId == b?.mediaId && one?.streaming == two?.streaming && (one?.partial != null) == (two?.partial != null)
    }

    /**
     * The finished download if there is one, else the stream, starting with the part already downloaded (owner,
     * 2026-12-01). An episode whose local bytes failed this session ([brokenFiles]) only streams, until its download
     * finishes again.
     */
    private fun itemFor(episode: PlayableEpisode): MediaItem {
        val local = episode.id !in brokenFiles
        return episode.toMediaItem(useFile = episode.localFile != null && local, usePartial = local)
    }

    private val spliced: Boolean get() = ItemSource.of(player.currentMediaItem)?.partial != null

    private fun adopt(id: Long, feedId: Long?) {
        if (currentId != id) {
            markedPlayed = false
            pausedAt = null
            currentKnownMs = null
            introArmed = null
            outroKeptFor = null
            landedAt = null
            tookOver = false
            outroFromMs = null
            // An outro skip's move to another episode than this one is over (it was handled, or never came).
            if (movingUndo?.next != id) endMove()
            // An Undo applies only while the episode it was offered with stays loaded.
            pendingUndo?.let { if (it.loaded != id) clearUndo() }
        }
        currentId = id
        currentFeedId = feedId
        switchToFilePending = false
    }

    private val streaming: Boolean get() = ItemSource.of(player.currentMediaItem)?.streaming ?: false

    private fun updateWakeMode() {
        // Streams need Wi-Fi kept awake; files only the CPU (SPEC §10: network wake mode while streaming).
        player.setWakeMode(if (streaming) C.WAKE_MODE_NETWORK else C.WAKE_MODE_LOCAL)
    }

    private fun onDownloaded(ids: Set<Long>) {
        // A download that finished again wrote a new file: it may be read again (PLAY-5).
        brokenFiles -= ids - lastDownloaded
        lastDownloaded = ids
        val current = currentId
        if (current != null && current in ids && streaming && current !in brokenFiles) {
            // Never switch mid-play: that would be an audible glitch (owner, M1-S7). Paused: switch now.
            if (player.isPlaying) switchToFilePending = true else scope.launch { switchToFile() }
        }
        scope.launch { reconcile() }
    }

    /** Moves the playing episode from its stream to its finished download, at the same position. */
    private suspend fun switchToFile() {
        playlist.withLock {
            switchToFilePending = false
            val id = currentId ?: return
            if (!streaming) return
            val episode = store.episode(id)?.takeIf { it.localFile != null } ?: return
            replaceCurrent(itemFor(episode), PositionCause.SwitchToFile)
        }
    }

    private fun replaceCurrent(item: MediaItem, cause: PositionCause, at: Long = player.currentPosition) {
        val position = player.currentPosition
        val wasFile = ItemSource.of(player.currentMediaItem)?.file != null
        val next = (1 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        rebuilding = true
        try {
            player.setMediaItems(listOf(item) + next, 0, at)
            player.prepare()
        } finally {
            rebuilding = false
        }
        silence.reset()
        val id = currentId ?: return
        logPosition(id, position, at, cause)
        updateWakeMode()
        // PR #37 review: sound breaks count only while the download plays ([playingDownload]); one that now appears where
        // playback is (the file took over inside it) plays, like late chapters, and one that went away goes.
        val isFile = ItemSource.of(item)?.file != null
        if (isFile != wasFile) {
            tookOver = isFile && at > 0
            adInputsChanged(id)
        }
    }

    /**
     * Playing without sound since [stoppedAtMs] (see [SilenceWatch]): log it and load the episode again from where
     * the sound stopped, so nothing is skipped.
     */
    private fun recoverFromSilence(stoppedAtMs: Long) {
        val id = currentId ?: return
        val tried = silentReloadAt
        if (tried != null && tried.first == id && kotlin.math.abs(tried.second - stoppedAtMs) <= SILENT_SAME_SPOT_MS) {
            // Loading it again didn't help: pause there rather than reload every 15 s.
            store.log("Episode $id: still without sound at ${stoppedAtMs / 1000} s after loading it again; pausing")
            player.playWhenReady = false
            return
        }
        silentReloadAt = id to stoppedAtMs
        store.log("Episode $id: playing without sound since ${stoppedAtMs / 1000} s; loading it again from there")
        scope.launch {
            playlist.withLock {
                if (released || currentId != id || player.mediaItemCount == 0) return@withLock
                val episode = store.episode(id) ?: return@withLock
                replaceCurrent(itemFor(episode), PositionCause.SilentRecovery, at = stoppedAtMs)
            }
        }
    }

    // --- Intro and outro skips (M2-S3) ---

    /** Reads the skips of [id] (and of [next], the episode after it) before they reach the player. */
    private suspend fun rememberSkips(id: Long, next: Long?) {
        skipsById[id] = firstSkips(id)
        if (next != null) skipsById[next] = firstSkips(next)
    }

    private suspend fun firstSkips(id: Long): ShowSkips = try {
        store.skips(id).first()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        store.log("Episode $id: no skip settings (${e.javaClass.simpleName})")
        ShowSkips()
    }

    /**
     * [id] is loaded at [startMs]: at its very start (0:00), it may skip its intro once it starts; anywhere else, a
     * saved position of half a second too, it is a resume and never does (PR #33 review). The tolerance for a play
     * callback that comes a moment after playback started is [maybeSkipIntro]'s, apart from this.
     */
    private fun armIntro(id: Long, startMs: Long) {
        introArmed = id.takeIf { startMs == 0L }
    }

    /**
     * Playback of the loaded episode is starting. If it was loaded at its start and nothing moved it (a seek disarms
     * it, so a seek to 0 never skips), its show's intro is skipped. Once per load; a resume never skips.
     */
    private fun maybeSkipIntro() {
        val id = currentId ?: return
        if (introArmed != id) return
        introArmed = null
        if (player.mediaItemCount == 0 || player.currentPosition >= FROM_START_MS) return
        val target = SkipRules.introEnd(skipsById[id] ?: ShowSkips(), durationForRules()) ?: return
        seekWithCause(target, PositionCause.SkipIntro)
        // After an outro skip, that skip's Undo stays on offer: undoing it undoes this one too.
        if (!skippingOutro) offerUndo(IntroUndo(++lastSerial, id), SkipKind.Intro, id)
    }

    /**
     * Playback moved from [fromMs] to [toMs] since the last tick. Crossing the outro's start while playing ends the
     * episode there; a seek or a resume that lands inside the outro plays it.
     */
    private fun maybeSkipOutro(fromMs: Long, toMs: Long): Boolean {
        val id = currentId ?: return false
        if (scrubbing()) {
            // Held while the owner scrubs: the crossing is checked from here once the hold ends (PR #35 review).
            if (outroFromMs == null) outroFromMs = fromMs
            return false
        }
        outroFromMs = null
        if (outroKeptFor == id || player.mediaItemCount == 0) return false
        // The player's own length must be known: a length only the feed claims (hostile input) never cuts audio.
        val playerMs = player.duration
        if (playerMs == C.TIME_UNSET || playerMs <= 0) return false
        val start = SkipRules.outroStart(skipsById[id] ?: ShowSkips(), durationForRules()) ?: return false
        if (fromMs >= start || toMs < start) return false
        skipOutro(id, toMs)
        return true
    }

    /**
     * Episode [id] reached its show's outro at [atMs]: it ends here as if it had ended (played, out of Up Next, the
     * next one starts; the end-of-episode sleep timer stops at this boundary), and Undo is offered.
     */
    private fun skipOutro(id: Long, atMs: Long, ad: AdSkip? = null) {
        val next = if (player.mediaItemCount > 1) player.getMediaItemAt(1).mediaId.toLongOrNull() else null
        val nextStart = nextSaved?.takeIf { it.first == next }?.second ?: 0
        val timerStops = sleep.value == SleepTimerState.EndOfEpisode
        val undo = OutroUndo(
            serial = ++lastSerial,
            skipped = id,
            atMs = atMs,
            loaded = next ?: id,
            next = next,
            nextBeforeMs = nextStart,
            markedInLoad = markedPlayed,
            wasPlaying = player.playWhenReady && !timerStops,
        )
        // Its played mark before the skip, read in order with the writes the end of the episode makes (finished()), and
        // the next episode's before it starts (and maybe crosses 98% while Undo is offered).
        handoff.submit(persistScope) {
            undo.playedBefore = store.playedNow(id)
            if (next != null) undo.nextPlayedBefore = store.playedNow(next)
        }
        val cause = if (ad == null) PositionCause.SkipOutro else PositionCause.AdSkip
        if (ad == null) {
            offerUndo(undo, SkipKind.Outro, id)
        } else {
            // M2-S5: a break that runs to the end (or into the outro) ends the episode; Undo comes back to its start.
            undo.adSpanStart = ad.span.startMs
            undo.record = recordAdSkip(id, ad)
            offerUndo(undo, SkipKind.Ad, id, skippedMs = (ad.span.endMs - ad.fromMs).coerceAtLeast(0))
        }
        skippingOutro = true
        movingUndo = undo
        try {
            if (next != null) {
                logPosition(id, ad?.fromMs ?: atMs, durationForRules() ?: atMs, cause)
                if (timerStops) {
                    cancelSleepTimer()
                    player.playWhenReady = false
                }
                // As at a natural end: finished, logged as the next episode, which starts at its saved position.
                advancingAfterPause = true
                player.seekTo(1, nextStart)
            } else {
                // The last episode: to its end, where the player stops and the episode is finished (STATE_ENDED).
                seekWithCause(playerEnd(), cause)
            }
        } finally {
            // Inside a player callback the move to the next episode is reported only after that callback: its context
            // stays until onTransition takes it (PR #35 review). Otherwise it was handled already, or never comes.
            val moveQueued = next != null && currentId == id && player.currentMediaItem?.mediaId == next.toString()
            if (!moveQueued) endMove()
        }
    }

    /** An outro skip's move to the next episode is over. */
    private fun endMove() {
        skippingOutro = false
        movingUndo = null
    }

    private fun playerEnd(): Long = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: player.currentPosition

    private fun offerUndo(undo: PendingUndo, kind: SkipKind, episodeId: Long, skippedMs: Long = 0) {
        pendingUndo = undo
        offer.value = SkipOffer(kind, episodeId, undo.serial, skippedMs)
        handler.postDelayed({ if (pendingUndo?.serial == undo.serial) clearUndo() }, UNDO_MS)
    }

    private fun clearUndo() {
        pendingUndo = null
        offer.value = null
    }

    /**
     * Undoes the skip offer [serial] is for, while it is offered ([skipNotice]); anything else is ignored. An intro
     * skip goes back to 0:00. An outro skip brings the skipped episode back where the skip happened, with its played
     * mark as it was just before and its position, at the head of Up Next; the episode that had started goes back
     * to the next place at the position it had before. Playing or paused stays as it is.
     */
    fun undoSkip(serial: Long) {
        val undo = pendingUndo
        if (undo == null || undo.serial != serial) {
            store.log("Ignored an Undo of a skip: it is no longer offered")
            return
        }
        clearUndo()
        when (undo) {
            is IntroUndo -> if (currentId == undo.episode && player.mediaItemCount > 0) seekWithCause(0, PositionCause.UndoSkip)
            is AdUndo -> undoAd(undo)
            is OutroUndo -> {
                // A Pause from now on wins over the play state Undo keeps (PR #33 review): Undo waits for writes.
                val pausesBefore = pauseRequests
                scope.launch { playlist.withLock { undoOutro(undo, pausesBefore) } }
            }
        }
    }

    private suspend fun undoOutro(undo: OutroUndo, pausesBefore: Int) {
        if (released) return
        val id = undo.skipped
        if (undo.playedBefore == null || (undo.next != null && undo.nextPlayedBefore == null)) handoff.await()
        val playedBefore = undo.playedBefore ?: undo.markedInLoad
        if (store.episode(id) == null) {
            store.log("Can't undo the outro skip of episode $id: it isn't in the library any more")
            return
        }
        if (released) return
        // M2-S5: the break that ended it plays from now on, and its record shows the Undo.
        undo.adSpanStart?.let { disableAdSpan(id, it) }
        markUndone(undo.record)
        if (currentId == id && player.mediaItemCount > 0) {
            // The last episode in Up Next: still loaded, stopped at its end.
            handoff.submit(persistScope) {
                if (!playedBefore) store.markUnplayed(id)
                store.savePosition(id, undo.atMs, null)
                store.putAtQueueHead(id)
            }
            markedPlayed = playedBefore
            outroKeptFor = id
            seekWithCause(undo.atMs, PositionCause.UndoSkip)
            if (undo.wasPlaying && pausesBefore == pauseRequests) {
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.playWhenReady = true
            }
            return
        }
        val playing = player.playWhenReady
        val started = currentId?.takeIf { it == undo.next }
        val startedWasPlayed = undo.nextPlayedBefore
        // M2-S5: a pre-roll skipped as it started is put back with it: that break plays from now on, its record shows
        // the Undo (read in order with the writes: the record's id arrives through them).
        val nextAd = undo.nextAd?.takeIf { started != null && it.episode == started }
        if (nextAd != null) {
            disableAdSpan(nextAd.episode, nextAd.spanStart)
            markUndone(nextAd.record)
        }
        // The started episode's position is set back below; it isn't saved from where it is now (load would).
        holdSavesOf = started
        try {
            handoff.submit(persistScope) {
                if (started != null) {
                    // Played since it started (past 98%): unplayed again, or its saved position would never be used.
                    if (startedWasPlayed == false) store.markUnplayed(started)
                    store.savePosition(started, undo.nextBeforeMs, null)
                }
                if (!playedBefore) store.markUnplayed(id)
                store.savePosition(id, undo.atMs, null)
                if (started != null) store.putAtQueueHead(started)
                store.putAtQueueHead(id)
            }
            load(
                id,
                play = playing,
                startAtMs = undo.atMs,
                pausesBefore = pausesBefore,
                startCause = PositionCause.UndoSkip,
                playedMark = playedBefore,
                observedStart = true,
            )
        } finally {
            holdSavesOf = null
        }
        if (currentId == id) outroKeptFor = id
    }

    // --- Ad breaks (M2-S5) ---

    /** One ad skip in the making: the break, where playback was when it was skipped, and who skipped it. */
    private class AdSkip(val span: AdSpan, val fromMs: Long, val trigger: AdSkipTrigger)

    /**
     * Reads the ad-skip settings and stored chapters of [ids] (the episode about to load and the one after it) before
     * they reach the player, so a break at 0:00 is known when the episode starts. No fetch: stored chapters only.
     */
    private suspend fun rememberAds(ids: List<Long>) {
        val read = ids.distinct().map { Triple(it, firstAdConfig(it), firstChapters(it)) to firstSoundBreaks(it) }
        adPinned = read.map { it.first.first }.toSet()
        adChaptersById.keys.retainAll(adPinned)
        adSoundsById.keys.retainAll(adPinned)
        for ((inputs, sounds) in read) {
            val (id, config, list) = inputs
            adConfigById[id] = config
            adChaptersById[id] = list
            adSoundsById[id] = sounds
        }
    }

    /** M2-S7: [id]'s sound breaks as stored now (no search runs for it here). */
    private suspend fun firstSoundBreaks(id: Long): List<AdBreak> = try {
        store.soundBreaks(id).first()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        store.log("Episode $id: no sound breaks (${e.javaClass.simpleName})")
        emptyList()
    }

    private suspend fun firstAdConfig(id: Long): AdSkipConfig = try {
        store.adSkip(id).first()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        store.log("Episode $id: no ad-skip settings (${e.javaClass.simpleName})")
        AdSkipConfig()
    }

    private suspend fun firstChapters(id: Long): List<Chapter> = try {
        store.chapters(id).first()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        store.log("Episode $id: no stored chapters (${e.javaClass.simpleName})")
        emptyList()
    }

    /**
     * PR #37 review: whether [id]'s download is what plays. Its sound breaks were found in that file; its stream (or a
     * part-download before the stream) can carry other inserted ads at other times, so there they could skip the show.
     */
    private fun playingDownload(id: Long): Boolean = downloadPlaying() == id

    /** The episode whose downloaded file is the current item, if any (a stream or a part-download isn't). */
    private fun downloadPlaying(): Long? = ItemSource.of(player.currentMediaItem)?.takeIf { it.file != null }?.episodeId

    /**
     * The loaded episode's breaks to skip, from its chapters, its sound breaks while its download plays, its length for
     * the rules and its show's settings.
     */
    private fun currentPlan(): List<AdSpan> {
        val id = currentId ?: return emptyList()
        val list = adChaptersById[id] ?: emptyList()
        val fromFile = playingDownload(id)
        val sounds = if (fromFile) adSoundsById[id] ?: emptyList() else emptyList()
        val lengthMs = durationForRules()
        val config = adConfigById[id] ?: AdSkipConfig()
        val cached = planFor
        if (cached != null && cached.id == id && cached.chapters === list && cached.sounds === sounds && cached.fromFile == fromFile &&
            cached.lengthMs == lengthMs && cached.config == config
        ) {
            return plan
        }
        planFor = PlanInputs(id, list, sounds, fromFile, lengthMs, config)
        plan = AdBreaks.plan(list, sounds, lengthMs, config)
        // Only stored data past every chapter limit (a restored backup) gets here; it plans nothing (PR #35 review).
        if (config.mode != AdSkipMode.Off && list.size > AdBreaks.MAX_PLANNED_CHAPTERS) {
            store.log("Episode $id: ${list.size} stored chapters, over the limit of ${AdBreaks.MAX_PLANNED_CHAPTERS}: no ad breaks")
        }
        return plan
    }

    private fun currentMode(): AdSkipMode = currentId?.let { adConfigById[it]?.mode } ?: AdSkipMode.Off

    /**
     * Episode [id]'s chapters or show settings changed. Breaks that appear where playback already is never jump (late
     * chapters, or the mode turned on during a break): that break plays, as after a seek into it. An episode waiting
     * paused at 0:00 still skips a break there when it starts.
     *
     * In the first seconds ([LATE_START_GRACE_MS]) chapters that come late still skip. Sound breaks don't once the file
     * took over from a playing stream ([tookOver]), even where a chapter marks the break too: the owner is already hearing
     * it. The store may deliver them a moment after the switch, so this holds for the rest of the load.
     */
    private fun adInputsChanged(id: Long) {
        if (id != currentId || player.mediaItemCount == 0) return
        val position = player.currentPosition
        // The first seconds of an episode started from its beginning: its chapters are usually fetched just now.
        val early = landedAt == null && position < LATE_START_GRACE_MS && !(tookOver && inSoundBreak(id, position))
        if (!early && (tookOver || player.playWhenReady || position > 0)) {
            val span = AdBreaks.spanAt(currentPlan(), position)
            if (span != null && landedAt?.let { it in span } != true) landedAt = position
        }
        if (early) maybeSkipAd() else updateAdNotice()
    }

    /** Whether [id]'s sounds alone, without its chapters, mark a break at [position] that Auto-skip would skip. */
    private fun inSoundBreak(id: Long, position: Long): Boolean {
        val plan = AdBreaks.plan(emptyList(), adSoundsById[id] ?: emptyList(), durationForRules(), adConfigById[id] ?: AdSkipConfig())
        return AdBreaks.spanAt(plan, position)?.offer == BreakOffer.Skip
    }

    private fun isDisabled(id: Long, span: AdSpan) = adDisabled[id]?.contains(span.startMs) == true

    private fun disableAdSpan(id: Long, startMs: Long) {
        adDisabled.getOrPut(id) { mutableSetOf() } += startMs
    }

    private fun scrubbing(): Boolean {
        val until = scrubbingUntil ?: return false
        if (clock.elapsedRealtime() < until) return true
        scrubbingUntil = null
        return false
    }

    /**
     * Our seek bar is being dragged ([active]) or let go. Meanwhile no ad or outro skip happens, so the episode doesn't
     * jump away under the owner's finger; a drag whose end never arrives holds them [SCRUB_HOLD_MS] at most.
     */
    fun setScrubbing(active: Boolean) {
        scrubbingUntil = if (active) clock.elapsedRealtime() + SCRUB_HOLD_MS else null
    }

    /**
     * Auto-skip: playing (or starting) inside a break that the owner didn't choose to hear and didn't undo, it jumps
     * to the break's end. A break that runs to the end of the episode, or into its outro, ends the episode like an
     * outro skip. True when it skipped.
     */
    private fun maybeSkipAd(): Boolean {
        updateAdNotice()
        val id = currentId ?: return false
        if (player.mediaItemCount == 0 || !player.playWhenReady || currentMode() != AdSkipMode.AutoSkip || scrubbing()) return false
        val position = player.currentPosition
        val span = AdBreaks.spanAt(currentPlan(), position) ?: return false
        // M2-S7: a sound switched to the button and an unpaired sound's "Skip to next chime" are only ever offered.
        if (span.offer != BreakOffer.Skip) return false
        if (landedAt?.let { it in span } == true || isDisabled(id, span)) return false
        if (span.endMs - position < AD_MIN_LEFT_MS) return false
        return skipAd(id, AdSkip(span, position, AdSkipTrigger.Auto))
    }

    /**
     * "Skip ad" on our screens: skips the break starting at [startMs] of [episodeId] if playback is in it now, in any
     * player state (paused stays paused). Anything else (another episode, another break, one gone) is ignored.
     */
    fun skipAdBreak(episodeId: Long, startMs: Long) {
        if (!isLoaded(episodeId, "skip an ad break")) return
        val position = player.currentPosition
        val span = AdBreaks.spanAt(currentPlan(), position)
        if (span == null || span.startMs != startMs || isDisabled(episodeId, span)) {
            store.log("Ignored Skip ad in episode $episodeId: playback isn't in that break")
            return
        }
        skipAd(episodeId, AdSkip(span, position, AdSkipTrigger.Button))
    }

    /**
     * Whether a jump within the loaded episode lands where it is sent: not in a stream the player can't seek in (UI2-8),
     * where Media3 would start it over. Before the player knows (a placeholder), a jump only sets where it starts.
     */
    private fun canJumpInEpisode(): Boolean {
        if (player.mediaItemCount == 0) return false
        val timeline = player.currentTimeline
        if (timeline.isEmpty) return true
        val window = timeline.getWindow(player.currentMediaItemIndex, Timeline.Window())
        return window.isPlaceholder || window.isSeekable
    }

    private fun skipAd(id: Long, ad: AdSkip): Boolean {
        if (!canJumpInEpisode()) return false
        val lengthMs = durationForRules()
        val outroStart = if (outroKeptFor == id) null else SkipRules.outroStart(skipsById[id] ?: ShowSkips(), lengthMs)
        val toEnd = (lengthMs != null && ad.span.endMs >= lengthMs - AD_END_SLACK_MS) || (outroStart != null && ad.span.endMs >= outroStart)
        if (toEnd) {
            // Ending the episode needs the player's own length: one only the feed claims (hostile input) never ends it.
            val playerMs = player.duration
            if (playerMs == C.TIME_UNSET || playerMs <= 0 || skippingOutro) return false
            skipOutro(id, ad.span.startMs, ad)
            return true
        }
        val undo = AdUndo(++lastSerial, id, ad.span.startMs, markedBefore = markedPlayed)
        // Its played mark before the jump, in order with the writes the jump makes (it may cross 98%).
        handoff.submit(persistScope) { undo.playedBefore = store.playedNow(id) }
        landedAt = ad.span.endMs
        seekWithCause(ad.span.endMs, PositionCause.AdSkip)
        undo.record = recordAdSkip(id, ad)
        // After an outro skip, that skip's Undo stays on offer: undoing it puts this episode back as it was, switches
        // this break off and marks its record undone (PR #35 review).
        val moving = movingUndo
        if (skippingOutro && moving != null && moving.next == id) {
            moving.nextAd = undo
        } else if (!skippingOutro) {
            offerUndo(undo, SkipKind.Ad, id, skippedMs = (ad.span.endMs - ad.fromMs).coerceAtLeast(0))
        }
        updateAdNotice()
        return true
    }

    /**
     * Records the skip for Settings › Logs, in order with the other writes. Playback never waits for it: a record that
     * can't be written is kept for the next write to try again (a few, in memory, while the service runs).
     */
    private fun recordAdSkip(id: Long, ad: AdSkip): SkipRecord {
        val skip = SkipRecord(
            AdSkipRecord(
                episodeId = id,
                at = clock.currentTimeMillis(),
                startMs = ad.span.startMs,
                endMs = ad.span.endMs,
                category = ad.span.category,
                source = ad.span.source,
                trigger = ad.trigger,
                templateId = ad.span.templateId,
                templateIds = ad.span.templateIds,
            ),
        )
        handoff.submit(persistScope) {
            retryUnrecorded()
            // Behind records still waiting, it waits too: the log keeps the order the skips happened in.
            if (unrecorded.isNotEmpty() || !writeRecord(skip, firstTry = true)) keepUnrecorded(skip)
        }
        return skip
    }

    /** Writes [skip]'s record (and its Undo, if that came first); false when it couldn't be written. In the writes. */
    private suspend fun writeRecord(skip: SkipRecord, firstTry: Boolean): Boolean {
        val episode = skip.record.episodeId
        val why = try {
            val id = store.recordAdSkip(skip.record)
            if (id != null) {
                skip.id = id
                if (!firstTry) store.log("Episode $episode: an ad skip that couldn't be recorded before is recorded now")
                if (skip.undone) markStoredUndone(episode, id)
                return true
            }
            "no library"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.javaClass.simpleName
        }
        if (firstTry) store.log("Episode $episode: the ad skip wasn't recorded ($why); trying again with the next write")
        return false
    }

    /** Keeps [skip] for a later try; past the limit the oldest kept record is dropped, and the log says so. */
    private fun keepUnrecorded(skip: SkipRecord) {
        unrecorded.addLast(skip)
        if (unrecorded.size > MAX_UNRECORDED_AD_SKIPS) {
            val dropped = unrecorded.removeFirst()
            store.log("Episode ${dropped.record.episodeId}: an ad skip that couldn't be recorded was dropped (${unrecorded.size} still waiting)")
        }
    }

    /** Writes the records kept after a failure, oldest first, until one fails again. In the writes. */
    private suspend fun retryUnrecorded() {
        while (unrecorded.isNotEmpty()) {
            if (!writeRecord(unrecorded.first(), firstTry = false)) return
            unrecorded.removeFirst()
        }
    }

    /** The owner undid the skip [skip] records: its row says so, now or when a later try writes it. */
    private fun markUndone(skip: SkipRecord?) {
        if (skip == null) return
        handoff.submit(persistScope) {
            retryUnrecorded()
            val id = skip.id
            if (id != null) markStoredUndone(skip.record.episodeId, id) else skip.undone = true
        }
    }

    private suspend fun markStoredUndone(episode: Long, recordId: Long) {
        try {
            store.markAdSkipUndone(recordId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            store.log("Episode $episode: an ad skip's Undo wasn't recorded (${e.javaClass.simpleName})")
        }
    }

    /** Undo of an ad skip within the episode: back to the break's start, which plays from now on in this episode. */
    private fun undoAd(undo: AdUndo) {
        val id = undo.episode
        if (currentId != id || player.mediaItemCount == 0) return
        disableAdSpan(id, undo.spanStart)
        val markedByJump = markedPlayed && !undo.markedBefore
        markedPlayed = undo.markedBefore
        handoff.submit(persistScope) {
            // Marked played by the jump (past 98%): unplayed again, as it was.
            if (markedByJump && undo.playedBefore == false) store.markUnplayed(id)
        }
        markUndone(undo.record)
        seekWithCause(undo.spanStart, PositionCause.UndoSkip)
        updateAdNotice()
    }

    /**
     * The break "Skip ad" would skip now: in Skip button mode any break playback is in; in Auto-skip mode one the owner
     * chose to hear (a seek or a resume into it). Never one the owner undid, and nothing in mode Off.
     */
    private fun updateAdNotice() {
        val id = currentId
        val mode = currentMode()
        val notice = if (id == null || player.mediaItemCount == 0 || mode == AdSkipMode.Off || !canJumpInEpisode()) {
            null
        } else {
            val span = AdBreaks.spanAt(currentPlan(), player.currentPosition)
            when {
                span == null || isDisabled(id, span) -> null
                mode == AdSkipMode.AutoSkip && span.offer == BreakOffer.Skip && landedAt?.let { it in span } != true -> null
                else -> AdBreakNotice(id, span.startMs, span.endMs, span.category, span.offer)
            }
        }
        if (adNow.value != notice) adNow.value = notice
    }

    // --- Episode boundaries ---

    /** [previous] ended (or reached the end-of-episode timer): played, out of the queue. */
    private fun finished(previous: Long?) {
        if (previous == null) return
        // The process scope, in order with the position writes: the service may end right after an episode ends,
        // and onDestroy cancels the service's scope (PLAY-9).
        handoff.submit(persistScope) {
            store.markPlayed(previous)
            store.appendAction(previous, EpisodeActionKind.Played, null, null)
            store.removeFromQueue(previous)
        }
    }

    private fun onTransition(item: MediaItem?, reason: Int) {
        if (rebuilding) return
        val newId = item?.mediaId?.toLongOrNull() ?: return
        val previous = currentId
        if (newId == previous) return
        // A controller's seek to an explicit position in this episode (requestSeekTo).
        val explicitStart = seekedInto == newId
        seekedInto = null
        val previousPosition = sample?.positionMs ?: 0
        val endedNaturally = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || advancingAfterPause
        advancingAfterPause = false
        // Keep the playing item at index 0.
        val index = player.currentMediaItemIndex
        val saved = nextSaved?.takeIf { it.first == newId }?.second ?: 0
        nextSaved = null
        rebuilding = true
        try {
            if (index > 0) player.removeMediaItems(0, index)
            // The next episode starts at its saved position, like every other way into an episode (owner's phone,
            // 2026-11-18: one saved at 34 s started over). Logged once, below, as the move to the next episode.
            if (endedNaturally && saved > 0 && player.currentPosition < saved) player.seekTo(saved)
        } finally {
            rebuilding = false
        }
        adopt(newId, null)
        val at = player.currentPosition
        // Any other start is the stored position; this one is saved at once, as in load() (Codex review, PR #46).
        place = Place(newId, at.takeUnless { explicitStart })
        if (explicitStart) submitPosition(persistScope, newId, at, null, ended = false)
        nextKnown?.takeIf { it.first == newId }?.let { currentKnownMs = it.second }
        nextKnown = null
        val chosenByController = reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
        if (endedNaturally) {
            finished(previous)
            logPosition(newId, previousPosition, player.currentPosition, PositionCause.NextEpisode)
        } else if (previous != null && !chosenByController) {
            // A controller skipped to the next item: the episode it left stays unplayed, out of the queue.
            handoff.submit(persistScope) { store.removeFromQueue(previous) }
            // It starts at its saved position (requestSeekToItem); a controller's set items log their own.
            if (player.currentPosition > 0) logPosition(newId, 0, player.currentPosition, PositionCause.Restore)
        }
        // The process scope too, so resumption offers the episode now loaded even if the service ends now (PLAY-9).
        handoff.submit(persistScope) {
            store.setCurrentEpisodeId(newId)
            // An episode a controller chose goes to the top of the queue, like one chosen in the app.
            if (chosenByController) store.putAtQueueHead(newId)
        }
        scope.launch {
            val episode = store.episode(newId)
            // Another episode may have loaded meanwhile; its show is its own.
            if (currentId != newId) return@launch
            currentFeedId = episode?.feedId
            currentKnownMs = episode?.durationMs
            applySpeed()
            // The next item was built with whatever artwork was cached then; fetch it if there was none.
            if (episode != null && player.currentMediaItem?.mediaMetadata?.artworkUri == null) {
                fetchMissingArtwork(episode.copy(artworkUri = null))
            }
        }
        lastSaveAt = clock.elapsedRealtime()
        updateWakeMode()
        resample()
        // M2-S3: an episode starting at its beginning skips its intro, now if it plays, else when it starts. After an
        // end, its start is the saved position it was moved to (the callback can come a moment into the episode); after
        // a seek or a controller's new items, the player is exactly where it was put. A controller's explicit
        // position, 0:00 too, plays the intro (PR #33 review).
        when {
            explicitStart -> introArmed = null
            endedNaturally -> armIntro(newId, saved)
            else -> armIntro(newId, player.currentPosition)
        }
        // M2-S5: like the intro, a break at its start is skipped; a resume or an explicit position plays the break there.
        tookOver = false
        landedAt = when {
            explicitStart -> player.currentPosition
            endedNaturally -> saved.takeIf { it > 0 }
            else -> player.currentPosition.takeIf { it > 0 }
        }
        if (player.playWhenReady) {
            maybeSkipIntro()
            maybeSkipAd()
        } else {
            updateAdNotice()
        }
        // An outro skip's move to this episode (reported now, or after the callback that made it) is over.
        endMove()
    }

    /**
     * Nothing follows the episode that just ended: it is played and out of the queue, and stays loaded, paused at its
     * end, so the player still shows it (owner, 2026-11-16). Play starts it over ([restartIfEnded]).
     */
    private fun endOfLastEpisode() {
        val previous = currentId ?: return
        player.playWhenReady = false
        if (sleep.value == SleepTimerState.EndOfEpisode) cancelSleepTimer()
        finished(previous)
    }

    /** Play on an episode that has ended starts it from the beginning. */
    private fun restartIfEnded() {
        if (player.playbackState == Player.STATE_ENDED) seekWithCause(0, PositionCause.Seek)
    }

    private fun onPausedAtEndOfItem() {
        // The end-of-episode sleep timer: stop here, with the next episode loaded at its saved position.
        cancelSleepTimer()
        if (player.mediaItemCount > 1) {
            advancingAfterPause = true
            val nextId = player.getMediaItemAt(1).mediaId.toLongOrNull()
            player.seekTo(1, nextSaved?.takeIf { it.first == nextId }?.second ?: 0)
        } else if (player.playbackState != Player.STATE_ENDED) {
            // Nothing follows: STATE_ENDED, reported first, already completed the episode.
            endOfLastEpisode()
        }
    }

    // --- Positions ---

    private fun persist(on: CoroutineScope = scope): Job? {
        val id = currentId ?: return null
        if (player.mediaItemCount == 0 || id == holdSavesOf) return null
        val position = player.currentPosition
        val duration = durationForRules()
        lastSaveAt = clock.elapsedRealtime()
        val write = submitPosition(on, id, position, duration, ended = player.playbackState == Player.STATE_ENDED)
        checkNearlyFinished(id, position, duration)
        return write
    }

    /**
     * Saves that [id] is at [position], after the writes before it. Marking played sets the position to 0, and a
     * position saved after that is the place in a replay ([PlaybackRecord.resumeMs]). So over a played mark nothing is
     * saved for an episode that [ended], or that hasn't moved from its [Place] (marked on its page while paused here):
     * it starts over next time. Decided when the writes before it are done, and a save that was cancelled on its way
     * (the service ending) doesn't count (PR #46 reviews).
     */
    private fun submitPosition(on: CoroutineScope, id: Long, position: Long, duration: Long?, ended: Boolean): Job {
        val of = place?.takeIf { it.id == id }
        return handoff.submit(on) {
            store.savePosition(id, position, duration, unlessPlayed = ended || of?.at == position)
            of?.at = position
            // M2-S5: ad-skip records that couldn't be written yet get another try, after the position.
            retryUnrecorded()
        }
    }

    /** SPEC §10: 98% of an episode counts as played, while it stays loaded until it ends or is left. */
    private fun checkNearlyFinished(id: Long, position: Long, duration: Long?) {
        // An episode whose position and mark an Undo is putting back: a mark now would land after them (PR #33 review).
        if (markedPlayed || duration == null || id == holdSavesOf) return
        if (PlaybackRecord.countsAsPlayed(position, duration)) {
            markedPlayed = true
            handoff.submit(persistScope) {
                store.markPlayed(id)
                store.appendAction(id, EpisodeActionKind.Played, position, duration)
            }
        }
    }

    private fun seekWithCause(positionMs: Long, cause: PositionCause) {
        pendingCauses.addLast(cause)
        player.seekTo(positionMs)
    }

    private fun maybeRewindAfterPause() {
        val since = pausedAt ?: return
        pausedAt = null
        if (!shouldRewindAfterPause(settings, pausedForMs = clock.elapsedRealtime() - since)) return
        seekWithCause((player.currentPosition - settings.rewindSeconds * 1000L).coerceAtLeast(0), PositionCause.RewindAfterPause)
    }

    private fun logPosition(id: Long, from: Long, to: Long, cause: PositionCause) {
        val change = PositionChange(episodeId = id, at = clock.currentTimeMillis(), fromMs = from, toMs = to, cause = cause, streaming = streaming)
        persistScope.launch { store.logPosition(change) }
    }

    private fun resample() {
        sample = Sample(player.currentPosition, clock.elapsedRealtime(), player.playbackParameters.speed)
    }

    // --- Speed ---

    private fun onSettings(new: PlaybackSettings) {
        settings = new
        scope.launch { applySpeed() }
    }

    private suspend fun applySpeed() {
        val id = currentId
        val feed = currentFeedId
        val speed = PlaybackSettings.clampSpeed((feed?.let { store.showSpeed(it) }) ?: settings.speed)
        // Looked up for an episode that has since been replaced: the new one applies its own.
        if (released || currentId != id || currentFeedId != feed) return
        if (player.playbackParameters.speed != speed) {
            // Pitch stays 1.0 (SPEC §10: pitch preserved).
            player.playbackParameters = PlaybackParameters(speed)
            resample()
        }
    }

    // --- The tick: periodic saves, 98%, jump detection, sleep timer ---

    /** Ticks only while audio plays, so a paused player never wakes the CPU (the sleep timer is paused too). */
    private fun ensureTicking() {
        if (ticking || released) return
        if (!player.isPlaying) return
        ticking = true
        handler.postDelayed(tick, TICK_MS)
    }

    private val tick = object : Runnable {
        override fun run() {
            ticking = false
            if (released) return
            val now = clock.elapsedRealtime()
            if (player.isPlaying) {
                val previous = sample
                if (previous != null && JumpDetector.isUnexplained(previous.positionMs, now - previous.at, player.currentPosition, previous.speed)) {
                    currentId?.let { logPosition(it, previous.positionMs, player.currentPosition, PositionCause.Unexplained) }
                }
                resample()
                // After a scrub hold, the outro's crossing counts from the last tick the hold didn't suppress.
                val outroFrom = outroFromMs ?: previous?.positionMs
                if (maybeSkipAd() || (outroFrom != null && maybeSkipOutro(outroFrom, player.currentPosition))) {
                    stepSleepTimer(now)
                    ensureTicking()
                    return
                }
                updateChapter()
                silence.check(player.currentPosition, renderedAudioBuffers())?.let(::recoverFromSilence)
                if (now - lastSaveAt >= SAVE_EVERY_MS) {
                    persist()
                } else {
                    currentId?.let { checkNearlyFinished(it, player.currentPosition, durationForRules()) }
                }
            }
            stepSleepTimer(now)
            ensureTicking()
        }
    }

    /**
     * Counts listening time only. [sleepCounting] follows the playing events rather than `player.isPlaying`, so a
     * tick that runs between a resume and its event never counts the paused gap as listening.
     */
    private fun stepSleepTimer(now: Long) {
        if (sleep.value !is SleepTimerState.Minutes) return
        val listened = if (sleepCounting) now - sleepCountedAt else 0
        sleepCountedAt = now
        val before = sleepRemainingMs
        sleepRemainingMs -= listened.coerceAtLeast(0)
        when {
            sleepRemainingMs <= 0 -> {
                sleep.value = SleepTimerState.Off
                player.playWhenReady = false
                player.volume = 1.0f
            }
            else -> {
                if (sleepRemainingMs <= FADE_MS && player.isPlaying) player.volume = sleepRemainingMs.toFloat() / FADE_MS
                // Publish once a second; the session sends it to our screens as extras.
                if (before / 1000 != sleepRemainingMs / 1000) sleep.value = SleepTimerState.Minutes(sleepRemainingMs)
            }
        }
    }

    // --- Player events ---

    private val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (rebuilding) return
            val id = currentId
            if (!playWhenReady) {
                persist()
                pausedAt = clock.elapsedRealtime()
                if (id != null) scope.launch { store.appendAction(id, EpisodeActionKind.Pause, player.currentPosition, null) }
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                    onPausedAtEndOfItem()
                } else if (switchToFilePending) {
                    scope.launch { switchToFile() }
                }
            } else if (id != null) {
                // M2-S3: the episode starts playing; still at its start, it skips its intro (once). M2-S5: then a break.
                maybeSkipIntro()
                maybeSkipAd()
                scope.launch { store.appendAction(id, EpisodeActionKind.Play, player.currentPosition, null) }
            }
        }

        override fun onPlaybackSuppressionReasonChanged(reason: Int) {
            // A transient focus loss (a call, a navigation prompt) keeps playWhenReady but stops the sound.
            if (reason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) persist()
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (rebuilding) return
            when (state) {
                Player.STATE_IDLE -> persist()
                // An empty player is ended too, but no episode reached its end there (PLAY-1).
                Player.STATE_ENDED -> if (player.mediaItemCount > 0) endOfLastEpisode() else store.log("The player's playlist was emptied; nothing finished")
                Player.STATE_BUFFERING, Player.STATE_READY -> Unit
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            resample()
            silence.reset()
            // The sleep timer counts listening time: up to a stop, and again from a start.
            val now = clock.elapsedRealtime()
            if (isPlaying) {
                sleepCountedAt = now
                sleepCounting = true
            } else {
                stepSleepTimer(now)
                sleepCounting = false
            }
            ensureTicking()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = onTransition(mediaItem, reason)

        // After each batch of changes (a new item, the file taking over from the stream or the stream from the file).
        override fun onEvents(player: Player, events: Player.Events) {
            downloadNow.value = downloadPlaying()
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            inPlayer.value = (0 until player.mediaItemCount).mapNotNull { ItemSource.of(player.getMediaItemAt(it))?.episodeId }.toSet()
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            // A jump moves the position without audio: the silence watch starts again from here.
            silence.reset()
            // The outro crossing a scrub hold kept counts from where playback went, not from before the jump.
            outroFromMs = null
            val cause = pendingCauses.removeFirstOrNull()
            val id = currentId
            val left = oldPosition.mediaItem?.mediaId
            if (!rebuilding && id != null && left == id.toString() && newPosition.mediaItem?.mediaId != left &&
                (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_REMOVE)
            ) {
                // A controller moved to another item or replaced the playlist: the episode it left is saved where it
                // was, from the event (the player's position already belongs to the new item).
                val leftAt = oldPosition.positionMs
                lastSaveAt = clock.elapsedRealtime()
                // The process scope: the service may end right after (a car switching off), and this is the last word.
                submitPosition(persistScope, id, leftAt, null, ended = false)
            }
            if (!rebuilding && id != null && oldPosition.mediaItemIndex == newPosition.mediaItemIndex) {
                when (reason) {
                    Player.DISCONTINUITY_REASON_SEEK -> {
                        logPosition(id, oldPosition.positionMs, newPosition.positionMs, cause ?: PositionCause.Seek)
                        // Any seek before the episode starts (a seek to 0 too) means it doesn't start from the top.
                        introArmed = null
                        // M2-S5: a break where a seek lands plays (the owner chose to hear it, or our jump landed
                        // there: no chains of jumps). An intro skip and a rewind after a pause are ours and choose
                        // nothing: one that lands in a break skips it.
                        if (cause != PositionCause.SkipIntro && cause != PositionCause.RewindAfterPause) landedAt = newPosition.positionMs
                        // A seek (never our own reload, which rebuilds) makes a spot that recovered before worth
                        // reloading again if the sound drops there.
                        silentReloadAt = null
                        persist()
                        if (switchToFilePending) scope.launch { switchToFile() }
                    }
                    // Transitions are logged by onTransition; removals are our own playlist edits.
                    Player.DISCONTINUITY_REASON_AUTO_TRANSITION, Player.DISCONTINUITY_REASON_REMOVE -> Unit
                    Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT,
                    Player.DISCONTINUITY_REASON_INTERNAL,
                    Player.DISCONTINUITY_REASON_SKIP,
                    Player.DISCONTINUITY_REASON_SILENCE_SKIP,
                    ->
                        logPosition(id, oldPosition.positionMs, newPosition.positionMs, PositionCause.Player)
                }
            }
            resample()
            updateChapter()
            updateAdNotice()
        }

        override fun onPlayerError(error: PlaybackException) {
            val id = currentId ?: return
            val splice = spliced && (isPartialMismatch(error) || error.errorCode in FILE_ERRORS)
            if (!streaming && isOutputError(error)) {
                // The audio output or the decoder failed (a new Bluetooth route, a decoder that didn't start), not
                // the file: prepare the same file again from the same spot, once per spot (PLAY-5).
                val at = player.currentPosition
                val tried = outputRetryAt
                if (tried == null || tried.first != id || abs(tried.second - at) > SILENT_SAME_SPOT_MS) {
                    outputRetryAt = id to at
                    store.log("Episode $id: playback failed (${error.errorCodeName}); playing the downloaded file again from ${at / 1000} s")
                    player.prepare()
                    return
                }
                if (error.errorCode in AUDIO_OUTPUT_ERRORS) {
                    // The output failed again there. The stream would play through the same output (and offline not
                    // at all), so the file is kept: Play prepares it again.
                    persist()
                    store.log("Episode $id: playback failed again (${error.errorCodeName}); Play tries the downloaded file again")
                    return
                }
                // A decoder failing twice at the same spot may be reading damaged bytes: the stream plays instead.
            }
            if (!streaming || splice) {
                // The downloaded file (or the part-download before the stream) failed: play the plain stream from
                // the same position instead.
                brokenFiles += id
                if (splice) {
                    store.log("Episode $id: the part-download couldn't be used (${error.errorCodeName}); playing the stream instead")
                } else {
                    store.log("Episode $id: the downloaded file failed (${error.errorCodeName}); playing the stream instead")
                }
                scope.launch {
                    playlist.withLock {
                        val episode = store.episode(id) ?: return@withLock
                        // A controller may have chosen another episode meanwhile (its set-items path doesn't wait
                        // for this lock): then that one plays, and this stream would replace it.
                        if (released || currentId != id || player.currentMediaItem?.mediaId != id.toString()) return@withLock
                        replaceCurrent(itemFor(episode), PositionCause.FallBackToStream)
                    }
                }
            } else {
                persist()
                val refused = refusalReason(error)
                if (refused != null) {
                    // Never the URL (CLAUDE.md): the reason names a host at most.
                    store.log("Episode $id: the stream was refused: $refused")
                    onPlaybackRefused(refused)
                } else {
                    store.log("Episode $id: playback failed (${error.errorCodeName})")
                }
            }
        }
    }

    companion object {
        /** SPEC §10: "rewind N seconds after a pause longer than M minutes", only when turned on. */
        fun shouldRewindAfterPause(settings: PlaybackSettings, pausedForMs: Long): Boolean =
            settings.rewindAfterPause && pausedForMs >= settings.rewindAfterPauseMinutes * 60_000L

        /** Where a forward skip of [skipMs] from [positionMs] lands, held to the episode's [durationMs] when known. */
        internal fun forwardSkipTarget(positionMs: Long, skipMs: Long, durationMs: Long?): Long {
            val target = positionMs + skipMs
            // Already past it, the length was wrong (an estimate) and the real end is unknown: never skip backwards.
            return if (durationMs != null && positionMs < durationMs) target.coerceAtMost(durationMs) else target
        }

        const val TICK_MS = 250L
        const val SAVE_EVERY_MS = 10_000L
        const val FADE_MS = 10_000L
        const val MIN_SLEEP_MINUTES = 5
        const val MAX_SLEEP_MINUTES = 120

        /** A stream dropping again and again shows one reconnect notice per this long, not one per attempt. */
        const val RECONNECT_NOTICE_GAP_MS = 30_000L

        /** A silence this close to where the last reload started counts as the same spot. */
        const val SILENT_SAME_SPOT_MS = 2_000L

        /** The longest a load waits for the episode's loudness gain before playing without it (M2-S2). */
        const val LOUDNESS_WAIT_MS = 500L

        /** M2-S3: how long a skip's Undo is offered. */
        const val UNDO_MS = 10_000L

        /** M2-S5: a scrub of our seek bar holds ad and outro skips at most this long, if its end never comes. */
        const val SCRUB_HOLD_MS = 30_000L

        /** M2-S5: less than this left of a break, auto-skip lets it play out. */
        const val AD_MIN_LEFT_MS = 1_000L

        /** M2-S5: a break ending this close to the episode's end runs to its end. */
        const val AD_END_SLACK_MS = 1_000L

        /**
         * M2-S5: chapters or a mode that arrive this early in an episode started from its beginning still skip the break
         * there (the chapters are usually fetched as the episode starts); later ones let it play.
         */
        const val LATE_START_GRACE_MS = 5_000L

        /** M2-S5: ad-skip records that couldn't be written are kept for a retry, this many at most (the newest). */
        const val MAX_UNRECORDED_AD_SKIPS = 20

        /** M2-S5: undone breaks are remembered for this many episodes. */
        const val MAX_DISABLED_EPISODES = 50

        /**
         * An episode armed at 0:00 (see armIntro) still skips its intro when the play callback finds it this far in:
         * playback can start a moment before the callback comes. Never applied to a saved position.
         */
        const val FROM_START_MS = 1_000L

        /**
         * Failures of the audio output or the decoder rather than of the bytes read (Media3's 4xxx and 5xxx codes):
         * a downloaded file that hit one is prepared again rather than given up for the stream.
         */
        internal fun isOutputError(error: PlaybackException): Boolean = error.errorCode in 4000..5999

        /** Media3's audio output (AudioTrack) failures: the file has nothing to do with them. */
        private val AUDIO_OUTPUT_ERRORS = 5000..5999

        /** Errors reading a part-download's file (deleted, unreadable): the plain stream plays instead. */
        private val FILE_ERRORS = setOf(
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
        )
    }
}
