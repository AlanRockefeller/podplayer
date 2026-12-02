/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

@file:OptIn(UnstableApi::class)

package us.dikarya.podplayer.playback

import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * What the player has while it is buffering, for the debug builds' screens (owner, 2026-12-01: "when buffering,
 * give some stats on what has buffered and how much will buffer"). No URLs: only sizes, times and rates.
 */
data class BufferStats(
    val source: Source,
    /** For a [Source.PartDownload]: the bytes on the phone, and the whole file's, when known. */
    val partBytes: Long?,
    val partTotalBytes: Long?,
    /** Audio loaded ahead of the position. */
    val bufferedAheadMs: Long,
    /** How much must be ahead before playback goes on (`PlayerFactory.Buffers`). */
    val resumeAtMs: Long,
    /** How far ahead the player keeps loading once playing, and the byte cap that wins over it. */
    val goalMinMs: Long,
    val goalMaxMs: Long,
    val goalBytes: Long,
    /** The player is loading right now (false: waiting on the network, or the goal is reached). */
    val loading: Boolean,
    /** Bytes received from the network for playback since the service started. */
    val networkBytes: Long,
    /** Recent download rate, or null while there is too little to tell. */
    val rateBytesPerSecond: Long?,
    /** The audio's bitrate (bits per second), when known. */
    val bitrate: Long?,
    val bufferingForMs: Long,
) {
    enum class Source { File, PartDownload, Stream }

    /** About how long until enough is buffered to play, at the recent rate; null when it can't be told. */
    val resumeInMs: Long?
        get() {
            val missingMs = (resumeAtMs - bufferedAheadMs).coerceAtLeast(0)
            if (missingMs == 0L) return 0
            val rate = rateBytesPerSecond?.takeIf { it > 0 } ?: return null
            val bits = bitrate?.takeIf { it > 0 } ?: return null
            val bytes = missingMs * bits / 8 / 1_000
            return bytes * 1_000 / rate
        }

    fun toBundle(): Bundle = Bundle().apply {
        putInt(KEY_SOURCE, source.ordinal)
        partBytes?.let { putLong(KEY_PART, it) }
        partTotalBytes?.let { putLong(KEY_PART_TOTAL, it) }
        putLong(KEY_AHEAD, bufferedAheadMs)
        putLong(KEY_RESUME_AT, resumeAtMs)
        putLong(KEY_GOAL_MIN, goalMinMs)
        putLong(KEY_GOAL_MAX, goalMaxMs)
        putLong(KEY_GOAL_BYTES, goalBytes)
        putBoolean(KEY_LOADING, loading)
        putLong(KEY_NETWORK, networkBytes)
        rateBytesPerSecond?.let { putLong(KEY_RATE, it) }
        bitrate?.let { putLong(KEY_BITRATE, it) }
        putLong(KEY_FOR, bufferingForMs)
    }

    companion object {
        private const val PREFIX = "buffer_stats_"
        private const val KEY_SOURCE = PREFIX + "source"
        private const val KEY_PART = PREFIX + "part"
        private const val KEY_PART_TOTAL = PREFIX + "part_total"
        private const val KEY_AHEAD = PREFIX + "ahead"
        private const val KEY_RESUME_AT = PREFIX + "resume_at"
        private const val KEY_GOAL_MIN = PREFIX + "goal_min"
        private const val KEY_GOAL_MAX = PREFIX + "goal_max"
        private const val KEY_GOAL_BYTES = PREFIX + "goal_bytes"
        private const val KEY_LOADING = PREFIX + "loading"
        private const val KEY_NETWORK = PREFIX + "network"
        private const val KEY_RATE = PREFIX + "rate"
        private const val KEY_BITRATE = PREFIX + "bitrate"
        private const val KEY_FOR = PREFIX + "for"

        /** The stats in session extras, or null when the player isn't buffering. */
        fun from(extras: Bundle): BufferStats? {
            if (!extras.containsKey(KEY_SOURCE)) return null
            fun optional(key: String) = if (extras.containsKey(key)) extras.getLong(key) else null
            return BufferStats(
                source = Source.entries.getOrNull(extras.getInt(KEY_SOURCE)) ?: return null,
                partBytes = optional(KEY_PART),
                partTotalBytes = optional(KEY_PART_TOTAL),
                bufferedAheadMs = extras.getLong(KEY_AHEAD),
                resumeAtMs = extras.getLong(KEY_RESUME_AT),
                goalMinMs = extras.getLong(KEY_GOAL_MIN),
                goalMaxMs = extras.getLong(KEY_GOAL_MAX),
                goalBytes = extras.getLong(KEY_GOAL_BYTES),
                loading = extras.getBoolean(KEY_LOADING),
                networkBytes = extras.getLong(KEY_NETWORK),
                rateBytesPerSecond = optional(KEY_RATE),
                bitrate = optional(KEY_BITRATE),
                bufferingForMs = extras.getLong(KEY_FOR),
            )
        }
    }
}

