/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

@file:OptIn(ExperimentalLayoutApi::class)

package us.dikarya.podplayer.ui.show

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarResult
import androidx.compose.ui.platform.LocalResources
import us.dikarya.podplayer.ui.browse.LocalSnackbars
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import us.dikarya.podplayer.ui.player.SPEED_CHOICES
import us.dikarya.podplayer.ui.browse.ArtworkBeside
import us.dikarya.podplayer.ui.browse.PullToRefresh
import us.dikarya.podplayer.ui.browse.ShareLinks
import us.dikarya.podplayer.ui.browse.ShareMenu
import us.dikarya.podplayer.ui.browse.MIN_TITLE_EMS
import us.dikarya.podplayer.ui.browse.showNameOrUntitled
import us.dikarya.podplayer.ui.browse.textRoom
import us.dikarya.podplayer.ui.player.speedText
import us.dikarya.podplayer.R
import us.dikarya.podplayer.core.feed.notes.RichStyle
import us.dikarya.podplayer.core.model.AdSkipMode
import us.dikarya.podplayer.core.model.ShowLoudness
import us.dikarya.podplayer.core.model.ShowSkips
import us.dikarya.podplayer.core.model.SoundBreakRule
import us.dikarya.podplayer.core.model.SoundRuleKind
import us.dikarya.podplayer.core.model.SoundTemplate
import us.dikarya.podplayer.core.model.SoundTemplateRules
import androidx.compose.ui.res.pluralStringResource
import us.dikarya.podplayer.ui.player.breakCategoryLabel
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import kotlin.math.roundToInt
import us.dikarya.podplayer.ui.artwork.Artwork
import us.dikarya.podplayer.ui.browse.CenteredMessage
import us.dikarya.podplayer.ui.browse.EpisodeRow
import us.dikarya.podplayer.ui.browse.Loading
import us.dikarya.podplayer.ui.browse.OfflineBanner
import us.dikarya.podplayer.ui.browse.StarUndoBar
import us.dikarya.podplayer.ui.browse.rememberDownloadStarter
import us.dikarya.podplayer.ui.notes.LinkConfirmDialog
import us.dikarya.podplayer.ui.notes.toAnnotatedString
import us.dikarya.podplayer.ui.theme.PodplayerTheme

