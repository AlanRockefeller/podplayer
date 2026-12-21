/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.chapters

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.metadata.id3.ChapterFrame
import androidx.media3.extractor.metadata.id3.ChapterTocFrame
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.metadata.id3.UrlLinkFrame
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import us.dikarya.podplayer.core.data.logs.AppLog
import us.dikarya.podplayer.core.feed.chapters.ChapterLimits
import us.dikarya.podplayer.core.feed.chapters.ChapterRules
import us.dikarya.podplayer.core.feed.chapters.ChaptersResult
import us.dikarya.podplayer.core.feed.chapters.RawChapter
import us.dikarya.podplayer.core.model.ChapterProblem
import androidx.media3.extractor.metadata.Chapter as MediaChapter

/**
 * Chapters inside a downloaded file (M2-S1), read with Media3's own JVM extractors, as [us.dikarya.podplayer.core.jobs.download.AudioProbe]
 * reads durations: no platform media parser, nothing decoded. Media3 1.11 puts them in the audio format's metadata:
 * ID3 `CHAP` frames (with `CTOC` saying which are in the table of contents) from MP3 and AAC files, and from
 * MP4 files the QuickTime chapter track and Nero `chpl` chapters. Reading stops at the first audio sample.
 *
 * The file is hostile: an ID3 tag declaring more than [maxId3Bytes] is refused before an extractor allocates it,
 * reading stops after [maxBytesRead] bytes or [timeLimit], extractor failures (out-of-memory included, see
 * AudioProbe) are typed results, and the chapters go through the same [ChapterRules] as the feed's.
 */
