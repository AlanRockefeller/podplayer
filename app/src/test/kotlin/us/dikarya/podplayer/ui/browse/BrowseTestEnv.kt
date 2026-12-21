/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.browse

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.robolectric.Shadows.shadowOf
import us.dikarya.podplayer.core.data.DataFiles
import us.dikarya.podplayer.core.data.DataLayer
import us.dikarya.podplayer.core.data.logs.AppLog
import us.dikarya.podplayer.core.data.repo.Repositories
import us.dikarya.podplayer.core.data.repo.SubscribeResult
import us.dikarya.podplayer.core.feed.FeedFormat
import us.dikarya.podplayer.core.feed.ParsedEnclosure
import us.dikarya.podplayer.core.feed.ParsedEpisode
import us.dikarya.podplayer.core.feed.ParsedFeed
import us.dikarya.podplayer.core.jobs.refresh.androidFeedParser
import us.dikarya.podplayer.core.net.FetchResult
import us.dikarya.podplayer.core.net.NetError
import us.dikarya.podplayer.playback.AdBreakNotice
import us.dikarya.podplayer.playback.PlaybackControls
import us.dikarya.podplayer.playback.PlaybackUiState
import us.dikarya.podplayer.playback.SkipOffer
import us.dikarya.podplayer.playback.SleepUi
import us.dikarya.podplayer.ui.discover.AppleSearch
import us.dikarya.podplayer.ui.discover.FeedPreviewer
import us.dikarya.podplayer.ui.discover.GateFetch
import us.dikarya.podplayer.ui.discover.importlist.Pacer

/**
 * The session as our screens see it, standing in for `PlaybackClient`. Commands are recorded, and [playEpisode]
 * changes [state] the way the real session reports it, so tests can watch the screens follow the session.
 */
class FakePlayback : PlaybackControls {
    override val state = MutableStateFlow(PlaybackUiState(connected = true))
    val commands = mutableListOf<String>()

    /** M2-S3: the session's Undo offer; a test sets it as the session would. */
    override val skipOffer = MutableStateFlow<SkipOffer?>(null)

    override fun undoSkip(serial: Long) {
        commands += "undo skip $serial"
        if (skipOffer.value?.serial == serial) skipOffer.value = null
    }

    /** M2-S5: the break "Skip ad" would skip; a test sets it as the session would. */
    override val adBreak = MutableStateFlow<AdBreakNotice?>(null)

    override fun skipAdBreak(episodeId: Long, startMs: Long) {
        commands += "skip ad $episodeId at $startMs"
        if (adBreak.value?.let { it.episodeId == episodeId && it.startMs == startMs } == true) adBreak.value = null
    }

    override fun setScrubbing(active: Boolean) {
        commands += "scrubbing $active"
    }

    override fun connect() = Unit

    override fun playEpisode(id: Long, startAtMs: Long?) {
        commands += if (startAtMs == null) "play $id" else "play $id at $startAtMs"
        state.value = state.value.copy(episodeId = id, playWhenReady = true, isPlaying = true, positionMs = startAtMs ?: 0, title = "Episode $id")
    }

    override fun play() {
        commands += "resume"
        state.value = state.value.copy(playWhenReady = true, isPlaying = true)
    }

    override fun pause() {
        commands += "pause"
        state.value = state.value.copy(playWhenReady = false, isPlaying = false)
    }

    override fun seekTo(positionMs: Long) {
        commands += "seek $positionMs"
    }

    override fun skipBack() {
        commands += "back"
    }

    override fun skipForward() {
        commands += "forward"
    }

    override fun setSpeed(speed: Float?, forShow: Boolean, feedId: Long?) {
        commands += "speed $speed forShow=$forShow" + (feedId?.let { " feed=$it" } ?: "")
    }

    override fun sleepAfterMinutes(minutes: Int) {
        commands += "sleep $minutes"
        state.value = state.value.copy(sleep = SleepUi.Minutes(minutes * 60_000L))
    }

    override fun sleepAtEndOfEpisode() {
        commands += "sleep end"
        state.value = state.value.copy(sleep = SleepUi.EndOfEpisode)
    }

    override fun cancelSleepTimer() {
        commands += "sleep off"
        state.value = state.value.copy(sleep = SleepUi.Off)
    }

    override fun jumpToChapter(episodeId: Long, startMs: Long) {
        commands += "chapter $episodeId at $startMs"
    }

    override fun nextChapter(episodeId: Long) {
        commands += "next chapter $episodeId"
    }

    override fun previousChapter(episodeId: Long) {
        commands += "previous chapter $episodeId"
    }
}

class FakeDownloads(private val repos: suspend () -> Repositories?) : DownloadActions {
    val calls = mutableListOf<String>()