/** A show's page (SPEC §12): header, the show's settings in a sheet, episodes with sort; refresh and unsubscribe. */
@Composable
fun ShowScreen(viewModel: ShowViewModel, onOpenEpisode: (Long) -> Unit, onGone: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val download = rememberDownloadStarter(viewModel.actions)
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    val sheetSnackbars = remember { SnackbarHostState() }
    // The open settings sheet covers the shell's snackbar, so a setting that couldn't be saved says so in the sheet.
    StarUndoBar(viewModel.actions, failuresIn = if (settingsOpen) sheetSnackbars else LocalSnackbars.current)
    UnsubscribeFailureBar(viewModel)
    LaunchedEffect(state.gone) { if (state.gone) onGone() }
    if (state.loading) return Loading()
    val feed = state.feed ?: return
    var link by remember { mutableStateOf<RichStyle.Link?>(null) }
    var confirmUnsubscribe by rememberSaveable { mutableStateOf(false) }
    val colors = PodplayerTheme.colors

    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle(false)
    // Pull down to check this show for new episodes (owner, 2026-11-18).
    PullToRefresh(refreshing, onRefresh = viewModel::refresh, modifier = Modifier.fillMaxSize()) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item { OfflineBanner(state.online) }
        item {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // At large font sizes the artwork moves above the title rather than squeeze it (see ArtworkBeside).
                val titleStyle = MaterialTheme.typography.titleLarge
                ArtworkBeside(
                    minTextWidth = textRoom(titleStyle.fontSize, MIN_TITLE_EMS),
                    artwork = { Box(Modifier.padding(end = 16.dp, bottom = 8.dp)) { Artwork(feed.imageUrl, feed.ownerApprovedHost, 96.dp) } },
                ) {
                    Column {
                        Text(showNameOrUntitled(feed), style = titleStyle)
                        feed.author?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary) }
                        if (!feed.isSecure) Text(stringResource(R.string.not_secure_feed), style = MaterialTheme.typography.bodySmall, color = colors.warning)
                    }
                }
                state.description?.let { description ->
                    var expanded by rememberSaveable { mutableStateOf(false) }
                    val text = remember(description, colors) { description.toAnnotatedString(colors, onLink = { link = it }, onTimestamp = null) }
                    Text(
                        text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textSecondary,
                        maxLines = if (expanded) Int.MAX_VALUE else DESCRIPTION_LINES,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(onClick = { expanded = !expanded }) {
                        Text(stringResource(if (expanded) R.string.show_less else R.string.show_more))
                    }
                }
                // A flow row: on a narrow phone, Unsubscribe moves to the next line instead of being squeezed to one
                // letter wide (seen on the owner's 360 dp phone).
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    // The show's settings are in a sheet: here they left no episode on the first screen of the owner's
                    // phone (M2 phone checks, 2026-12-23).
                    OutlinedButton(onClick = { settingsOpen = true }, modifier = Modifier.heightIn(min = 48.dp).testTag(TAG_SHOW_SETTINGS)) {
                        Text(stringResource(R.string.show_settings), maxLines = 1, softWrap = false)
                    }
                    IconButton(onClick = viewModel::refresh) {
                        Icon(painterResource(R.drawable.ic_refresh), contentDescription = stringResource(R.string.action_refresh_show))
                    }
                    // The show's website only, never its feed address (CLAUDE.md: feed URLs are secrets).
                    val share = remember(feed) { ShareLinks.show(feed) }
                    ShareMenu(share, share?.let { ShareLinks.text(null, feed.title, it) })
                    IconButton(onClick = viewModel::toggleSort) {
                        Icon(
                            painterResource(R.drawable.ic_sort),
                            contentDescription = stringResource(if (state.newestFirst) R.string.show_sort_oldest else R.string.show_sort_newest),
                        )
                    }
                    FilterChip(
                        selected = state.starredOnly,
                        onClick = viewModel::toggleStarredOnly,
                        label = { Text(stringResource(R.string.show_starred_only), maxLines = 1, softWrap = false) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_star), contentDescription = null, modifier = Modifier.size(18.dp)) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                    if (feed.subscribed) {
                        TextButton(onClick = { confirmUnsubscribe = true }) {
                            Text(stringResource(R.string.action_unsubscribe), maxLines = 1, softWrap = false)
                        }
                    }
                }
                if (!feed.subscribed) {
                    // Kept aside to play from a preview (SPEC §12): not in the library until subscribed.
                    Text(stringResource(R.string.show_not_subscribed), style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
                    Button(onClick = viewModel::subscribe, modifier = Modifier.testTag(TAG_SHOW_SUBSCRIBE)) {
                        Text(stringResource(R.string.action_subscribe))
                    }
                }
            }
            HorizontalDivider()
        }
        if (state.episodes.isEmpty()) {
            val message = when {
                state.starredOnly -> R.string.show_no_starred
                feed.lastRefreshSuccessAt == null -> R.string.show_not_refreshed
                else -> R.string.show_no_episodes
            }
            item { CenteredMessage(stringResource(message)) }
        }
        items(state.episodes, key = { it.id }) { item ->
            EpisodeRow(item, withShow = false, onOpen = { onOpenEpisode(item.id) }, actions = viewModel.actions, onDownload = download)
        }
    }
    }

    link?.let { LinkConfirmDialog(it) { link = null } }
    if (settingsOpen) ShowSettingsSheet(viewModel, sheetSnackbars) { settingsOpen = false }
    if (confirmUnsubscribe) {
        AlertDialog(
            onDismissRequest = { confirmUnsubscribe = false },
            title = { Text(stringResource(R.string.unsubscribe_title, showNameOrUntitled(feed))) },
            text = { Text(stringResource(R.string.unsubscribe_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmUnsubscribe = false
                    viewModel.unsubscribe()
                }) { Text(stringResource(R.string.action_unsubscribe)) }
            },
            dismissButton = { TextButton(onClick = { confirmUnsubscribe = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** "Show settings" (owner, 2026-12-24): opened whole, so everything in it is seen at once where it fits. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShowSettingsSheet(viewModel: ShowViewModel, snackbars: SnackbarHostState, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Box(Modifier.fillMaxWidth()) {
            ShowSettingsContent(viewModel)
            SnackbarHost(snackbars, Modifier.align(Alignment.BottomCenter))
        }
    }
}

/** What applies to this show only: speed, loudness, skips, automatic downloads and its taught sounds. */
@Composable
internal fun ShowSettingsContent(viewModel: ShowViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val sounds by viewModel.sounds.collectAsStateWithLifecycle()
    val feed = state.feed ?: return
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(R.string.show_settings),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(vertical = 8.dp).semantics { heading() },
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            SpeedPicker(state.showSpeed, state.globalSpeed, viewModel::setShowSpeed)
            LoudnessPicker(state.loudness, viewModel::setLoudness)
            SkipPicker(R.string.show_skip_intro, state.skips.introSeconds, viewModel::setIntroSkip)
            SkipPicker(R.string.show_skip_outro, state.skips.outroSeconds, viewModel::setOutroSkip)
            AdSkipPicker(state.adSkipMode, state.defaultAdSkipMode, viewModel::setAdSkipMode)
        }
        if (feed.subscribed) AutoDownloadRow(state.autoDownload, viewModel::setAutoDownload)
        // A kept-aside show's episodes can be downloaded and marked too, so its sounds (and their Delete) show either
        // way (Codex, PR 36).
        if (sounds.isNotEmpty()) {
            ShowSounds(sounds, viewModel::deleteSound, viewModel::setSoundRule, viewModel::skipSoundByItselfAgain)
        }
    }
}

/** SPEC §9 "Download new episodes": the whole row is the switch, at least 56 dp tall. */
@Composable
private fun AutoDownloadRow(checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .testTag(TAG_SHOW_AUTO_DOWNLOAD),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.show_auto_download), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(R.string.show_auto_download_body),
                style = MaterialTheme.typography.bodySmall,
                color = PodplayerTheme.colors.textSecondary,
            )
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

/**
 * M2-S6: the show's taught sounds, each with Delete. M2-S7: each with its break rule, how close a match it needs once
 * corrections raised it, and, when it was undone too often, why its breaks wait for Skip ad, with "Skip by itself again".
 */
@Composable
private fun ShowSounds(
    sounds: List<SoundTemplate>,
    onDelete: (Long) -> Unit,
    onRule: (Long, SoundBreakRule) -> Unit,
    onSkipAgain: (Long) -> Unit,
) {
    val names = sounds.mapIndexed { index, sound -> sound.id to (sound.name?.takeIf { it.isNotBlank() } ?: stringResource(R.string.show_sound_unnamed, index + 1)) }.toMap()
    Column(Modifier.fillMaxWidth().testTag(TAG_SHOW_SOUNDS)) {
        Text(stringResource(R.string.show_sounds), style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        sounds.forEach { sound ->
            val name = names.getValue(sound.id)
            val seconds = String.format(LocalConfiguration.current.locales[0], "%.1f", sound.lengthMs / 1000.0)
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    var details = stringResource(R.string.show_sound_details, stringResource(breakCategoryLabel(sound.category)), seconds)
                    if (sound.threshold > SoundTemplateRules.DEFAULT_THRESHOLD) {
                        details += " · " + stringResource(R.string.show_sound_stricter, (sound.threshold * 100).roundToInt())
                    }
                    Text(details, style = MaterialTheme.typography.bodySmall, color = PodplayerTheme.colors.textSecondary)
                }
                val description = stringResource(R.string.show_sound_delete_description, name)
                TextButton(onClick = { onDelete(sound.id) }, modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = description }) {
                    Text(stringResource(R.string.show_sound_delete), maxLines = 1, softWrap = false)
                }
            }
            SoundRulePicker(sound, name, names, onRule)
            if (sound.buttonOnlySince != null) {
                Text(
                    pluralStringResource(R.plurals.show_sound_switched, sound.corrections, sound.corrections),
                    style = MaterialTheme.typography.bodyMedium,
                    color = PodplayerTheme.colors.warning,
                )
                TextButton(onClick = { onSkipAgain(sound.id) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.show_sound_skip_again))
                }
            }
        }
    }
}