/**
 * Counts the bytes playback receives from the network (the gated HTTP sources report to it), and the recent rate.
 * Media3's own bandwidth estimate only changes when a whole transfer ends, which for an episode's one long stream
 * is rarely. Transfers report on the loading thread; [sample] runs on the main thread.
 */
class LoadMeter(private val now: () -> Long = System::currentTimeMillis) : TransferListener {
    private val total = AtomicLong(0)
    private val samples = ArrayDeque<Pair<Long, Long>>()

    val bytes: Long get() = total.get()

    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
        if (isNetwork) total.addAndGet(bytesTransferred.toLong())
    }

    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

    /** Records the count now; returns bytes per second over the last few seconds, or null with too little to go on. */
    fun sample(): Long? {
        val at = now()
        samples.addLast(at to total.get())
        while (samples.size > 2 && at - samples.first.first > WINDOW_MS) samples.removeFirst()
        val (since, from) = samples.first
        val elapsed = at - since
        if (elapsed <= 0) return null
        return (total.get() - from) * 1_000 / elapsed
    }

    private companion object {
        const val WINDOW_MS = 5_000L
    }
}

/**
 * Publishes [BufferStats] about once a second while [player] is buffering, and null otherwise; the service puts
 * them in the session extras. Main thread.
 */
class BufferStatsReporter(private val player: ExoPlayer, private val meter: LoadMeter, private val now: () -> Long = System::currentTimeMillis) {
    private val mutable = MutableStateFlow<BufferStats?>(null)
    val stats: StateFlow<BufferStats?> = mutable

    private val history = BufferingHistory(now)

    fun start(scope: CoroutineScope) {
        // From player events, not the once-a-second samples, so short episodes between them still count
        // (CodeRabbit review, PR #18).
        history.onItemChanged(player.playbackState == Player.STATE_BUFFERING)
        player.addListener(
            object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) = history.onBuffering(playbackState == Player.STATE_BUFFERING)

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) history.onPlaying()
                }

                override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) =
                    history.onItemChanged(player.playbackState == Player.STATE_BUFFERING)
            },
        )
        scope.launch {
            while (true) {
                mutable.value = measure()
                delay(INTERVAL_MS)
            }
        }
    }

    private fun measure(): BufferStats? {
        val rate = meter.sample()
        val item = player.currentMediaItem
        val since = history.bufferingSince
        if (player.playbackState != Player.STATE_BUFFERING || item == null || since == null) return null
        val source = ItemSource.of(item)
        val part = source?.partial
        val local = source?.file != null
        val rebuffer = history.played
        val format = player.audioFormat
        val bitrate = format?.bitrate?.takeIf { it != Format.NO_VALUE }?.toLong()
            ?: part?.totalBytes?.let { total -> player.duration.takeIf { it != C.TIME_UNSET && it > 0 }?.let { total * 8_000 / it } }
        return BufferStats(
            source = when {
                local -> BufferStats.Source.File
                part != null -> BufferStats.Source.PartDownload
                else -> BufferStats.Source.Stream
            },
            partBytes = part?.bytesOnPhone,
            partTotalBytes = part?.totalBytes,
            bufferedAheadMs = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0),
            resumeAtMs = when {
                local -> PlayerFactory.Buffers.START_MS
                rebuffer -> PlayerFactory.Buffers.RESTART_AFTER_REBUFFER_MS
                else -> PlayerFactory.Buffers.START_MS
            }.toLong(),
            goalMinMs = (if (local) PlayerFactory.Buffers.LOCAL_MIN_MS else PlayerFactory.Buffers.STREAM_MIN_MS).toLong(),
            goalMaxMs = (if (local) PlayerFactory.Buffers.LOCAL_MAX_MS else PlayerFactory.Buffers.STREAM_MAX_MS).toLong(),
            goalBytes = PlayerFactory.Buffers.TARGET_BYTES.toLong(),
            loading = player.isLoading,
            networkBytes = meter.bytes,
            rateBytesPerSecond = rate,
            bitrate = bitrate,
            bufferingForMs = now() - since,
        )
    }

    private companion object {
        const val INTERVAL_MS = 1_000L
    }
}

/**
 * When the current buffering began and whether the loaded item has played, kept from player events. A new item
 * starts afresh: its buffering time and its first start aren't the last item's.
 */
internal class BufferingHistory(private val now: () -> Long) {
    var bufferingSince: Long? = null
        private set

    /** The loaded item has played: a stall now needs more audio ahead to go on than its first start did. */
    var played = false
        private set

    fun onBuffering(buffering: Boolean) {
        bufferingSince = if (buffering) bufferingSince ?: now() else null
    }

    fun onPlaying() {
        played = true
    }

    fun onItemChanged(buffering: Boolean) {
        played = false
        bufferingSince = if (buffering) now() else null
    }
}
