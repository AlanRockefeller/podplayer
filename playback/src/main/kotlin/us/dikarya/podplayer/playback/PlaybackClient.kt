/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

@file:OptIn(UnstableApi::class)

package us.dikarya.podplayer.playback

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** What our screens show. Derived only from the session (LESSONS "Playback rewrite"). */
data class PlaybackUiState(
    val connected: Boolean = false,
    val episodeId: Long? = null,
    val title: String? = null,
    val showTitle: String? = null,
    val isPlaying: Boolean = false,
    val playWhenReady: Boolean = false,
    val buffering: Boolean = false,
    val positionMs: Long = 0,
    /** How far the player has loaded ahead (streams keep 10 to 15 minutes; `PlayerFactory.Buffers`). */
    val bufferedPositionMs: Long = 0,
    val durationMs: Long? = null,
    val speed: Float = 1.0f,
    val sleep: SleepUi = SleepUi.Off,
    /** While buffering: what is loaded and what is still to come (shown in debug builds only). */
    val bufferStats: BufferStats? = null,
    /**
     * The player stopped on an error (UI2-4). It still has [playWhenReady] set but won't play until told to again,
     * so screens show Play, not Pause.
     */
    val failed: Boolean = false,
    /** Whether the session can seek within the loaded episode (UI2-8): a stream with no length or index can't. */
    val seekable: Boolean = true,
    /**
     * M2-S7 (PR #37 review): the episode whose downloaded file is what the session plays now, or null while it streams
     * (also from a part-download, or after a file error fell back to the stream). Sound breaks were found in that file,
     * so the session plans them only then, and screens band them only then.
     */
    val playingDownloadOf: Long? = null,
)

sealed interface SleepUi {
    data object Off : SleepUi

    /** [remainingMs] of listening left; it doesn't count down while paused. */
    data class Minutes(val remainingMs: Long) : SleepUi

    data object EndOfEpisode : SleepUi
}

/**
 * What our screens may do with playback: observe the session's [state] and send commands. Screens hold no
 * playback state of their own (CLAUDE.md "Playback"). Main thread only.
 */
interface PlaybackControls {
    val state: StateFlow<PlaybackUiState>

    /** Connects if needed; safe to call repeatedly. */
    fun connect()

    /** Plays [id] from [startAtMs], or from its saved position; it goes to the top of the queue. */
    fun playEpisode(id: Long, startAtMs: Long? = null)

    fun play()

    fun pause()

    fun seekTo(positionMs: Long)

    fun skipBack()

    fun skipForward()

    /**
     * [speed] null clears the show's own speed; [forShow] false sets the global default. [feedId] names the show
     * a show speed is for; null means whichever show is loaded when the session runs the command.
     */
    fun setSpeed(speed: Float?, forShow: Boolean, feedId: Long? = null)

    /** SPEC §10: pauses after [minutes] of listening (5–120), with a 10 s fade. Runs in the service. */
    fun sleepAfterMinutes(minutes: Int)

    fun sleepAtEndOfEpisode()

    fun cancelSleepTimer()

    /** M2-S1: jumps to [startMs] in [episodeId]; the session ignores it unless that episode is loaded. */
    fun jumpToChapter(episodeId: Long, startMs: Long)

    fun nextChapter(episodeId: Long)

    fun previousChapter(episodeId: Long)

    /**
     * M2-S3: the skip whose Undo the session offers now ("Skipped intro · Undo"), or null. Its own flow, apart from
     * [state], so a screen showing it doesn't make the position poll run.
     */
    val skipOffer: StateFlow<SkipOffer?>

    /** Undoes the skip of offer [serial]; the session ignores it once that offer is gone. */
    fun undoSkip(serial: Long)

    /** M2-S5: the ad break "Skip ad" would skip now, or null; like [skipOffer], apart from [state]. */
    val adBreak: StateFlow<AdBreakNotice?>

    /** Skips the break of [episodeId] starting at [startMs]; the session ignores it unless playback is in that break. */
    fun skipAdBreak(episodeId: Long, startMs: Long)

    /** Our seek bar is being dragged ([active]) or was let go: no ad or outro skip meanwhile. */
    fun setScrubbing(active: Boolean)
}

/**
 * Our screens' side of the playback session: connects a [MediaController] marked as our own UI, exposes the
 * session's state as a Flow, and sends commands. Main thread only.
 */
