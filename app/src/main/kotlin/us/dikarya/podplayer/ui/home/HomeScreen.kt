/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxDefaults
import androidx.compose.material3.SwipeToDismissBoxState
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import us.dikarya.podplayer.R
import us.dikarya.podplayer.ui.browse.ActionsBeside
import us.dikarya.podplayer.ui.browse.EpisodeTitleStyle
import us.dikarya.podplayer.ui.browse.ShowNameLine
import us.dikarya.podplayer.ui.browse.MIN_TITLE_EMS
import us.dikarya.podplayer.ui.browse.showNameOrUntitled
import us.dikarya.podplayer.ui.browse.textRoom
import us.dikarya.podplayer.core.model.Feed
import us.dikarya.podplayer.ui.artwork.Artwork
import us.dikarya.podplayer.ui.browse.CenteredMessage
import us.dikarya.podplayer.ui.browse.EpisodeItem
import us.dikarya.podplayer.ui.browse.EpisodeRow
import us.dikarya.podplayer.ui.browse.FindShowsButton
import us.dikarya.podplayer.ui.browse.LibraryClosed
import us.dikarya.podplayer.ui.browse.LocalSnackbars
import us.dikarya.podplayer.ui.browse.Loading
import us.dikarya.podplayer.ui.browse.OfflineBanner
import us.dikarya.podplayer.ui.browse.PullToRefresh
import us.dikarya.podplayer.ui.browse.SectionHeading
import us.dikarya.podplayer.ui.browse.StarUndoBar
import us.dikarya.podplayer.ui.browse.episodeMeta
import us.dikarya.podplayer.ui.browse.rememberDownloadStarter
import us.dikarya.podplayer.ui.theme.PodplayerTheme

/** Home (SPEC §12): the Continue card, New episodes, Your shows. */
@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    onOpenEpisode: (Long) -> Unit,
    onOpenShow: (Long) -> Unit,
    onDiscover: () -> Unit,
    onOpenStarred: () -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val download = rememberDownloadStarter(viewModel.actions)
    StarUndoBar(viewModel.actions)
    DismissUndoBar(viewModel)
    when {
        state.loading -> return Loading()
        state.libraryClosed -> return LibraryClosed()
    }
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle(false)
    // Pull down to check every show for new episodes (owner, 2026-11-18).
    PullToRefresh(refreshing, onRefresh = viewModel::refresh, modifier = Modifier.fillMaxSize()) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item { OfflineBanner(state.online) }
        if (state.empty) {
            item { CenteredMessage(stringResource(R.string.home_empty)) { FindShowsButton(onDiscover) } }
            return@LazyColumn
        }
        state.continueItem?.let { item ->
            item(key = "continue") {
                SectionHeading(R.string.home_continue)
                ContinueCard(item, onOpen = { onOpenEpisode(item.id) }, onPlay = { viewModel.actions.togglePlay(item) })
            }
        }
        if (!state.noShows) {
            item(key = "shows") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    SectionHeading(R.string.home_your_shows, Modifier.weight(1f))
                    IconButton(onClick = viewModel::refresh) {
                        Icon(painterResource(R.drawable.ic_refresh), contentDescription = stringResource(R.string.action_refresh_all))
                    }
                }
                ShowsRow(state.shows, onOpenShow)
            }
        }
        if (state.starred.isNotEmpty()) {
            item(key = "starred") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    SectionHeading(R.string.home_starred, Modifier.weight(1f))
                    TextButton(onClick = onOpenStarred) { Text(stringResource(R.string.home_starred_all)) }
                }
                StarredRow(state.starred, onOpenEpisode)
            }
        }
        // No show subscribed, but a kept-aside episode above (Codex review, PR #1): invite a subscription below it.
        if (state.noShows) {
            item(key = "no-shows") { CenteredMessage(stringResource(R.string.home_empty)) { FindShowsButton(onDiscover) } }
            return@LazyColumn
        }
        item(key = "new-heading") {
            // Read while drawing, not in onClick (state is a delegate, so a read there is the state at tap time): a
            // refresh landing between drawing and the tap must not widen what is dismissed (CodeRabbit, PR #34).
            val cutoff = state.dismissAllCutoff
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SectionHeading(R.string.home_new_episodes, Modifier.weight(1f))
                // M2-S4: triage everything listed at once; the snackbar offers Undo.
                if (state.newEpisodes.isNotEmpty() && cutoff != null) {
                    TextButton(onClick = { viewModel.dismissAll(cutoff) }) { Text(stringResource(R.string.home_dismiss_all)) }
                }
            }
        }
        if (state.newEpisodes.isEmpty()) {
            item(key = "new-empty") { CenteredMessage(stringResource(R.string.home_no_new_episodes)) }
        }
        // Star and queue live on the episode page; Home rows keep the title room (owner, 2026-11-16).
        itemsIndexed(state.newEpisodes, key = { _, item -> "new-${item.id}" }) { index, item ->
            NewEpisodeRow(item, viewModel, onOpen = { onOpenEpisode(item.id) }, onDownload = download)
            // Near the end of the list: ask for older episodes (keyed on the size, so once per page).
            if (index >= state.newEpisodes.size - LOAD_MORE_AHEAD && state.canLoadMore) {
                LaunchedEffect(state.newEpisodes.size) { viewModel.loadMore() }
            }
        }
    }
    }
}

