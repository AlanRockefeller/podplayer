/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.Clock
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.test.utils.ExoPlayerTestRunner
import androidx.media3.test.utils.FakeAudioRenderer
import androidx.media3.test.utils.FakeClock
import androidx.media3.test.utils.FakeMediaPeriod
import androidx.media3.test.utils.FakeMediaSource
import androidx.media3.test.utils.FakeTimeline
import androidx.media3.test.utils.robolectric.RobolectricUtil
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.yield
import org.robolectric.Shadows.shadowOf
import us.dikarya.podplayer.core.model.AdBreak
import us.dikarya.podplayer.core.model.AdSkipConfig
import us.dikarya.podplayer.core.model.AdSkipRecord
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.EpisodeActionKind
import us.dikarya.podplayer.core.model.PlaybackRecord
import us.dikarya.podplayer.core.model.PlaybackSettings
import us.dikarya.podplayer.core.model.PositionChange
import us.dikarya.podplayer.core.model.ShowSkips

internal fun appContext(): Context = ApplicationProvider.getApplicationContext()

/** The player of the harness most recently built, if it's still alive. */
private var activePlayer: ExoPlayer? = null

/**
 * Lets queued work run: player commands, their callbacks and the coroutines they start on the main thread.
 * With a live player this waits for its pending commands rather than draining the looper: the fake clock
 * advances whenever the looper is idle, so a playing player would never let a full drain finish.
 */
internal fun idle() {
    val player = activePlayer
    if (player != null) idle(player) else shadowOf(Looper.getMainLooper()).idle()
}

/** [idle] for [player]: its thread handles what it was sent, then the main looper what came back. */
internal fun idle(player: ExoPlayer) {
    TestPlayerRunHelper.advance(player).untilPendingCommandsAreFullyHandled()
    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ZERO)
}

/**
 * How long, in real time, a test may wait for something the fake clock makes happen. Media3's helpers allow 10 s,
 * which a loaded machine (other builds at once) can use up before a few seconds of fake playback have run.
 */
internal const val WAIT_MS = 60_000L

/**
 * A fake clock that moves only when the test moves it ([Harness.advanceUntil], [advanceClockUntil]). Media3's
 * auto-advancing clock lets the player's thread move fake time on by itself, in real time, while the test thread
 * reads and checks (and any of its clock's messages moves Robolectric's clock too, which coroutine timeouts read):
 * how far it got depended on how the threads were scheduled, and tests passed here and failed on the CI runner. On
 * this clock nothing moves between two steps, so a test reads exactly the state at a known fake time.
 */
internal fun manualClock(): FakeClock = FakeClock(false)

/** How far one step of [advanceClockUntil] moves fake time: Media3 does its playback work every 10 ms. */
internal const val STEP_MS = 10L

/**
 * For [player] on a [manualClock]: moves [clock] on in [STEP_MS] steps, each followed by [idle] (everything due
 * runs, on the player's thread and the main looper), until [condition] holds. Fails after [maxMs] of fake time.
 */
internal fun advanceClockUntil(player: ExoPlayer, clock: FakeClock, maxMs: Long = 60 * 60_000L, condition: () -> Boolean) {
    idle(player)
    var spent = 0L
    while (!condition()) {
        if (spent >= maxMs) throw AssertionError("not reached after $maxMs ms of fake time")
        clock.advanceTime(STEP_MS)
        idle(player)
        spent += STEP_MS
    }
}

/** Media3's run helper for [player], with [WAIT_MS] to wait. */
internal fun waitFor(player: ExoPlayer) = TestPlayerRunHelper.run(player).withTimeoutMs(WAIT_MS)

/** Runs the main looper until [condition] holds, waiting up to [WAIT_MS] in real time. */
internal fun waitUntil(condition: () -> Boolean) = RobolectricUtil.runMainLooperUntil(WAIT_MS) { condition() }

/** An in-memory [PlaybackStore]. Every write is recorded so tests can check when positions were saved. */
internal class FakePlaybackStore : PlaybackStore {
    val episodes = mutableMapOf<Long, PlayableEpisode>()

