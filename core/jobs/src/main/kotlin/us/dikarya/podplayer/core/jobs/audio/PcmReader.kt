/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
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
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import us.dikarya.podplayer.core.data.logs.AppLog
import us.dikarya.podplayer.core.model.DecodeProblem

/** Where decoded PCM goes: interleaved floats in -1..1. [format] comes first, and again if the decoder changes it. */
interface PcmSink {
    fun format(sampleRate: Int, channels: Int)

    /** [frames] frames of [samples] (the array is reused after the call). */
    fun pcm(samples: FloatArray, frames: Int)

    /**
     * As [pcm], with the file time of the block's first frame in microseconds, from the samples' presentation
     * timestamps (M2-S6 review): a gap in the file's timestamps is a jump between blocks, never inside one. Block times
     * only move forward and each block starts at or after the end of the one before. A sink that needs times overrides
     * this; the reader calls only this one.
     */
    fun pcm(samples: FloatArray, frames: Int, startUs: Long) = pcm(samples, frames)

    /** The whole file was decoded (not called after a failure). */
    fun end() = Unit
}

/** M2.md's limits: bytes read, one compressed sample's size, decoded duration, wall time, and a decoder that stops. */
data class PcmLimits(
    val maxBytes: Long = 2L * 1024 * 1024 * 1024,
    val maxSampleBytes: Int = 1024 * 1024,
    val maxDurationUs: Long = 12L * 3600 * 1_000_000,
    val timeLimit: Duration = 20.minutes,
    /** No input taken and no output given for this long: the decoder is stuck. */
    val stallLimit: Duration = 10.seconds,
    /**
     * Compressed samples held between the extractor and the decoder. Reading pauses at half of each (at most
     * [PcmReader]'s read-ahead), but one extractor read can commit many samples (a laced Matroska block holds up to
     * 256), so these are hard limits, checked before each sample is copied.
     */
    val maxQueuedBytes: Long = 8L * 1024 * 1024,
    val maxQueuedSamples: Int = 1024,
)

sealed interface PcmResult {
    /** Decoded to the end. [sampleRate] and [channels] are the last format; [peakHeapBytes] is approximate. */
    data class Done(
        val sampleRate: Int,
        val channels: Int,
        val frames: Long,
        val durationMs: Long,
        val decoder: String,
        val bytesRead: Long,
        val wallMs: Long,
        val peakHeapBytes: Long,
        /** Where the audio handed to the sink starts in the file (0 unless a window was asked for). */
        val startUs: Long = 0,
    ) : PcmResult

    data class Failed(val problem: DecodeProblem, val decoder: String? = null, val wallMs: Long = 0) : PcmResult
}

/**
 * Decodes a downloaded file to float PCM (M2-S2): Media3's JVM extractors read the container (driven directly, like
 * `AudioProbe`, never the platform's extractor), and the first audio track's samples go to a [PcmDecoder] (the platform's
 * codecs through Media3, or raw PCM). Output keeps the source's channels and rate and is streamed to a [PcmSink] in
 * blocks of [BLOCK_FRAMES] frames, so memory stays flat however long the file is.
 *
 * The file is hostile input: every failure, including codec exceptions, out-of-memory and stack overflow, is a
 * [PcmResult.Failed], never an exception. A file damaged part-way gives the audio before the damage; one that gives no
 * audio at all is a failure too, so it is never taken for silence.
 */
