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
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.metadata.id3.ChapterFrame
import androidx.media3.extractor.metadata.id3.ChapterTocFrame
import androidx.media3.extractor.metadata.id3.Id3Decoder
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.metadata.id3.UrlLinkFrame
import java.io.ByteArrayOutputStream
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
import us.dikarya.podplayer.core.feed.chapters.Id3ChapterEnds
import us.dikarya.podplayer.core.feed.chapters.Id3ScanLimits
import us.dikarya.podplayer.core.feed.chapters.Id3ScanResult
import us.dikarya.podplayer.core.feed.chapters.OpenChapterEnd
import us.dikarya.podplayer.core.feed.chapters.ReadAt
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
 *
 * Review fixes (PR #31): an ADTS file's ID3 tag arrives as metadata samples and is decoded from them; a `CHAP` end
 * of 0xFFFFFFFF ("no end", which Media3 drops the chapter for) is found by [Id3ChapterEnds] first and shown to the
 * extractors as the chapter's start, so the chapter is kept with no end; the deadline is checked after the last read;
 * `CHAP` and `CTOC` frames nested too deeply are refused before Media3 decodes them (it calls itself for each level),
 * and a stack overflow while decoding is a malformed file, like any other extractor failure.
 */
@OptIn(markerClass = [UnstableApi::class])
class FileChapterReader(
    private val limits: ChapterLimits = ChapterLimits(),
    private val timeLimit: Duration = 10.seconds,
    private val maxBytesRead: Long = 64L * MIB,
    private val maxId3Bytes: Int = 16 * MIB,
    private val log: AppLog? = null,
    private val nanoTime: () -> Long = System::nanoTime,
    /** The extractors to try, fresh for each read (tests replace them). */
    private val extractors: () -> Array<Extractor> = ::defaultExtractors,
) {
    fun read(file: File): ChaptersResult {
        val deadline = nanoTime() + timeLimit.inWholeNanoseconds
        return try {
            RandomAccessFile(file, "r").use { raf -> read(raf, deadline) }
        } catch (_: TooSlow) {
            ChaptersResult.Rejected(ChapterProblem.TooSlow)
        } catch (_: ReadTooMuch) {
            ChaptersResult.Rejected(ChapterProblem.TooLarge)
        } catch (_: TooManyParts) {
            ChaptersResult.Rejected(ChapterProblem.TooMany)
        } catch (_: IOException) {
            ChaptersResult.Rejected(ChapterProblem.Malformed)
        } catch (_: RuntimeException) {
            // Extractors throw assorted runtime exceptions on hostile input; none of them is our bug.
            ChaptersResult.Rejected(ChapterProblem.Malformed)
        } catch (_: OutOfMemoryError) {
            log?.w(TAG, "A downloaded file declared a part too large for memory; its chapters were not read")
            ChaptersResult.Rejected(ChapterProblem.TooLarge)
        } catch (_: StackOverflowError) {
            // Media3's ID3 decoder calls itself for the frames inside a chapter. Id3ChapterEnds refuses a deep nest
            // first, but not one it can't see (unsynchronised, or in a second tag): still a typed result (PR #31).
            log?.w(TAG, "A downloaded file nested its chapter frames too deeply; its chapters were not read")
            ChaptersResult.Rejected(ChapterProblem.Malformed)
        }
    }

    private fun read(raf: RandomAccessFile, deadline: Long): ChaptersResult {
        val length = raf.length()
        if (length == 0L) return ChaptersResult.Rejected(ChapterProblem.Malformed)
        if (id3TagBytes(raf) > maxId3Bytes) return ChaptersResult.Rejected(ChapterProblem.TooLarge)
        val budget = ReadBudget(maxBytesRead)
        val scanLimits = Id3ScanLimits(maxEnds = limits.maxChapters)
        val openEnds = when (val scan = Id3ChapterEnds.scan(readAt(raf, budget), scanLimits, timeUp = { nanoTime() - deadline > 0 })) {
            is Id3ScanResult.Found -> Overlay(scan.ends)
            is Id3ScanResult.Rejected -> return ChaptersResult.Rejected(scan.problem)
        }
        val extractor = sniff(raf, length, deadline, budget, openEnds) ?: return ChaptersResult.Rejected(ChapterProblem.Malformed)
        val output = Output(maxId3Bytes)
        try {
            extractor.init(output)
            var input = inputAt(raf, 0, length, budget, openEnds)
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
                        input = inputAt(raf, seek.position, length, budget, openEnds)
                    }
                    else -> break
                }
            }
        } finally {
            extractor.release()
        }
        // The last read may have run past the deadline: checked before anything is accepted (CodeRabbit, PR #31).
        checkTime(deadline)
        val result = ChapterRules.normalize(chaptersIn(output.metadata()), limits)
        checkTime(deadline)
        return result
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
    private fun sniff(raf: RandomAccessFile, length: Long, deadline: Long, budget: ReadBudget, openEnds: Overlay): Extractor? {
        val candidates = extractors()
        var chosen: Extractor? = null
        for (candidate in candidates) {
            if (chosen == null) {
                checkTime(deadline)
                val recognised = try {
                    candidate.sniff(inputAt(raf, 0, length, budget, openEnds))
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
                } catch (e: StackOverflowError) {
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

    private fun inputAt(raf: RandomAccessFile, position: Long, length: Long, budget: ReadBudget, openEnds: Overlay): ExtractorInput {
        raf.seek(position)
        val reader = DataReader { buffer, offset, count ->
            if (count == 0) {
                0
            } else {
                val at = raf.filePointer
                val read = raf.read(buffer, offset, count)
                if (read < 0) {
                    C.RESULT_END_OF_INPUT
                } else {
                    budget.spend(read)
                    openEnds.apply(at, buffer, offset, read)
                    read
                }
            }
        }
        return DefaultExtractorInput(reader, position, length)
    }

    /** The file for [Id3ChapterEnds]: plain reads, counted in [budget] like the extractors'. */
    private fun readAt(raf: RandomAccessFile, budget: ReadBudget) = ReadAt { position, into, count ->
        raf.seek(position)
        var got = 0
        while (got < count) {
            val read = raf.read(into, got, count - got)
            if (read < 0) break
            got += read
        }
        budget.spend(got)
        got
    }

    /**
     * What the extractors see in place of each open chapter end (0xFFFFFFFF, which Media3 reads as an end before the
     * start and drops the chapter for): the chapter's start, so the frame is kept and [ChapterRules] then treats the
     * end as unknown. Only those four bytes per chapter differ from the file.
     */
    private class Overlay(private val ends: List<OpenChapterEnd>) {
        private val last = ends.maxOfOrNull { it.position + 4 } ?: 0L

        fun apply(at: Long, buffer: ByteArray, offset: Int, count: Int) {
            if (at >= last) return
            for (end in ends) {
                for (i in 0 until 4) {
                    val index = end.position + i - at
                    if (index in 0 until count) buffer[offset + index.toInt()] = (end.startMs ushr (24 - 8 * i)).toByte()
                }
            }
        }
    }

    private fun checkTime(deadline: Long) {
        if (nanoTime() - deadline > 0) throw TooSlow()
    }

    private class TooSlow : RuntimeException()

    private class ReadTooMuch : RuntimeException()

    private class TooManyParts : RuntimeException()

    private class ReadBudget(private val max: Long) {
        private var spent = 0L

        fun spend(bytes: Int) {
            spent += bytes
            if (spent > max) throw ReadTooMuch()
        }
    }

    /**
     * Keeps each track's latest format and throws sample data away, except ID3 samples: Media3's ADTS reader hands an
     * AAC file's ID3 tag to a metadata track's samples, not to the audio format (CodeRabbit review, PR #31). Those
     * are kept, at most [maxId3Bytes] in all and [MAX_ID3_SAMPLES] of them, and decoded with Media3's ID3 decoder
     * (pictures skipped), as the MP3 extractor decodes a tag.
     */
    private class Output(private val maxId3Bytes: Int) : ExtractorOutput {
        val tracks = mutableListOf<Track>()

        /** The first audio sample arrived: every format before it is final, chapters included. */
        var audioStarted = false

        private val id3Entries = mutableListOf<Metadata.Entry>()
        private var id3Bytes = 0L
        private var id3Samples = 0

        inner class Track(val type: Int) : TrackOutput {
            var format: Format? = null
            private val discard = DiscardingTrackOutput()
            private val pending = ByteArrayOutputStream()

            private val keepsSamples: Boolean get() = format?.sampleMimeType == MimeTypes.APPLICATION_ID3

            override fun format(format: Format) {
                this.format = format
            }

            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
                if (!keepsSamples) return discard.sampleData(input, length, allowEndOfInput, sampleDataPart)
                val chunk = ByteArray(minOf(length, CHUNK))
                spend(chunk.size)
                val read = input.read(chunk, 0, chunk.size)
                if (read == C.RESULT_END_OF_INPUT) {
                    if (allowEndOfInput) return read
                    throw EOFException()
                }
                pending.write(chunk, 0, read)
                return read
            }

            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                if (!keepsSamples) return discard.sampleData(data, length, sampleDataPart)
                spend(length)
                pending.write(data.data, data.position, length)
                data.skipBytes(length)
            }

            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                if (type == C.TRACK_TYPE_AUDIO) audioStarted = true
                if (!keepsSamples) return
                // The sample is the [size] bytes that end [offset] bytes before the last one written.
                val bytes = pending.toByteArray()
                pending.reset()
                val end = bytes.size - offset
                val start = end - size
                if (offset < 0 || size < 0 || start < 0) return
                pending.write(bytes, end, offset)
                if (++id3Samples > MAX_ID3_SAMPLES) throw TooManyParts()
                val sample = if (start == 0) bytes else bytes.copyOfRange(start, end)
                val metadata = Id3Decoder(Id3Decoder.NO_ARTWORK_PREDICATE).decode(sample, size) ?: return
                for (i in 0 until metadata.length()) id3Entries += metadata[i]
            }

            private fun spend(bytes: Int) {
                id3Bytes += bytes
                if (id3Bytes > maxId3Bytes) throw ReadTooMuch()
            }
        }

        override fun track(id: Int, type: Int): TrackOutput {
            if (tracks.size >= MAX_TRACKS) return DiscardingTrackOutput()
            return Track(type).also { tracks += it }
        }

        override fun endTracks() = Unit

        override fun seekMap(seekMap: SeekMap) = Unit

        /** Audio tracks' metadata first, then the others', then the ID3 samples'. */
        fun metadata(): List<Metadata.Entry> = tracks.sortedBy { if (it.type == C.TRACK_TYPE_AUDIO) 0 else 1 }
            .mapNotNull { it.format?.metadata }
            .flatMap { metadata -> (0 until metadata.length()).map(metadata::get) } + id3Entries

        private companion object {
            const val MAX_TRACKS = 64

            /** A file has one ID3 tag before its audio, sometimes two. */
            const val MAX_ID3_SAMPLES = 8
            const val CHUNK = 64 * 1024
        }
    }

    companion object {
        private const val TAG = "Chapters"
        private const val MIB = 1024 * 1024
        private const val ID3_HEADER = 10

        private fun defaultExtractors(): Array<Extractor> = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            // Chapter images are not decoded in M2; their bytes are skipped, not kept.
            .setDisableArtworkMetadata(true)
            .createExtractors()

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
