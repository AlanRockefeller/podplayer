/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.home

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import us.dikarya.podplayer.core.data.repo.KeepAsideResult
import us.dikarya.podplayer.core.feed.FeedFormat
import us.dikarya.podplayer.core.feed.ParsedEnclosure
import us.dikarya.podplayer.core.feed.ParsedEpisode
import us.dikarya.podplayer.core.feed.ParsedFeed
import us.dikarya.podplayer.ui.browse.BrowseTestEnv
import us.dikarya.podplayer.ui.discover.PreviewOutcome
import us.dikarya.podplayer.ui.discover.rss
import us.dikarya.podplayer.ui.discover.success
import us.dikarya.podplayer.ui.browse.awaitState
import us.dikarya.podplayer.ui.browse.eventually

/** SPEC §12 Home: Continue card, New episodes (play, queue, download), Your shows. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class HomeViewModelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val env by lazy { BrowseTestEnv(tmp.root) }

    /** Where [collected] collects; cancelled after each test. */
    private val collectors = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)

    @After
    fun tearDown() {
        collectors.cancel()
        env.close()
    }

    @Test
    fun anEmptyLibraryAsksTheOwnerToFindAShow() {
        val vm = HomeViewModel(env.deps)
        val state = awaitState(vm.state) { !it.loading }
        assertTrue(state.noShows)
        assertNull(state.continueItem)
        assertTrue(state.newEpisodes.isEmpty())
    }

    @Test
    fun aShowKeptAsideFromAPreviewIsOnlyOnTheContinueCard() = runBlocking {
        // SPEC §12: listening without subscribing keeps the show out of Your shows and New episodes.
        val subscribed = env.show("Alpha", episodes = 1)
        env.answer = { success(rss("Aside", episodes = 2).toByteArray(), "application/rss+xml") }
        val parsed = env.deps.previewer.preview("https://aside.example.com/feed.xml", ownerTyped = false) as PreviewOutcome.Ready
        val aside = (env.repos.feeds.keepAside("https://aside.example.com/feed.xml", parsed.preview.feed) as KeepAsideResult.Stored).feedId
        val started = env.episodeIds(aside).first()
        env.repos.playback.savePosition(started, 60_000, 1_800_000)
        val vm = HomeViewModel(env.deps)
        val state = awaitState(vm.state) { it.continueItem != null && it.shows.isNotEmpty() }
        assertEquals(started, state.continueItem!!.id)
        assertEquals("Aside", state.continueItem!!.showTitle)
        assertEquals(listOf(subscribed), state.shows.map { it.id })
        assertEquals(listOf(subscribed), state.newEpisodes.map { it.episode.feedId }.distinct())
    }

    @Test
    fun scrollingToTheEndLoadsOlderEpisodes() = runBlocking {
        // Owner, 2026-11-16: Home stopped at about 20 episodes; it should keep going as you scroll.
        env.show("Alpha", episodes = 70, publishedBase = 1_790_000_000_000L)
        val vm = HomeViewModel(env.deps)
        val first = awaitState(vm.state) { it.newEpisodes.size == HomeViewModel.PAGE }
        assertTrue(first.canLoadMore)
        vm.loadMore()
        val second = awaitState(vm.state) { it.newEpisodes.size == 2 * HomeViewModel.PAGE }
        assertEquals("the first page is kept, in order", first.newEpisodes.map { it.id }, second.newEpisodes.take(HomeViewModel.PAGE).map { it.id })
        vm.loadMore()
        val all = awaitState(vm.state) { it.newEpisodes.size == 70 }
        assertFalse("nothing older is left", all.canLoadMore)
    }

    /** CodeRabbit review, PR #1: several rows near the end each asked, and each call added a page. */
    @Test
    fun manyAsksForTheNextPageBeforeItArrivesLoadOnlyOnePage() = runBlocking {
        env.show("Alpha", episodes = 200, publishedBase = 1_790_000_000_000L)
        val vm = HomeViewModel(env.deps)
        awaitState(vm.state) { it.newEpisodes.size == HomeViewModel.PAGE }
        repeat(4) { vm.loadMore() }
        awaitState(vm.state) { it.newEpisodes.size >= 2 * HomeViewModel.PAGE }
        vm.loadMore()
        val next = awaitState(vm.state) { it.newEpisodes.size >= 3 * HomeViewModel.PAGE }
        assertEquals(3 * HomeViewModel.PAGE, next.newEpisodes.size)
    }

    /** Codex and CodeRabbit review, PR #1: past 500 listed episodes, older rows lost their played marks. */
    @Test
    fun episodesListedPastFiveHundredKeepTheirPlaybackRecords() = runBlocking {
        val feed = env.show("Alpha", episodes = 530, publishedBase = 1_790_000_000_000L)
        val oldest = env.episodeIds(feed).last()
        env.repos.playback.setPlayed(oldest, true)
        val vm = HomeViewModel(env.deps)
        var state = awaitState(vm.state) { it.newEpisodes.size == HomeViewModel.PAGE }
        while (state.canLoadMore) {
            val before = state.newEpisodes.size
            vm.loadMore()
            state = awaitState(vm.state, timeoutMs = 20_000) { it.newEpisodes.size > before }
        }
        assertEquals(530, state.newEpisodes.size)
        val last = awaitState(vm.state) { s -> s.newEpisodes.lastOrNull()?.played == true }
        assertEquals(oldest, last.newEpisodes.last().id)
    }

    /** Codex review, PR #1: with no show subscribed, Home hid what the owner was listening to or had starred. */
    @Test
    fun withNoShowSubscribedHomeStillHasTheContinueCardAndStarred() = runBlocking {
        env.answer = { success(rss("Aside", episodes = 2).toByteArray(), "application/rss+xml") }
        val parsed = env.deps.previewer.preview("https://aside.example.com/feed.xml", ownerTyped = false) as PreviewOutcome.Ready
        val aside = (env.repos.feeds.keepAside("https://aside.example.com/feed.xml", parsed.preview.feed) as KeepAsideResult.Stored).feedId
        val (started, starred) = env.episodeIds(aside)
        env.repos.playback.savePosition(started, 60_000, 1_800_000)
        env.repos.starred.setStarred(starred, true)
        val vm = HomeViewModel(env.deps)
        val state = awaitState(vm.state) { it.continueItem != null && it.starred.isNotEmpty() }
        assertTrue("no show is subscribed", state.noShows)
        assertFalse("but Home is not empty", state.empty)
        assertEquals(started, state.continueItem!!.id)
        assertEquals(listOf(starred), state.starred.map { it.id })
    }

    @Test
    fun newEpisodesAreNewestFirstAcrossShowsAndPlayedOnesStayInPlace() = runBlocking {
        // Owner, 2026-11-18: "Playing episode shouldn't remove it from feed, but should mark it played, but let it
        // stay where it is."
        val a = env.show("Alpha", episodes = 2, publishedBase = 1_790_000_000_000L)
        val b = env.show("Beta", episodes = 2, publishedBase = 1_790_000_000_000L + BrowseTestEnv.DAY / 2)
        val played = env.episodeIds(a).first()
        env.repos.playback.setPlayed(played, true)
        val vm = HomeViewModel(env.deps)
        val state = awaitState(vm.state) { it.newEpisodes.size == 4 && it.newEpisodes.any { item -> item.played } }
        assertEquals(listOf("Beta 1", "Alpha 1", "Beta 2", "Alpha 2"), state.newEpisodes.map { it.episode.title })
        assertEquals(listOf(false, true, false, false), state.newEpisodes.map { it.started })
        assertEquals("Beta", state.newEpisodes.first().showTitle)
        assertEquals(listOf("Alpha", "Beta"), state.shows.map { it.title })
        assertFalse(state.noShows)
        assertTrue(b > 0)
    }

    @Test
    fun theContinueCardIsTheLastStartedEpisodeUntilTheSessionHasOne() = runBlocking {
        val feed = env.show("Alpha", episodes = 3)
        val (newest, middle) = env.episodeIds(feed)
        env.repos.playback.savePosition(middle, 600_000, 1_800_000)
        val vm = HomeViewModel(env.deps)
        val started = awaitState(vm.state) { it.continueItem != null }
        assertEquals(middle, started.continueItem!!.id)
        assertEquals(1f / 3, started.continueItem!!.progress!!, 0.01f)
        assertFalse("not loaded, so its button plays it", started.continueItem!!.playing)
        // Owner, 2026-11-18: a started episode stays in its place in the list too, shown as started.
        assertEquals(listOf(newest, middle), started.newEpisodes.map { it.id }.take(2))
        assertTrue(started.newEpisodes.single { it.id == middle }.started)
        assertFalse(started.newEpisodes.single { it.id == newest }.started)

        // The session loads another episode: the card follows the session, the single source of truth.
        env.playback.playEpisode(newest)
        val playing = awaitState(vm.state) { it.continueItem?.id == newest }
        assertTrue(playing.continueItem!!.playing)
    }

    @Test
    fun rowCommandsGoToTheSessionAndTheLibrary() = runBlocking {
        val feed = env.show("Alpha", episodes = 2)
        val (first, second) = env.episodeIds(feed)
        val vm = HomeViewModel(env.deps)
        val state = awaitState(vm.state) { it.newEpisodes.size == 2 }
        val item = state.newEpisodes.first { it.id == first }

        vm.actions.togglePlay(item)
        assertEquals(listOf("play $first"), env.playback.commands)
        val loaded = awaitState(vm.state) { it.continueItem?.id == first }
        vm.actions.togglePlay(loaded.continueItem!!)
        assertEquals("a second tap pauses", "pause", env.playback.commands.last())

        vm.actions.toggleQueue(state.newEpisodes.first { it.id == second })
        awaitState(vm.state) { s -> s.newEpisodes.firstOrNull { it.id == second }?.queued == true }
        assertEquals(listOf(second), env.repos.queue.entries().first().map { it.episodeId })

        vm.actions.download(second)
        eventually { env.downloads.calls == listOf("download $second") }

        vm.refresh()
        assertEquals(listOf<Long?>(null), env.refreshes)
    }