@Composable
private fun ContinueCard(item: EpisodeItem, onOpen: () -> Unit, onPlay: () -> Unit) {
    val colors = PodplayerTheme.colors
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).clickable(role = Role.Button, onClick = onOpen),
        colors = CardDefaults.cardColors(containerColor = colors.surfaceElevated),
    ) {
        val title = EpisodeTitleStyle
        // At large font sizes Resume moves under the title rather than squeeze it (see ActionsBeside).
        ActionsBeside(
            minMainWidth = textRoom(title.fontSize, MIN_TITLE_EMS, extra = CONTINUE_ARTWORK + 12.dp),
            modifier = Modifier.padding(12.dp),
            main = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Artwork(item.imageUrl, item.approvedHost, CONTINUE_ARTWORK)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        ShowNameLine(item.showTitle)
                        Text(item.episode.title ?: stringResource(R.string.untitled_episode), style = title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(episodeMeta(item, withShow = false), style = MaterialTheme.typography.bodySmall, color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        item.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
                    }
                }
            },
            actions = {
                Button(onClick = onPlay, modifier = Modifier.padding(start = 8.dp, top = 4.dp)) {
                    Icon(painterResource(if (item.playing) R.drawable.ic_pause else R.drawable.ic_play), contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(item.playLabel))
                }
            },
        )
    }
}

