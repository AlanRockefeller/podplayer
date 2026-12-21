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
import us.dikarya.podplayer.core.data.repo.ListedSoundMatch
import us.dikarya.podplayer.core.data.repo.ListedSoundScan
import us.dikarya.podplayer.ui.theme.PodplayerTheme

/**
 * M2-S6: each search of a download for a show's sound, with the CPU time it took per hour of audio (the target is
 * under 30 s on the phone), and every match with its score, so the owner can check them by ear. Debug builds only.
 */
@Composable
internal fun SoundScanRow(row: ListedSoundScan) = Lines(soundScanLines(row, LocalResources.current))

@Composable
internal fun SoundMatchRow(row: ListedSoundMatch) = Lines(soundMatchLines(row, LocalResources.current))

@Composable
private fun Lines(lines: List<String>) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(lines.first(), style = MaterialTheme.typography.labelMedium)
        for (line in lines.drop(1)) {
            Text(line, style = MaterialTheme.typography.bodySmall, color = PodplayerTheme.colors.textSecondary)
        }
    }
}

/** The scan's lines, in order. Titles come from feeds and names from the owner: plain text only. */
internal fun soundScanLines(row: ListedSoundScan, resources: Resources): List<String> = buildList {
    val scan = row.scan
    val unknown = resources.getString(R.string.dev_unknown)
    add(resources.getString(R.string.dev_loudness_title, scan.episodeId, row.episodeTitle ?: unknown))
    add(resources.getString(R.string.dev_sound_name, scan.templateId, row.templateName ?: unknown))
    val problem = scan.problem
    add(
        if (problem != null) {
            resources.getString(R.string.dev_sound_failed, problem.name)
        } else {
            resources.getString(R.string.dev_sound_found, scan.matches)
        },
    )
    val perHour = if (scan.audioMs > 0) String.format(Locale.ROOT, "%.1f s", scan.cpuMs * 3_600.0 / scan.audioMs) else unknown
    add(resources.getString(R.string.dev_sound_cpu, String.format(Locale.ROOT, "%.1f s", scan.cpuMs / 1_000.0), clockText(scan.audioMs), perHour))
}

internal fun soundMatchLines(row: ListedSoundMatch, resources: Resources): List<String> {
    val match = row.match
    val unknown = resources.getString(R.string.dev_unknown)
    return listOf(
        resources.getString(R.string.dev_loudness_title, match.episodeId, row.episodeTitle ?: unknown),
        resources.getString(
            R.string.dev_sound_match,
            clockText(match.startMs),
            clockText(match.endMs),
            String.format(Locale.ROOT, "%.2f", match.score),
            row.templateName ?: "#" + match.templateId,
            row.category.name,
        ),
    )
}

private fun clockText(ms: Long): String {
    val s = ms / 1_000
    return if (s >= 3_600) {
        String.format(Locale.ROOT, "%d:%02d:%02d", s / 3_600, s / 60 % 60, s % 60)
    } else {
        String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
    }
}