/** What [rule] says, with the other sounds' names. */
@Composable
private fun soundRuleText(rule: SoundBreakRule, names: Map<Long, String>): String = when (rule.kind) {
    SoundRuleKind.None -> stringResource(R.string.sound_rule_none)
    SoundRuleKind.StartAndEnd -> stringResource(R.string.sound_rule_start_and_end)
    SoundRuleKind.UntilSound -> names[rule.endTemplateId]?.let { stringResource(R.string.sound_rule_until_sound, it) } ?: stringResource(R.string.sound_rule_none)
    SoundRuleKind.UntilNextOrMinutes -> stringResource(
        R.string.sound_rule_until_next,
        (rule.minutes ?: SoundBreakRule.MIN_MINUTES).coerceIn(SoundBreakRule.MIN_MINUTES, SoundBreakRule.MAX_MINUTES),
    )
}

/**
 * M2-S7: a sound's break rule: none (Skip to next chime is offered), start and end, ended by another of the show's
 * sounds, or ended by the next sound or after 1 to 10 minutes (a second menu).
 */
@Composable
private fun SoundRulePicker(sound: SoundTemplate, name: String, names: Map<Long, String>, onRule: (Long, SoundBreakRule) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var minutes by remember { mutableStateOf(false) }
    val current = soundRuleText(sound.rule, names)
    val description = stringResource(R.string.show_sound_rule_description, name, current)
    fun choose(rule: SoundBreakRule) {
        open = false
        minutes = false
        onRule(sound.id, rule)
    }
    Box {
        OutlinedButton(
            onClick = { open = true },
            modifier = Modifier.heightIn(min = 48.dp).testTag(TAG_SOUND_RULE + sound.id).semantics { contentDescription = description },
        ) {
            Text(stringResource(R.string.show_sound_rule, current))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val choices = buildList {
                add(SoundBreakRule())
                add(SoundBreakRule(SoundRuleKind.StartAndEnd))
                names.keys.filter { it != sound.id }.forEach { add(SoundBreakRule(SoundRuleKind.UntilSound, endTemplateId = it)) }
            }
            choices.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(soundRuleText(choice, names)) },
                    leadingIcon = { RadioButton(selected = choice == sound.rule, onClick = null) },
                    onClick = { choose(choice) },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.sound_rule_until_next_pick)) },
                leadingIcon = { RadioButton(selected = sound.rule.kind == SoundRuleKind.UntilNextOrMinutes, onClick = null) },
                onClick = {
                    open = false
                    minutes = true
                },
            )
        }
        DropdownMenu(expanded = minutes, onDismissRequest = { minutes = false }) {
            (SoundBreakRule.MIN_MINUTES..SoundBreakRule.MAX_MINUTES).forEach { n ->
                val choice = SoundBreakRule(SoundRuleKind.UntilNextOrMinutes, minutes = n)
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.sound_rule_minutes, n)) },
                    leadingIcon = { RadioButton(selected = choice == sound.rule, onClick = null) },
                    onClick = { choose(choice) },
                )
            }
        }
    }
}