@OptIn(markerClass = [UnstableApi::class])
class FileChapterReader(
    private val limits: ChapterLimits = ChapterLimits(),
    private val timeLimit: Duration = 10.seconds,
    private val maxBytesRead: Long = 64L * MIB,
    private val maxId3Bytes: Int = 16 * MIB,
    private val log: AppLog? = null,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    fun read(file: File): ChaptersResult {
        val deadline = nanoTime() + timeLimit.inWholeNanoseconds
        return try {
            RandomAccessFile(file, "r").use { raf -> read(raf, deadline) }
        } catch (_: TooSlow) {
            ChaptersResult.Rejected(ChapterProblem.TooSlow)
        } catch (_: ReadTooMuch) {
            ChaptersResult.Rejected(ChapterProblem.TooLarge)
        } catch (_: IOException) {
            ChaptersResult.Rejected(ChapterProblem.Malformed)
        } catch (_: RuntimeException) {
            // Extractors throw assorted runtime exceptions on hostile input; none of them is our bug.
            ChaptersResult.Rejected(ChapterProblem.Malformed)
        } catch (_: OutOfMemoryError) {
            log?.w(TAG, "A downloaded file declared a part too large for memory; its chapters were not read")
            ChaptersResult.Rejected(ChapterProblem.TooLarge)
        }
    }

    private fun read(raf: RandomAccessFile, deadline: Long): ChaptersResult {
        val length = raf.length()
        if (length == 0L) return ChaptersResult.Rejected(ChapterProblem.Malformed)
        if (id3TagBytes(raf) > maxId3Bytes) return ChaptersResult.Rejected(ChapterProblem.TooLarge)
        val budget = ReadBudget(maxBytesRead)
        val extractor = sniff(raf, length, deadline, budget) ?: return ChaptersResult.Rejected(ChapterProblem.Malformed)
        val output = Output()
        try {
            extractor.init(output)
            var input = inputAt(raf, 0, length, budget)
            val seek = PositionHolder()
            while (!output.audioStarted) {
                checkTime(deadline)
                val result = try {
                    extractor.read(input, seek)
                } catch (_: EOFException) {
                    Extractor.RESULT_END_OF_INPUT
                }
                when (result) {
                    Extractor.RESULT_CONTINUE -> Unit
                    Extractor.RESULT_SEEK -> {
                        if (seek.position !in 0..length) return ChaptersResult.Rejected(ChapterProblem.Malformed)
                        input = inputAt(raf, seek.position, length, budget)
                    }
                    else -> break
                }
            }
        } finally {
            extractor.release()
        }
        return ChapterRules.normalize(chaptersIn(output.metadata()), limits)
    }

    /** The size of an ID3v2 tag at the start of the file (header and footer included), or 0 when there is none. */
    private fun id3TagBytes(raf: RandomAccessFile): Long {
        val header = ByteArray(ID3_HEADER)
        raf.seek(0)
        if (raf.read(header) < ID3_HEADER) return 0
        if (header[0] != 'I'.code.toByte() || header[1] != 'D'.code.toByte() || header[2] != '3'.code.toByte()) return 0
        var size = 0L
        for (i in 6..9) size = (size shl 7) or (header[i].toLong() and 0x7F)
        val footer = if (header[5].toInt() and 0x10 != 0) ID3_HEADER else 0
        return ID3_HEADER + size + footer
    }

    /** The first extractor that recognises the file, or null. Each one gets a fresh input from the start. */
    private fun sniff(raf: RandomAccessFile, length: Long, deadline: Long, budget: ReadBudget): Extractor? {
        val candidates = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            // Chapter images are not decoded in M2; their bytes are skipped, not kept.
            .setDisableArtworkMetadata(true)
            .createExtractors()
        var chosen: Extractor? = null
        for (candidate in candidates) {
            if (chosen == null) {
                checkTime(deadline)
                val recognised = try {
                    candidate.sniff(inputAt(raf, 0, length, budget))
                } catch (_: IOException) {
                    false
                } catch (e: RuntimeException) {
                    if (e is TooSlow || e is ReadTooMuch) {
                        candidates.forEach { it.release() }
                        throw e
                    }
                    false
                } catch (e: OutOfMemoryError) {
                    candidates.forEach { it.release() }
                    throw e
                }
                if (recognised) {
                    chosen = candidate
                    continue
                }
            }
            candidate.release()
        }
        return chosen
    }

    private fun inputAt(raf: RandomAccessFile, position: Long, length: Long, budget: ReadBudget): ExtractorInput {
        raf.seek(position)
        val reader = DataReader { buffer, offset, count ->
            if (count == 0) {
                0
            } else {
                val read = raf.read(buffer, offset, count)
                if (read < 0) C.RESULT_END_OF_INPUT else read.also(budget::spend)
            }
        }
        return DefaultExtractorInput(reader, position, length)
    }

    private fun checkTime(deadline: Long) {
        if (nanoTime() - deadline > 0) throw TooSlow()
    }

    private class TooSlow : RuntimeException()

    private class ReadTooMuch : RuntimeException()

    private class ReadBudget(private val max: Long) {
        private var spent = 0L

        fun spend(bytes: Int) {
            spent += bytes
            if (spent > max) throw ReadTooMuch()
        }
    }

    /** Keeps each track's latest format; sample data is thrown away. */
    private class Output : ExtractorOutput {
        val tracks = mutableListOf<Track>()

        /** The first audio sample arrived: every format before it is final, chapters included. */
        var audioStarted = false

        inner class Track(val type: Int) : ForwardingTrackOutput(DiscardingTrackOutput()) {
            var format: Format? = null

            override fun format(format: Format) {
                this.format = format
            }

            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                if (type == C.TRACK_TYPE_AUDIO) audioStarted = true
                super.sampleMetadata(timeUs, flags, size, offset, cryptoData)
            }
        }

        override fun track(id: Int, type: Int): TrackOutput {
            if (tracks.size >= MAX_TRACKS) return DiscardingTrackOutput()
            return Track(type).also { tracks += it }
        }

        override fun endTracks() = Unit

        override fun seekMap(seekMap: SeekMap) = Unit

        /** Audio tracks' metadata first, then the others'. */
        fun metadata(): List<Metadata.Entry> = tracks.sortedBy { if (it.type == C.TRACK_TYPE_AUDIO) 0 else 1 }
            .mapNotNull { it.format?.metadata }
            .flatMap { metadata -> (0 until metadata.length()).map(metadata::get) }

        private companion object {
            const val MAX_TRACKS = 64
        }
    }

    companion object {
        private const val TAG = "Chapters"
        private const val MIB = 1024 * 1024
        private const val ID3_HEADER = 10

        /** The chapters among [entries], as the sources state them; [ChapterRules] checks them afterwards. */
        internal fun chaptersIn(entries: List<Metadata.Entry>): List<RawChapter> {
            val tocs = entries.filterIsInstance<ChapterTocFrame>()
            val listed = listedIds(tocs)
            return entries.filterIsInstance<MediaChapter>().map { chapter ->
                if (chapter is ChapterFrame) {
                    val subFrames = (0 until chapter.subFrameCount).map(chapter::getSubFrame)
                    RawChapter(
                        startMs = chapter.startTimeMs.toLong(),
                        endMs = chapter.endTimeMs.toLong(),
                        title = subFrames.filterIsInstance<TextInformationFrame>().firstOrNull { it.id == "TIT2" }?.values?.firstOrNull()
                            ?: chapter.title?.value,
                        url = subFrames.filterIsInstance<UrlLinkFrame>().firstOrNull()?.url,
                        toc = listed?.contains(chapter.chapterId) ?: true,
                    )
                } else {
                    RawChapter(
                        startMs = chapter.startTimeMs,
                        endMs = chapter.endTimeMs,
                        title = chapter.title?.value,
                        toc = !chapter.isHidden,
                    )
                }
            }
        }

        /**
         * The chapter ids a root table of contents reaches, through nested tables, or null when there is no root
         * table (then every chapter is listed). A table that names itself, directly or not, is visited once.
         */
        private fun listedIds(tocs: List<ChapterTocFrame>): Set<String>? {
            val root = tocs.firstOrNull { it.isRoot } ?: return null
            val byId = tocs.associateBy { it.elementId }
            val seen = mutableSetOf<String>()
            val ids = mutableSetOf<String>()
            val pending = ArrayDeque(listOf(root))
            while (pending.isNotEmpty()) {
                val toc = pending.removeFirst()
                if (!seen.add(toc.elementId)) continue
                for (child in toc.children) {
                    val nested = byId[child]
                    if (nested != null) pending += nested else ids += child
                }
            }
            return ids
        }
    }
}