    /** Changes whenever [add] or [removeEpisode] changes [episodes], for [episodeExists]. */
    private val library = MutableStateFlow(0)
    val positions = mutableMapOf<Long, Long>()
    val played = mutableSetOf<Long>()
    val queue = MutableStateFlow<List<Long>>(emptyList())
    var current: Long? = null
    val settings = MutableStateFlow(PlaybackSettings())
    val showSpeeds = mutableMapOf<Long, Float>()
    val downloaded = MutableStateFlow<Set<Long>>(emptySet())
    val positionLog = mutableListOf<PositionChange>()
    val actions = mutableListOf<Pair<Long, EpisodeActionKind>>()
    val saves = mutableListOf<Pair<Long, Long>>()
    val logLines = mutableListOf<String>()

    /** M2-S2: each episode's loudness gain, as the real store derives it. */
    val loudness = mutableMapOf<Long, MutableStateFlow<Float?>>()
    val loudnessAsked = mutableListOf<Long>()

    /** Replaces [loudness] when set: e.g. a gain whose first value is slow to come (the real store reads Room). */
    var loudnessFlow: ((Long) -> Flow<Float?>)? = null

    /** M2-S3: each show's intro and outro skips, by feed id, as the show page stores them. */
    private val showSkips = mutableMapOf<Long, MutableStateFlow<ShowSkips>>()

    fun setSkips(feedId: Long, skips: ShowSkips) {
        showSkips.getOrPut(feedId) { MutableStateFlow(ShowSkips()) }.value = skips
    }

    override fun skips(id: Long): Flow<ShowSkips> {
        val feedId = episodes[id]?.feedId ?: return MutableStateFlow(ShowSkips())
        return showSkips.getOrPut(feedId) { MutableStateFlow(ShowSkips()) }
    }

    /** M2-S5: each show's ad-skip mode and categories, by feed id, resolved as the real store does. */
    private val showAdSkips = mutableMapOf<Long, MutableStateFlow<AdSkipConfig>>()

    fun setAdSkip(feedId: Long, config: AdSkipConfig) {
        showAdSkips.getOrPut(feedId) { MutableStateFlow(AdSkipConfig()) }.value = config
    }

    override fun adSkip(id: Long): Flow<AdSkipConfig> {
        val feedId = episodes[id]?.feedId ?: return MutableStateFlow(AdSkipConfig())
        return showAdSkips.getOrPut(feedId) { MutableStateFlow(AdSkipConfig()) }
    }

    /** Every ad skip recorded, with the id the store gave it, and the ids marked undone. */
    val adSkipRecords = mutableListOf<AdSkipRecord>()
    val undoneAdSkips = mutableListOf<Long>()

    /** How many of the next [recordAdSkip] calls fail, as a full or locked database would. */
    var failAdSkipRecords = 0

    override suspend fun recordAdSkip(skip: AdSkipRecord): Long? {
        if (failAdSkipRecords > 0) {
            failAdSkipRecords--
            throw IOException("test: the skip log can't be written")
        }
        val id = adSkipRecords.size + 1L
        adSkipRecords += skip.copy(id = id)
        return id
    }

    override suspend fun markAdSkipUndone(recordId: Long) {
        undoneAdSkips += recordId
    }

    override suspend fun markUnplayed(id: Long) {
        played -= id
    }

    override suspend fun playedNow(id: Long): Boolean = id in played

    /** Artwork [fetchArtwork] produces (a sandbox cache URI in the app), by episode id. */
    val fetchableArtwork = mutableMapOf<Long, Uri>()
    val artworkFetches = mutableListOf<Long>()

    /**
     * Where the real store suspends (Room, DataStore) and this one doesn't: a test can hold any of these open to
     * let other events in while the engine waits. Each runs before the call's effect.
     */
    var beforeEpisode: suspend (Long) -> Unit = {}
    var beforeSetCurrent: suspend (Long?) -> Unit = {}
    var beforeShowSpeed: suspend (Long) -> Unit = {}
    var beforeSave: suspend (Long, Long) -> Unit = { _, _ -> }
    var beforeMarkPlayed: suspend (Long) -> Unit = {}

    /** Adds an episode; [file] makes it a completed download. [artworkUri] is artwork already cached. */
    fun add(
        id: Long,
        durationMs: Long? = 600_000,
        feedId: Long = 1,
        file: File? = null,
        approvedHost: String? = null,
        artworkUri: Uri? = null,
        partial: PartialDownload? = null,
    ) {
        episodes[id] = PlayableEpisode(
            id = id,
            feedId = feedId,
            title = "Episode $id",
            showTitle = "Show $feedId",
            streamUrl = "https://media.example.com/$id.mp3",
            localFile = file,
            approvedHost = approvedHost,
            artworkUri = artworkUri,
            durationMs = durationMs,
            partial = partial,
        )
        if (file != null) downloaded.value = downloaded.value + id
        library.value++
    }