const val TAG_SHOW_SETTINGS = "show-settings"
const val TAG_SHOW_SOUNDS = "show-sounds"

/** Followed by the sound's id. */
const val TAG_SOUND_RULE = "sound-rule-"
const val TAG_SHOW_AUTO_DOWNLOAD = "show-auto-download"
const val TAG_SHOW_SUBSCRIBE = "show-subscribe"

/** SPEC §10: a show's own speed, or the global one. */
@Composable
private fun SpeedPicker(showSpeed: Float?, globalSpeed: Float, onChange: (Float?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) {
            Text(
                if (showSpeed == null) {
                    stringResource(R.string.speed_default_label, speedText(globalSpeed))
                } else {
                    stringResource(R.string.speed_show_label, speedText(showSpeed))
                },
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.speed_use_default, speedText(globalSpeed))) },
                leadingIcon = { RadioButton(selected = showSpeed == null, onClick = null) },
                onClick = {
                    open = false
                    onChange(null)
                },
            )
            SPEED_CHOICES.forEach { speed ->
                DropdownMenuItem(
                    text = { Text(speedText(speed)) },
                    leadingIcon = { RadioButton(selected = showSpeed == speed, onClick = null) },
                    onClick = {
                        open = false
                        onChange(speed)
                    },
                )
            }
        }
    }
}

/** M2-S2: the show's offsets from the common loudness, in dB; 0 is Normal. */
private val LOUDNESS_OFFSETS = listOf(-6f, -3f, 0f, 3f, 6f)

@Composable
private fun loudnessText(setting: ShowLoudness): String = when {
    setting.off -> stringResource(R.string.loudness_off)
    setting.offsetDb == 0f -> stringResource(R.string.loudness_normal)
    else -> stringResource(R.string.loudness_offset, setting.offsetDb.roundToInt())
}

