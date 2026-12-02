/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.browse

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.first
import us.dikarya.podplayer.core.data.repo.KeepAsideResult
import us.dikarya.podplayer.core.data.repo.Repositories
import us.dikarya.podplayer.core.data.repo.SubscribeResult
import us.dikarya.podplayer.core.feed.ParsedFeed
import us.dikarya.podplayer.core.feed.opml.OpmlFeed
import us.dikarya.podplayer.core.net.UrlProblem

sealed interface SubscribeOutcome {
    data class Subscribed(val feedId: Long) : SubscribeOutcome

    data class AlreadySubscribed(val feedId: Long) : SubscribeOutcome

    data class Refused(val problem: UrlProblem) : SubscribeOutcome

    data object LibraryClosed : SubscribeOutcome
}

sealed interface KeepAsideOutcome {
    data class Stored(val feedId: Long) : KeepAsideOutcome

    data class Refused(val problem: UrlProblem) : KeepAsideOutcome

    data object LibraryClosed : KeepAsideOutcome
}

data class ImportSummary(val added: Int, val alreadySubscribed: Int, val refused: Int)

/**
 * A new subscription to [feedId] was saved, then saving its preview's episodes failed ([cause]); a refresh was
 * still asked for. No message of its own: the cause's could quote the feed's address (a secret).
 */
class PreviewNotSaved(val feedId: Long, cause: Exception) : Exception(null, cause)

/**
 * A failed write's class for the log, with the underlying cause for [PreviewNotSaved]
 * (`PreviewNotSaved(SQLiteFullException)`). Class names only: messages could quote a feed's address (a secret).
 */
fun writeFailureName(e: Throwable): String = when (e) {
    is PreviewNotSaved -> "PreviewNotSaved(${e.cause?.javaClass?.simpleName})"
    else -> e.javaClass.simpleName
}

/**
 * Subscribing from Discover. [refresh] fetches a feed (or all, for null) when a network is there; it is the
 * jobs layer's refresh, so the fetch goes through the gate with the feed's own policy.
 */
class Subscriptions(
    private val repositories: suspend () -> Repositories?,
    /** SPEC §9: the owner's "Download new episodes" default for new shows (`AppSettings.autoDownloadNewShows`). */
    private val autoDownloadDefault: suspend () -> Boolean = { false },
    private val refresh: (feedId: Long?) -> Unit,
) {
    /**
     * [ownerTyped] is true only for an address the owner typed or pasted (its host is approved, SPEC §3); false for
     * search results and OPML imports. A [preview] already fetched is applied at once, so the show page has its
     * episodes without waiting for the refresh; also to a show already subscribed that has no episodes yet.
     *
     * The subscription and its episodes are separate writes (CodeRabbit review, PR #10). Once the subscription is
     * saved a refresh is always asked for, even if saving the preview's episodes fails; that failure is thrown as
     * [PreviewNotSaved], so callers counting new shows still count this one. Subscribing again applies the preview.
     */
    suspend fun subscribe(url: String, ownerTyped: Boolean, preview: ParsedFeed? = null): SubscribeOutcome {
        val repos = repositories() ?: return SubscribeOutcome.LibraryClosed
        return when (val result = repos.feeds.subscribe(url, ownerTyped, autoDownloadDefault())) {
            is SubscribeResult.Refused -> SubscribeOutcome.Refused(result.problem)
            is SubscribeResult.AlreadySubscribed -> {
                if (preview != null && repos.episodes.forFeed(result.feedId).first().isEmpty()) {
                    try {
                        repos.feeds.applyRefresh(result.feedId, preview)
                    } finally {
                        refresh(result.feedId)
                    }
                }
                SubscribeOutcome.AlreadySubscribed(result.feedId)
            }
            is SubscribeResult.Subscribed -> {
                try {
                    // Same parser and limits as a refresh; the refresh below records validators and redirects.
                    if (preview != null) repos.feeds.applyRefresh(result.feedId, preview)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw PreviewNotSaved(result.feedId, e)
                } finally {
                    refresh(result.feedId)
                }
                SubscribeOutcome.Subscribed(result.feedId)
            }
        }
    }

    /**
     * Keeps a previewed show aside, unsubscribed, so its episodes can be played (SPEC §12). [preview] is the feed
     * already fetched; nothing more is fetched and no refresh is asked for.
     */
    suspend fun keepAside(url: String, preview: ParsedFeed): KeepAsideOutcome {
        val repos = repositories() ?: return KeepAsideOutcome.LibraryClosed
        return when (val result = repos.feeds.keepAside(url, preview)) {
            is KeepAsideResult.Stored -> KeepAsideOutcome.Stored(result.feedId)
            is KeepAsideResult.Refused -> KeepAsideOutcome.Refused(result.problem)
        }
    }

    /**
     * OPML import (SPEC §4): every feed with [ownerTyped] false, then one refresh of everything. A failed write
     * throws, but the feeds subscribed before it stay and are still refreshed.
     */
    suspend fun importAll(feeds: List<OpmlFeed>): ImportSummary? {
        val repos = repositories() ?: return null
        var added = 0
        var already = 0
        var refused = 0
        val autoDownload = autoDownloadDefault()
        try {
            for (feed in feeds) {
                when (repos.feeds.subscribe(feed.feedUrl, ownerTyped = false, autoDownload = autoDownload)) {
                    is SubscribeResult.Subscribed -> added++
                    is SubscribeResult.AlreadySubscribed -> already++
                    is SubscribeResult.Refused -> refused++
                }
            }
        } finally {
            if (added > 0) refresh(null)
        }
        return ImportSummary(added, already, refused)
    }
}
