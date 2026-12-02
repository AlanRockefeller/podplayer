/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/**
 * Owner, 2026-12-01: "If we have partially downloaded an episode, can we play the partial download if we hit play,
 * and gracefully switch to streaming if we run out of downloaded audio?" The bytes on the phone are read first; the
 * rest comes from the server in the same read, from the exact byte where the file ends, and only if the server
 * confirms (`If-Range` answered with `206` from that byte) that it is still the same file.
 */
@RunWith(AndroidJUnit4::class)
class PartialFileDataSourceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val whole = ByteArray(1_000) { (it % 251).toByte() }
    private val spec = DataSpec(Uri.parse("https://media.example.com/a.mp3?token=secret"))

    private fun part(bytes: Int, total: Long? = whole.size.toLong(), ifRange: String = "\"v1\""): PartialDownload {
        val file = File(tmp.root, "a.mp3").apply { writeBytes(whole.copyOf(bytes)) }
        return PartialDownload(file, ifRange, total, bytesOnPhone = bytes.toLong())
    }

    @Test
    fun theFileIsReadFirstThenTheRestStreamsFromWhereItEnds() {
        val server = Server(whole)
        val source = PartialFileDataSource(part(400), server)
        assertEquals("the whole episode's length", 1_000, source.open(spec))
        assertArrayEquals(whole, drain(source))
        assertEquals("one request, for the rest only", 1, server.opened.size)
        val asked = server.opened.single()
        assertEquals(400, asked.position)
        assertEquals("\"v1\"", asked.httpRequestHeaders["If-Range"])
    }

    @Test
    fun theEndOfTheFileIsNeverTheEndOfTheEpisode() {
        val source = PartialFileDataSource(part(400), Server(whole))
        source.open(spec)
        var read = 0
        val buffer = ByteArray(64)
        while (read < 400) {
            val n = source.read(buffer, 0, buffer.size)
            assertTrue("no end of input inside the file", n != C.RESULT_END_OF_INPUT)
            read += n
        }
        assertTrue("the next read goes on past the file", source.read(buffer, 0, buffer.size) > 0)
    }

    @Test
    fun aSeekPastTheFileStreamsFromThere() {
        val server = Server(whole)
        val source = PartialFileDataSource(part(400), server)
        assertEquals(300, source.open(spec.subrange(700)))
        assertArrayEquals(whole.copyOfRange(700, 1_000), drain(source))
        assertEquals(700, server.opened.single().position)
    }

    @Test
    fun aSeekInsideTheFileNeedsNoNetworkUntilItRunsOut() {
        val server = Server(whole)
        val source = PartialFileDataSource(part(400), server)
        source.open(spec.subrange(100, 200))
        assertArrayEquals(whole.copyOfRange(100, 300), drain(source))
        assertTrue("never asked the server", server.opened.isEmpty())
    }

    @Test
    fun aChangedFileOnTheServerIsNeverSpliced() {
        // The server ignores If-Range because the file changed (new ads): a 200 with the whole new file.
        val server = Server(ByteArray(1_200) { 7 }, honoursIfRange = false)
        val source = PartialFileDataSource(part(400), server)
        source.open(spec)
        val error = assertThrows(IOException::class.java) { drain(source) }
        assertTrue(error is PartialDownloadMismatchException)
        assertFalse("never the URL, which may carry a token", "secret" in error.toString())
    }

    @Test
    fun aDifferentTotalLengthIsAChangedFile() {
        val server = Server(whole + ByteArray(10))
        val source = PartialFileDataSource(part(400), server)
        source.open(spec)
        assertThrows(PartialDownloadMismatchException::class.java) { drain(source) }
    }

    @Test
    fun bytesAddedByARunningDownloadAreReadFromTheFile() {
        val part = part(400)
        val server = Server(whole)
        val source = PartialFileDataSource(part, server)
        source.open(spec)
        val buffer = ByteArray(400)
        var read = 0
        while (read < 400) read += source.read(buffer, read, 400 - read)
        part.file.writeBytes(whole.copyOf(700))
        val rest = drain(source)
        assertArrayEquals(whole.copyOfRange(400, 1_000), rest)
        assertEquals("the stream starts where the grown file ends", 700, server.opened.single().position)
    }

    /** Codex review, PR #18: a download that finished while playing must not send a request past the end. */
    @Test
    fun aFileThatHoldsTheWholeEpisodeEndsWithoutTheNetwork() {
        val server = Server(whole)
        val source = PartialFileDataSource(part(1_000), server)
        source.open(spec)
        assertArrayEquals(whole, drain(source))
        assertTrue(server.opened.isEmpty())
    }

    /**
     * Codex review, PR #18: a download that starts over (the server's file changed) writes a new file. A reader
     * that is open keeps the old one to its end, then needs the server's If-Range confirmation; it never reads the
     * new file's bytes after the old ones.
     */
    @Test
    fun aRestartedDownloadsNewBytesAreNeverJoinedToTheOldOnes() {
        val part = part(400)
        val server = Server(whole)
        val source = PartialFileDataSource(part, server)
        source.open(spec)
        val buffer = ByteArray(200)
        var read = 0
        while (read < 200) read += source.read(buffer, read, 200 - read)
        // FileDownloadSink.truncate: a new file under the same name, then the new version's bytes.
        part.file.delete()
        part.file.writeBytes(ByteArray(900) { 9 })
        val rest = drain(source)
        assertArrayEquals(whole.copyOfRange(200, 1_000), rest)
        assertEquals("the old file to its end, then the server", 400, server.opened.single().position)
    }

    @Test
    fun aReplacedFileIsNotReadAfterASeek() {
        val part = part(400)
        part.file.delete()
        part.file.writeBytes(ByteArray(900) { 9 })
        val server = Server(whole)
        val source = PartialFileDataSource(part, server)
        source.open(spec.subrange(100))
        assertArrayEquals(whole.copyOfRange(100, 1_000), drain(source))
        assertEquals(100, server.opened.single().position)
    }

    /** CI, PR #18: the system may give the new file the old one's inode number; its bytes still give it away. */
    @Test
    fun aReplacedFileWithTheOldIdentityIsCaughtByItsBytes() {
        val original = part(400)
        original.file.delete()
        original.file.writeBytes(ByteArray(900) { 9 })
        val reused = original.copy(fileKey = fileKeyOf(original.file))
        val server = Server(whole)
        val source = PartialFileDataSource(reused, server)
        source.open(spec.subrange(100))
        assertArrayEquals(whole.copyOfRange(100, 1_000), drain(source))
        assertEquals(100, server.opened.single().position)
    }

    @Test
    fun aShorterFileIsADownloadThatStartedOver() {
        val part = part(400)
        part.file.writeBytes(whole.copyOf(300))
        val server = Server(whole)
        val source = PartialFileDataSource(part.copy(fileKey = fileKeyOf(part.file)), server)
        source.open(spec.subrange(100))
        assertArrayEquals(whole.copyOfRange(100, 1_000), drain(source))
        assertEquals(100, server.opened.single().position)
    }

    /** CodeRabbit review, PR #18: streamed from the start instead, the new file's own length counts, not the old one's. */
    @Test
    fun aReplacedFileStreamedFromTheStartPlaysToTheNewFilesEnd() {
        val part = part(400)
        part.file.delete()
        part.file.writeBytes(ByteArray(900) { 9 })
        val newer = ByteArray(1_200) { 5 }
        val source = PartialFileDataSource(part, Server(newer))
        assertEquals(1_200, source.open(spec))
        assertArrayEquals(newer, drain(source))
    }

    /**
     * CodeRabbit review, PR #18: with no known total, a file that already holds the whole episode reaches the
     * server's "nothing after this" answer (416, `bytes * /400`), which is the end, not a different file.
     */
    @Test
    fun theServerSayingTheFileEndsHereIsTheEnd() {
        val part = part(1_000, total = null)
        val server = object : DataSource by Server(whole) {
            override fun open(dataSpec: DataSpec): Long = 0
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = C.RESULT_END_OF_INPUT
            override fun getResponseHeaders(): Map<String, List<String>> = mapOf("content-range" to listOf("bytes */1000"))
        }
        val source = PartialFileDataSource(part, server)
        source.open(spec)
        assertArrayEquals(whole, drain(source))
    }

    /** Codex review, PR #18: a stream whose open failed is still closed. */
    @Test
    fun aStreamThatFailsToOpenIsStillClosed() {
        val server = object : DataSource by Server(whole) {
            var closed = false
            override fun open(dataSpec: DataSpec): Long = throw IOException("no network")
            override fun close() {
                closed = true
            }
        }
        val source = PartialFileDataSource(part(400), server)
        assertThrows(IOException::class.java) { source.open(spec.subrange(500)) }
        source.close()
        assertTrue(server.closed)
    }

    @Test
    fun anUnknownTotalLeavesTheLengthUnset() {
        val source = PartialFileDataSource(part(400, total = null), Server(whole))
        assertEquals(C.LENGTH_UNSET.toLong(), source.open(spec))
        assertArrayEquals(whole, drain(source))
    }

    @Test
    fun closingClosesTheStreamToo() {
        val server = Server(whole)
        val source = PartialFileDataSource(part(400), server)
        source.open(spec.subrange(500))
        source.close()
        assertTrue(server.closed)
        assertNull(source.uri)
    }

    private fun drain(source: DataSource): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(128)
        while (true) {
            val read = source.read(buffer, 0, buffer.size)
            if (read == C.RESULT_END_OF_INPUT) return out.toByteArray()
            out.write(buffer, 0, read)
        }
    }

    /** Answers ranges of [data] with 206 and Content-Range, like a server that supports If-Range. */
    private class Server(private val data: ByteArray, private val honoursIfRange: Boolean = true) : DataSource {
        val opened = mutableListOf<DataSpec>()
        var closed = false
        private var position = 0
        private var headers: Map<String, List<String>> = emptyMap()

        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun open(dataSpec: DataSpec): Long {
            opened += dataSpec
            closed = false
            val from = dataSpec.position.toInt()
            return if (honoursIfRange && from > 0) {
                position = from
                // OkHttp lower-cases header names in its multimap.
                headers = mapOf("content-range" to listOf("bytes $from-${data.size - 1}/${data.size}"))
                (data.size - from).toLong()
            } else {
                position = from // OkHttpDataSource skips to the position itself on a 200
                headers = emptyMap()
                (data.size - from).toLong()
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (position >= data.size) return C.RESULT_END_OF_INPUT
            val count = minOf(length, data.size - position)
            data.copyInto(buffer, offset, position, position + count)
            position += count
            return count
        }

        override fun getResponseHeaders(): Map<String, List<String>> = headers

        override fun getUri(): Uri? = null

        override fun close() {
            closed = true
        }
    }
}
