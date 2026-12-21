/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
@file:OptIn(ExperimentalLayoutApi::class)

package us.dikarya.podplayer.ui.player

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Button
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.Text
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import us.dikarya.podplayer.BuildTypeSetup
import us.dikarya.podplayer.R
import us.dikarya.podplayer.core.model.BreakOffer
import us.dikarya.podplayer.playback.AdBreakNotice
import us.dikarya.podplayer.core.model.Chapter
import us.dikarya.podplayer.playback.PlaybackEngine
import us.dikarya.podplayer.playback.SleepUi
import us.dikarya.podplayer.ui.artwork.Artwork
import us.dikarya.podplayer.ui.browse.CenteredMessage
import us.dikarya.podplayer.ui.browse.DownloadButton
import us.dikarya.podplayer.ui.browse.Loading
import us.dikarya.podplayer.ui.browse.QueueButton
import us.dikarya.podplayer.ui.browse.StarButton
import us.dikarya.podplayer.ui.browse.StarUndoBar
import us.dikarya.podplayer.ui.browse.rememberDownloadStarter
import us.dikarya.podplayer.ui.theme.PodplayerTheme

/**
 * The full player (SPEC §12): artwork, title, show, seek bar with elapsed and remaining, back / play / forward,
 * speed, sleep timer, queue and download. It only shows the session's state and sends it commands.
 */
@Composable
fun PlayerScreen(
    viewModel: PlayerViewModel,
    onOpenEpisode: (Long) -> Unit,
    onOpenQueue: () -> Unit,
    onMarkSound: (episodeId: Long, positionMs: Long) -> Unit = { _, _ -> },
) {
    LaunchedEffect(viewModel) { viewModel.connect() }
    val state by viewModel.state.collectAsStateWithLifecycle()
    StarUndoBar(viewModel.actions)
    var sheet by rememberSaveable { mutableStateOf(Sheet.None) }
    when {
        state.loading -> Loading()
        state.episodeId == null -> CenteredMessage(stringResource(R.string.player_nothing))
        else -> Player(state, viewModel, onOpenEpisode, onOpenQueue, onMarkSound, onSheet = { sheet = it })
    }
    when (sheet) {
        Sheet.Speed -> SpeedSheet(state, viewModel, onDismiss = { sheet = Sheet.None })
        Sheet.Sleep -> SleepSheet(state.sleep, viewModel, onDismiss = { sheet = Sheet.None })
        Sheet.Chapters -> ChaptersSheet(state, viewModel, onDismiss = { sheet = Sheet.None })
        Sheet.None -> Unit
    }
}

private enum class Sheet { None, Speed, Sleep, Chapters }

