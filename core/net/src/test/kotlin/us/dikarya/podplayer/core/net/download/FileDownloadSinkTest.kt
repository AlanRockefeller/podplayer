/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.net.download

import java.io.RandomAccessFile
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class FileDownloadSinkTest {
    /**
     * Codex review, PR #18: playback may be reading a part-download while its download starts over (the server's
     * file changed). Starting over makes a new file, so the reader keeps the old bytes and never gets the new
     * version's bytes in the middle of the old ones.
     */
    @Test
    fun startingOverLeavesAnOpenReaderOnTheOldBytes() {
        val file = createTempDirectory().resolve("a.mp3").toFile()
        val sink = FileDownloadSink(file)
        sink.write(ByteArray(100) { 1 }, 0, 100)
        sink.close()
        RandomAccessFile(file, "r").use { reader ->
            sink.truncate()
            assertEquals(0, sink.length())
            sink.write(ByteArray(300) { 2 }, 0, 300)
            sink.close()
            val old = ByteArray(100)
            reader.readFully(old)
            assertArrayEquals(ByteArray(100) { 1 }, old)
            assertEquals(-1, reader.read())
        }
        assertEquals(300, file.length())
    }
}
