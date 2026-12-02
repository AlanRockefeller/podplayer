/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

@file:OptIn(UnstableApi::class)

package us.dikarya.podplayer.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.io.RandomAccessFile
import us.dikarya.podplayer.core.net.download.ContentRange

/**
 * The server's answer shows its file is not the one the part-download came from (it changed, or it ignored
 * `If-Range`), so the two can't be joined. Final: asking again gets the same answer. The message never holds the
 * URL, which may carry a private token.
 */
class PartialDownloadMismatchException(why: String) : IOException("The part-download can't be joined to the stream: $why")

/**
 * Plays a part-downloaded episode (owner, 2026-12-01: "play the partial download if we hit play, and gracefully
 * switch to streaming if we run out of downloaded audio"). Bytes the phone has are read from [part]'s file; from the
 * first byte it doesn't have, the same read carries on from [stream] with a range request, so the player sees one
 * unbroken file and nothing is heard at the join.
 *
 * The rest is only used when the server proves it is the same file: the request carries the download's validator
 * in `If-Range`, and the answer must be a `206` whose `Content-Range` starts at that byte (and, when both are known,
 * has the same total). Anything else is a [PartialDownloadMismatchException] before a single byte of it is read; the
 * engine then plays the plain stream instead. The end of the file is never reported as the end of the episode.
 *
 * A download still running adds bytes to the file; they are read from the file too, as far as it has got when the
 * reader reaches its end. [stream] is the gated HTTP source (`OkHttpDataSource` through [WholeBodyDataSource]).
 */
internal class PartialFileDataSource(private val part: PartialDownload, private val stream: DataSource) : DataSource {
    private var spec: DataSpec? = null
    private var file: RandomAccessFile? = null
    private var streaming = false

    /** The next byte's offset in the episode. */
    private var position = 0L

    /** Bytes still wanted by this open, or [C.LENGTH_UNSET]. */
    private var remaining = C.LENGTH_UNSET.toLong()

    /** The episode's length for this open: the download's, unless the stream replaced the file from the start. */
    private var total: Long? = part.totalBytes

    // Only network transfers are reported, so the player's bandwidth estimate measures the network, not the disk.
    override fun addTransferListener(transferListener: TransferListener) = stream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        position = dataSpec.position
        remaining = dataSpec.length
        total = part.totalBytes
        // Only the file this item was made with: a download that started over wrote another version's bytes into
        // a new file (FileDownloadSink.truncate). An open reader stays on its own file whatever happens to the name.
        if (part.isSameFile() && position < part.file.length()) {
            file = RandomAccessFile(part.file, "r").also { it.seek(position) }
        } else if (!complete()) {
            val streamed = openStream()
            if (position == 0L) {
                // Plain streaming of whatever the server has now: its length, not the download's (CodeRabbit, PR #18).
                total = null
                return if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else streamed
            }
        }
        val known = total
        return when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            known != null && known > position -> known - position
            else -> C.LENGTH_UNSET.toLong()
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L || complete()) return C.RESULT_END_OF_INPUT
        val wanted = if (remaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), remaining).toInt()
        val local = file
        if (local != null) {
            val read = local.read(buffer, offset, wanted)
            if (read > 0) return advance(read)
            // The end of what the phone has (a running download may have added more since the last read: the read
            // above would have returned it). A download that finished meanwhile has the whole episode; otherwise
            // the rest comes from the server (Codex review, PR #18).
            local.close()
            file = null
            if (complete()) return C.RESULT_END_OF_INPUT
            openStream()
        }
        if (!streaming) return C.RESULT_END_OF_INPUT
        val read = stream.read(buffer, offset, wanted)
        return if (read == C.RESULT_END_OF_INPUT) read else advance(read)
    }

    /** Every byte of the episode, as far as its known length goes, has been read. */
    private fun complete(): Boolean = total.let { it != null && position >= it }

    private fun advance(read: Int): Int {
        position += read
        if (remaining != C.LENGTH_UNSET.toLong()) remaining -= read
        return read
    }

    /** Opens the stream at [position]; returns the length it announced. */
    private fun openStream(): Long {
        val from = position
        val original = spec ?: throw IOException("not open")
        val request = original.buildUpon()
            .setPosition(from)
            .setLength(remaining)
            .setHttpRequestHeaders(original.httpRequestHeaders + ("If-Range" to part.ifRange))
            .build()
        // Set first: a failed open still needs its close (Codex review, PR #18).
        streaming = true
        val length = stream.open(request)
        // From the very start, any answer is the whole file: there is nothing to join.
        if (from == 0L) return length
        val header = stream.responseHeaders.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }?.value?.firstOrNull()
        val range = ContentRange.parse(header)
        val why = when {
            // 416 "bytes */N" with N here: the file ends where the phone's copy does (CodeRabbit, PR #18).
            range != null && range.first == null && range.total == from -> null
            range == null -> "the server sent the whole file, not the rest from byte $from"
            range.first != from -> "the server sent bytes from ${range.first}, not $from"
            range.total != null && part.totalBytes != null && range.total != part.totalBytes ->
                "the server's file is ${range.total} bytes, the download's ${part.totalBytes}"
            else -> null
        }
        if (why != null) {
            closeStream()
            throw PartialDownloadMismatchException(why)
        }
        return length
    }

    override fun getUri(): Uri? = spec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = if (streaming) stream.responseHeaders else emptyMap()

    override fun close() {
        spec = null
        try {
            file?.close()
        } finally {
            file = null
            closeStream()
        }
    }

    private fun closeStream() {
        if (!streaming) return
        streaming = false
        stream.close()
    }

    class Factory(private val part: PartialDownload, private val stream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = PartialFileDataSource(part, stream.createDataSource())
    }
}
