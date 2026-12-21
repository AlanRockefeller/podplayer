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
import kotlin.math.log10
import us.dikarya.podplayer.R
import us.dikarya.podplayer.core.data.repo.MeasuredDownload
import us.dikarya.podplayer.ui.theme.PodplayerTheme

/**
 * M2-S2: each download's loudness measurement and what it cost to decode, so the owner can check on the phone that
 * decoding runs well above 50× real time and memory stays low. Debug builds only.
 */
@Composable
internal fun LoudnessStatsRow(row: MeasuredDownload) {
    val resources = LocalResources.current
    val lines = loudnessLines(row, resources)
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(lines.first(), style = MaterialTheme.typography.labelMedium)
        for (line in lines.drop(1)) {
            Text(line, style = MaterialTheme.typography.bodySmall, color = PodplayerTheme.colors.textSecondary)
        }
    }
}

/** The row's lines, in order. Titles come from feeds: shown as plain text only. */
internal fun loudnessLines(row: MeasuredDownload, resources: Resources): List<String> = buildList {
    val m = row.measurement
    val unknown = resources.getString(R.string.dev_unknown)
    add(resources.getString(R.string.dev_loudness_title, m.episodeId, row.episodeTitle ?: unknown))
    val problem = m.problem
    add(
        when {
            problem != null -> resources.getString(R.string.dev_loudness_failed, problem.name)
            m.integratedLufs == null -> resources.getString(R.string.dev_loudness_silent)
            else -> resources.getString(
                R.string.dev_loudness_measured,
                String.format(Locale.ROOT, "%.1f", m.integratedLufs),
                m.samplePeak?.takeIf { it > 0f }?.let { String.format(Locale.ROOT, "%.1f", 20 * log10(it.toDouble())) } ?: unknown,
            )
        },
    )
    val speed = if (m.decodeMs > 0 && m.durationMs > 0) String.format(Locale.ROOT, "%.0f", m.durationMs.toDouble() / m.decodeMs) else unknown
    add(resources.getString(R.string.dev_loudness_decode, clock(m.durationMs), seconds(m.decodeMs), speed, m.decoder ?: unknown))
    add(
        resources.getString(
            R.string.dev_loudness_format,
            m.channels,
            String.format(Locale.ROOT, "%.1f", m.sampleRate / 1_000.0),
            String.format(Locale.ROOT, "%.1f MiB", m.peakHeapBytes / 1_048_576.0),
        ),
    )
}

private fun seconds(ms: Long): String = String.format(Locale.ROOT, "%.1f s", ms / 1_000.0)

private fun clock(ms: Long): String {
    val s = ms / 1_000
    return if (s >= 3_600) {
        String.format(Locale.ROOT, "%d:%02d:%02d", s / 3_600, s / 60 % 60, s % 60)
    } else {
        String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
    }
}
