/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

@file:OptIn(UnstableApi::class)

package us.dikarya.podplayer.playback

import android.app.PendingIntent
import android.os.Bundle
import android.widget.Toast
import androidx.media3.common.util.Clock
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import okhttp3.Call
import us.dikarya.podplayer.core.imagesandbox.ArtworkBitmaps
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.BreakOffer

/** What the app hands the playback service. The Application implements [PlaybackHost]. */
class PlaybackDependencies(
    val store: PlaybackStore,
    /** The gate's call factory for a feed's owner-approved host (null: no exception). */
    val callFactoryFor: (approvedHost: String?) -> Call.Factory,
    /** Sandbox-produced artwork; the session's bitmap loader reads only these (SPEC §6). */
    val artwork: ArtworkBitmaps,
    val playGate: PlayGate,
    /** Lives as long as the process, so the last position write survives the service. */
    val processScope: CoroutineScope,
    /** Opens the app when the notification is tapped. */
    val sessionActivity: PendingIntent?,
) {
    /** Lives as long as the process too: a new service's engine waits for the last one's final position write. */
    val saveHandoff = SaveHandoff()
}

interface PlaybackHost {
    fun playbackDependencies(): PlaybackDependencies
}

/**
 * The playback service (SPEC §10): one ExoPlayer behind a media library session. The session is the single
 * source of truth for playback state; our screens, the notification, the lock screen, Bluetooth and (from S10)
 * Android Auto only observe it and send commands.
 */