    /** The episode leaves the library (its show was unsubscribed): its queue entry, if any, is the test's to drop. */
    fun removeEpisode(id: Long) {
        episodes.remove(id)
        library.value++
    }

    override fun episodeExists(id: Long): Flow<Boolean> = library.map { id in episodes }.distinctUntilChanged()

    override suspend fun fetchArtwork(id: Long): Uri? {
        artworkFetches += id
        return fetchableArtwork[id]
    }

    override suspend fun episode(id: Long): PlayableEpisode? {
        beforeEpisode(id)
        // A finished download has no part-download any more; one still on its way has no file.
        return episodes[id]?.let { ep -> if (id in downloaded.value) ep.copy(partial = null) else ep.copy(localFile = null) }
    }

    /** The lengths positions were saved with, as the real store keeps them: a later save without one keeps the last. */
    private val savedDurations = mutableMapOf<Long, Long>()

    override suspend fun startPosition(id: Long): Long =
        PlaybackRecord(id, positions[id] ?: 0, savedDurations[id] ?: episodes[id]?.durationMs, id in played, 0).resumeMs

    override suspend fun savePosition(id: Long, positionMs: Long, durationMs: Long?, unlessPlayed: Boolean) {
        beforeSave(id, positionMs)
        if (unlessPlayed && id in played) return
        positions[id] = positionMs
        durationMs?.takeIf { it > 0 }?.let { savedDurations[id] = it }
        saves += id to positionMs
    }

    /** Sets the position to 0, like the real store: a played episode starts over. */
    override suspend fun markPlayed(id: Long) {
        beforeMarkPlayed(id)
        played += id
        positions[id] = 0
    }

    override fun queue(): Flow<List<Long>> = queue

    override suspend fun putAtQueueHead(id: Long) {
        queue.value = listOf(id) + queue.value.filter { it != id }
    }

    override suspend fun addToQueue(id: Long) {
        if (id !in queue.value) queue.value = queue.value + id
    }

    override suspend fun removeFromQueue(id: Long) {
        queue.value = queue.value.filter { it != id }
    }

    override suspend fun currentEpisodeId(): Long? = current

    override suspend fun setCurrentEpisodeId(id: Long?) {
        beforeSetCurrent(id)
        current = id
    }

    override fun settings(): Flow<PlaybackSettings> = settings

    override fun loudnessGainDb(id: Long): Flow<Float?> {
        loudnessAsked += id
        loudnessFlow?.let { return it(id) }
        return loudness.getOrPut(id) { MutableStateFlow(null) }
    }

    override suspend fun showSpeed(feedId: Long): Float? {
        beforeShowSpeed(feedId)
        return showSpeeds[feedId]
    }

    override suspend fun setShowSpeed(feedId: Long, speed: Float?) {
        if (speed == null) showSpeeds.remove(feedId) else showSpeeds[feedId] = speed
    }

    override suspend fun setGlobalSpeed(speed: Float) {
        settings.value = settings.value.copy(speed = PlaybackSettings.clampSpeed(speed))
    }

    override fun downloaded(): Flow<Set<Long>> = downloaded

    override suspend fun logPosition(change: PositionChange) {
        positionLog += change
    }

    override suspend fun appendAction(id: Long, kind: EpisodeActionKind, positionMs: Long?, durationMs: Long?) {
        actions += id to kind
    }

    override fun log(message: String) {
        logLines += message
    }

    /** Each episode's chapters (M2-S1), as the store would emit them. */
    private val chapterFlows = mutableMapOf<Long, MutableStateFlow<List<Chapter>>>()

    /** Episode ids [loadChapters] was called for, in order. */
    val chapterLoads = mutableListOf<Long>()

    fun setChapters(id: Long, chapters: List<Chapter>) {
        chapterFlows.getOrPut(id) { MutableStateFlow(emptyList()) }.value = chapters
    }

    override fun chapters(id: Long): Flow<List<Chapter>> = chapterFlows.getOrPut(id) { MutableStateFlow(emptyList()) }