@Composable
private fun Player(
    state: PlayerUiState,
    viewModel: PlayerViewModel,
    onOpenEpisode: (Long) -> Unit,
    onOpenQueue: () -> Unit,
    onMarkSound: (episodeId: Long, positionMs: Long) -> Unit,
    onSheet: (Sheet) -> Unit,
) {
    val colors = PodplayerTheme.colors
    val item = state.item
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Artwork(item?.imageUrl, item?.approvedHost, 280.dp, contentDescription = stringResource(R.string.artwork))
        Spacer(Modifier.height(20.dp))
        Text(
            state.title ?: stringResource(R.string.untitled_episode),
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { heading() },
        )
        state.showTitle?.let {
            Text(it, style = MaterialTheme.typography.bodyLarge, color = colors.textSecondary, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        // M2-S1: the current chapter under the episode title.
        state.currentChapter?.let { chapter ->
            val title = chapterTitle(chapter, state.chapters)
            val description = stringResource(R.string.player_chapter, title)
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.accent,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp).semantics { contentDescription = description }.testTag(TAG_CURRENT_CHAPTER),
            )
        }
        Spacer(Modifier.height(16.dp))
        SeekBar(state, viewModel::seekTo, viewModel::setScrubbing)
        // M2-S5: while a break the session would skip plays (Skip button mode, or one chosen in Auto-skip mode).
        state.adBreak?.let { notice ->
            Button(onClick = { viewModel.skipAd(notice) }, modifier = Modifier.padding(top = 4.dp).heightIn(min = 48.dp).testTag(TAG_SKIP_AD)) {
                Text(stringResource(skipAdLabel(notice)))
            }
        }
        if (state.failed) {
            Text(stringResource(R.string.player_failed), style = MaterialTheme.typography.bodyMedium, color = colors.error, textAlign = TextAlign.Center)
        }
        // Debug builds only: what is buffered and what is still to come (release builds have no panel).
        val stats = state.bufferStats
        val panel = BuildTypeSetup.bufferStatsPanel
        if (state.buffering && stats != null && panel != null) panel(stats)
        val hasChapters = state.chapters.isNotEmpty()
        // The chapter buttons sit beside the transport when it all fits (the owner's 360 dp); narrower, they get a row
        // of their own, so every target keeps 48 dp (CodeRabbit review, PR #31: at 320 dp next chapter had 16 dp).
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val chaptersBeside = hasChapters && maxWidth >= TRANSPORT_WITH_CHAPTERS
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Transport(state, viewModel, chapters = chaptersBeside)
                if (hasChapters && !chaptersBeside) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                        PreviousChapterButton(viewModel)
                        NextChapterButton(viewModel)
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        // Wraps at large font sizes, so the speed label can grow without squeezing the buttons under 48 dp.
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, itemVerticalAlignment = Alignment.CenterVertically) {
            val speedDescription = stringResource(R.string.player_speed, speedText(state.speed))
            TextButton(
                onClick = { onSheet(Sheet.Speed) },
                modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = speedDescription },
            ) { Text(speedText(state.speed)) }
            val sleepDescription = when (val sleep = state.sleep) {
                SleepUi.Off -> stringResource(R.string.player_sleep)
                is SleepUi.Minutes -> stringResource(R.string.player_sleep_minutes_left, clockText(sleep.remainingMs))
                SleepUi.EndOfEpisode -> stringResource(R.string.player_sleep_end)
            }
            if (hasChapters) {
                IconButton(onClick = { onSheet(Sheet.Chapters) }) {
                    Icon(painterResource(R.drawable.ic_list), contentDescription = stringResource(R.string.player_chapters))
                }
            }
            IconButton(onClick = { onSheet(Sheet.Sleep) }) {
                Icon(
                    painterResource(R.drawable.ic_bedtime),
                    contentDescription = sleepDescription,
                    tint = if (state.sleep == SleepUi.Off) colors.textSecondary else colors.accent,
                )
            }
            if (item != null) {
                StarButton(item, viewModel.actions)
                QueueButton(item, viewModel.actions)
                DownloadButton(item, viewModel.actions, rememberDownloadStarter(viewModel.actions))
            }
            IconButton(onClick = onOpenQueue) {
                Icon(painterResource(R.drawable.ic_queue_music), contentDescription = stringResource(R.string.player_open_queue))
            }
        }
        (state.sleep as? SleepUi.Minutes)?.let {
            Text(stringResource(R.string.sleep_running, clockText(it.remainingMs)), style = MaterialTheme.typography.bodySmall, color = colors.accent)
        }
        if (state.sleep == SleepUi.EndOfEpisode) {
            Text(stringResource(R.string.sleep_running_end), style = MaterialTheme.typography.bodySmall, color = colors.accent)
        }
        Spacer(Modifier.height(8.dp))
        state.episodeId?.let { id ->
            OutlinedButton(onClick = { onOpenEpisode(id) }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.player_open_episode))
            }
            // M2-S6: teach the sound just heard (a downloaded episode; the next screen says so for a stream).
            TextButton(onClick = { onMarkSound(id, state.positionMs) }, modifier = Modifier.heightIn(min = 48.dp).testTag(TAG_MARK_SOUND)) {
                Text(stringResource(R.string.player_mark_sound))
            }
        }
    }
}

/** Skip back, play or pause, skip forward; with [chapters], the previous and next chapter buttons at either end. */
@Composable
private fun Transport(state: PlayerUiState, viewModel: PlayerViewModel, chapters: Boolean) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        if (chapters) PreviousChapterButton(viewModel)
        IconButton(onClick = viewModel::skipBack, modifier = Modifier.size(64.dp)) {
            NumberedSkipIcon(
                R.drawable.ic_replay,
                state.skipBackSeconds,
                pluralStringResource(R.plurals.player_skip_back, state.skipBackSeconds, state.skipBackSeconds),
            )
        }
        FilledIconButton(onClick = viewModel::togglePlay, modifier = Modifier.size(80.dp)) {
            Icon(
                painterResource(if (state.playing) R.drawable.ic_pause else R.drawable.ic_play),
                contentDescription = stringResource(if (state.playing) R.string.action_pause else R.string.action_play),
                modifier = Modifier.size(44.dp),
            )
        }
        IconButton(onClick = viewModel::skipForward, modifier = Modifier.size(64.dp)) {
            NumberedSkipIcon(
                R.drawable.ic_forward_media,
                state.skipForwardSeconds,
                pluralStringResource(R.plurals.player_skip_forward, state.skipForwardSeconds, state.skipForwardSeconds),
            )
        }
        if (chapters) NextChapterButton(viewModel)
    }
}