    /** Thrown by every download, cancel and delete while set (WorkManager or the database failing). */
    @Volatile
    var failure: Exception? = null

    override suspend fun download(episodeId: Long) {
        calls += "download $episodeId"
        failure?.let { throw it }
    }

    override suspend fun cancel(episodeId: Long) {
        calls += "cancel $episodeId"
        failure?.let { throw it }
    }

    override suspend fun delete(episodeId: Long) {
        calls += "delete $episodeId"
        failure?.let { throw it }
    }

    /** Thrown by the next unsubscribe, before the feed is removed (a delete that failed part way). */
    @Volatile
    var unsubscribeFailure: Exception? = null

    override suspend fun unsubscribe(feedId: Long) {
        calls += "unsubscribe $feedId"
        unsubscribeFailure?.let {
            unsubscribeFailure = null
            throw it
        }
        repos()?.feeds?.unsubscribe(feedId)
    }
}

/** [Dispatchers.Default], counting what is sent to it: tests see that parsing left the main thread. */
class CountingDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
    val dispatches = java.util.concurrent.atomic.AtomicInteger()

    /** Blocks run so far. */
    val finished = java.util.concurrent.atomic.AtomicInteger()

    /** When set, blocks dispatched now wait for it before running: a parse held part-way. */
    @Volatile
    var gate: java.util.concurrent.CountDownLatch? = null

    override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
        dispatches.incrementAndGet()
        val held = gate
        Dispatchers.Default.dispatch(context) {
            held?.await()
            block.run()
            finished.incrementAndGet()
        }
    }
}

/** A real library in a temporary folder, with fakes for the session, downloads and the network. */
class BrowseTestEnv(root: File) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()
    val log = AppLog({ File(root, "logs") }, echo = false)
    val data = DataLayer(context, scope, "test", log, filesProvider = { DataFiles.under(File(root, "app")) }).also { it.start() }
    val repos: Repositories = runBlocking { data.awaitRepositories()!! }
    val playback = FakePlayback()
    val downloads = FakeDownloads { repos }
    val refreshes = mutableListOf<Long?>()

    /** Episodes whose chapters were asked for (M2-S1). */
    val chapterLoads: MutableList<Long> = java.util.Collections.synchronizedList(mutableListOf())
    val online = MutableStateFlow(true)

    /** What the gate answers; every request is recorded. */
    var answer: (okhttp3.HttpUrl) -> FetchResult = { FetchResult.Failure(NetError.Network("no test server")) }
    val requests = mutableListOf<okhttp3.HttpUrl>()

    /** The address policy each request was made with, in the same order as [requests]. */
    val policies = mutableListOf<us.dikarya.podplayer.core.net.AddressPolicy>()

    /** Each request with the list importer's (fake) time when it was made. */
    val requestTimes = mutableListOf<Pair<okhttp3.HttpUrl, Long>>()

    /** Runs before each answer; a test can suspend here to hold a request open. */
    var beforeAnswer: suspend (okhttp3.HttpUrl) -> Unit = {}
    private val gate = GateFetch { url, _, policy ->
        requests += url
        policies += policy
        requestTimes += url to pacerNow
        beforeAnswer(url)
        answer(url)
    }

    /** False: the screens see the library closed (damaged), as before Start fresh; true again opens it. */
    val libraryOpen = MutableStateFlow(true)

    /** Runs before each one-off repositories lookup by a screen; a test can throw here to fail a write. */
    var beforeRepositories: suspend () -> Unit = {}

    /** Runs inside each subscribe before anything is written; a test can suspend here to hold it open. */
    var beforeSubscribe: suspend () -> Unit = {}

    /** Where the screens parse large input; [CountingDispatcher.dispatches] says whether they did. */
    val parsing = CountingDispatcher()

    /** M2-S6: what "Mark ad sound" decodes; each request is recorded as (episode, position). */
    var capture: suspend (episodeId: Long, positionMs: Long) -> us.dikarya.podplayer.core.model.SoundCaptureResult =
        { _, _ -> us.dikarya.podplayer.core.model.SoundCaptureResult.NotDownloaded }
    val captures: MutableList<Pair<Long, Long>> = java.util.Collections.synchronizedList(mutableListOf())

    /** M2-S6: how many times a saved sound asked for a search of the downloads. */
    val soundSaves = java.util.concurrent.atomic.AtomicInteger()

    val deps = BrowseDeps(
        repositories = { beforeRepositories(); data.awaitRepositories() },
        library = combine(data.repositories, libraryOpen) { repos, open -> repos.takeIf { open } },
        settings = data.settings,
        playback = playback,
        downloads = downloads,
        refresh = { refreshes += it },
        online = online,
        search = AppleSearch(gate, parsing),
        previewer = FeedPreviewer(gate, androidFeedParser()),
        subscriptions = Subscriptions({ data.awaitRepositories() }, { beforeSubscribe(); data.settings.autoDownloadNewShows.first() }) { refreshes += it },
        log = log,
        importPacer = { Pacer(clock = { pacerNow }) { ms -> pacedWaits += ms; pacerNow += ms } },
        parseDispatcher = parsing,
        loadChapters = { chapterLoads += it },
        captureSound = { id, position -> captures += id to position; capture(id, position) },
        soundSaved = { soundSaves.incrementAndGet() },
    )

    /** The list importer's pacing, on a clock of its own so tests don't wait: every wait is recorded. */
    val pacedWaits: MutableList<Long> = java.util.Collections.synchronizedList(mutableListOf<Long>())

    @Volatile
    private var pacerNow = 0L

    /** Subscribes to a show with [episodes] episodes (newest first: "<title> 1" is the newest). */
    fun show(title: String, episodes: Int = 3, url: String = "https://${title.lowercase().replace(' ', '-')}.example.com/feed.xml", publishedBase: Long = 1_790_000_000_000L): Long = runBlocking {
        val id = (repos.feeds.subscribe(url, ownerTyped = false) as SubscribeResult.Subscribed).feedId
        val items = (1..episodes).map { n ->
            ParsedEpisode(
                guid = "$title-$n",
                title = "$title $n",
                publishedAt = publishedBase - n * DAY,
                enclosure = ParsedEnclosure("https://cdn.example.com/${id}_$n.mp3", "audio/mpeg", 1000),
                durationMs = 1_800_000,
                notes = "<p>Notes for $title $n. Chapter two at 12:34.</p>",
            )
        }
        repos.feeds.applyRefresh(id, ParsedFeed(FeedFormat.Rss, title = title, author = "Host of $title", description = "<p>About $title</p>", episodes = items))
        id
    }

    fun episodeIds(feedId: Long): List<Long> = runBlocking { repos.episodes.forFeed(feedId).first().map { it.id } }

    /**
     * Closes on another thread while the main looper keeps running: a view model's write that is still finishing
     * resumes on the main thread, and blocking that thread here would wait for it forever.
     */
    fun close() {
        val done = CountDownLatch(1)
        thread(name = "close-test-env") {
            try {
                try {
                    runBlocking { data.close() }
                } finally {
                    scope.cancel()
                    // Last, once nothing writes to it: data.close() only flushes it, and each open log keeps a thread.
                    log.close()
                }
            } finally {
                done.countDown()
            }
        }
        while (!done.await(10, TimeUnit.MILLISECONDS)) shadowOf(Looper.getMainLooper()).idle()
    }

    companion object {
        const val DAY = 24L * 3600 * 1000
    }
}