    /** M2-S7: each episode's sound breaks, as the real store derives them from its matches and its show's rules. */
    private val soundBreakFlows = mutableMapOf<Long, MutableStateFlow<List<AdBreak>>>()

    fun setSoundBreaks(id: Long, breaks: List<AdBreak>) {
        soundBreakFlows.getOrPut(id) { MutableStateFlow(emptyList()) }.value = breaks
    }

    /** Like Room: a new collector's first value comes a moment later, from the main looper, not at once. */
    var soundBreaksLater = false

    override fun soundBreaks(id: Long): Flow<List<AdBreak>> {
        val breaks = soundBreakFlows.getOrPut(id) { MutableStateFlow(emptyList()) }
        return if (soundBreaksLater) {
            flow {
                yield()
                emitAll(breaks)
            }
        } else {
            breaks
        }
    }

    /** What a chapter load does after it is recorded: a test can make it hang or fail. */
    var chapterLoad: suspend (Long) -> Unit = {}

    override suspend fun loadChapters(id: Long) {
        chapterLoads += id
        chapterLoad(id)
    }
}

/**
 * Builds fake media for our items: a seekable window of the episode's length, carrying the item so the
 * player's current item keeps its id. Records which items were opened from a file and which streamed.
 */
internal class TestSources(private val store: FakePlaybackStore) : MediaSource.Factory {
    /** (episode id, opened from a file) for every source created. */
    val created = mutableListOf<Pair<Long, Boolean>>()

    /** Episode ids whose downloaded file fails to open. */
    val brokenFiles = mutableSetOf<Long>()

    /** Episode ids that stay buffering forever. */
    val stalled = mutableSetOf<Long>()

    /** Episode ids whose stream fails. */
    val brokenStreams = mutableSetOf<Long>()

    /** Episode ids of every source created that plays a part-download, then the stream. */
    val spliced = mutableListOf<Long>()

    /** Episode ids whose part-download can't be joined to the stream (the file changed on the server). */
    val brokenSplices = mutableSetOf<Long>()

    /**
     * What the player takes an episode's length to be, when it differs from the library's (a stream whose length
     * Media3 estimated from the first frame's bitrate).
     */
    val playerDurations = mutableMapOf<Long, Long>()

    /**
     * Episode ids whose stream has no known length (M2-S3): the player never learns it, whatever the library says.
     * The fake media holds ten minutes of samples (a shorter run stalls near its end: with no length, the player
     * can't tell the last sample from a slow network).
     */
    val unknownLength = mutableSetOf<Long>()

    /** Episode ids whose stream the player can't seek in (UI2-8, M2-S5). */
    val unseekable = mutableSetOf<Long>()

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val source = ItemSource.of(mediaItem) ?: error("an item without our tag reached the player")
        val id = source.episodeId
        val fromFile = source.file != null
        created += id to fromFile
        if (source.partial != null) spliced += id
        val durationMs = playerDurations[id] ?: store.episodes[id]?.durationMs ?: 600_000
        if (id in unknownLength) {
            val unknown = FakeTimeline(
                FakeTimeline.TimelineWindowDefinition.Builder()
                    .setUid(mediaItem.mediaId + "/" + fromFile)
                    .setDurationUs(androidx.media3.common.C.TIME_UNSET)
                    .setMediaItem(mediaItem)
                    .build(),
            )
            val samples = FakeMediaPeriod.TrackDataFactory.samplesWithRateDurationAndKeyframeInterval(0, 10f, 600_000_000, 1)
            return FakeMediaSource(unknown, DrmSessionManager.DRM_UNSUPPORTED, samples, ExoPlayerTestRunner.AUDIO_FORMAT)
        }
        val timeline = FakeTimeline(
            FakeTimeline.TimelineWindowDefinition.Builder()
                .setUid(mediaItem.mediaId + "/" + fromFile)
                .setDurationUs(durationMs * 1000)
                .setSeekable(id !in unseekable)
                .setMediaItem(mediaItem)
                .build(),
        )
        val brokenSplice = source.partial != null && id in brokenSplices
        val fails = (fromFile && id in brokenFiles) || (!fromFile && id in brokenStreams) || brokenSplice
        return if (fails) {
            object : FakeMediaSource(timeline, ExoPlayerTestRunner.AUDIO_FORMAT) {
                override fun maybeThrowSourceInfoRefreshError() =
                    throw if (brokenSplice) PartialDownloadMismatchException("test") else IOException("broken source for $id")
            }.also { it.setAllowPreparation(false) }
        } else {
            FakeMediaSource(timeline, ExoPlayerTestRunner.AUDIO_FORMAT).also {
                if (id in stalled) it.setAllowPreparation(false)
                // Like the real progressive sources (GatedMediaSourceFactoryTest): new metadata for the same
                // audio updates the item in place.
                it.setCanUpdateMediaItems(true)
            }
        }
    }

    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider): MediaSource.Factory = this

    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy): MediaSource.Factory = this

    override fun getSupportedTypes(): IntArray = intArrayOf(androidx.media3.common.C.CONTENT_TYPE_OTHER)
}

