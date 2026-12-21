/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.core.jobs.chapters

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.dikarya.podplayer.core.data.logs.AppLog
import us.dikarya.podplayer.core.data.media.MediaPaths
import us.dikarya.podplayer.core.data.repo.ChapterChoice
import us.dikarya.podplayer.core.data.repo.Repositories
import us.dikarya.podplayer.core.feed.chapters.ChaptersJson
import us.dikarya.podplayer.core.feed.chapters.ChaptersResult
import us.dikarya.podplayer.core.jobs.Messages
import us.dikarya.podplayer.core.jobs.download.KeyedLocks
import us.dikarya.podplayer.core.model.ChapterProblem
import us.dikarya.podplayer.core.model.ChapterSource
import us.dikarya.podplayer.core.model.DownloadState
import us.dikarya.podplayer.core.net.AddressPolicy
import us.dikarya.podplayer.core.net.BodyLimit
import us.dikarya.podplayer.core.net.FetchResult
import us.dikarya.podplayer.core.net.NetError
import us.dikarya.podplayer.core.net.NetGate
import us.dikarya.podplayer.core.net.UrlCheck
import us.dikarya.podplayer.core.net.UrlPolicy

/**
 * Loads an episode's chapters (M2-S1), one episode at a time and never in bulk.
 *
 * - [ensure] runs when the owner opens an episode's page and when the player loads an episode: the feed's chapters
 *   file through the gated client (the feed's own approved host only, [BodyLimit.CHAPTERS], conditional GET with
 *   the stored validators), tried again at most every [RECHECK_MS] (or [RETRY_MS] after a network failure), or at
 *   once when the feed names a different file; then the downloaded file's chapters, if not read yet.
 * - [afterDownload] runs when a download finishes and only reads that file: no request is ever made from it.
 *
 * A failure keeps the last good chapters and is recorded with its reason. Feed chapters win over file chapters
 * (ChapterRepository); a change of choice goes to the app log.
 */
