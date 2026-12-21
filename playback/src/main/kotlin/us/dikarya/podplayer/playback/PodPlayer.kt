/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

@file:OptIn(UnstableApi::class)

package us.dikarya.podplayer.playback

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.FlagSet
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.IdentityHashMap

/**
 * The player the media session exposes to every controller: our screens, the notification, the lock screen,
 * Bluetooth, the car. It routes the commands that carry rules through [PlaybackEngine]:
 * - every Play goes through the Bluetooth play gate (never auto-start on connect);
 * - skip back/forward use the owner's intervals (SPEC §10), clamped to the episode;
 * - "next" and "previous" (a car's or headset's track buttons) skip within the episode instead of changing
 *   episode, which is what a podcast listener means by them;
 * - every seek is logged with its cause;
 * - the playlist is a projection of the database queue (CLAUDE.md): a controller's additions go to the queue, and
 *   its other edits (clear, remove, replace, or setting an empty list) are ignored, so they can never end, skip or
 *   unload the episode (PLAY-1).
 * - the now-playing metadata (notification, lock screen, car) carries the current chapter's title as its second
 *   line (M2-S1); the item's own metadata, which our screens read, stays the episode's.
 */
class PodPlayer internal constructor(private val exo: ExoPlayer, private val engine: PlaybackEngine) : ForwardingPlayer(exo) {
    override fun play() = engine.requestPlay()