/** Output failures a test makes the renderer report (an audio route that changed, a decoder that won't start). */
internal class RendererFaults {
    /** How many of the next renders fail. Read on the player's playback thread. */
    val pending = AtomicInteger(0)

    @Volatile
    var errorCode: Int = PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED
}

/** Renderers that consume samples without a codec, so playback runs under Robolectric. */
internal fun fakeRenderers(clock: Clock, faults: RendererFaults = RendererFaults()) = RenderersFactory { handler, _, audioListener, _, _ ->
    arrayOf(
        object : FakeAudioRenderer(clock.createHandler(handler.looper, null), audioListener) {
            override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
                if (faults.pending.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) {
                    throw createRendererException(IllegalStateException("test output failure"), null, false, faults.errorCode)
                }
                super.render(positionUs, elapsedRealtimeUs)
            }
        },
    )
}

/** A player built by the production [PlayerFactory], with fake media, renderers and clock. */
internal fun testPlayer(sources: MediaSource.Factory, clock: FakeClock = FakeClock(true), faults: RendererFaults = RendererFaults()): ExoPlayer =
    PlayerFactory.create(appContext(), sources, clock, fakeRenderers(clock, faults))

/** One engine over a fresh player, the way the service builds it. [release] simulates the service ending. */
internal class Harness(
    val store: FakePlaybackStore = FakePlaybackStore(),
    val clock: FakeClock = FakeClock(true),
    /** Shared between harnesses that stand for one service after another in the same process. */
    handoff: SaveHandoff = SaveHandoff(),
    /** The process scope; null: the harness's own [scope], which [release] cancels. */
    persistScope: CoroutineScope? = null,
) {
    val sources = TestSources(store)
    val faults = RendererFaults()
    val player: ExoPlayer = testPlayer(sources, clock, faults)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val gains = LoudnessGains()

    /**
     * The audio buffers handed to the output, as the engine's silence watch sees them. The fake media holds a
     * single sample, so the real count would stop at once: null (unknown) unless a test sets it.
     */
    var renderedAudioBuffers: () -> Int? = { null }
    val engine = PlaybackEngine(
        player, store, scope, clock,
        persistScope = persistScope ?: scope,
        renderedAudioBuffers = { renderedAudioBuffers() },
        handoff = handoff,
        loudness = gains,
    )

    init {
        activePlayer = player
    }

    fun start(): Harness {
        engine.start()
        idle()
        return this
    }

    /** With a [manualClock]: plays on (fake time moves in steps) until [condition] holds; see [advanceClockUntil]. */
    fun advanceUntil(condition: () -> Boolean) = advanceClockUntil(player, clock, condition = condition)

    /**
     * Plays until at least [positionMs], then pauses. Not exact: the fake clock advances by itself while a test
     * waits, so playback can run seconds past the target (and minutes pass in one step while paused). Tests read
     * the position after this rather than assume it.
     */
    fun pauseAfter(positionMs: Long) {
        player.play()
        TestPlayerRunHelper.run(player).untilPositionAtLeast(positionMs)
        player.pause()
        idle()
    }

    /** The process died: nothing is saved, the player just stops existing. */
    fun kill() {
        scope.cancel()
        player.release()
        if (activePlayer === player) activePlayer = null
    }

    fun release() {
        if (activePlayer !== player && activePlayer != null) activePlayer = player
        engine.release()
        idle()
        scope.cancel()
        player.release()
        if (activePlayer === player) activePlayer = null
    }
}