class PlaybackClient(
    context: Context,
    /** The session to connect to: the playback service's (tests pass a session of their own). */
    private val sessionToken: (Context) -> SessionToken = { SessionToken(it, ComponentName(it, PlaybackService::class.java)) },
) : PlaybackControls {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var controller: MediaController? = null
    private var connecting = false
    private val mutable = MutableStateFlow(PlaybackUiState())
    override val state: StateFlow<PlaybackUiState> = mutable.asStateFlow()
    private val offer = MutableStateFlow<SkipOffer?>(null)
    override val skipOffer: StateFlow<SkipOffer?> = offer.asStateFlow()
    private val ad = MutableStateFlow<AdBreakNotice?>(null)
    override val adBreak: StateFlow<AdBreakNotice?> = ad.asStateFlow()

    /** The connection being made, so [release] can end it before it completes. */
    private var connection: ListenableFuture<MediaController>? = null

    /** Counts connection attempts; a completion for an older one (released meanwhile) is dropped. */
    private var attempt = 0

    override fun connect() {
        if (controller != null || connecting) return
        connecting = true
        val mine = ++attempt
        val token = sessionToken(appContext)
        val future = MediaController.Builder(appContext, token)
            .setConnectionHints(Bundle().apply { putBoolean(HINT_OWN_UI, true) })
            .setListener(object : MediaController.Listener {
                override fun onExtrasChanged(controller: MediaController, extras: Bundle) = refresh()

                override fun onDisconnected(controller: MediaController) {
                    // Only the controller in use: an old one's late notice must not drop a newer connection.
                    if (this@PlaybackClient.controller !== controller) return
                    this@PlaybackClient.controller = null
                    // The poll stops here, so a reconnect starts exactly one.
                    main.removeCallbacks(poll)
                    mutable.value = PlaybackUiState()
                    offer.value = null
                    ad.value = null
                }
            })
            .buildAsync()
        connection = future
        future.addListener(
            {
                // Released (or superseded) meanwhile: release() already let go of this connection.
                if (mine != attempt) return@addListener
                connecting = false
                connection = null
                val connected = runCatching { future.get() }.getOrNull()
                val waiting = pending
                pending = null
                if (connected == null) return@addListener
                connected.addListener(object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) = refresh()
                })
                controller = connected
                // Starts the poll if it is wanted.
                refresh()
                waiting?.invoke()
            },
            appContext.mainExecutor,
        )
    }

    fun release() {
        attempt++
        connecting = false
        connection?.let(MediaController::releaseFuture)
        connection = null
        main.removeCallbacks(poll)
        controller?.release()
        controller = null
        pending = null
        mutable.value = PlaybackUiState()
        offer.value = null
        ad.value = null
    }

    /** The last command sent before the session connected (a tap right after the app opened). */
    private var pending: (() -> Unit)? = null

    private fun whenConnected(action: () -> Unit) {
        if (controller != null) action() else pending = action
    }

    override fun playEpisode(id: Long, startAtMs: Long?) {
        connect()
        whenConnected {
            custom(SessionCallback.Commands.PLAY_EPISODE) {
                putLong(SessionCallback.Commands.ARG_EPISODE_ID, id)
                startAtMs?.let { putLong(SessionCallback.Commands.ARG_START_MS, it) }
            }
        }
    }

    override fun play() {
        controller?.play()
    }

    override fun pause() {
        controller?.pause()
    }

    override fun seekTo(positionMs: Long) {
        controller?.seekTo(positionMs)
    }

    override fun skipBack() {
        controller?.seekBack()
    }

    override fun skipForward() {
        controller?.seekForward()
    }

    override fun setSpeed(speed: Float?, forShow: Boolean, feedId: Long?) = custom(SessionCallback.Commands.SET_SPEED) {
        speed?.let { putFloat(SessionCallback.Commands.ARG_SPEED, it) }
        putBoolean(SessionCallback.Commands.ARG_FOR_SHOW, forShow)
        feedId?.let { putLong(SessionCallback.Commands.ARG_FEED_ID, it) }
    }

    override fun sleepAfterMinutes(minutes: Int) = custom(SessionCallback.Commands.SLEEP_MINUTES) { putInt(SessionCallback.Commands.ARG_MINUTES, minutes) }

    override fun sleepAtEndOfEpisode() = custom(SessionCallback.Commands.SLEEP_END_OF_EPISODE) {}

    override fun cancelSleepTimer() = custom(SessionCallback.Commands.SLEEP_CANCEL) {}

    override fun jumpToChapter(episodeId: Long, startMs: Long) = custom(SessionCallback.Commands.JUMP_TO_CHAPTER) {
        putLong(SessionCallback.Commands.ARG_EPISODE_ID, episodeId)
        putLong(SessionCallback.Commands.ARG_START_MS, startMs)
    }

    override fun nextChapter(episodeId: Long) = custom(SessionCallback.Commands.NEXT_CHAPTER) {
        putLong(SessionCallback.Commands.ARG_EPISODE_ID, episodeId)
    }

    override fun previousChapter(episodeId: Long) = custom(SessionCallback.Commands.PREVIOUS_CHAPTER) {
        putLong(SessionCallback.Commands.ARG_EPISODE_ID, episodeId)
    }

    override fun undoSkip(serial: Long) = custom(SessionCallback.Commands.UNDO_SKIP) {
        putLong(SessionCallback.Commands.ARG_SERIAL, serial)
    }

    override fun skipAdBreak(episodeId: Long, startMs: Long) = custom(SessionCallback.Commands.SKIP_AD_BREAK) {
        putLong(SessionCallback.Commands.ARG_EPISODE_ID, episodeId)
        putLong(SessionCallback.Commands.ARG_START_MS, startMs)
    }

    override fun setScrubbing(active: Boolean) = custom(SessionCallback.Commands.SET_SCRUBBING) {
        putBoolean(SessionCallback.Commands.ARG_ACTIVE, active)
    }

    private fun custom(action: String, args: Bundle.() -> Unit) {
        controller?.sendCustomCommand(SessionCommand(action, Bundle.EMPTY), Bundle().apply(args))
    }

    /**
     * The position moves without events while playing or loading (UI2-10): poll it then, and only while a screen
     * watches. Every other change comes as an event, which refreshes the state and decides again.
     */
    private val poll = Runnable { refresh() }

    /** Whether the position is being polled (tests). */
    internal val polling: Boolean get() = main.hasCallbacks(poll)

    /** Whether a screen collects [state]; with none, nothing needs the position. */
    private var watched = false

    /** Main thread, like everything here; lives as long as the client (the app's process). */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    init {
        scope.launch {
            mutable.subscriptionCount.map { it > 0 }.distinctUntilChanged().collect {
                watched = it
                // A screen that starts watching gets the position now, not at the next event.
                if (it) refresh() else updatePolling()
            }
        }
    }

    private fun updatePolling() {
        val c = controller
        val wanted = c != null && watched && (c.isPlaying || c.isLoading)
        if (!wanted) {
            main.removeCallbacks(poll)
        } else if (!main.hasCallbacks(poll)) {
            main.postDelayed(poll, POLL_MS)
        }
    }

    private fun refresh() {
        val c = controller ?: return
        refreshFrom(c)
        updatePolling()
    }

    private fun refreshFrom(c: MediaController) {
        val item = c.currentMediaItem
        val extras = c.sessionExtras
        mutable.value = PlaybackUiState(
            connected = true,
            episodeId = item?.mediaId?.toLongOrNull(),
            title = item?.mediaMetadata?.title?.toString(),
            showTitle = item?.mediaMetadata?.artist?.toString(),
            isPlaying = c.isPlaying,
            playWhenReady = c.playWhenReady,
            buffering = c.playbackState == Player.STATE_BUFFERING,
            positionMs = c.currentPosition.coerceAtLeast(0),
            bufferedPositionMs = c.bufferedPosition.coerceAtLeast(0),
            durationMs = c.duration.takeIf { it > 0 },
            speed = c.playbackParameters.speed,
            sleep = when (extras.getInt(PlaybackService.EXTRA_SLEEP_MODE, PlaybackService.SLEEP_OFF)) {
                PlaybackService.SLEEP_MINUTES -> SleepUi.Minutes(extras.getLong(PlaybackService.EXTRA_SLEEP_REMAINING))
                PlaybackService.SLEEP_END_OF_EPISODE -> SleepUi.EndOfEpisode
                else -> SleepUi.Off
            },
            bufferStats = BufferStats.from(extras),
            failed = stoppedOnError(c),
            seekable = canSeekIn(c),
            playingDownloadOf = PlaybackService.playingDownloadFrom(extras),
        )
        offer.value = PlaybackService.skipOfferFrom(extras)
        ad.value = PlaybackService.adBreakFrom(extras)
    }

    companion object {
        /** Connection hint our own screens send, so the session can tell them from other controllers. */
        const val HINT_OWN_UI = "us.dikarya.podplayer.OWN_UI"
        private const val POLL_MS = 500L
    }
}

/** The player gave up on the current episode with an error and waits for a new command (UI2-4). */
internal fun stoppedOnError(player: Player): Boolean = player.playerError != null

/** Whether a seek within the current episode would be carried out, not dropped (UI2-8). */
internal fun canSeekIn(player: Player): Boolean =
    player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) && player.isCurrentMediaItemSeekable
