/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.discover.importlist

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import us.dikarya.podplayer.core.data.repo.MoveResult
import us.dikarya.podplayer.core.data.repo.SubscribeResult
import us.dikarya.podplayer.core.net.FetchResult
import us.dikarya.podplayer.core.net.NetError
import us.dikarya.podplayer.ui.browse.BrowseTestEnv
import us.dikarya.podplayer.ui.browse.awaitState
import us.dikarya.podplayer.ui.browse.crashesDuring
import us.dikarya.podplayer.ui.browse.eventually
import us.dikarya.podplayer.ui.discover.DiscoverProblem
import us.dikarya.podplayer.ui.discover.rss
import us.dikarya.podplayer.ui.discover.success

/**
 * SPEC §12 "Import a list of shows": lines matched through Apple's search (paced), a preview to pick, change or
 * skip each match, and subscribing only after the owner confirms, with `ownerTyped = false`.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class ListImportViewModelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val env by lazy { BrowseTestEnv(tmp.root) }

    @After
    fun tearDown() = env.close()

    private fun slug(text: String) = text.lowercase().replace(Regex("[^a-z0-9]+"), "-")

    /** Apple answers every search with up to three shows named after the term. */
    private fun appleAnswers(empty: Set<String> = emptySet(), status: Map<String, Int> = emptyMap()) {
        env.answer = { url ->
            when (url.host) {
                "itunes.apple.com" -> {
                    val term = url.queryParameter("term") ?: "id${url.queryParameter("id")}"
                    val code = status[term]
                    when {
                        code != null -> FetchResult.Failure(NetError.HttpStatus(code))
                        term in empty -> success("""{"results":[]}""".toByteArray(), "application/json")
                        else -> {
                            val results = (1..3).joinToString(",") { n ->
                                """{"collectionName":"$term $n","artistName":"Host","feedUrl":"https://feeds.example.com/${slug(term)}-$n.xml"}"""
                            }
                            success("""{"results":[$results]}""".toByteArray(), "application/json")
                        }
                    }
                }
                else -> success(rss("Fetched ${url.encodedPath}", episodes = 3).toByteArray(), "application/rss+xml")
            }
        }
    }

    private fun hosts(): Set<String> = env.requests.map { it.host }.toSet()

    private fun ListImportViewModel.matched() = awaitState(state) { s -> s.rows.isNotEmpty() && !s.matching }

    @Test
    fun namesAreSearchedPacedAndNothingIsSubscribedUntilConfirmed() = runBlocking {
        appleAnswers()
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange("Science Hour\nGardening\nThe Daily")
        vm.findShows()
        val state = vm.matched()
        assertEquals(listOf("Science Hour 1", "Gardening 1", "The Daily 1"), state.rows.map { it.chosenHit?.title })
        assertEquals("only Apple's search was asked", setOf("itunes.apple.com"), hosts())
        assertEquals(3, env.requests.size)
        assertEquals("one request every 3 s", listOf(Pacer.DEFAULT_INTERVAL_MS, Pacer.DEFAULT_INTERVAL_MS), env.pacedWaits.toList())
        assertTrue("a preview subscribes nothing", env.repos.feeds.feeds().first().isEmpty())
        assertEquals(3, state.toSubscribe)
    }

    @Test
    fun theOwnerCanPickAnotherMatchOrSkipThenConfirm() = runBlocking {
        appleAnswers()
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange("Science Hour\nGardening\nThe Daily")
        vm.findShows()
        val rows = vm.matched().rows
        vm.choose(rows[0].key, 2)
        vm.skip(rows[1].key)
        assertEquals(2, awaitState(vm.state) { it.toSubscribe == 2 }.toSubscribe)
        vm.confirm()
        val done = awaitState(vm.state) { it.summary != null }.summary!!
        assertEquals(2, done.added)
        assertEquals(1, done.skipped)
        val feeds = env.repos.feeds.feeds().first()
        assertEquals(
            setOf("https://feeds.example.com/science-hour-3.xml", "https://feeds.example.com/the-daily-1.xml"),
            feeds.map { it.url }.toSet(),
        )
        assertTrue("search matches are never owner-typed", feeds.all { it.ownerApprovedHost == null })
    }

    @Test
    fun feedAddressesAreNotFetchedBeforeConfirmingAndApproveNoHost() = runBlocking {
        appleAnswers()
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange("http://192.168.1.20/feed.xml\nhttps://feeds.example.org/rss?token=SECRET")
        vm.findShows()
        val state = vm.matched()
        assertEquals(2, state.toSubscribe)
        assertTrue("no request at all for addresses", env.requests.isEmpty())
        assertTrue("addresses are shown redacted", state.rows.none { "SECRET" in it.label })
        vm.confirm()
        awaitState(vm.state) { it.summary != null }
        val feeds = env.repos.feeds.feeds().first()
        assertEquals(2, feeds.size)
        assertTrue(feeds.all { it.ownerApprovedHost == null })
    }

    /** UI1-1: an OPML file pasted or picked here is refused as a whole; none of its lines is searched. */
    @Test
    fun anOpmlFileIsRefusedAndNothingIsSent() = runBlocking {
        appleAnswers()
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <opml version="2.0"><body>
            <outline text="My Show" type="rss" xmlUrl="https://feeds.example.com/p/abc?token=SECRET"/>
            </body></opml>
            """.trimIndent(),
        )
        vm.findShows()
        assertEquals(ListImportProblem.Opml, awaitState(vm.state) { it.problem != null }.problem)
        assertTrue(env.requests.isEmpty())
    }

    /** UI1-1: a pasted line holding a feed address among other text never reaches Apple's search. */
    @Test
    fun noTokenFromAPastedListReachesApple() = runBlocking {
        appleAnswers()
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange("Your RSS link: https://www.example.com/rss/show?auth=SECRET\n[Show](https://host.example.com/feed?token=SECRET)\nScience Hour")
        vm.findShows()
        val state = vm.matched()
        assertEquals(listOf("Science Hour"), state.rows.map { it.label })
        assertTrue(env.requests.none { "SECRET" in it.toString() })
    }

    /** UI1-6: leaving the screen while subscribing no longer cuts the import short; it finishes and logs. */
    @Test
    fun leavingWhileSubscribingLetsTheImportFinish() = runBlocking {
        appleAnswers()
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange("Science Hour\nGardening\nThe Daily")
        vm.findShows()
        vm.matched()
        val held = CompletableDeferred<Unit>()
        env.beforeSubscribe = { held.await() }
        vm.confirm()
        awaitState(vm.state) { it.subscribing }
        // The screen was left: its view model is cleared, which cancels its scope.
        vm.viewModelScope.cancel()
        held.complete(Unit)
        // Waits for the import's own last step, its summary line, so nothing still runs when the library closes.
        eventually {
            env.log.flush()
            env.log.snapshot(1_000_000).joinToString("\n").contains("Import: 3 added, 0 already there, 0 refused")
        }
        assertEquals(3, env.repos.feeds.feeds().first().size)
    }

    /**
     * UI1-7 follow-up: an import file now parses off the main thread; starting over (or a share, or another file)
     * meanwhile drops that parse, so it can't put the old file's rows over what the owner did since.
     */
    @Test
    fun aParseOvertakenByTheOwnerIsDropped() = runBlocking {
        appleAnswers()
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange("""{"format":"podplayer-import","version":1,"shows":[{"title":"Science Hour","feedUrl":"https://feeds.example.com/s.xml"}]}""")
        val gate = java.util.concurrent.CountDownLatch(1)
        env.parsing.gate = gate
        val before = env.parsing.finished.get()
        vm.findShows()
        vm.startOver()
        vm.onTextChange("Gardening")
        env.parsing.gate = null
        vm.findShows()
        assertEquals(listOf("Gardening"), awaitState(vm.state) { it.rows.isNotEmpty() }.rows.map { it.label })
        gate.countDown()
        eventually { env.parsing.finished.get() > before }
        eventually { true } // lets the main thread run what the parse resumed
        assertEquals("the old file's rows never replace the new list", listOf("Gardening"), vm.state.value.rows.map { it.label })
    }

    /** UI1-5: a share arriving while an import subscribes waits for it; it is taken when the owner is done. */
    @Test
    fun aShareWhileSubscribingWaitsUntilTheImportEnds() = runBlocking {
        appleAnswers()
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange("Science Hour\nGardening\nThe Daily")
        vm.findShows()
        vm.matched()
        val held = CompletableDeferred<Unit>()
        env.beforeSubscribe = { held.await() }
        vm.confirm()
        awaitState(vm.state) { it.subscribing }
        env.deps.sharedText.value = "New Show"
        vm.takeSharedText()
        assertTrue("the import is still shown", vm.state.value.subscribing && vm.state.value.rows.size == 3)
        held.complete(Unit)
        val done = awaitState(vm.state) { it.summary != null }
        assertEquals(3, done.summary?.added)
        assertTrue("OK takes the waiting share instead of leaving", vm.finish())
        val next = awaitState(vm.state) { it.summary == null }
        assertEquals("New Show", next.text)
        assertTrue(next.rows.isEmpty())
        assertNull(env.deps.sharedText.value)
        assertFalse("with nothing waiting, OK leaves", vm.finish())
    }

    /** UI1-7: an import file (up to 4 MiB of JSON) is parsed off the main thread. */
    @Test
    fun anImportFileIsParsedOffTheMainThread() = runBlocking {
        appleAnswers()
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange("""{"format":"podplayer-import","version":1,"shows":[{"title":"Science Hour","feedUrl":"https://feeds.example.com/s.xml"}]}""")
        val before = env.parsing.dispatches.get()
        vm.findShows()
        vm.matched()
        assertTrue(env.parsing.dispatches.get() > before)
    }

    /** UI1-8: a documents provider that throws something other than an IOException is a plain failure. */
    @Test
    fun aFileFromABrokenProviderIsUnreadableNotACrash() {
        val vm = ListImportViewModel(env.deps)
        val crashes = crashesDuring { vm.filePicked { throw IllegalStateException("provider") } }
        assertEquals(emptyList<Throwable>(), crashes)
        assertEquals(ListImportProblem.FileUnreadable, awaitState(vm.state) { it.problem != null }.problem)
    }

    @Test
    fun anAppleLinkIsLookedUp() = runBlocking {
        appleAnswers()
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange("https://podcasts.apple.com/us/podcast/x/id42")
        vm.findShows()
        vm.matched()
        assertEquals(listOf("lookup"), env.requests.single().pathSegments)
    }

    /** When (on the importer's fake clock) each search term was asked. */
    private fun askedAt(term: String): List<Long> =
        env.requestTimes.filter { (url, _) -> url.queryParameter("term") == term }.map { it.second }

    @Test
    fun aFailedSearchIsTriedAgainAfter10_30And90SecondsThenGivesUp() = runBlocking {
        appleAnswers(empty = setOf("Nothing Like It"), status = mapOf("Busy" to 429))
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange("Nothing Like It\nBusy\nFine")
        vm.findShows()
        val rows = vm.matched().rows
        assertEquals(listOf(RowStatus.NoMatch, RowStatus.Failed, RowStatus.Matched), rows.map { it.status })
        val times = askedAt("Busy")
        assertEquals("the first try and three retries", 4, times.size)
        val gaps = times.zipWithNext { a, b -> b - a }
        // The spec's waits, not the code's constant, so shortening the constant fails here (CodeRabbit review, PR 2).
        listOf(10_000L, 30_000L, 90_000L).zip(gaps).forEach { (wait, gap) -> assertTrue("waited $gap for $wait", gap >= wait) }
        assertNull("it gave up: no retry is pending", rows[1].retryAt)
        assertEquals("a search that wasn't throttled isn't retried", 1, askedAt("Nothing Like It").size)

        appleAnswers()
        vm.retry(rows[1].key)
        assertEquals(RowStatus.Matched, awaitState(vm.state) { s -> s.rows[1].status == RowStatus.Matched && !s.matching }.rows[1].status)
        assertEquals(2, vm.state.value.toSubscribe)
    }

    @Test
    fun aSearchThatWorksOnARetryMatchesWithoutTheOwnerAndDoesNotHoldUpTheOthers() = runBlocking {
        var busyLeft = 2
        appleAnswers()
        val apple = env.answer
        env.answer = { url ->
            if (url.queryParameter("term") == "Busy" && busyLeft-- > 0) FetchResult.Failure(NetError.HttpStatus(503)) else apple(url)
        }
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange("Busy\nGardening\nThe Daily")
        vm.findShows()
        val state = vm.matched()
        assertEquals(listOf(RowStatus.Matched, RowStatus.Matched, RowStatus.Matched), state.rows.map { it.status })
        assertEquals("Busy 1", state.rows[0].chosenHit?.title)
        val terms = env.requests.map { it.queryParameter("term") }
        assertEquals("the other lines went on while Busy waited", listOf("Busy", "Gardening", "The Daily", "Busy", "Busy"), terms)
    }

    @Test
    fun matchingStaysOnWhileARetryIsPending() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        appleAnswers()
        val apple = env.answer
        env.answer = { url -> if (env.requests.size == 1) FetchResult.Failure(NetError.HttpStatus(429)) else apple(url) }
        env.beforeAnswer = { if (env.requests.size == 2) gate.await() }
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange("Busy")
        vm.findShows()
        val waiting = awaitState(vm.state) { s -> s.rows.firstOrNull()?.status == RowStatus.Searching && env.requests.size == 2 }
        assertTrue("still matching during the retry", waiting.matching)
        gate.complete(Unit)
        assertEquals(RowStatus.Matched, vm.matched().rows.single().status)
    }

    @Test
    fun aLongListThroughAThrottlingBurstAllMatchesInBoundedTime() = runBlocking {
        appleAnswers()
        val apple = env.answer
        var throttledFrom: Long? = null
        env.answer = { url ->
            // Apple refuses everything for 2 minutes from the 20th request, like the owner's 230-show import
            // (21 lines "The search didn't work"). The retries (10 s, 30 s, 90 s) outlast such a window.
            val now = env.requestTimes.last().second
            if (env.requests.size == 20) throttledFrom = now
            val from = throttledFrom
            if (from != null && now - from < 2 * 60_000L) FetchResult.Failure(NetError.HttpStatus(429)) else apple(url)
        }
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange((1..230).joinToString("\n") { "Show $it" })
        vm.findShows()
        val state = awaitState(vm.state, timeoutMs = 60_000) { s -> s.rows.isNotEmpty() && !s.matching }
        assertEquals(230, state.rows.count { it.status == RowStatus.Matched })
        val took = env.requestTimes.last().second - env.requestTimes.first().second
        assertTrue("took $took ms of (fake) time", took < 30 * 60_000L)
    }

    @Test
    fun linesFoundOfflineAreRetriedAndGiveUpWithoutAnyRequest() = runBlocking {
        appleAnswers()
        env.online.value = false
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange("Science Hour\nGardening")
        vm.findShows()
        val state = vm.matched()
        assertTrue(state.rows.all { it.status == RowStatus.Failed && it.problem == DiscoverProblem.Offline && it.retryAt == null })
        assertTrue("no request while offline", env.requests.isEmpty())

        env.online.value = true
        state.rows.forEach { vm.retry(it.key) }
        assertEquals(2, awaitState(vm.state) { s -> !s.matching && s.toSubscribe == 2 }.toSubscribe)
    }

    @Test
    fun tooManyLinesAreRefusedWithoutAnyRequest() {
        appleAnswers()
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange((1..ImportLines.MAX_LINES + 1).joinToString("\n") { "Show $it" })
        vm.findShows()
        assertEquals(ListImportProblem.TooMany, awaitState(vm.state) { it.problem != null }.problem)
        assertTrue(env.requests.isEmpty())
        assertTrue(vm.state.value.rows.isEmpty())
    }

    @Test
    fun textSharedIntoTheAppIsTakenOnce() {
        env.deps.sharedText.value = "Gardening"
        val vm = ListImportViewModel(env.deps)
        assertEquals("Gardening", awaitState(vm.state) { it.text.isNotEmpty() }.text)
        assertNull(env.deps.sharedText.value)
    }

    @Test
    fun theSharedTextShowsAtOnceNotAfterTheLibraryAnswers() {
        // ShareIntoAppUiTest failed on CI: the importer opened with an empty field. Its state waited for the
        // subscribed-address query (Room, on its own thread) before showing the text it already held.
        env.deps.sharedText.value = "Gardening"
        val vm = ListImportViewModel(env.deps)
        assertEquals("Gardening", vm.state.value.text)
        vm.onTextChange("Gardening\nThe Daily")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Gardening\nThe Daily", vm.state.value.text)
    }

    @Test
    fun anImportFileBringsShowsAndTheirStarsAndPlayedMarks() = runBlocking {
        appleAnswers()
        val file = """
            {"format":"podplayer-import","version":1,"shows":[
              {"title":"Science Hour","feedUrl":"https://feeds.example.com/science.xml","episodes":[
                {"title":"Episode 3","starred":true},
                {"title":"Episode 1","played":true},
                {"title":"Episode 99","starred":true}
              ]},
              {"title":"Gardening"}
            ]}
        """.trimIndent()
        val vm = ListImportViewModel(env.deps)
        vm.filePicked { file.byteInputStream() }
        val state = vm.matched()
        assertEquals(2, state.rows.size)
        assertEquals("only the name line was searched", 1, env.requests.size)
        vm.confirm()
        val summary = awaitState(vm.state) { it.summary != null }.summary!!
        assertEquals(2, summary.added)
        assertEquals(listOf("Episode 99"), summary.unmatchedEpisodes)

        val science = env.repos.feeds.feeds().first().single { it.url == "https://feeds.example.com/science.xml" }
        assertNull(science.ownerApprovedHost)
        val episodes = env.repos.episodes.forFeed(science.id).first().associateBy { it.title }
        assertTrue(episodes.getValue("Episode 3").starred)
        assertTrue(env.repos.playback.get(episodes.getValue("Episode 1").id)!!.played)
    }

    @Test
    fun rowsCantBeChangedWhileSubscribing() = runBlocking {
        // CodeRabbit review (PR 1): skipping a row during confirmation showed it skipped, yet it was subscribed.
        appleAnswers()
        val hold = CompletableDeferred<Unit>()
        env.beforeSubscribe = { hold.await() }
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange("Science Hour\nGardening")
        vm.findShows()
        val rows = vm.matched().rows
        vm.confirm()
        awaitState(vm.state) { it.subscribing }
        vm.skip(rows[1].key)
        vm.choose(rows[0].key, 2)
        hold.complete(Unit)
        val done = awaitState(vm.state) { it.summary != null }
        assertEquals(listOf(false, false), done.rows.map { it.skipped })
        assertEquals(listOf(0, 0), done.rows.map { it.chosen })
        assertEquals(2, done.summary!!.added)
    }

    @Test
    fun aNewListIsNotFilledWithTheResultsOfTheListBefore() = runBlocking {
        // CodeRabbit review (PR 1): a search still running for the first list wrote its matches into the new
        // list's row with the same key, so confirming could subscribe a show the owner never asked for.
        appleAnswers()
        val gate = CompletableDeferred<Unit>()
        env.beforeAnswer = { url -> if (url.queryParameter("term") == "Alpha") gate.await() }
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange("Alpha")
        vm.findShows()
        awaitState(vm.state) { s -> s.rows.firstOrNull()?.status == RowStatus.Searching }
        vm.onTextChange("Beta")
        vm.findShows()
        gate.complete(Unit)
        val row = awaitState(vm.state) { s -> s.rows.singleOrNull()?.let { it.label == "Beta" && it.status == RowStatus.Matched } == true && !s.matching }.rows.single()
        assertEquals("Beta 1", row.chosenHit?.title)
    }

    @Test
    fun aWriteThatFailsWhileImportingStopsWithASummaryOfWhatWasAdded() = runBlocking {
        // CodeRabbit review (PR 1): an exception from applying the marks escaped confirm(), so the import never
        // finished (and on a phone the uncaught exception ends the app).
        appleAnswers()
        val file = """
            {"format":"podplayer-import","version":1,"shows":[
              {"title":"Science Hour","feedUrl":"https://feeds.example.com/science.xml","episodes":[{"title":"Episode 3","starred":true}]},
              {"title":"Gardening"}
            ]}
        """.trimIndent()
        val vm = ListImportViewModel(env.deps)
        vm.filePicked { file.byteInputStream() }
        vm.matched()
        env.beforeRepositories = { throw android.database.sqlite.SQLiteFullException("database or disk is full") }
        vm.confirm()
        val done = awaitState(vm.state) { it.summary != null }
        assertTrue(done.summary!!.stoppedByError)
        assertEquals(1, done.summary!!.added)
        assertTrue(!done.subscribing)
        assertEquals(listOf("https://feeds.example.com/science.xml"), env.repos.feeds.feeds().first().map { it.url })
    }

    /**
     * CodeRabbit review, PRs #10 and #12: the subscription committed and then saving its episodes failed; the
     * summary said nothing was added although the show is in the library.
     */
    @Test
    fun aShowSubscribedBeforeItsEpisodesFailedToSaveIsCountedAsAdded() = runBlocking {
        appleAnswers()
        val file = """
            {"format":"podplayer-import","version":1,"shows":[
              {"title":"Science Hour","feedUrl":"https://feeds.example.com/science.xml","episodes":[{"title":"Episode 3","starred":true}]}
            ]}
        """.trimIndent()
        val vm = ListImportViewModel(env.deps)
        vm.filePicked { file.byteInputStream() }
        vm.matched()
        withContext(Dispatchers.IO) {
            SQLiteDatabase.openDatabase(env.data.files.databaseFile.path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL("CREATE TRIGGER full_disk BEFORE INSERT ON episodes BEGIN SELECT RAISE(ABORT, 'disk full'); END")
            }
        }
        vm.confirm()
        val summary = awaitState(vm.state) { it.summary != null }.summary!!
        assertTrue(summary.stoppedByError)
        assertEquals("the show is in the library", 1, summary.added)
        // The log names the write's own failure, never the feed's address.
        env.log.flush()
        val line = env.log.snapshot(1_000_000).joinToString("\n").lines().single { "Import stopped" in it }
        assertTrue(line, Regex("""PreviewNotSaved\(SQLite\w+Exception\)""").containsMatchIn(line))
        assertTrue(line, "feeds.example.com" !in line)
        assertEquals(listOf("https://feeds.example.com/science.xml"), env.repos.feeds.feeds().first().map { it.url })
    }

    @Test
    fun marksForAShowAlreadySubscribedButWithoutEpisodesYetAreApplied() = runBlocking {
        // CodeRabbit CLI review (PR 10): an existing subscription that hadn't been refreshed yet got no preview, so
        // every imported mark came back unmatched.
        appleAnswers()
        env.repos.feeds.subscribe("https://feeds.example.com/science.xml", ownerTyped = false)
        val file = """
            {"format":"podplayer-import","version":1,"shows":[
              {"title":"Science Hour","feedUrl":"https://feeds.example.com/science.xml","episodes":[{"title":"Episode 3","starred":true}]}
            ]}
        """.trimIndent()
        val vm = ListImportViewModel(env.deps)
        vm.filePicked { file.byteInputStream() }
        awaitState(vm.state) { s -> s.rows.isNotEmpty() && !s.matching && s.subscribedUrls.isNotEmpty() }
        vm.confirm()
        val summary = awaitState(vm.state) { it.summary != null }.summary!!
        assertEquals(1, summary.alreadySubscribed)
        assertEquals(emptyList<String>(), summary.unmatchedEpisodes)
        val science = env.repos.feeds.feeds().first().single()
        assertTrue(env.repos.episodes.forFeed(science.id).first().single { it.title == "Episode 3" }.starred)
    }

    /** UI1-4: a list naming a show at the address its feed moved from marks it as already subscribed. */
    @Test
    fun aShowWhoseFeedMovedIsAlreadySubscribedAtItsOldAddress() = runBlocking {
        appleAnswers()
        val old = "https://feeds.example.com/science.xml"
        val id = (env.repos.feeds.subscribe(old, ownerTyped = false) as SubscribeResult.Subscribed).feedId
        assertEquals(MoveResult.Moved, env.repos.feeds.moveUrl(id, "https://moved.example.com/science.xml"))
        val vm = ListImportViewModel(env.deps)
        vm.onTextChange(old)
        vm.findShows()
        val state = awaitState(vm.state) { s -> s.rows.isNotEmpty() && !s.matching && s.subscribedUrls.isNotEmpty() }
        assertEquals(old, state.rows.single().chosenHit?.feedUrl)
        assertEquals(id, state.subscribedUrls[old])
        vm.confirm()
        val summary = awaitState(vm.state) { it.summary != null }.summary!!
        assertEquals(1, summary.alreadySubscribed)
        assertEquals(0, summary.added)
        assertEquals(listOf(id), env.repos.feeds.feeds().first().map { it.id })
    }

    @Test
    fun aRefusedImportFileSaysWhy() {
        val vm = ListImportViewModel(env.deps)
        vm.filePicked { """{"format":"podplayer-import","version":9,"shows":[]}""".byteInputStream() }
        assertEquals(ListImportProblem.NewerFile, awaitState(vm.state) { it.problem != null }.problem)
    }
}