@Composable
private fun StarredRow(items: List<EpisodeItem>, onOpenEpisode: (Long) -> Unit) {
    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(items, key = { it.id }) { item ->
            Column(Modifier.width(120.dp).clickable(role = Role.Button) { onOpenEpisode(item.id) }) {
                Artwork(item.imageUrl, item.approvedHost, 120.dp)
                Text(
                    item.episode.title ?: stringResource(R.string.untitled_episode),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
                item.showTitle?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = PodplayerTheme.colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun ShowsRow(shows: List<Feed>, onOpenShow: (Long) -> Unit) {
    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(shows, key = { it.id }) { feed ->
            Column(Modifier.width(96.dp).clickable(role = Role.Button) { onOpenShow(feed.id) }) {
                Artwork(feed.imageUrl, feed.ownerApprovedHost, 96.dp)
                Text(
                    showNameOrUntitled(feed),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

/** The test tag of a New episodes row (M2-S4). */
internal fun newRowTag(episodeId: Long) = "home-new-$episodeId"

/**
 * One row of New episodes with its triage (M2-S4): swipe left to dismiss, right to add to the queue (a queued row
 * can't be swiped right, so no swipe takes an episode out of the queue unnoticed). The row's TalkBack actions and its
 * "More actions" menu dismiss and add to or remove from the queue, so nothing needs a swipe.
 */
@Composable
private fun NewEpisodeRow(item: EpisodeItem, viewModel: HomeViewModel, onOpen: () -> Unit, onDownload: (Long) -> Unit) {
    val scope = rememberCoroutineScope()
    val threshold = SwipeToDismissBoxDefaults.positionalThreshold
    // Not saveable on purpose: a row that comes back (Undo, or a dismissal that failed) is in place, not swiped away.
    val swipe = remember(item.id) { SwipeToDismissBoxState(SwipeToDismissBoxValue.Settled, threshold) }
    val title = item.episode.title.orEmpty()
    val queueLabel = stringResource(if (item.queued) R.string.action_remove_from_queue else R.string.action_add_to_queue)
    val dismissLabel = stringResource(R.string.action_dismiss)
    val addLabel = stringResource(R.string.action_add_to_queue)
    val queue = { viewModel.actions.toggleQueue(item) }
    val dismiss = {
        val done = viewModel.dismiss(item.id)
        // A dismissed row leaves the list; one whose dismissal failed swipes back.
        scope.launch { if (!done.await()) swipe.reset() }
        Unit
    }
    SwipeToDismissBox(
        state = swipe,
        backgroundContent = { SwipeBackground(swipe.dismissDirection, addLabel, dismissLabel) },
        enableDismissFromStartToEnd = !item.queued,
        onDismiss = { direction ->
            when (direction) {
                SwipeToDismissBoxValue.StartToEnd -> {
                    if (!item.queued) queue()
                    // Queued rows stay in the list (M2-S4), so this one springs back.
                    scope.launch { swipe.reset() }
                }
                SwipeToDismissBoxValue.EndToStart -> dismiss()
                SwipeToDismissBoxValue.Settled -> Unit
            }
        },
    ) {
        EpisodeRow(
            item,
            withShow = true,
            onOpen = onOpen,
            actions = viewModel.actions,
            onDownload = onDownload,
            modifier = Modifier
                .background(PodplayerTheme.colors.background)
                .testTag(newRowTag(item.id))
                .semantics {
                    customActions = listOf(
                        CustomAccessibilityAction(queueLabel) { queue(); true },
                        CustomAccessibilityAction(dismissLabel) { dismiss(); true },
                    )
                },
            compact = true,
            menu = { RowMenu(title, queueLabel, dismissLabel, onQueue = queue, onDismiss = dismiss) },
        )
    }
}

/** What a swipe will do, shown under the row as it moves. Nothing while the row is at rest. */
@Composable
private fun RowScope.SwipeBackground(direction: SwipeToDismissBoxValue, addLabel: String, dismissLabel: String) {
    if (direction == SwipeToDismissBoxValue.Settled) return
    val colors = PodplayerTheme.colors
    val toQueue = direction == SwipeToDismissBoxValue.StartToEnd
    Row(
        Modifier.fillMaxSize().background(colors.surfaceElevated).padding(horizontal = 24.dp),
        horizontalArrangement = if (toQueue) Arrangement.Start else Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val icon = if (toQueue) R.drawable.ic_queue_add else R.drawable.ic_done
        Icon(painterResource(icon), contentDescription = null, tint = if (toQueue) colors.accent else colors.accentSecondary)
        Spacer(Modifier.width(8.dp))
        Text(if (toQueue) addLabel else dismissLabel, style = MaterialTheme.typography.labelLarge, color = colors.textPrimary, maxLines = 1)
    }
}

/** The row's "More actions" button: the swipe actions as menu items, for anyone who can't or won't swipe. */
@Composable
private fun RowMenu(title: String, queueLabel: String, dismissLabel: String, onQueue: () -> Unit, onDismiss: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(painterResource(R.drawable.ic_more_vert), contentDescription = stringResource(R.string.action_more_episode, title))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text(queueLabel) }, onClick = { open = false; onQueue() })
            DropdownMenuItem(text = { Text(dismissLabel) }, onClick = { open = false; onDismiss() })
        }
    }
}

/** "N episodes dismissed" with Undo after each dismissal (M2-S4). A newer one replaces the bar. */
@Composable
private fun DismissUndoBar(viewModel: HomeViewModel) {
    val snackbars = LocalSnackbars.current
    val resources = LocalResources.current
    LaunchedEffect(viewModel, snackbars) {
        viewModel.dismissals.collectLatest { dismissal ->
            val result = snackbars.showSnackbar(
                message = resources.getQuantityString(R.plurals.home_dismissed, dismissal.count, dismissal.count),
                actionLabel = resources.getString(R.string.undo),
                withDismissAction = true,
                // "Dismiss all" can take hundreds of episodes: more time to take it back.
                duration = if (dismissal.count > 1) SnackbarDuration.Long else SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) viewModel.undoDismiss(dismissal)
        }
    }
}

/** How many rows before the end Home asks for older episodes. */
private const val LOAD_MORE_AHEAD = 5

private val CONTINUE_ARTWORK = 72.dp
