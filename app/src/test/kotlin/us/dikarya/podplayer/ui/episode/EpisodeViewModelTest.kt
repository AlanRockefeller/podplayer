/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.episode

import android.app.Application
import android.database.sqlite.SQLiteFullException
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import us.dikarya.podplayer.core.feed.notes.RichStyle
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.model.MediaFile
import us.dikarya.podplayer.ui.browse.BrowseTestEnv
import us.dikarya.podplayer.ui.browse.awaitState
import us.dikarya.podplayer.ui.browse.crashesDuring
import us.dikarya.podplayer.ui.browse.eventually
import us.dikarya.podplayer.ui.home.HomeViewModel
import us.dikarya.podplayer.ui.show.ShowViewModel

/** SPEC §12 episode page: sanitized notes with timestamp links, play, queue, download, mark played. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class EpisodeViewModelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val env by lazy { BrowseTestEnv(tmp.root) }

    @After
    fun tearDown() = env.close()

    /** M2-S1: opening an episode's page loads its chapters; pages that list episodes load none (never in bulk). */
    @Test
    fun openingAnEpisodeLoadsItsChaptersAndListsLoadNone() {
        val feed = env.show("Alpha", episodes = 3)
        val ids = env.episodeIds(feed)
        val show = ShowViewModel(env.deps, feed)
        val home = HomeViewModel(env.deps)
        awaitState(show.state) { it.episodes.size == 3 }
        awaitState(home.state) { !it.loading }
        assertEquals(emptyList<Long>(), env.chapterLoads.toList())

        EpisodeViewModel(env.deps, ids[1])
        assertEquals(listOf(ids[1]), env.chapterLoads.toList())
    }

    @Test
    fun notesAreSanitizedWithTheirTimestampsAndATimestampPlaysFromThere() {
        val feed = env.show("Alpha", episodes = 1)
        val id = env.episodeIds(feed).single()
        val vm = EpisodeViewModel(env.deps, id)
        val state = awaitState(vm.state) { it.notes is NotesState.Ready }
        assertEquals("Alpha", state.item!!.showTitle)
        val notes = (state.notes as NotesState.Ready).text
        assertTrue(notes.text.contains("Chapter two at 12:34."))
        val stamp = notes.spans.single { it.style is RichStyle.Timestamp }.style as RichStyle.Timestamp
        assertEquals(754_000L, stamp.positionMs)

        vm.playAt(stamp.positionMs)
        assertEquals(listOf("play $id at 754000"), env.playback.commands)
    }

    /**
     * UI2-6: Room re-emits the episode on any write to its table (another show's refresh, a star). The notes the
     * owner is reading stay as they are: no spinner, no new sanitizing, so the scroll position isn't lost.
     */
    @Test
    fun notesStayPutWhenTheEpisodeRowIsWrittenAgain() = runBlocking {
        val feed = env.show("Alpha", episodes = 1)
        val id = env.episodeIds(feed).single()
        val vm = EpisodeViewModel(env.deps, id)
        val first = awaitState(vm.state) { it.notes is NotesState.Ready }.notes
        val seen = mutableListOf<NotesState>()
        val screen = CoroutineScope(Dispatchers.Main.immediate).launch { vm.state.collect { seen += it.notes } }
        env.show("Beta", episodes = 2)
        env.repos.starred.setStarred(id, true)
        val after = awaitState(vm.state) { it.item?.starred == true && it.notes is NotesState.Ready }
        screen.cancel()
        assertTrue("the same notes, not sanitized again", after.notes === first)
        assertTrue("no spinner in between", seen.none { it is NotesState.Loading })
    }

    /**
     * FEED-7: timestamps past the episode's length aren't links, and the feed's length can be wrong (or 0). Once
     * the episode is downloaded, the length probed from the file decides; without one, the feed's still does.
     */
    @Test
    fun aDownloadsProbedLengthDecidesWhichTimestampsAreLinks() = runBlocking {
        val feed = env.show("Alpha", episodes = 1)
        val id = env.episodeIds(feed).single()
        val parsed = us.dikarya.podplayer.core.feed.ParsedFeed(
            us.dikarya.podplayer.core.feed.FeedFormat.Rss,
            title = "Alpha",
            episodes = listOf(
                us.dikarya.podplayer.core.feed.ParsedEpisode(
                    guid = "Alpha-1",
                    title = "Alpha 1",
                    publishedAt = 1_790_000_000_000L - BrowseTestEnv.DAY,
                    enclosure = us.dikarya.podplayer.core.feed.ParsedEnclosure("https://cdn.example.com/${feed}_1.mp3", "audio/mpeg", 1000),
                    notes = "<p>Intro at 1:00. Interview at 40:00.</p>",
                    // The feed says ten minutes; the file runs an hour.
                    durationMs = 600_000,
                ),
            ),
        )
        env.repos.feeds.applyRefresh(feed, parsed)
        val vm = EpisodeViewModel(env.deps, id)
        fun stamps(state: EpisodeUiState) = (state.notes as? NotesState.Ready)?.text?.spans.orEmpty()
            .mapNotNull { (it.style as? RichStyle.Timestamp)?.positionMs }
        val before = awaitState(vm.state) { s -> (s.notes as? NotesState.Ready)?.text?.text?.contains("Interview") == true }
        assertEquals("the feed's length, while nothing better is known", listOf(60_000L), stamps(before))

        env.repos.media.upsert(MediaFile(id, "media/$id.mp3", DownloadState.Complete, 1_000, 1_000, 3_600_000, 1L))
        val after = awaitState(vm.state) { stamps(it).size == 2 }
        assertEquals(listOf(60_000L, 2_400_000L), stamps(after))
    }

    @Test
    fun hostileNotesNeverReachTheScreen() = runBlocking {
        val feed = env.show("Alpha", episodes = 1)
        val id = env.episodeIds(feed).single()
        val parsed = us.dikarya.podplayer.core.feed.ParsedFeed(
            us.dikarya.podplayer.core.feed.FeedFormat.Rss,
            title = "Alpha",
            episodes = listOf(
                us.dikarya.podplayer.core.feed.ParsedEpisode(
                    guid = "Alpha-1",
                    title = "Alpha 1",
                    publishedAt = 1_790_000_000_000L - BrowseTestEnv.DAY,
                    enclosure = us.dikarya.podplayer.core.feed.ParsedEnclosure("https://cdn.example.com/${feed}_1.mp3", "audio/mpeg", 1000),
                    notes = """<script>steal()</script><p onclick="x()">Hi <a href="javascript:alert(1)">there</a> <img src="https://tracker.example/p.gif"></p><iframe src="https://evil.example"></iframe>""",
                ),
            ),
        )
        env.repos.feeds.applyRefresh(feed, parsed)
        val vm = EpisodeViewModel(env.deps, id)
        val notes = (awaitState(vm.state) { s -> (s.notes as? NotesState.Ready)?.text?.text?.startsWith("Hi") == true }.notes as NotesState.Ready).text
        assertEquals("Hi there", notes.text.trim())
        assertTrue(notes.spans.none { it.style is RichStyle.Link })
    }

    @Test
    fun markPlayedQueueAndDownload() = runBlocking {
        val feed = env.show("Alpha", episodes = 1)
        val id = env.episodeIds(feed).single()
        val vm = EpisodeViewModel(env.deps, id)
        val item = awaitState(vm.state) { it.item != null }.item!!
        assertFalse(item.played)

        vm.actions.setPlayed(id, true)
        awaitState(vm.state) { it.item?.played == true }
        vm.actions.setPlayed(id, false)
        awaitState(vm.state) { it.item?.played == false }

        vm.actions.toggleQueue(item)
        awaitState(vm.state) { it.item?.queued == true }
        assertEquals(listOf(id), env.repos.queue.entries().first().map { it.episodeId })

        vm.actions.download(id)
        eventually { env.downloads.calls == listOf("download $id") }

        vm.actions.togglePlay(item)
        assertEquals(listOf("play $id"), env.playback.commands)
    }

    /** UI2-1: a row action whose write throws (storage full, say) is reported, never a crash. */
    @Test
    fun aFailedRowActionSaysSoInsteadOfCrashing() {
        val feed = env.show("Alpha", episodes = 1)
        val id = env.episodeIds(feed).single()
        val vm = EpisodeViewModel(env.deps, id)
        val item = awaitState(vm.state) { it.item != null }.item!!
        env.beforeRepositories = { throw SQLiteFullException("disk full") }
        env.downloads.failure = SQLiteFullException("disk full")
        val reported = mutableListOf<Unit>()
        val screen = CoroutineScope(Dispatchers.Main.immediate).launch { vm.actions.writeFailures.collect { reported += it } }
        val crashes = crashesDuring {
            vm.actions.toggleStar(item)
            vm.actions.setPlayed(id, true)
            vm.actions.toggleQueue(item)
            vm.actions.download(id)
            vm.actions.cancelDownload(id)
            vm.actions.deleteDownload(id)
        }
        screen.cancel()
        assertEquals(emptyList<Throwable>(), crashes)
        assertTrue("the screen is told, to say so", reported.isNotEmpty())
    }

    /** UI2-9: while the library is closed the page says so; it doesn't claim the episode was removed. */
    @Test
    fun aClosedLibraryIsNotAGoneEpisode() {
        val feed = env.show("Alpha", episodes = 1)
        val id = env.episodeIds(feed).single()
        val vm = EpisodeViewModel(env.deps, id)
        awaitState(vm.state) { it.item != null }
        env.libraryOpen.value = false
        val closed = awaitState(vm.state, timeoutMs = 2_000) { it.item == null }
        assertTrue(closed.libraryClosed)
        assertFalse(closed.gone)
        env.libraryOpen.value = true
        awaitState(vm.state) { it.item != null && !it.libraryClosed }
    }

    @Test
    fun anEpisodeThatIsGoneSaysSo() {
        val vm = EpisodeViewModel(env.deps, 9_999)
        awaitState(vm.state) { it.gone }
    }

    @Test
    fun theScreenKnowsWhetherAWaitingDownloadWaitsForWifi() = runBlocking {
        // The owner's phone showed only "Stop download" for a download waiting for Wi-Fi (2026-11-12).
        val feed = env.show("Alpha", episodes = 1)
        val id = env.episodeIds(feed).single()
        val vm = EpisodeViewModel(env.deps, id)
        awaitState(vm.state) { it.item != null && it.downloadsWifiOnly }
        env.deps.settings.setDownloadsWifiOnly(false)
        awaitState(vm.state) { it.item != null && !it.downloadsWifiOnly }
        Unit
    }
}
