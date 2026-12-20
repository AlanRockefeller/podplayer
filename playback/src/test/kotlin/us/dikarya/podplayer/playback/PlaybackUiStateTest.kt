/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

@file:OptIn(UnstableApi::class)

package us.dikarya.podplayer.playback

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** What [PlaybackClient] reads from the session's player into [PlaybackUiState], beyond the plain fields. */
@RunWith(AndroidJUnit4::class)
class PlaybackUiStateTest {
    private class StubPlayer(private val stub: State) : SimpleBasePlayer(Looper.getMainLooper()) {
        override fun getState(): State = stub
    }

    private fun player(
        error: PlaybackException? = null,
        seekable: Boolean = true,
        commands: Player.Commands = Player.Commands.Builder().addAllCommands().build(),
    ): Player = StubPlayer(
        SimpleBasePlayer.State.Builder()
            .setAvailableCommands(commands)
            .setPlaylist(listOf(SimpleBasePlayer.MediaItemData.Builder("1").setIsSeekable(seekable).build()))
            .setPlaybackState(if (error != null) Player.STATE_IDLE else Player.STATE_READY)
            .setPlayWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlayerError(error)
            .build(),
    )

    /**
     * UI2-4: after an error ExoPlayer keeps playWhenReady set (idle, with playerError), which the screens read as
     * playing; the state says it stopped.
     */
    @Test
    fun aPlayerThatStoppedOnAnErrorIsFailed() {
        val error = PlaybackException("unsupported container", null, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)
        assertTrue(stoppedOnError(player(error = error)))
        assertFalse(stoppedOnError(player()))
    }

    /** UI2-8: a stream with no length or index can't seek; the seek bar must know before a seek is dropped. */
    @Test
    fun seekableOnlyWhenTheEpisodeAndTheSessionAllowIt() {
        assertTrue(canSeekIn(player()))
        assertFalse("the stream can't seek", canSeekIn(player(seekable = false)))
        val noSeek = Player.Commands.Builder().addAllCommands().remove(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM).build()
        assertFalse("the session doesn't offer it", canSeekIn(player(commands = noSeek)))
    }
}