/**
 * Waits until [state] satisfies [predicate], running the main looper (where view models collect) meanwhile.
 * Room answers on its own threads, so this polls with a deadline instead of assuming one idle is enough.
 */
fun <T> awaitState(state: StateFlow<T>, timeoutMs: Long = 5_000, predicate: (T) -> Boolean): T {
    // A screen collects the state while it is shown; view models only compute it while someone does.
    val screen = CoroutineScope(Dispatchers.Main.immediate).launch { state.collect {} }
    try {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            val value = state.value
            if (predicate(value)) return value
            if (System.currentTimeMillis() > deadline) throw AssertionError("state never matched; last: $value")
            Thread.sleep(10)
        }
    } finally {
        screen.cancel()
    }
}

/**
 * Runs [block] with the test thread's uncaught-exception handler recording instead of passing on, and returns what
 * it caught: what would have ended the app (a coroutine that threw in a view model's scope, which has no handler).
 * The main looper runs a little longer afterwards, so writes that are still finishing get to throw.
 */
fun crashesDuring(block: () -> Unit): List<Throwable> {
    val thread = Thread.currentThread()
    val previous = thread.uncaughtExceptionHandler.takeIf { it !== thread.threadGroup }
    val crashes = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
    thread.setUncaughtExceptionHandler { _, e -> crashes += e }
    try {
        block()
        repeat(SETTLE_ROUNDS) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    } finally {
        thread.setUncaughtExceptionHandler(previous)
    }
    return crashes.toList()
}

private const val SETTLE_ROUNDS = 50

/** Runs the main looper until [condition] holds, for side effects that aren't in a state. */
fun eventually(timeoutMs: Long = 5_000, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
        shadowOf(Looper.getMainLooper()).idle()
        if (condition()) return
        if (System.currentTimeMillis() > deadline) throw AssertionError("condition never held")
        Thread.sleep(10)
    }
}
