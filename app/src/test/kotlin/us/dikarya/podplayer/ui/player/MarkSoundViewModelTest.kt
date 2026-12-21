/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.player

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import us.dikarya.podplayer.core.data.repo.AddSoundResult
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.CapturedSound
import us.dikarya.podplayer.core.model.DecodeProblem
import us.dikarya.podplayer.core.model.NewSoundTemplate
import us.dikarya.podplayer.core.model.SoundCaptureResult
import us.dikarya.podplayer.core.model.SoundTemplateRules
import us.dikarya.podplayer.ui.browse.BrowseTestEnv
import us.dikarya.podplayer.ui.browse.awaitState
import us.dikarya.podplayer.ui.browse.eventually
import us.dikarya.podplayer.ui.show.ShowViewModel

/** M2-S6 "Mark ad sound": capture around the position, trim 1 to 4 s, pick a category, save for the show. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class MarkSoundViewModelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val env by lazy { BrowseTestEnv(tmp.root) }

    @After
    fun tearDown() = env.close()

    /** 10 s captured from 21 s: each sample says which tenth of a second it is in (0.00 to 0.99). */
    private fun captured(feedId: Long, episodeId: Long, startMs: Long = 21_000): CapturedSound {
        val samples = SoundTemplateRules.msToSamples(SoundTemplateRules.CAPTURE_MS)
        return CapturedSound(episodeId, feedId, startMs, FloatArray(samples) { (it / 1_600) / 100f })
    }

    private fun ready(positionMs: Long = 30_000): Triple<Long, Long, MarkSoundViewModel> {
        val feed = env.show("Alpha", episodes = 1)
        val episode = env.episodeIds(feed).single()
        env.capture = { _, _ -> SoundCaptureResult.Captured(captured(feed, episode)) }
        val vm = MarkSoundViewModel(env.deps, episode, positionMs)
        awaitState(vm.state) { it is MarkSoundUiState.Ready }
        return Triple(feed, episode, vm)
    }

    private val MarkSoundViewModel.ready get() = state.value as MarkSoundUiState.Ready

    @Test
    fun theTrimStartsAsTheThreeSecondsBeforeThePosition() {
        val (_, episode, vm) = ready(positionMs = 30_000)
        assertEquals(listOf(episode to 30_000L), env.captures)
        val state = vm.ready
        assertEquals("Alpha 1", state.episodeTitle)
        assertEquals(21_000L, state.captureStartMs)
        assertEquals(10_000L, state.captureMs)
        assertEquals(6_000L, state.trimStartMs)
        assertEquals(9_000L, state.trimEndMs)
        assertEquals(Waveform.COLUMNS, state.peaks.size)
        assertEquals(BreakCategory.PaidAd, state.category)
    }

    @Test
    fun theTrimIsHeldToOneToFourSecondsInsideTheCapture() {
        val (_, _, vm) = ready()
        vm.setTrim(1_000, 9_000)
        assertEquals(4_000L, vm.ready.trimMs)
        vm.setTrim(5_000, 5_200)
        assertEquals(SoundTemplateRules.MIN_LENGTH_MS, vm.ready.trimMs)
        vm.setTrim(9_800, 10_000)
        assertTrue(vm.ready.trimStartMs >= 0 && vm.ready.trimEndMs <= 10_000)
        assertEquals(SoundTemplateRules.MIN_LENGTH_MS, vm.ready.trimMs)
    }

    @Test
    fun savingStoresTheTrimmedSoundForTheShowAndStartsASearch() = runBlocking {
        val (feed, episode, vm) = ready()
        vm.setTrim(2_000, 4_500)
        vm.setCategory(BreakCategory.CrossPromo)
        vm.setName("  Promo   bell ")
        vm.save()
        awaitState(vm.state) { it == MarkSoundUiState.Saved }
        assertEquals(1, env.soundSaves.get())
        val sound = env.repos.soundTemplates.forShow(feed).first().single()
        assertEquals(BreakCategory.CrossPromo, sound.category)
        assertEquals("Promo bell", sound.name)
        assertEquals(2_500L, sound.lengthMs)
        assertEquals(episode, sound.sourceEpisodeId)
        assertEquals(23_000L, sound.sourceStartMs)
        val pcm = env.repos.soundTemplates.pcm(sound.id)!!
        assertEquals(SoundTemplateRules.msToSamples(2_500), pcm.size)
        assertEquals("from 2 s into the capture", 0.20f, pcm.first(), 0.001f)
        assertEquals(0.44f, pcm.last(), 0.001f)
    }

    @Test
    fun aShowWithTwentySoundsSaysSoAndKeepsTheScreen() = runBlocking {
        val (feed, _, vm) = ready()
        repeat(SoundTemplateRules.MAX_TEMPLATES_PER_SHOW) {
            val added = env.repos.soundTemplates.add(NewSoundTemplate(feed, BreakCategory.PaidAd, null, FloatArray(16_000), null, null))
            assertTrue(added is AddSoundResult.Added)
        }
        vm.save()
        val state = awaitState(vm.state) { it is MarkSoundUiState.Ready && !it.saving && it.problem != null } as MarkSoundUiState.Ready
        assertEquals(SoundSaveProblem.TooMany, state.problem)
        assertEquals(0, env.soundSaves.get())
    }

    @Test
    fun aStreamedEpisodeSaysItMustBeDownloaded() {
        val feed = env.show("Alpha", episodes = 1)
        val vm = MarkSoundViewModel(env.deps, env.episodeIds(feed).single(), 5_000)
        assertEquals(MarkSoundUiState.NotDownloaded, awaitState(vm.state) { it != MarkSoundUiState.Loading })
    }

    @Test
    fun aDecodeFailureOrCrashIsAPlainMessage() {
        val feed = env.show("Alpha", episodes = 1)
        val episode = env.episodeIds(feed).single()
        env.capture = { _, _ -> SoundCaptureResult.Failed(DecodeProblem.NoDecoder) }
        val failed = MarkSoundViewModel(env.deps, episode, 5_000)
        assertEquals(MarkSoundUiState.Failed(DecodeProblem.NoDecoder), awaitState(failed.state) { it != MarkSoundUiState.Loading })
        env.capture = { _, _ -> throw IllegalStateException("boom") }
        val crashed = MarkSoundViewModel(env.deps, episode, 5_000)
        assertEquals(MarkSoundUiState.Failed(DecodeProblem.Unreadable), awaitState(crashed.state) { it != MarkSoundUiState.Loading })
    }

    @Test
    fun theWaveformIsThePeakOfEachSlice() {
        val pcm = FloatArray(1_000) { if (it == 249) -0.8f else if (it == 900) Float.NaN else 0.1f }
        val peaks = Waveform.peaks(pcm, columns = 4)
        assertEquals(listOf(0.8f, 0.1f, 0.1f, 0.1f), peaks)
        assertEquals(3, Waveform.peaks(FloatArray(3) { 2f }, columns = 10).size)
        assertEquals(listOf(1f, 1f, 1f), Waveform.peaks(FloatArray(3) { 2f }, columns = 10))
        assertEquals(emptyList<Float>(), Waveform.peaks(FloatArray(0)))
    }

    @Test
    fun timesShowTenthsOfASecond() {
        assertEquals("0:04.2", tenthsText(4_240))
        assertEquals("1:00.0", tenthsText(59_960))
        assertEquals("1:02:03.5", tenthsText(3_723_500))
    }

    @Test
    fun theShowPageListsItsSoundsAndDeletesThem() = runBlocking {
        val feed = env.show("Alpha", episodes = 1)
        val id = (env.repos.soundTemplates.add(NewSoundTemplate(feed, BreakCategory.PaidAd, "Bell", FloatArray(24_000), null, null)) as AddSoundResult.Added).id
        val show = ShowViewModel(env.deps, feed)
        assertEquals(listOf("Bell"), awaitState(show.sounds) { it.isNotEmpty() }.map { it.name })
        show.deleteSound(id)
        awaitState(show.sounds) { it.isEmpty() }
        eventually { runBlocking { env.repos.soundTemplates.get(id) == null } }
    }
}