    override fun pause() = engine.requestPause()

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) engine.requestPlay() else engine.requestPause()
    }

    /**
     * Media3 answers Play on an ended episode by seeking to its start first, before [play] asks the Bluetooth gate.
     * An ignored automatic Play must leave the episode where it ended; an obeyed one starts it over itself
     * ([PlaybackEngine.requestPlay]).
     */
    override fun seekToDefaultPosition() {
        if (exo.playbackState == Player.STATE_ENDED) return
        super.seekToDefaultPosition()
    }

    override fun seekBack() = engine.skipBack()

    override fun seekForward() = engine.skipForward()

    override fun getSeekBackIncrement(): Long = engine.settings.skipBackSeconds * 1000L

    override fun getSeekForwardIncrement(): Long = engine.settings.skipForwardSeconds * 1000L

    override fun seekToNext() = engine.skipForward()

    override fun seekToPrevious() = engine.skipBack()

    override fun seekTo(positionMs: Long) = engine.requestSeek(positionMs)

    // PLAY-2: moving to another item (a watch's or another app's "next item", a car's queue list through Media3's
    // legacy skip-to-queue-item) starts that episode at its saved position, like every other way into an episode.
    override fun seekToDefaultPosition(mediaItemIndex: Int) = engine.requestSeekToItem(mediaItemIndex)

    override fun seekToNextMediaItem() = engine.requestSeekToItem(exo.currentMediaItemIndex + 1)

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        if (positionMs == C.TIME_UNSET) engine.requestSeekToItem(mediaItemIndex) else engine.requestSeekTo(mediaItemIndex, positionMs)
    }

    // A controller's additions go to the database queue, the source of truth for Up Next (CLAUDE.md); the player
    // holds what the queue says, so they are not added here too. The index is ignored: they go to the end.
    override fun addMediaItem(mediaItem: MediaItem) = engine.addToQueue(listOf(mediaItem))

    override fun addMediaItem(index: Int, mediaItem: MediaItem) = engine.addToQueue(listOf(mediaItem))

    override fun addMediaItems(mediaItems: List<MediaItem>) = engine.addToQueue(mediaItems)

    override fun addMediaItems(index: Int, mediaItems: List<MediaItem>) = engine.addToQueue(mediaItems)

    // PLAY-1: an emptied playlist made the player report STATE_ENDED, which counted as the end of the episode
    // (marked played, its position zeroed, out of Up Next). A controller's request to set items goes through
    // SessionCallback.onSetMediaItems first, which resolves nothing for an unknown id or a search: an empty answer
    // keeps what is loaded.
    override fun setMediaItems(mediaItems: List<MediaItem>) {
        if (mediaItems.isEmpty()) engine.ignorePlaylistEdit("an empty list of items") else super.setMediaItems(mediaItems)
    }

    override fun setMediaItems(mediaItems: List<MediaItem>, resetPosition: Boolean) {
        if (mediaItems.isEmpty()) engine.ignorePlaylistEdit("an empty list of items") else super.setMediaItems(mediaItems, resetPosition)
    }

    override fun setMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
        if (mediaItems.isEmpty()) {
            engine.ignorePlaylistEdit("an empty list of items")
        } else {
            super.setMediaItems(mediaItems, startIndex, startPositionMs)
        }
    }

    override fun clearMediaItems() = engine.ignorePlaylistEdit("clearing the playlist")

    override fun removeMediaItem(index: Int) = engine.ignorePlaylistEdit("removing an item")

    override fun removeMediaItems(fromIndex: Int, toIndex: Int) = engine.ignorePlaylistEdit("removing items")

    override fun replaceMediaItem(index: Int, mediaItem: MediaItem) = engine.ignorePlaylistEdit("replacing an item")

    override fun replaceMediaItems(fromIndex: Int, toIndex: Int, mediaItems: List<MediaItem>) = engine.ignorePlaylistEdit("replacing items")

    // PLAY-6: the loaded episode stays at index 0 (a move put it at 1 with no event, and the next queue edit removed
    // it while it played). The order of Up Next is the database queue's.
    override fun moveMediaItem(currentIndex: Int, newIndex: Int) = engine.ignorePlaylistEdit("moving an item")

    override fun moveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int) = engine.ignorePlaylistEdit("moving items")

    // PLAY-7: SPEC §10, finishing an episode marks it played, removes it from the queue and advances. "Repeat one"
    // looped it forever and "repeat all" went back to it, so both modes and shuffle stay off and aren't offered.
    override fun setRepeatMode(repeatMode: Int) = Unit

    override fun getRepeatMode(): Int = Player.REPEAT_MODE_OFF

    override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) = Unit

    override fun getShuffleModeEnabled(): Boolean = false

    /** The current chapter's title, shown under the episode title (M2-S1); null: the show's name, as without chapters. */
    private var chapterTitle: String? = null

    /**
     * Shows [title] as the current chapter. Only the session's metadata changes, so the item and its audio are
     * untouched (no glitch). Listeners hear it as Media3 sends every change: the change's own callback, then
     * onEvents with [Player.EVENT_MEDIA_METADATA_CHANGED] (CodeRabbit review, PR #31), on the application looper.
     */
    internal fun showChapter(title: String?) {
        if (Looper.myLooper() != applicationLooper) {
            Handler(applicationLooper).post { showChapter(title) }
            return
        }
        if (title == chapterTitle) return
        chapterTitle = title
        val metadata = mediaMetadata
        val listeners = wrappers.keys.toList()
        listeners.forEach { it.onMediaMetadataChanged(metadata) }
        val events = Player.Events(FlagSet.Builder().add(Player.EVENT_MEDIA_METADATA_CHANGED).build())
        listeners.forEach { it.onEvents(this, events) }
    }

    override fun getMediaMetadata(): MediaMetadata = withChapter(exo.mediaMetadata)

    private fun withChapter(metadata: MediaMetadata): MediaMetadata {
        val title = chapterTitle ?: return metadata
        return metadata.buildUpon().setArtist(title).setSubtitle(title).build()
    }

    override fun getAvailableCommands(): Player.Commands = ours(exo.availableCommands)

    override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)

    // The session learns of command changes from the listener's event, not from getAvailableCommands, so the event
    // carries the same commands ("next" on the last episode included).
    // ForwardingPlayer finds a listener to remove by identity, so each listener keeps its one wrapper.
    private val wrappers = IdentityHashMap<Player.Listener, Player.Listener>()

    override fun addListener(listener: Player.Listener) = super.addListener(wrappers.getOrPut(listener) { withOurCommands(listener) })

    override fun removeListener(listener: Player.Listener) {
        super.removeListener(wrappers.remove(listener) ?: return)
    }

    /** [commands] with our skips (where the episode can seek), and without repeat and shuffle (PLAY-7). */
    private fun ours(commands: Player.Commands): Player.Commands {
        val builder = commands.buildUpon().removeAll(Player.COMMAND_SET_REPEAT_MODE, Player.COMMAND_SET_SHUFFLE_MODE)
        if (commands.contains(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) {
            builder.addAll(Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD, Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS)
        }
        return builder.build()
    }

    /**
     * [listener], hearing every event, with available commands and metadata as [getAvailableCommands] and
     * [getMediaMetadata] report them. A proxy, not
     * Kotlin's `by`: every Player.Listener method is a Java default method, and `by` forwards none of those.
     */
    private fun withOurCommands(listener: Player.Listener): Player.Listener =
        Proxy.newProxyInstance(Player.Listener::class.java.classLoader, arrayOf(Player.Listener::class.java), CommandsHandler(listener))
            as Player.Listener

    private inner class CommandsHandler(private val listener: Player.Listener) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? = when (method.name) {
            "equals" -> proxy === args?.get(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "PodPlayer listener for $listener"
            "onAvailableCommandsChanged" -> listener.onAvailableCommandsChanged(ours(args!![0] as Player.Commands))
            "onMediaMetadataChanged" -> listener.onMediaMetadataChanged(withChapter(args!![0] as MediaMetadata))
            else -> try {
                method.invoke(listener, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
    }
}