class PlaybackService : MediaLibraryService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var engine: PlaybackEngine? = null
    private var session: MediaLibrarySession? = null

    override fun onCreate() {
        super.onCreate()
        val deps = (application as PlaybackHost).playbackDependencies()
        val meter = LoadMeter()
        val gains = LoudnessGains()
        val player = PlayerFactory.create(this, GatedMediaSourceFactory(meter, deps.callFactoryFor), loudness = LoudnessProcessor(gains))
        val engine = PlaybackEngine(player, deps.store, scope, Clock.DEFAULT, deps.processScope, handoff = deps.saveHandoff, loudness = gains)
        engine.playGate = deps.playGate
        engine.onStreamReconnecting = {
            Toast.makeText(this, R.string.playback_stream_reconnecting, Toast.LENGTH_SHORT).show()
        }
        engine.onPlaybackRefused = {
            Toast.makeText(this, R.string.playback_stream_refused, Toast.LENGTH_LONG).show()
        }
        val session = MediaLibrarySession.Builder(this, engine.sessionPlayer, SessionCallback(engine, scope))
            .setBitmapLoader(ArtworkBitmapLoader(deps.artwork, deps.processScope))
            .setMediaButtonPreferences(SessionCallback.buttons(this, engine.settings))
            .apply { deps.sessionActivity?.let(::setSessionActivity) }
            .build()
        engine.currentController = { session.controllerForCurrentRequest }
        engine.start()
        scope.launch { deps.store.settings().collect { session.setMediaButtonPreferences(SessionCallback.buttons(this@PlaybackService, it)) } }
        val bufferStats = BufferStatsReporter(player, meter).also { it.start(scope) }
        // One bundle holds every extra: setSessionExtras replaces the whole set.
        scope.launch {
            combine(engine.sleepTimer, bufferStats.stats, engine.skipNotice, engine.adBreak, engine.playingDownloadOf) { sleep, stats, skip, ad, download ->
                sleepExtras(sleep).apply {
                    stats?.let { putAll(it.toBundle()) }
                    putAll(skipExtras(skip))
                    putAll(adBreakExtras(ad))
                    putAll(playingDownloadExtras(download))
                }
            }.collect { session.setSessionExtras(it) }
        }
        this.engine = engine
        this.session = session
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onDestroy() {
        engine?.release()
        session?.run {
            player.release()
            release()
        }
        session = null
        engine = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SLEEP_MODE = "sleep_mode"
        const val EXTRA_SLEEP_REMAINING = "sleep_remaining_ms"
        const val SLEEP_OFF = 0
        const val SLEEP_MINUTES = 1
        const val SLEEP_END_OF_EPISODE = 2

        /**
         * M2-S3: the skip whose Undo is offered (0: none, 1: intro, 2: outro, 3: an ad break, M2-S5), its episode and its
         * serial; for an ad break, how much it skipped.
         */
        const val EXTRA_SKIP_KIND = "skip_kind"
        const val EXTRA_SKIP_EPISODE = "skip_episode"
        const val EXTRA_SKIP_SERIAL = "skip_serial"
        const val EXTRA_SKIP_SKIPPED_MS = "skip_skipped_ms"
        private const val SKIP_NONE = 0
        private const val SKIP_INTRO = 1
        private const val SKIP_OUTRO = 2
        private const val SKIP_AD = 3

        /** M2-S5: the break "Skip ad" would skip: its episode, start, end and category (by name); no episode: none. */
        const val EXTRA_AD_EPISODE = "ad_episode"
        const val EXTRA_AD_START = "ad_start_ms"
        const val EXTRA_AD_END = "ad_end_ms"
        const val EXTRA_AD_CATEGORY = "ad_category"

        /** M2-S7: how the break is offered ([BreakOffer] by name); missing or unknown: Skip ad. */
        const val EXTRA_AD_OFFER = "ad_offer"

        fun adBreakExtras(notice: AdBreakNotice?): Bundle = Bundle().apply {
            putLong(EXTRA_AD_EPISODE, notice?.episodeId ?: -1)
            if (notice == null) return@apply
            putLong(EXTRA_AD_START, notice.startMs)
            putLong(EXTRA_AD_END, notice.endMs)
            putString(EXTRA_AD_CATEGORY, notice.category.name)
            putString(EXTRA_AD_OFFER, notice.offer.name)
        }

        /** The break in [extras], or null when there is none or it doesn't make sense. */
        fun adBreakFrom(extras: Bundle): AdBreakNotice? {
            val episode = extras.getLong(EXTRA_AD_EPISODE, -1)
            if (episode < 0) return null
            val start = extras.getLong(EXTRA_AD_START, -1)
            val end = extras.getLong(EXTRA_AD_END, -1)
            val category = BreakCategory.entries.firstOrNull { it.name == extras.getString(EXTRA_AD_CATEGORY) } ?: return null
            if (start < 0 || end <= start) return null
            val offer = BreakOffer.entries.firstOrNull { it.name == extras.getString(EXTRA_AD_OFFER) } ?: BreakOffer.Skip
            return AdBreakNotice(episode, start, end, category, offer)
        }

        /** PR #37 review: the episode whose download plays ([PlaybackEngine.playingDownloadOf]); -1 while streaming. */
        const val EXTRA_PLAYING_DOWNLOAD = "playing_download"

        fun playingDownloadExtras(episodeId: Long?): Bundle = Bundle().apply { putLong(EXTRA_PLAYING_DOWNLOAD, episodeId ?: -1) }

        /** The episode in [extras] whose download plays, or null when it streams (or the extras hold none). */
        fun playingDownloadFrom(extras: Bundle): Long? = extras.getLong(EXTRA_PLAYING_DOWNLOAD, -1).takeIf { it >= 0 }

        /** The skip offer, for our screens, as session extras. */
        fun skipExtras(offer: SkipOffer?): Bundle = Bundle().apply {
            if (offer == null) {
                putInt(EXTRA_SKIP_KIND, SKIP_NONE)
                return@apply
            }
            putInt(
                EXTRA_SKIP_KIND,
                when (offer.kind) {
                    SkipKind.Intro -> SKIP_INTRO
                    SkipKind.Outro -> SKIP_OUTRO
                    SkipKind.Ad -> SKIP_AD
                },
            )
            putLong(EXTRA_SKIP_EPISODE, offer.episodeId)
            putLong(EXTRA_SKIP_SERIAL, offer.serial)
            putLong(EXTRA_SKIP_SKIPPED_MS, offer.skippedMs)
        }

        /** The skip offer in [extras], or null when there is none (or the extras hold something else). */
        fun skipOfferFrom(extras: Bundle): SkipOffer? {
            val kind = when (extras.getInt(EXTRA_SKIP_KIND, SKIP_NONE)) {
                SKIP_INTRO -> SkipKind.Intro
                SKIP_OUTRO -> SkipKind.Outro
                SKIP_AD -> SkipKind.Ad
                else -> return null
            }
            return SkipOffer(
                kind,
                extras.getLong(EXTRA_SKIP_EPISODE, -1),
                extras.getLong(EXTRA_SKIP_SERIAL, -1),
                extras.getLong(EXTRA_SKIP_SKIPPED_MS, 0).coerceAtLeast(0),
            )
        }

        /** The sleep timer, for our screens, as session extras. */
        fun sleepExtras(state: SleepTimerState): Bundle = Bundle().apply {
            when (state) {
                SleepTimerState.Off -> putInt(EXTRA_SLEEP_MODE, SLEEP_OFF)
                SleepTimerState.EndOfEpisode -> putInt(EXTRA_SLEEP_MODE, SLEEP_END_OF_EPISODE)
                is SleepTimerState.Minutes -> {
                    putInt(EXTRA_SLEEP_MODE, SLEEP_MINUTES)
                    putLong(EXTRA_SLEEP_REMAINING, state.remainingMs)
                }
            }
        }
    }
}