@OptIn(markerClass = [UnstableApi::class])
class PcmReader(
    private val limits: PcmLimits = PcmLimits(),
    private val decoders: PcmDecoders = PcmDecoders.Platform,
    private val nanoTime: () -> Long = System::nanoTime,
    private val heapUsed: () -> Long = { Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() } },
    private val log: AppLog? = null,
) {
    /**
     * Decodes [file] into [sink]. With a window ([startUs] to [endUs], M2-S6's "Mark ad sound"), only that part reaches
     * the sink: the reader seeks to it through the container's seek map when it has one (MP3s without a seek table use
     * constant-bitrate seeking), else decodes from the start and drops what comes before, and stops at [endUs]. Times
     * come from the decoded audio's own presentation timestamps, gaps included (a window inside a gap starts where the
     * audio after it does), so they are as exact as the file's seek map (frames for WAV and MP4, about a frame for
     * constant-bitrate MP3).
     */
    fun read(
        file: File,
        sink: PcmSink,
        cancelled: () -> Boolean = { false },
        startUs: Long = 0,
        endUs: Long = Long.MAX_VALUE,
    ): PcmResult {
        val start = nanoTime()
        val run = Run(sink, cancelled, start, startUs.coerceAtLeast(0), endUs)
        fun failed(problem: DecodeProblem) = PcmResult.Failed(problem, run.decoder?.name, (nanoTime() - start) / 1_000_000)
        return try {
            RandomAccessFile(file, "r").use { raf -> run.read(raf) }
        } catch (stop: Stop) {
            failed(stop.problem)
        } catch (e: DecoderFailure) {
            log?.w(TAG, "Decoder failed: ${e.message}")
            failed(DecodeProblem.DecoderFailed)
        } catch (_: IOException) {
            failed(DecodeProblem.Unreadable)
        } catch (_: OutOfMemoryError) {
            log?.w(TAG, "A file asked for more memory than the app has; it wasn't decoded (${file.length()} bytes)")
            failed(DecodeProblem.OutOfMemory)
        } catch (_: StackOverflowError) {
            failed(DecodeProblem.Unrecognized)
        } catch (_: RuntimeException) {
            failed(DecodeProblem.Unrecognized)
        } finally {
            run.release()
        }
    }

    private class Stop(val problem: DecodeProblem) : RuntimeException(null, null, false, false)

    /** The window's end was reached: a normal end, not a failure. */
    private class WindowEnd : RuntimeException(null, null, false, false)

    private class Sample(val data: ByteArray, val timeUs: Long)

    private inner class Run(
        private val sink: PcmSink,
        private val cancelled: () -> Boolean,
        private val start: Long,
        private val windowStartUs: Long,
        private val windowEndUs: Long,
    ) {
        private val deadline = start + limits.timeLimit.inWholeNanoseconds
        var decoder: PcmDecoder? = null

        /** Bytes the extractors took (not what was read ahead of them into [fileBuffer]). */
        private var bytesRead = 0L

        /** Bytes read from the file, those the extractors never took included: what the limit is on. */
        private var fileBytesRead = 0L

        /** The file is read in pieces of this size: an extractor asks for a few bytes at a time. */
        private val fileBuffer = ByteArray(FILE_BUFFER_BYTES)
        private var fileBufferAt = 0
        private var fileBufferEnd = 0
        private var frames = 0L
        private var durationUs = 0.0
        private var sampleRate = 0
        private var channels = 0
        private var blocks = 0
        private val windowed = windowStartUs > 0 || windowEndUs != Long.MAX_VALUE

        /** A sample went to the decoder since the last seek (then seeking to the window is too late). */
        private var fed = false
        private var deliveredStartUs: Long? = null
        private var seekTried = false
        private val heapBaseline = heapUsed()
        private var peakHeap = 0L
        private val output = Output()
        private val converter = PcmConverter(
            BLOCK_FRAMES,
            onFormat = { f ->
                if (f.channels !in 1..MAX_CHANNELS || f.sampleRate !in MIN_RATE..MAX_RATE) {
                    throw DecoderFailure("decoder output ${f.channels} channels at ${f.sampleRate} Hz")
                }
                sampleRate = f.sampleRate
                channels = f.channels
                sink.format(f.sampleRate, f.channels)
            },
            onBlock = { block, n, startUs ->
                val us = n * 1_000_000.0 / sampleRate
                if (durationUs + us > limits.maxDurationUs) throw Stop(DecodeProblem.TooLong)
                durationUs += us
                if (windowed) deliverWindowed(block, n, us, startUs) else deliver(block, n, startUs)
                if (++blocks % HEAP_SAMPLE_EVERY == 0) samplePeakHeap()
            },
            // A timestamp can't place audio past the longest file accepted: hostile ones stay bounded.
            maxTimeUs = limits.maxDurationUs,
        )
        private val pcmOut: (ByteBuffer, PcmFormat, Long) -> Unit = converter::accept

        private fun deliver(block: FloatArray, n: Int, startUs: Long) {
            frames += n
            sink.pcm(block, n, startUs)
        }

        /**
         * The part of a block inside the window. [startUs] is the block's file time from the decoded audio's timestamps
         * (CodeRabbit, PR 36: adding up decoded durations put everything after a gap too early).
         */
        private fun deliverWindowed(block: FloatArray, n: Int, us: Double, startUs: Long) {
            val blockStart = startUs.toDouble()
            val blockEnd = blockStart + us
            if (blockStart >= windowEndUs) throw WindowEnd()
            if (blockEnd <= windowStartUs) return
            val from = if (blockStart < windowStartUs) Math.ceil((windowStartUs - blockStart) * sampleRate / 1_000_000.0).toInt().coerceIn(0, n) else 0
            val to = if (blockEnd > windowEndUs) Math.ceil((windowEndUs - blockStart) * sampleRate / 1_000_000.0).toInt().coerceIn(from, n) else n
            if (deliveredStartUs == null && to > from) deliveredStartUs = Math.round(blockStart + from * 1_000_000.0 / sampleRate)
            if (from == 0 && to == n) {
                deliver(block, n, startUs)
            } else if (to > from) {
                deliver(block.copyOfRange(from * channels, to * channels), to - from, Math.round(blockStart + from * 1_000_000.0 / sampleRate))
            }
            if (blockEnd >= windowEndUs) throw WindowEnd()
        }

        fun read(raf: RandomAccessFile): PcmResult {
            val length = raf.length()
            if (length == 0L) throw Stop(DecodeProblem.Unrecognized)
            if (length > limits.maxBytes) throw Stop(DecodeProblem.TooLarge)
            val (extractor, input) = sniff(raf, length) ?: throw Stop(DecodeProblem.Unrecognized)
            try {
                extractor.init(output)
                decodeAll(extractor, input, raf, length)
                converter.flush()
                // Asked for the whole file (a window may well hold nothing) and nothing came out: not silence.
                if (!windowed && frames == 0L) throw Stop(if (fed) DecodeProblem.DecoderFailed else DecodeProblem.Unrecognized)
            } catch (_: WindowEnd) {
                // The window is complete; the rest of the file isn't needed.
            } finally {
                extractor.release()
            }
            samplePeakHeap()
            sink.end()
            return PcmResult.Done(
                sampleRate = sampleRate,
                channels = channels,
                frames = frames,
                durationMs = Math.round(durationUs / 1000),
                decoder = decoder?.name ?: "none",
                bytesRead = bytesRead,
                wallMs = (nanoTime() - start) / 1_000_000,
                peakHeapBytes = peakHeap,
                startUs = deliveredStartUs ?: windowStartUs,
            )
        }

        private fun decodeAll(extractor: Extractor, sniffed: ExtractorInput, raf: RandomAccessFile, length: Long) {
            var input = sniffed
            val seek = PositionHolder()
            var extractorEnded = false
            var endQueued = false
            var lastProgress = nanoTime()
            var idle = 0L
            while (true) {
                checkStopped()
                var progressed = false
                // As much as is read ahead before each turn of the decoder: asking it for room and output costs far more
                // than reading a frame (phone check, 2026-12-23).
                while (!extractorEnded && output.wantsMore()) {
                    if (progressed) checkStopped()
                    val result = try {
                        extractor.read(input, seek)
                    } catch (stop: Stop) {
                        throw stop
                    } catch (_: EOFException) {
                        Extractor.RESULT_END_OF_INPUT
                    } catch (e: IOException) {
                        // ParserException and friends: damaged from here on. Keep what came before, if anything did.
                        if (frames == 0L && output.queued() == 0) throw Stop(DecodeProblem.Unrecognized)
                        Extractor.RESULT_END_OF_INPUT
                    }
                    progressed = true
                    when (result) {
                        Extractor.RESULT_CONTINUE -> Unit
                        Extractor.RESULT_SEEK -> {
                            if (seek.position !in 0..length) throw Stop(DecodeProblem.Unrecognized)
                            input = inputAt(raf, seek.position, length)
                        }
                        else -> extractorEnded = true
                    }
                    if (!seekTried && windowStartUs > 0 && !extractorEnded) {
                        seekToWindow(extractor, length)?.let { position -> input = inputAt(raf, position, length) }
                    }
                }
                val d = decoder ?: run {
                    val format = output.audioFormat
                    if (format == null) {
                        if (extractorEnded) throw Stop(if (output.sawTracks) DecodeProblem.NotAudio else DecodeProblem.Unrecognized)
                        return@run null
                    }
                    if (format.channelCount != Format.NO_VALUE && format.channelCount !in 1..MAX_CHANNELS) throw Stop(DecodeProblem.Unrecognized)
                    if (format.sampleRate != Format.NO_VALUE && format.sampleRate !in MIN_RATE..MAX_RATE) throw Stop(DecodeProblem.Unrecognized)
                    if (output.encrypted) throw Stop(DecodeProblem.NoDecoder)
                    (decoders.create(format, limits.maxSampleBytes) ?: throw Stop(DecodeProblem.NoDecoder)).also { decoder = it }
                }
                if (d == null) {
                    if (!progressed) throw Stop(DecodeProblem.Unrecognized)
                    continue
                }
                while (true) {
                    val sample = output.peek() ?: break
                    if (!d.queueInput(sample.data, sample.data.size, sample.timeUs)) break
                    fed = true
                    output.pop()
                    progressed = true
                }
                if (extractorEnded && output.queued() == 0 && !endQueued && d.queueEndOfStream()) {
                    endQueued = true
                    progressed = true
                }
                val drained = d.drain(pcmOut)
                if (drained and PcmDecoder.DRAINED_END != 0) return
                if (drained != 0) progressed = true
                if (progressed) {
                    lastProgress = nanoTime()
                    idle = 0
                } else {
                    if (nanoTime() - lastProgress > limits.stallLimit.inWholeNanoseconds) throw DecoderFailure("decoder stopped answering")
                    idle = (idle + 1).coerceAtMost(MAX_IDLE_MS)
                    Thread.sleep(idle)
                }
            }
        }

        private fun checkStopped() {
            if (nanoTime() - deadline > 0) throw Stop(DecodeProblem.TooSlow)
            if (cancelled()) throw Stop(DecodeProblem.Cancelled)
        }

        /**
         * Once the container has given its seek map: moves the extractor to the last seek point at or before the window's
         * start and returns the byte position to read from, or null to decode from the start and drop what comes before
         * (no seek map yet, not seekable, or audio already decoded). Tried once.
         */
        private fun seekToWindow(extractor: Extractor, length: Long): Long? {
            val map = output.seekMap ?: return null
            seekTried = true
            if (!map.isSeekable || frames > 0 || fed) return null
            val point = map.getSeekPoints(windowStartUs).first
            if (point.position !in 0..length || point.timeUs < 0 || point.timeUs > windowStartUs) return null
            extractor.seek(point.position, point.timeUs)
            output.clear()
            decoder?.release()
            decoder = null
            return point.position
        }

        /**
         * The first extractor that recognises the file, with the input it sniffed, or null. Each candidate gets a fresh
         * input from the start, and the chosen one must go on with its own: sniffing may move the input (Media3's MP3
         * extractor skips the ID3 tag) and the extractor remembers that it did. Given a new input from byte 0 it took the
         * tag for audio, or found no audio at all behind a tag over 128 KiB.
         */
        private fun sniff(raf: RandomAccessFile, length: Long): Pair<Extractor, ExtractorInput>? {
            // Constant-bitrate seeking gives MP3s without a seek table a seek map, so a window needn't decode from the start.
            val candidates = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true).createExtractors()
            var chosen: Extractor? = null
            var chosenInput: ExtractorInput? = null
            try {
                for (candidate in candidates) {
                    if (chosen != null) break
                    if (nanoTime() - deadline > 0) throw Stop(DecodeProblem.TooSlow)
                    val input = inputAt(raf, 0, length)
                    val recognised = try {
                        candidate.sniff(input)
                    } catch (stop: Stop) {
                        // Our own limits (bytes read) end the whole read, not just this candidate.
                        throw stop
                    } catch (_: IOException) {
                        false
                    } catch (_: RuntimeException) {
                        false
                    }
                    if (recognised) {
                        chosen = candidate
                        chosenInput = input
                    }
                }
            } finally {
                candidates.forEach { if (it !== chosen) it.release() }
            }
            val input = chosenInput ?: return null
            input.resetPeekPosition()
            return chosen?.let { it to input }
        }

        private fun inputAt(raf: RandomAccessFile, position: Long, length: Long): ExtractorInput {
            raf.seek(position)
            // Only the newest input is read (each candidate's sniffing ends before the next one's), so they share this.
            fileBufferAt = 0
            fileBufferEnd = 0
            val reader = DataReader { buffer, offset, count ->
                if (count == 0) return@DataReader 0
                if (fileBufferAt == fileBufferEnd) {
                    fileBufferAt = 0
                    fileBufferEnd = raf.read(fileBuffer).coerceAtLeast(0)
                    if (fileBufferEnd == 0) return@DataReader C.RESULT_END_OF_INPUT
                    fileBytesRead += fileBufferEnd
                    if (fileBytesRead > limits.maxBytes) throw Stop(DecodeProblem.TooLarge)
                }
                val n = minOf(count, fileBufferEnd - fileBufferAt)
                fileBuffer.copyInto(buffer, offset, fileBufferAt, fileBufferAt + n)
                fileBufferAt += n
                bytesRead += n
                n
            }
            return DefaultExtractorInput(reader, position, length)
        }

        private fun samplePeakHeap() {
            val used = heapUsed() - heapBaseline
            if (used > peakHeap) peakHeap = used
        }

        fun release() {
            decoder?.release()
        }

        /** Collects the first audio track's samples; every other track is skipped. */
        private inner class Output : ExtractorOutput {
            var audioFormat: Format? = null
            var sawTracks = false
            var encrypted = false
            var seekMap: SeekMap? = null
            private var audio: AudioTrack? = null
            private val samples = ArrayDeque<Sample>()
            private var queuedBytes = 0L

            fun wantsMore(): Boolean =
                samples.size < minOf(READ_AHEAD_SAMPLES, limits.maxQueuedSamples / 2) &&
                    queuedBytes < minOf(READ_AHEAD_BYTES, limits.maxQueuedBytes / 2)

            fun queued(): Int = samples.size

            fun peek(): Sample? = samples.firstOrNull()

            fun pop() {
                queuedBytes -= samples.removeFirst().data.size
            }

            /** After a seek: samples read before it are dropped. */
            fun clear() {
                samples.clear()
                queuedBytes = 0
                audio?.reset()
            }

            override fun track(id: Int, type: Int): TrackOutput {
                sawTracks = true
                if (type == C.TRACK_TYPE_AUDIO && audio == null) return AudioTrack().also { audio = it }
                return DiscardingTrackOutput()
            }

            override fun endTracks() = Unit

            override fun seekMap(seekMap: SeekMap) {
                this.seekMap = seekMap
            }

            /** Sample bytes arrive first, then the sample's metadata names the last `size` bytes before `offset`. */
            inner class AudioTrack : TrackOutput {
                private var pending = ByteArray(64 * 1024)
                private var pendingSize = 0

                fun reset() {
                    pendingSize = 0
                }

                override fun format(format: Format) {
                    if (audioFormat == null) audioFormat = format
                }

                override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
                    ensureRoom(length)
                    val n = input.read(pending, pendingSize, length)
                    if (n == C.RESULT_END_OF_INPUT) {
                        if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                        throw EOFException()
                    }
                    pendingSize += n
                    return n
                }

                override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                    ensureRoom(length)
                    data.readBytes(pending, pendingSize, length)
                    pendingSize += length
                }

                override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                    if (cryptoData != null) encrypted = true
                    val end = pendingSize - offset
                    val begin = end - size
                    if (size < 0 || offset < 0 || begin < 0) throw Stop(DecodeProblem.Unrecognized)
                    if (size > limits.maxSampleBytes) throw Stop(DecodeProblem.TooLarge)
                    // One extractor read may commit many samples (wantsMore() is only asked between reads), so the
                    // queue's limits are held here, before anything is copied.
                    if (size > 0 && (samples.size >= limits.maxQueuedSamples || queuedBytes + size > limits.maxQueuedBytes)) {
                        throw Stop(DecodeProblem.TooLarge)
                    }
                    if (size > 0) {
                        samples.addLast(Sample(pending.copyOfRange(begin, end), timeUs))
                        queuedBytes += size
                    }
                    // Bytes before the end of this sample are spent; the offset bytes after it belong to the next.
                    pending.copyInto(pending, 0, end, pendingSize)
                    pendingSize -= end
                }

                private fun ensureRoom(length: Int) {
                    if (length < 0) throw Stop(DecodeProblem.Unrecognized)
                    val needed = pendingSize.toLong() + length
                    if (needed > limits.maxSampleBytes.toLong() * 2 + PENDING_SLACK) throw Stop(DecodeProblem.TooLarge)
                    if (needed > pending.size) pending = pending.copyOf(maxOf(needed.toInt(), pending.size * 2).coerceAtMost(limits.maxSampleBytes * 2 + PENDING_SLACK))
                }
            }
        }
    }

    companion object {
        private const val TAG = "PcmReader"
        const val BLOCK_FRAMES = 4_096
        const val MAX_CHANNELS = 8
        const val MIN_RATE = 4_000
        const val MAX_RATE = 384_000
        private const val READ_AHEAD_SAMPLES = 64
        private const val READ_AHEAD_BYTES = 4L * 1024 * 1024
        private const val PENDING_SLACK = 64 * 1024
        private const val HEAP_SAMPLE_EVERY = 16
        private const val FILE_BUFFER_BYTES = 64 * 1024

        /** The longest wait before asking a busy decoder again, in milliseconds. */
        private const val MAX_IDLE_MS = 3L
    }
}
