/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.chapters

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import us.dikarya.podplayer.core.jobs.HOUR
import us.dikarya.podplayer.core.jobs.Item
import us.dikarya.podplayer.core.jobs.MINUTE
import us.dikarya.podplayer.core.jobs.OTHER_HOST
import us.dikarya.podplayer.core.jobs.TestAudio
import us.dikarya.podplayer.core.jobs.TestEnv
import us.dikarya.podplayer.core.jobs.download.DownloadOutcome
import us.dikarya.podplayer.core.jobs.feedXml
import us.dikarya.podplayer.core.jobs.refresh.RefreshRequest
import us.dikarya.podplayer.core.jobs.xmlResponse
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.core.model.ChapterProblem
import us.dikarya.podplayer.core.model.ChapterSource

/** M2-S1: loading chapters through the gated client and from downloaded files, against a local server. */
@RunWith(AndroidJUnit4::class)
class ChapterLoaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var env: TestEnv
    private lateinit var loader: ChapterLoader

    private val json = """{"version":"1.2.0","chapters":[{"startTime":0,"title":"Intro"},{"startTime":61.5,"title":"Main"}]}"""
    private val fromFeed = listOf(Chapter(0, title = "Intro"), Chapter(61_500, title = "Main"))
    private val fileTag = TestId3.tag(
        listOf(TestId3.Chap("a", 0, 5_000, "File start"), TestId3.Chap("b", 5_000, 9_000, "File end")),
    )
    private val fromFile = listOf(Chapter(0, 5_000, "File start"), Chapter(5_000, 9_000, "File end"))

    @Before
    fun setUp() {
        env = TestEnv(tmp.root, onComplete = { loader.afterDownload(it) })
        loader = ChapterLoader({ env.data.awaitRepositories() }, { env.gate }, env.data.paths, FileChapterReader(), env.log, env.clock)
    }

    @After
    fun tearDown() = env.close()

    private fun chaptersResponse(body: String = json, etag: String? = "\"c1\""): MockResponse = MockResponse.Builder()
        .addHeader("Content-Type", "application/json+chapters")
        .apply { etag?.let { addHeader("ETag", it) } }
        .body(body)
        .build()

    /** A feed of [count] episodes, each with a chapters file at /c<n>.json (or [chaptersHost]) and audio at /e<n>.mp3. */
    private fun episodes(count: Int = 1, chaptersHost: String? = null, chaptersPath: (Int) -> String = { "/c$it.json" }): List<Long> {
        val feedId = env.subscribe("/feed.xml")
        val items = (1..count).map { n ->
            val chapters = (if (chaptersHost == null) env.url(chaptersPath(n)) else env.url(chaptersPath(n), chaptersHost)).toString()
            Item("guid-$n", "Episode $n", env.url("/e$n.mp3").toString(), length = null, chapters = chapters)
        }
        env.routes["/feed.xml"] = { xmlResponse(feedXml(items)) }
        runBlocking { env.refresher.refresh(RefreshRequest.Feed(feedId)) }
        return runBlocking { env.repos().episodes.forFeed(feedId).first().sortedBy { it.title }.map { it.id } }
    }

    private fun ensure(id: Long) = runBlocking { loader.ensure(id) }

    private fun chosen(id: Long) = runBlocking { env.repos().chapters.chosenNow(id) }

    private fun feedState(id: Long) = runBlocking { env.repos().chapters.state(id, ChapterSource.Feed) }

    private fun download(id: Long): DownloadOutcome = runBlocking {
        env.runner.queue(id)
        env.runner.run(id)
    }

    @Test
    fun aRefreshFetchesNoChapters() {
        env.routes["/c1.json"] = { chaptersResponse() }
        episodes(10)
        assertEquals(0, env.routes.requests.count { it.url.encodedPath.endsWith(".json") })
    }

    @Test
    fun theFeedsChaptersAreFetchedOnceAndStored() {
        env.routes["/c1.json"] = { chaptersResponse() }
        val (id) = episodes()
        ensure(id)
        assertEquals(fromFeed, chosen(id))
        ensure(id)
        env.clock.advance(6 * 24 * HOUR)
        ensure(id)
        assertEquals("checked again only after a week", 1, env.routes.count("/c1.json"))
    }

    @Test
    fun afterAWeekTheStoredValidatorsAreSent() {
        env.routes["/c1.json"] = { request ->
            if (request.headers["If-None-Match"] == "\"c1\"") MockResponse.Builder().code(304).build() else chaptersResponse()
        }
        val (id) = episodes()
        ensure(id)
        env.clock.advance(7 * 24 * HOUR + 1)
        ensure(id)
        assertEquals(2, env.routes.count("/c1.json"))
        assertEquals("\"c1\"", env.routes.requestsTo("/c1.json").last().headers["If-None-Match"])
        assertEquals(fromFeed, chosen(id))
        assertEquals(env.clock.now, feedState(id)!!.successAt)
    }

    @Test
    fun aNetworkFailureKeepsTheLastGoodChaptersAndIsRetriedAfterAnHour() {
        var fail = false
        env.routes["/c1.json"] = { if (fail) MockResponse.Builder().code(503).build() else chaptersResponse() }
        val (id) = episodes()
        ensure(id)
        fail = true
        env.clock.advance(7 * 24 * HOUR + 1)
        ensure(id)
        assertEquals(fromFeed, chosen(id))
        assertEquals(ChapterProblem.Network, feedState(id)!!.problem)
        env.clock.advance(30 * MINUTE)
        ensure(id)
        assertEquals(2, env.routes.count("/c1.json"))
        fail = false
        env.clock.advance(31 * MINUTE)
        ensure(id)
        assertEquals(3, env.routes.count("/c1.json"))
        assertNull(feedState(id)!!.problem)
    }

    /**
     * Codex and CodeRabbit review, PR #31: an address longer than 2,048 characters was stored cut, so it never matched
     * the episode's again: fetched on every open, without validators, and with no backoff after a failure.
     */
    @Test
    fun aLongAddressIsCheckedWeeklyWithItsValidators() {
        env.routes["/c1.json"] = { request ->
            if (request.headers["If-None-Match"] == "\"c1\"") MockResponse.Builder().code(304).build() else chaptersResponse()
        }
        val (id) = episodes(chaptersPath = { "/c1.json?t=" + "a".repeat(2_100) })
        ensure(id)
        ensure(id)
        assertEquals("checked again only after a week", 1, env.routes.count("/c1.json"))
        env.clock.advance(7 * 24 * HOUR + 1)
        ensure(id)
        assertEquals(2, env.routes.count("/c1.json"))
        assertEquals("\"c1\"", env.routes.requestsTo("/c1.json").last().headers["If-None-Match"])
        assertEquals(fromFeed, chosen(id))
    }

    @Test
    fun aFailureAtALongAddressWaitsAnHour() {
        env.routes["/c1.json"] = { MockResponse.Builder().code(503).build() }
        val (id) = episodes(chaptersPath = { "/c1.json?t=" + "a".repeat(2_100) })
        ensure(id)
        ensure(id)
        assertEquals(1, env.routes.count("/c1.json"))
        env.clock.advance(61 * MINUTE)
        ensure(id)
        assertEquals(2, env.routes.count("/c1.json"))
    }

    /**
     * CodeRabbit review, PR #31: a 304 to a request that sent no validators (nothing stored yet) recorded nothing,
     * so every open asked again. It counts as a failed try, and the retry wait applies.
     */
    @Test
    fun anUnaskedNotModifiedIsAFailedTry() {
        env.routes["/c1.json"] = { MockResponse.Builder().code(304).build() }
        val (id) = episodes()
        ensure(id)
        assertEquals(ChapterProblem.Network, feedState(id)!!.problem)
        ensure(id)
        assertEquals(1, env.routes.count("/c1.json"))
        assertEquals(emptyList<Chapter>(), chosen(id))
    }

    @Test
    fun hostileFilesAreRefusedAndNothingIsStored() {
        env.routes["/c1.json"] = { MockResponse.Builder().body(Buffer().write(ByteArray(6 * 1024 * 1024) { ' '.code.toByte() })).build() }
        env.routes["/c2.json"] = { chaptersResponse("<html><body>Not found</body></html>") }
        env.routes["/c3.json"] = { chaptersResponse("{\"chapters\":" + "[".repeat(50_000) + "]".repeat(50_000) + "}") }
        val ids = episodes(3)
        ids.forEach(::ensure)
        assertEquals(listOf(ChapterProblem.TooLarge, ChapterProblem.Malformed, ChapterProblem.Malformed), ids.map { feedState(it)!!.problem })
        ids.forEach { assertEquals(emptyList<Chapter>(), chosen(it)) }
        // A refused file isn't asked for again before the week is up.
        ids.forEach(::ensure)
        assertEquals(1, env.routes.count("/c1.json"))
    }

    @Test
    fun aChaptersFileOnAnotherPrivateHostIsRefusedWithoutARequest() {
        env.routes["/c1.json"] = { chaptersResponse() }
        val (id) = episodes(chaptersHost = OTHER_HOST)
        ensure(id)
        assertEquals(0, env.routes.count("/c1.json"))
        assertEquals(ChapterProblem.Refused, feedState(id)!!.problem)
    }

    @Test
    fun aNewAddressIsFetchedAtOnce() {
        env.routes["/c1.json"] = { chaptersResponse() }
        env.routes["/moved.json"] = { chaptersResponse("""{"chapters":[{"startTime":5,"title":"Moved"}]}""", etag = null) }
        val (id) = episodes()
        ensure(id)
        val feedId = runBlocking { env.repos().episodes.get(id)!!.feedId }
        val moved = Item("guid-1", "Episode 1", env.url("/e1.mp3").toString(), length = null, chapters = env.url("/moved.json").toString())
        env.routes["/feed.xml"] = { xmlResponse(feedXml(listOf(moved))) }
        runBlocking { env.refresher.refresh(RefreshRequest.Feed(feedId)) }
        ensure(id)
        assertEquals(listOf(Chapter(5_000, title = "Moved")), chosen(id))
        assertNull("the old file's validators aren't sent to the new one", env.routes.requestsTo("/moved.json").single().headers["If-None-Match"])
    }

    @Test
    fun finishedDownloadsReadTheirFileAndMakeNoChapterRequests() {
        val ids = episodes(5)
        for (n in 1..5) env.routes.file("/e$n.mp3", fileTag + TestAudio.mp3(300))
        ids.forEach { assertEquals(DownloadOutcome.Completed, download(it)) }
        assertEquals(0, env.routes.requests.count { it.url.encodedPath.endsWith(".json") })
        ids.forEach { assertEquals(fromFile, chosen(it)) }
    }

    @Test
    fun feedChaptersWinOverTheFilesAndTheChoiceIsLogged() {
        env.routes["/c1.json"] = { chaptersResponse() }
        val (id) = episodes()
        env.routes.file("/e1.mp3", fileTag + TestAudio.mp3(300))
        download(id)
        assertEquals(fromFile, chosen(id))
        ensure(id)
        assertEquals(fromFeed, chosen(id))
        env.log.flush()
        val lines = env.log.snapshot(1024 * 1024).joinToString("\n")
        assertTrue(lines, lines.contains("Episode $id now uses 2 chapters from the feed's chapters file"))
        assertFalse("addresses are secrets", lines.contains("SECRETTOKEN"))
    }

    @Test
    fun eachDownloadIsReadOnceAndItsChaptersGoWithIt() {
        val (id) = episodes(chaptersPath = { "/none.json" })
        env.routes.file("/e1.mp3", fileTag + TestAudio.mp3(300))
        download(id)
        assertEquals(fromFile, chosen(id))
        val readAt = runBlocking { env.repos().chapters.state(id, ChapterSource.File)!!.attemptAt }
        env.clock.advance(MINUTE)
        ensure(id)
        assertEquals(readAt, runBlocking { env.repos().chapters.state(id, ChapterSource.File)!!.attemptAt })
        runBlocking { env.runner.delete(id) }
        ensure(id)
        assertEquals(emptyList<Chapter>(), chosen(id))
        assertNull(runBlocking { env.repos().chapters.state(id, ChapterSource.File) })
    }
}