@Composable
private fun PreviousChapterButton(viewModel: PlayerViewModel) {
    IconButton(onClick = viewModel::previousChapter) {
        Icon(painterResource(R.drawable.ic_skip_previous), contentDescription = stringResource(R.string.player_chapter_previous))
    }
}

@Composable
private fun NextChapterButton(viewModel: PlayerViewModel) {
    IconButton(onClick = viewModel::nextChapter) {
        Icon(painterResource(R.drawable.ic_skip_next), contentDescription = stringResource(R.string.player_chapter_next))
    }
}

/**
 * The seek bar follows the session; while the owner drags, it shows the finger's position, and the seek is sent
 * once, on release. That drag value is gesture state, not playback state.
 */
@OptIn(ExperimentalMaterial3Api::class) // Slider's track slot, for the buffered mark.
@Composable
private fun SeekBar(state: PlayerUiState, onSeek: (Long) -> Unit, onScrub: (Boolean) -> Unit) {
    val colors = PodplayerTheme.colors
    val duration = state.durationMs
    val drag = remember { SeekDrag() }
    val episodeId = state.episodeId
    LaunchedEffect(episodeId) { drag.onEpisode(episodeId) }
    val dragging = drag.shown(episodeId)
    // M2-S5: the session holds its ad and outro skips while the finger is on the bar, so nothing jumps under it.
    var scrubbing by remember { mutableStateOf(false) }
    val currentOnScrub by rememberUpdatedState(onScrub)
    val interactions = remember { MutableInteractionSource() }
    val bandCount = state.adBands.size
    val description = if (bandCount == 0) {
        stringResource(R.string.player_seek)
    } else {
        stringResource(R.string.player_seek_with_breaks, pluralStringResource(R.plurals.player_ad_breaks, bandCount, bandCount))
    }
    if (duration != null && duration > 0) {
        val shown = dragging ?: (state.positionMs.toFloat() / duration).coerceIn(0f, 1f)
        val available = state.availableFraction
        val bufferedColor = MaterialTheme.colorScheme.primary.copy(alpha = BUFFERED_ALPHA)
        // M2-S1: chapter starts are cut into the track in the screen's background colour.
        val marks = state.chapterMarks.map { (it.toFloat() / duration).coerceIn(0f, 1f) }
        val markColor = colors.background
        // M2-S5: ad breaks are hatched bands in the warning colour.
        val bands = state.adBands.map { (it.startMs.toFloat() / duration).coerceIn(0f, 1f) to (it.endMs.toFloat() / duration).coerceIn(0f, 1f) }
        val bandColor = colors.warning
        // The session's hold runs out by itself (a lost release can't switch skipping off for good), so it is renewed
        // while a finger is on the bar, moving or still (PR #35 review). A change with no finger on the bar whose end
        // never comes ends by itself shortly after; the bar leaving the screen ends it at once.
        val pressed by interactions.collectIsPressedAsState()
        val dragged by interactions.collectIsDraggedAsState()
        val touching = pressed || dragged
        LaunchedEffect(touching, scrubbing) {
            if (touching) {
                if (!scrubbing) {
                    scrubbing = true
                    currentOnScrub(true)
                }
                while (true) {
                    delay(SCRUB_RENEW_MS)
                    currentOnScrub(true)
                }
            } else if (scrubbing) {
                delay(SCRUB_LOST_MS)
                drag.release(episodeId)
                scrubbing = false
                currentOnScrub(false)
            }
        }
        DisposableEffect(Unit) {
            onDispose {
                if (scrubbing) {
                    drag.release(null)
                    scrubbing = false
                    currentOnScrub(false)
                }
            }
        }
        Slider(
            value = shown,
            onValueChange = {
                if (!scrubbing) {
                    scrubbing = true
                    onScrub(true)
                }
                drag.move(it, episodeId)
            },
            onValueChangeFinished = {
                // The seek first: a skip between the two messages could jump out of the break the owner chose.
                drag.release(episodeId)?.let { onSeek((it * duration).toLong()) }
                if (scrubbing) {
                    scrubbing = false
                    onScrub(false)
                }
            },
            // A stream the session can't seek in (UI2-8): the bar still shows progress but can't be dragged.
            enabled = state.seekable,
            interactionSource = interactions,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = description },
            track = { sliderState ->
                // The buffered mark is painted only over the track the slider drew (SrcAtop on its own layer), so
                // the gap around the thumb and the rounded end stay as they are.
                SliderDefaults.Track(
                    sliderState = sliderState,
                    modifier = Modifier
                        .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                        .drawWithContent {
                            drawContent()
                            if (available != null && available > sliderState.value) {
                                val start = size.width * sliderState.value
                                drawRect(
                                    color = bufferedColor,
                                    topLeft = Offset(start, 0f),
                                    size = Size(size.width * available - start, size.height),
                                    blendMode = BlendMode.SrcAtop,
                                )
                            }
                            val stripe = AD_STRIPE_GAP.toPx()
                            for ((from, to) in bands) {
                                val left = size.width * from
                                val right = size.width * to
                                if (right <= left) continue
                                clipRect(left = left, right = right) {
                                    // Diagonal stripes across the band, drawn only over the track (SrcAtop).
                                    var x = left - size.height
                                    while (x < right) {
                                        drawLine(
                                            color = bandColor,
                                            start = Offset(x, size.height),
                                            end = Offset(x + size.height, 0f),
                                            strokeWidth = stripe / 2,
                                            blendMode = BlendMode.SrcAtop,
                                        )
                                        x += stripe
                                    }
                                }
                            }
                            val markWidth = CHAPTER_MARK_WIDTH.toPx()
                            for (mark in marks) {
                                drawRect(
                                    color = markColor,
                                    topLeft = Offset(size.width * mark - markWidth / 2, 0f),
                                    size = Size(markWidth, size.height),
                                    blendMode = BlendMode.SrcAtop,
                                )
                            }
                        },
                )
            },
        )
        val position = dragging?.let { (it * duration).toLong() } ?: state.positionMs
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val elapsedText = clockText(position)
            val remainingText = clockText(duration - position)
            val elapsedDescription = stringResource(R.string.player_elapsed, elapsedText)
            val remainingDescription = stringResource(R.string.player_remaining, remainingText)
            Text(
                elapsedText,
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary,
                modifier = Modifier.semantics { contentDescription = elapsedDescription },
            )
            Text(
                stringResource(R.string.player_remaining_short, remainingText),
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary,
                modifier = Modifier.semantics { contentDescription = remainingDescription },
            )
        }
    } else {
        Text(clockText(state.positionMs), style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SpeedSheet(state: PlayerUiState, viewModel: PlayerViewModel, onDismiss: () -> Unit) {
    var forShow by rememberSaveable { mutableStateOf(state.showSpeed != null) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            SheetTitle(R.string.speed_sheet_title)
            Text(
                stringResource(R.string.speed_scope),
                style = MaterialTheme.typography.bodyMedium,
                color = PodplayerTheme.colors.textQuiet,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
            Column(Modifier.selectableGroup()) {
                ChoiceRow(stringResource(R.string.speed_for_all), selected = !forShow) { forShow = false }
                ChoiceRow(stringResource(R.string.speed_for_show), selected = forShow) { forShow = true }
            }
            state.showSpeed?.let {
                Text(
                    stringResource(R.string.speed_show_uses_own, speedText(it)),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                )
                TextButton(
                    onClick = {
                        viewModel.useDefaultSpeedForShow()
                        onDismiss()
                    },
                    modifier = Modifier.padding(horizontal = 12.dp).heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.speed_use_default_for_show)) }
            }
            val chosen = selectedSpeed(forShow, state.showSpeed, state.globalSpeed)
            Column(Modifier.selectableGroup()) {
                SPEED_CHOICES.forEach { speed ->
                    ChoiceRow(speedText(speed), selected = speed == chosen) {
                        viewModel.setSpeed(speed, forShow)
                        onDismiss()
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SleepSheet(sleep: SleepUi, viewModel: PlayerViewModel, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            SheetTitle(R.string.sleep_sheet_title)
            val status = when (sleep) {
                SleepUi.Off -> stringResource(R.string.sleep_sheet_body)
                is SleepUi.Minutes -> stringResource(R.string.sleep_running, clockText(sleep.remainingMs))
                SleepUi.EndOfEpisode -> stringResource(R.string.sleep_running_end)
            }
            Text(status, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp))
            Column(Modifier.selectableGroup()) {
                SLEEP_MINUTES.forEach { minutes ->
                    ChoiceRow(pluralStringResource(R.plurals.sleep_minutes, minutes, minutes), selected = false) {
                        viewModel.sleepAfter(minutes)
                        onDismiss()
                    }
                }
                ChoiceRow(stringResource(R.string.sleep_end_of_episode), selected = sleep == SleepUi.EndOfEpisode) {
                    viewModel.sleepAtEndOfEpisode()
                    onDismiss()
                }
            }
            if (sleep != SleepUi.Off) {
                TextButton(
                    onClick = {
                        viewModel.cancelSleep()
                        onDismiss()
                    },
                    modifier = Modifier.padding(horizontal = 12.dp).heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.sleep_off)) }
            }
        }
    }
}

/**
 * A skip arrow with its interval inside, like the notification's numbered icons. The number is drawn as text so it
 * scales with the owner's font size; TalkBack reads [description] only.
 */
@Composable
private fun NumberedSkipIcon(@DrawableRes arrow: Int, seconds: Int, description: String) {
    Box(Modifier.size(40.dp).semantics { contentDescription = description }, contentAlignment = Alignment.Center) {
        Icon(painterResource(arrow), contentDescription = null, modifier = Modifier.fillMaxSize())
        Text(
            seconds.toString(),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            // The arrow's ring is centred a little below the icon's centre.
            modifier = Modifier.offset(y = 2.dp).clearAndSetSemantics {}.testTag(TAG_SKIP_NUMBER),
        )
    }
}

internal const val TAG_SKIP_NUMBER = "skip_number"

@Composable
private fun SheetTitle(@StringRes text: Int) {
    Text(
        stringResource(text),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics { heading() },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChaptersSheet(state: PlayerUiState, viewModel: PlayerViewModel, onDismiss: () -> Unit) {
    // The rows and the episode they belong to come from the same state, so a tap can't land on the next episode.
    val episodeId = state.episodeId
    ModalBottomSheet(onDismissRequest = onDismiss) {
        ChaptersSheetContent(state.chapters, state.currentChapter) { chapter ->
            if (episodeId != null) viewModel.jumpToChapter(episodeId, chapter)
            onDismiss()
        }
    }
}

/** The Chapters sheet's list: each chapter's start and title, the current one selected; a tap jumps there. */
@Composable
internal fun ChaptersSheetContent(chapters: List<Chapter>, current: Chapter?, onJump: (Chapter) -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        SheetTitle(R.string.chapters_sheet_title)
        Column(Modifier.selectableGroup()) {
            chapters.forEach { chapter ->
                val text = stringResource(R.string.chapter_row, clockText(chapter.startMs), chapterTitle(chapter, chapters))
                ChoiceRow(text, selected = chapter == current) { onJump(chapter) }
            }
        }
    }
}

/** A chapter's title, or "Chapter n" by its place in the list when it has none. */
@Composable
private fun chapterTitle(chapter: Chapter, listed: List<Chapter>): String =
    chapter.title ?: stringResource(R.string.chapter_untitled, listed.indexOf(chapter) + 1)

internal const val TAG_CURRENT_CHAPTER = "current_chapter"

internal const val TAG_SKIP_AD = "skip_ad"

/** M2-S7: "Skip to next chime" for an unpaired sound (where its break ends is a guess), else "Skip ad". */
internal fun skipAdLabel(notice: AdBreakNotice): Int =
    if (notice.offer == BreakOffer.NextChime) R.string.player_skip_next_chime else R.string.player_skip_ad
internal const val TAG_MARK_SOUND = "mark_sound"

/** M2-S5: the distance between the stripes of an ad break's band on the seek bar. */
private val AD_STRIPE_GAP = 6.dp

/** How wide a chapter mark is cut into the seek bar's track. */
private val CHAPTER_MARK_WIDTH = 2.dp

/** Skip back (64 dp), play (80 dp), skip forward (64 dp) and the two 48 dp chapter buttons side by side. */
private val TRANSPORT_WITH_CHAPTERS = 64.dp + 80.dp + 64.dp + 48.dp + 48.dp

/** The buffered part of the seek bar: the played colour, faded, over the unplayed track. */
private const val BUFFERED_ALPHA = 0.4f

/** How often a finger on the seek bar renews the session's scrub hold: well inside the hold's own limit. */
private const val SCRUB_RENEW_MS = PlaybackEngine.SCRUB_HOLD_MS / 3

/** A scrub with no finger on the bar whose end never came ends after this. */
private const val SCRUB_LOST_MS = 1_000L

/** One choice in a sheet: the whole row is the control (48 dp and more). */
@Composable
internal fun ChoiceRow(text: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).selectable(selected = selected, onClick = onClick, role = Role.RadioButton).padding(horizontal = 24.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}