/** M2-S4 (owner, 2026-12-20): New episodes is where episodes are triaged; a dismissal stays, and can be undone. */
    @Test
    fun aDismissedRowLeavesNewEpisodesForGoodAndUndoBringsItBackInPlace(): Unit = runBlocking {
        val feed = env.show("Alpha", episodes = 3)
        val (newest, middle, oldest) = env.episodeIds(feed)
        val vm = HomeViewModel(env.deps)
        awaitState(vm.state) { it.newEpisodes.size == 3 }
        val dismissals = collected(vm.dismissals)

        val done = vm.dismiss(middle)
        eventually { done.isCompleted }
        assertTrue(done.await())
        awaitState(vm.state) { s -> s.newEpisodes.map { it.id } == listOf(newest, oldest) }
        eventually { dismissals.size == 1 }
        assertEquals(1, dismissals.single().count)

        // Persisted: a new Home (the app opened again) leaves it out too; its show still has it.
        val again = HomeViewModel(env.deps)
        awaitState(again.state) { s -> !s.loading && s.newEpisodes.map { it.id } == listOf(newest, oldest) }
        assertEquals(listOf(newest, middle, oldest), env.episodeIds(feed))

        vm.undoDismiss(dismissals.single())
        awaitState(vm.state) { s -> s.newEpisodes.map { it.id } == listOf(newest, middle, oldest) }
    }

    @Test
    fun startedAndPlayedRowsStayDimmedUntilDismissed(): Unit = runBlocking {
        val feed = env.show("Alpha", episodes = 3)
        val (played, started, _) = env.episodeIds(feed)
        env.repos.playback.setPlayed(played, true)
        env.repos.playback.savePosition(started, 60_000, 1_800_000)
        val vm = HomeViewModel(env.deps)
        val before = awaitState(vm.state) { s -> s.newEpisodes.count { it.started } == 2 }
        assertEquals(3, before.newEpisodes.size)
        vm.dismiss(played)
        vm.dismiss(started)
        val after = awaitState(vm.state) { it.newEpisodes.size == 1 }
        assertFalse(after.newEpisodes.single().started)
        assertTrue("dismissing kept the played mark", env.repos.playback.get(played)!!.played)
        assertEquals("and the position", 60_000L, env.repos.playback.get(started)!!.positionMs)
    }

    @Test
    fun dismissAllEmptiesTheListBeyondTheLoadedPageAndUndoBringsItBack(): Unit = runBlocking {
        env.show("Alpha", episodes = 70, publishedBase = 1_790_000_000_000L)
        val vm = HomeViewModel(env.deps)
        val first = awaitState(vm.state) { it.newEpisodes.size == HomeViewModel.PAGE }
        assertEquals("the cutoff names the rows drawn, not the extra one read", first.newEpisodes.map { it.id }, first.dismissAllCutoff!!.listedIds)
        val dismissals = collected(vm.dismissals)
        vm.dismissAll(first.dismissAllCutoff!!)
        val empty = awaitState(vm.state) { it.newEpisodes.isEmpty() }
        assertFalse("nothing older is waiting either", empty.canLoadMore)
        eventually { dismissals.size == 1 }
        assertEquals(70, dismissals.single().count)
        vm.undoDismiss(dismissals.single())
        val back = awaitState(vm.state) { it.newEpisodes.size == HomeViewModel.PAGE }
        assertEquals(first.newEpisodes.map { it.id }, back.newEpisodes.map { it.id })
        assertTrue(back.canLoadMore)
    }

    @Test
    fun dismissAllTakesTheListTheButtonWasDrawnWithNotANewerOne(): Unit = runBlocking {
        env.show("Alpha", episodes = 3)
        val vm = HomeViewModel(env.deps)
        val drawn = awaitState(vm.state) { it.newEpisodes.size == 3 }
        // CodeRabbit, PR #34: a refresh publishes a newer episode after the list was drawn, before the tap is handled.
        val beta = env.show("Beta", episodes = 1, publishedBase = 1_790_000_000_000L + 10 * 86_400_000L)
        val newer = env.episodeIds(beta).single()
        // And an older one: its date sorts it below the top row, but it wasn't stored when the list was drawn.
        val gamma = env.show("Gamma", episodes = 1, publishedBase = 1_790_000_000_000L - 100 * 86_400_000L)
        val older = env.episodeIds(gamma).single()
        awaitState(vm.state) { s -> s.newEpisodes.firstOrNull()?.id == newer && s.newEpisodes.lastOrNull()?.id == older }
        val dismissals = collected(vm.dismissals)
        vm.dismissAll(drawn.dismissAllCutoff!!)
        awaitState(vm.state) { s -> s.newEpisodes.map { it.id } == listOf(newer, older) }
        eventually { dismissals.size == 1 }
        assertEquals(drawn.newEpisodes.size, dismissals.single().count)
    }

    @Test
    fun dismissAllTakesADrawnRowThatARefreshRedatedAboveTheTopRow(): Unit = runBlocking {
        val base = 1_790_000_000_000L
        val feed = env.show("Alpha", episodes = 3, publishedBase = base)
        val drawnIds = env.episodeIds(feed)
        val oldest = drawnIds.last()
        val vm = HomeViewModel(env.deps)
        val drawn = awaitState(vm.state) { it.newEpisodes.size == 3 }
        // CodeRabbit, PR #34: before the tap, a refresh gives the bottom row a date newer than the top row's.
        val items = (1..3).map { n ->
            ParsedEpisode(
                guid = "Alpha-$n",
                title = "Alpha $n",
                publishedAt = if (n == 3) base + 10 * 86_400_000L else base - n * 86_400_000L,
                enclosure = ParsedEnclosure("https://cdn.example.com/${feed}_$n.mp3", "audio/mpeg", 1000),
                durationMs = 1_800_000,
                notes = "<p>Notes for Alpha $n. Chapter two at 12:34.</p>",
            )
        }
        env.repos.feeds.applyRefresh(feed, ParsedFeed(FeedFormat.Rss, title = "Alpha", author = "Host of Alpha", description = "<p>About Alpha</p>", episodes = items))
        assertEquals("the same episodes, none new", drawnIds.toSet(), env.episodeIds(feed).toSet())
        awaitState(vm.state) { s -> s.newEpisodes.firstOrNull()?.id == oldest }
        val dismissals = collected(vm.dismissals)
        vm.dismissAll(drawn.dismissAllCutoff!!)
        awaitState(vm.state) { it.newEpisodes.isEmpty() }
        eventually { dismissals.size == 1 }
        assertEquals(3, dismissals.single().count)
    }

    @Test
    fun aRowQueuedFromNewEpisodesStaysThereMarkedQueued(): Unit = runBlocking {
        val feed = env.show("Alpha", episodes = 2)
        val (newest, _) = env.episodeIds(feed)
        val vm = HomeViewModel(env.deps)
        val state = awaitState(vm.state) { it.newEpisodes.size == 2 }
        vm.actions.toggleQueue(state.newEpisodes.first { it.id == newest })
        val queued = awaitState(vm.state) { s -> s.newEpisodes.firstOrNull { it.id == newest }?.queued == true }
        assertEquals(2, queued.newEpisodes.size)
        assertEquals(listOf(newest), env.repos.queue.entries().first().map { it.episodeId })
    }

    @Test
    fun aDismissalThatCannotBeSavedSaysSoAndKeepsTheRow(): Unit = runBlocking {
        val feed = env.show("Alpha", episodes = 2)
        val (newest, _) = env.episodeIds(feed)
        val vm = HomeViewModel(env.deps)
        awaitState(vm.state) { it.newEpisodes.size == 2 }
        val failures = collected(vm.actions.writeFailures)
        env.beforeRepositories = { throw java.io.IOException("disk full") }
        val done = vm.dismiss(newest)
        eventually { done.isCompleted }
        assertFalse("the row swipes back", done.await())
        eventually { failures.size == 1 }
        env.beforeRepositories = {}
        assertEquals(2, awaitState(vm.state) { !it.loading }.newEpisodes.size)
    }

    /** Collects [flow] on the main thread (where screens collect) from now on, into the returned list. */
    private fun <T> collected(flow: kotlinx.coroutines.flow.Flow<T>): List<T> {
        val items = java.util.Collections.synchronizedList(mutableListOf<T>())
        collectors.launch { flow.collect { items += it } }
        return items
    }

    @Test
    fun goingOfflineIsShown() {
        env.show("Alpha")
        val vm = HomeViewModel(env.deps)
        awaitState(vm.state) { it.online && !it.loading }
        env.online.value = false
        awaitState(vm.state) { !it.online }
    }
}