class ChapterLoader(
    private val repositories: suspend () -> Repositories?,
    private val gate: () -> NetGate,
    private val paths: MediaPaths,
    private val reader: FileChapterReader,
    private val log: AppLog,
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val locks = KeyedLocks()

    /** The feed's chapters (when due) and the downloaded file's (when not read yet). Never throws but cancellation. */
    suspend fun ensure(episodeId: Long) = guarded(episodeId) { repos ->
        feed(repos, episodeId)
        file(repos, episodeId)
    }

    /** After a download of [episodeId] finished: its file's chapters. Makes no network request. */
    suspend fun afterDownload(episodeId: Long) = guarded(episodeId) { repos -> file(repos, episodeId) }

    private suspend fun guarded(episodeId: Long, block: suspend (Repositories) -> Unit) {
        try {
            val repos = repositories() ?: return
            locks.withLock(episodeId) { block(repos) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e(TAG, "Loading chapters for episode $episodeId failed", e)
        }
    }

    private suspend fun feed(repos: Repositories, episodeId: Long) {
        val address = repos.chapters.address(episodeId)
        if (address == null) {
            // The feed no longer names a chapters file: its old chapters go too.
            repos.chapters.drop(episodeId, ChapterSource.Feed)?.let { record(episodeId, it) }
            return
        }
        // Only JSON chapters exist in Podcasting 2.0; a feed that declares another type is skipped.
        val type = address.type
        if (type != null && !type.contains("json", ignoreCase = true)) return
        val state = repos.chapters.state(episodeId, ChapterSource.Feed)
        val sameAddress = state?.url == address.url
        if (state != null && sameAddress) {
            val wait = if (state.problem?.transient == true) RETRY_MS else RECHECK_MS
            if (clock() - state.attemptAt in 0 until wait) return
        }
        val url = when (val check = UrlPolicy.checkFeedUrl(address.url)) {
            is UrlCheck.Allowed -> check.url
            is UrlCheck.Rejected -> {
                repos.chapters.saveProblem(episodeId, ChapterSource.Feed, ChapterProblem.Refused, url = address.url)?.let { record(episodeId, it) }
                log.w(TAG, "Episode $episodeId: its chapters address isn't one this app can use (${check.problem.name})")
                return
            }
        }
        val episode = repos.episodes.get(episodeId) ?: return
        val feed = repos.feeds.get(episode.feedId) ?: return
        val policy = feed.ownerApprovedHost?.let { AddressPolicy.approvingHosts(it) } ?: AddressPolicy.Default
        val validators = state?.validators?.takeIf { sameAddress && state.count > 0 && !it.isEmpty }
        val choice = when (val result = gate().fetch(url, BodyLimit.CHAPTERS, policy, validators)) {
            // Only an answer to the validators we sent (stored chapters from this same address) means "still good". A
            // 304 to a plain request is a server fault: a failed try, so the retry wait applies (CodeRabbit, PR #31).
            is FetchResult.NotModified -> if (validators != null) {
                repos.chapters.stillGood(episodeId, ChapterSource.Feed)
            } else {
                log.w(TAG, "Episode $episodeId: chapters from ${url.host} answered \"not modified\" to a request that asked for no copy")
                repos.chapters.saveProblem(episodeId, ChapterSource.Feed, ChapterProblem.Network, url = address.url)
            }
            is FetchResult.Failure -> {
                val problem = problemFor(result.error)
                log.w(TAG, "Episode $episodeId: chapters from ${url.host} failed: ${Messages.net(result.error)}")
                repos.chapters.saveProblem(episodeId, ChapterSource.Feed, problem, url = address.url)
            }
            is FetchResult.Success -> when (val parsed = withContext(io) { ChaptersJson.parse(result.body) }) {
                is ChaptersResult.Ok -> repos.chapters.saveChapters(
                    episodeId,
                    ChapterSource.Feed,
                    parsed.chapters,
                    url = address.url,
                    validators = result.validators,
                )
                is ChaptersResult.Rejected -> {
                    log.w(TAG, "Episode $episodeId: the chapters file from ${url.host} was refused (${parsed.problem}); the last good chapters are kept")
                    repos.chapters.saveProblem(episodeId, ChapterSource.Feed, parsed.problem, url = address.url)
                }
            }
        }
        choice?.let { record(episodeId, it) }
    }

    private suspend fun file(repos: Repositories, episodeId: Long) {
        val media = repos.media.get(episodeId)
        val state = repos.chapters.state(episodeId, ChapterSource.File)
        val path = media?.relativePath?.takeIf { media.state == DownloadState.Complete }
        if (path == null || media.completedAt == null) {
            // No finished download: chapters read from an earlier one may not match what streams.
            if (state != null) repos.chapters.drop(episodeId, ChapterSource.File)?.let { record(episodeId, it) }
            return
        }
        if (state?.fileCompletedAt == media.completedAt) return
        val file = paths.resolve(path) ?: return
        val choice = when (val result = withContext(io) { reader.read(file) }) {
            is ChaptersResult.Ok -> repos.chapters.saveChapters(episodeId, ChapterSource.File, result.chapters, fileCompletedAt = media.completedAt)
            is ChaptersResult.Rejected -> {
                log.w(TAG, "Episode $episodeId: the downloaded file's chapters were refused (${result.problem})")
                repos.chapters.saveProblem(episodeId, ChapterSource.File, result.problem, fileCompletedAt = media.completedAt)
            }
        }
        choice?.let { record(episodeId, it) }
    }

    private fun record(episodeId: Long, choice: ChapterChoice) {
        if (!choice.changed) return
        val what = when (choice.source) {
            ChapterSource.Feed -> "${choice.count} chapters from the feed's chapters file"
            ChapterSource.File -> "${choice.count} chapters from the downloaded file"
            null -> "no chapters"
        }
        log.i(TAG, "Episode $episodeId now uses $what")
    }

    private fun problemFor(error: NetError): ChapterProblem = when (error) {
        is NetError.TooLarge -> ChapterProblem.TooLarge
        is NetError.InvalidUrl, is NetError.BlockedAddress, is NetError.BadRedirect, is NetError.TooManyRedirects -> ChapterProblem.Refused
        is NetError.HttpStatus -> if (error.code in 400..499 && error.code != 408 && error.code != 429) ChapterProblem.Refused else ChapterProblem.Network
        NetError.TimedOut, NetError.Stalled, is NetError.Network, is NetError.Storage -> ChapterProblem.Network
    }

    companion object {
        private const val TAG = "Chapters"

        /** A chapters file that was read (or refused) is asked for again after a week at the soonest. */
        const val RECHECK_MS = 7L * 24 * 60 * 60 * 1000

        /** After a network failure: an hour. */
        const val RETRY_MS = 60L * 60 * 1000
    }
}