/** M2-S2: a show's Loudness (Off, or louder or quieter than the common level). Downloaded episodes only. */
@Composable
private fun LoudnessPicker(setting: ShowLoudness, onChange: (ShowLoudness) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) {
            Text(stringResource(R.string.loudness_label, loudnessText(setting)))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val choices = listOf(ShowLoudness(off = true)) + LOUDNESS_OFFSETS.map { ShowLoudness(offsetDb = it) }
            choices.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(loudnessText(choice)) },
                    leadingIcon = { RadioButton(selected = choice == setting, onClick = null) },
                    onClick = {
                        open = false
                        onChange(choice)
                    },
                )
            }
        }
    }
}

/** M2-S3: the choices for a show's intro or outro skip, from none to 5 minutes. */
private val SKIP_CHOICES = listOf(0, 5, 10, 15, 20, 30, 45, 60, 90, 120, 180, 240, ShowSkips.MAX_SECONDS)

@Composable
private fun skipText(seconds: Int): String = when {
    seconds <= 0 -> stringResource(R.string.skip_off)
    seconds < 60 -> stringResource(R.string.skip_seconds, seconds)
    seconds % 60 == 0 -> stringResource(R.string.skip_minutes, seconds / 60)
    else -> stringResource(R.string.skip_minutes_seconds, seconds / 60, seconds % 60)
}

/**
 * M2-S3: a show's intro skip (the start of an episode that starts from the beginning) or outro skip (the episode
 * counts as ended this long before its end), [label] saying which.
 */
@Composable
private fun SkipPicker(@StringRes label: Int, seconds: Int, onChange: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) {
            Text(stringResource(label, skipText(seconds)))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            SKIP_CHOICES.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(skipText(choice)) },
                    leadingIcon = { RadioButton(selected = choice == seconds, onClick = null) },
                    onClick = {
                        open = false
                        onChange(choice)
                    },
                )
            }
        }
    }
}

@Composable
internal fun adSkipModeText(mode: AdSkipMode): String = stringResource(
    when (mode) {
        AdSkipMode.Off -> R.string.ad_skip_off
        AdSkipMode.SkipButton -> R.string.ad_skip_button
        AdSkipMode.AutoSkip -> R.string.ad_skip_auto
    },
)

/**
 * M2-S5: a show's ad skipping: the default from Settings (named, so the owner sees what it is), Off, a Skip button
 * during breaks, or skipping them automatically. Breaks come from the show's own ad chapters.
 */
@Composable
private fun AdSkipPicker(mode: AdSkipMode?, default: AdSkipMode, onChange: (AdSkipMode?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val defaultText = stringResource(R.string.ad_skip_default, adSkipModeText(default))
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.testTag(TAG_AD_SKIP_PICKER)) {
            Text(stringResource(R.string.show_ad_skip, if (mode == null) defaultText else adSkipModeText(mode)))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            (listOf<AdSkipMode?>(null) + AdSkipMode.entries).forEach { choice ->
                DropdownMenuItem(
                    text = { Text(if (choice == null) defaultText else adSkipModeText(choice)) },
                    leadingIcon = { RadioButton(selected = choice == mode, onClick = null) },
                    onClick = {
                        open = false
                        onChange(choice)
                    },
                )
            }
        }
    }
}

internal const val TAG_AD_SKIP_PICKER = "ad_skip_picker"

/** Unsubscribing failed: the page stayed; say so, with Try again. */
@Composable
private fun UnsubscribeFailureBar(viewModel: ShowViewModel) {
    // Keyed on the failure's number: a retry that fails again shows the bar again.
    val failed by viewModel.unsubscribeFailed.collectAsStateWithLifecycle()
    val snackbars = LocalSnackbars.current
    val resources = LocalResources.current
    LaunchedEffect(failed, snackbars) {
        val id = failed ?: return@LaunchedEffect
        val result = snackbars.showSnackbar(
            message = resources.getString(R.string.unsubscribe_failed),
            actionLabel = resources.getString(R.string.unsubscribe_try_again),
            withDismissAction = true,
            duration = SnackbarDuration.Long,
        )
        if (result == SnackbarResult.ActionPerformed) viewModel.unsubscribe() else viewModel.unsubscribeFailureShown(id)
    }
}

private const val DESCRIPTION_LINES = 3
