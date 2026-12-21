/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.player

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import us.dikarya.podplayer.R
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.SoundTemplateRules
import us.dikarya.podplayer.ui.browse.CenteredMessage
import us.dikarya.podplayer.ui.browse.Loading
import us.dikarya.podplayer.ui.theme.PodplayerTheme

const val TAG_MARK_SOUND_WAVEFORM = "mark-sound-waveform"
const val TAG_MARK_SOUND_TRIM = "mark-sound-trim"
const val TAG_MARK_SOUND_SAVE = "mark-sound-save"

/** A break category as the owner reads it. */
@StringRes
internal fun breakCategoryLabel(category: BreakCategory): Int = when (category) {
    BreakCategory.PaidAd -> R.string.ad_category_paid
    BreakCategory.CrossPromo -> R.string.ad_category_promo
    BreakCategory.CreatorAppeal -> R.string.ad_category_appeal
    BreakCategory.IntroOutro -> R.string.ad_category_intro_outro
}

/** 0:04.2 style, for times inside an episode to a tenth of a second. */
internal fun tenthsText(ms: Long): String {
    val tenths = (ms.coerceAtLeast(0) + 50) / 100
    val totalSeconds = tenths / 10
    val h = totalSeconds / 3_600
    val m = totalSeconds / 60 % 60
    val s = totalSeconds % 60
    return if (h > 0) {
        String.format(Locale.ROOT, "%d:%02d:%02d.%d", h, m, s, tenths % 10)
    } else {
        String.format(Locale.ROOT, "%d:%02d.%d", m, s, tenths % 10)
    }
}

/**
 * M2-S6 "Mark ad sound": the 10 s around where the owner was listening, as a waveform with the trim on it; the trim
 * (1 to 4 s) is set with a range slider under it. Then the category, an optional name, and Save. [onDone] goes back.
 */
@Composable
fun MarkSoundScreen(viewModel: MarkSoundViewModel, onDone: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(state) { if (state == MarkSoundUiState.Saved) onDone() }
    when (val s = state) {
        MarkSoundUiState.Loading, MarkSoundUiState.Saved -> Loading()
        MarkSoundUiState.NotDownloaded -> CenteredMessage(stringResource(R.string.mark_sound_not_downloaded)) {
            OutlinedButton(onClick = onDone, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.mark_sound_back)) }
        }
        is MarkSoundUiState.Failed -> CenteredMessage(stringResource(R.string.mark_sound_failed)) {
            OutlinedButton(onClick = onDone, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.mark_sound_back)) }
        }
        is MarkSoundUiState.Ready -> MarkSoundContent(s, viewModel, onDone)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MarkSoundContent(state: MarkSoundUiState.Ready, viewModel: MarkSoundViewModel, onDone: () -> Unit) {
    val colors = PodplayerTheme.colors
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        state.episodeTitle?.let {
            Text(it, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
        }
        Text(stringResource(R.string.mark_sound_body), style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
        val from = tenthsText(state.captureStartMs + state.trimStartMs)
        val to = tenthsText(state.captureStartMs + state.trimEndMs)
        val length = String.format(LocalConfiguration.current.locales[0], "%.1f", state.trimMs / 1000.0)
        val waveformDescription = stringResource(R.string.mark_sound_waveform, from, to, length)
        Canvas(
            Modifier.fillMaxWidth().height(96.dp).testTag(TAG_MARK_SOUND_WAVEFORM).semantics { contentDescription = waveformDescription },
        ) {
            val peaks = state.peaks
            if (peaks.isEmpty()) return@Canvas
            val column = size.width / peaks.size
            val middle = size.height / 2
            val selectedFrom = state.trimStartMs.toFloat() / state.captureMs * size.width
            val selectedTo = state.trimEndMs.toFloat() / state.captureMs * size.width
            drawRect(colors.accent.copy(alpha = SELECTION_ALPHA), topLeft = Offset(selectedFrom, 0f), size = androidx.compose.ui.geometry.Size(selectedTo - selectedFrom, size.height))
            for ((i, peak) in peaks.withIndex()) {
                val x = (i + 0.5f) * column
                val half = (peak * middle).coerceAtLeast(1f)
                val inside = x in selectedFrom..selectedTo
                drawLine(if (inside) colors.accent else colors.textSecondary, Offset(x, middle - half), Offset(x, middle + half), strokeWidth = (column * 0.7f).coerceAtLeast(1f))
            }
        }
        RangeSlider(
            value = state.trimStartMs.toFloat()..state.trimEndMs.toFloat(),
            onValueChange = { range -> viewModel.setTrim(range.start.toLong(), range.endInclusive.toLong()) },
            valueRange = 0f..state.captureMs.toFloat(),
            modifier = Modifier.fillMaxWidth().testTag(TAG_MARK_SOUND_TRIM),
        )
        Text(stringResource(R.string.mark_sound_selection, from, to, length), style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.mark_sound_category), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        Column {
            for (category in BreakCategory.entries) {
                ChoiceRow(stringResource(breakCategoryLabel(category)), selected = state.category == category) { viewModel.setCategory(category) }
            }
        }
        OutlinedTextField(
            value = state.name,
            onValueChange = viewModel::setName,
            label = { Text(stringResource(R.string.mark_sound_name)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            modifier = Modifier.fillMaxWidth(),
        )
        state.problem?.let { problem ->
            val text = when (problem) {
                SoundSaveProblem.TooMany -> stringResource(R.string.mark_sound_too_many, SoundTemplateRules.MAX_TEMPLATES_PER_SHOW)
                SoundSaveProblem.ShowGone -> stringResource(R.string.mark_sound_show_gone)
                SoundSaveProblem.Failed -> stringResource(R.string.mark_sound_save_failed)
            }
            Text(text, style = MaterialTheme.typography.bodyMedium, color = colors.error)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = viewModel::save, enabled = !state.saving, modifier = Modifier.heightIn(min = 48.dp).testTag(TAG_MARK_SOUND_SAVE)) {
                Text(stringResource(R.string.mark_sound_save))
            }
            OutlinedButton(onClick = onDone, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.cancel)) }
        }
    }
}

private const val SELECTION_ALPHA = 0.18f
