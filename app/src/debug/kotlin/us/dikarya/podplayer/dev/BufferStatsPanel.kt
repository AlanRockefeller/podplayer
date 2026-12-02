/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.dev

import android.content.res.Resources
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.dp
import java.util.Locale
import us.dikarya.podplayer.R
import us.dikarya.podplayer.playback.BufferStats
import us.dikarya.podplayer.ui.theme.PodplayerTheme

/**
 * What the player has loaded and what it still needs, while it buffers (owner, 2026-12-01: "In developer mode,
 * when buffering, give some stats on what has buffered and how much will buffer"). Debug builds only: on the
 * player screen and the Developer screen.
 */
@Composable
internal fun BufferStatsPanel(stats: BufferStats) {
    val resources = LocalResources.current
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        for (line in bufferStatsLines(stats, resources)) {
            Text(line, style = MaterialTheme.typography.bodySmall, color = PodplayerTheme.colors.textSecondary)
        }
    }
}

/** The panel's lines, in order. */
internal fun bufferStatsLines(stats: BufferStats, resources: Resources): List<String> = buildList {
    val unknown = resources.getString(R.string.dev_unknown)
    add(
        resources.getString(
            R.string.dev_buffer_title,
            seconds(stats.bufferingForMs),
            resources.getString(if (stats.loading) R.string.dev_buffer_loading else R.string.dev_buffer_idle),
        ),
    )
    add(
        when (stats.source) {
            BufferStats.Source.File -> resources.getString(R.string.dev_buffer_source_file)
            BufferStats.Source.Stream -> resources.getString(R.string.dev_buffer_source_stream)
            BufferStats.Source.PartDownload -> resources.getString(
                R.string.dev_buffer_source_part,
                stats.partBytes?.let(::size) ?: unknown,
                stats.partTotalBytes?.let(::size) ?: unknown,
            )
        },
    )
    add(resources.getString(R.string.dev_buffer_ahead, seconds(stats.bufferedAheadMs), seconds(stats.resumeAtMs)))
    add(resources.getString(R.string.dev_buffer_goal, duration(stats.goalMinMs), duration(stats.goalMaxMs), size(stats.goalBytes)))
    add(
        resources.getString(
            R.string.dev_buffer_network,
            size(stats.networkBytes),
            stats.rateBytesPerSecond?.let { size(it) + "/s" } ?: unknown,
            stats.bitrate?.let { "${it / 1_000} kbit/s" } ?: unknown,
        ),
    )
    add(stats.resumeInMs?.let { resources.getString(R.string.dev_buffer_eta, seconds(it)) } ?: resources.getString(R.string.dev_buffer_eta_unknown))
}

private fun seconds(ms: Long): String = String.format(Locale.ROOT, "%.1f s", ms / 1_000.0)

private fun duration(ms: Long): String = if (ms >= 60_000 && ms % 60_000 == 0L) "${ms / 60_000} min" else seconds(ms)

private fun size(bytes: Long): String = when {
    bytes >= 1L shl 20 -> String.format(Locale.ROOT, "%.1f MiB", bytes / 1_048_576.0)
    bytes >= 1L shl 10 -> String.format(Locale.ROOT, "%.0f KiB", bytes / 1_024.0)
    else -> "$bytes B"
}
