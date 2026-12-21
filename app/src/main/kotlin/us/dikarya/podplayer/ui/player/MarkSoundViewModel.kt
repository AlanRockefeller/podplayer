/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package us.dikarya.podplayer.ui.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import us.dikarya.podplayer.core.data.repo.AddSoundResult
import us.dikarya.podplayer.core.model.BreakCategory
import us.dikarya.podplayer.core.model.CapturedSound
import us.dikarya.podplayer.core.model.DecodeProblem
import us.dikarya.podplayer.core.model.NewSoundTemplate
import us.dikarya.podplayer.core.model.SoundCaptureResult
import us.dikarya.podplayer.core.model.SoundTemplateRules
import us.dikarya.podplayer.ui.browse.BrowseDeps

/** Why a sound wasn't saved. */
enum class SoundSaveProblem { TooMany, ShowGone, Failed }

sealed interface MarkSoundUiState {
    data object Loading : MarkSoundUiState

    /** Only a downloaded episode can be decoded. */
    data object NotDownloaded : MarkSoundUiState

    data class Failed(val problem: DecodeProblem) : MarkSoundUiState

    /**
     * The captured window ([captureStartMs] in the episode, [captureMs] long), its waveform as [peaks] (0..1, one per
     * column), and the owner's trim inside it, always 1 to 4 s.
     */
    data class Ready(
        val episodeTitle: String?,
        val captureStartMs: Long,
        val captureMs: Long,
        val peaks: List<Float>,
        val trimStartMs: Long,
        val trimEndMs: Long,
        val category: BreakCategory = BreakCategory.PaidAd,
        val name: String = "",
        val saving: Boolean = false,
        val problem: SoundSaveProblem? = null,
    ) : MarkSoundUiState {
        val trimMs: Long get() = trimEndMs - trimStartMs
    }

    data object Saved : MarkSoundUiState
}

/** The waveform the owner trims on: the loudest sample in each of [columns] equal slices, as 0..1. */
object Waveform {
    const val COLUMNS = 200

    fun peaks(pcm: FloatArray, columns: Int = COLUMNS): List<Float> {
        if (pcm.isEmpty() || columns <= 0) return emptyList()
        val n = minOf(columns, pcm.size)
        return List(n) { c ->
            val from = (c.toLong() * pcm.size / n).toInt()
            val to = ((c + 1L) * pcm.size / n).toInt().coerceAtLeast(from + 1)
            var peak = 0f
            for (i in from until to) {
                val v = pcm[i]
                if (!v.isNaN()) peak = maxOf(peak, abs(v))
            }
            peak.coerceAtMost(1f)
        }
    }
}

/**
 * M2-S6 "Mark ad sound": decodes the 10 s around where the owner was listening ([positionMs] in [episodeId]), offers
 * a trim of 1 to 4 s on its waveform, a category and an optional name, and saves the trimmed sound for the episode's
 * show; its downloads are then searched for it in the background.
 */
class MarkSoundViewModel(private val deps: BrowseDeps, private val episodeId: Long, private val positionMs: Long) : ViewModel() {
    private val mutableState = MutableStateFlow<MarkSoundUiState>(MarkSoundUiState.Loading)
    val state: StateFlow<MarkSoundUiState> = mutableState
    private var captured: CapturedSound? = null

    init {
        viewModelScope.launch {
            mutableState.value = try {
                when (val result = deps.captureSound.capture(episodeId, positionMs)) {
                    is SoundCaptureResult.Captured -> ready(result.sound)
                    SoundCaptureResult.NotDownloaded -> MarkSoundUiState.NotDownloaded
                    is SoundCaptureResult.Failed -> MarkSoundUiState.Failed(result.problem)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                deps.log.w(TAG, "Couldn't take the sound around the position", e)
                MarkSoundUiState.Failed(DecodeProblem.Unreadable)
            }
        }
    }

    private suspend fun ready(sound: CapturedSound): MarkSoundUiState {
        captured = sound
        val length = sound.lengthMs
        // The owner taps just after hearing it: start with the 3 s before the position.
        val at = (positionMs - sound.startMs).coerceIn(0, length)
        val trim = SoundTemplateRules.trim(at - DEFAULT_TRIM_MS, at, length) ?: return MarkSoundUiState.Failed(DecodeProblem.Unrecognized)
        val title = deps.repositories()?.episodes?.get(episodeId)?.title
        return MarkSoundUiState.Ready(title, sound.startMs, length, Waveform.peaks(sound.pcm), trim.startMs, trim.endMs)
    }

    /** Moves the trim, held to 1 to 4 s inside the capture. */
    fun setTrim(startMs: Long, endMs: Long) = updateReady { ready ->
        val trim = SoundTemplateRules.trim(startMs, endMs, ready.captureMs) ?: return@updateReady ready
        ready.copy(trimStartMs = trim.startMs, trimEndMs = trim.endMs, problem = null)
    }

    fun setCategory(category: BreakCategory) = updateReady { it.copy(category = category) }

    fun setName(name: String) = updateReady { it.copy(name = name.take(SoundTemplateRules.MAX_NAME_CHARS * 2)) }

    fun save() {
        val ready = mutableState.value as? MarkSoundUiState.Ready ?: return
        val sound = captured ?: return
        if (ready.saving) return
        mutableState.value = ready.copy(saving = true, problem = null)
        viewModelScope.launch {
            val from = SoundTemplateRules.msToSamples(ready.trimStartMs).coerceIn(0, sound.pcm.size)
            val to = SoundTemplateRules.msToSamples(ready.trimEndMs).coerceIn(from, sound.pcm.size)
            val new = NewSoundTemplate(sound.feedId, ready.category, ready.name, sound.pcm.copyOfRange(from, to), episodeId, sound.startMs + ready.trimStartMs)
            val problem = try {
                when (deps.repositories()?.soundTemplates?.add(new)) {
                    is AddSoundResult.Added -> null
                    AddSoundResult.TooMany -> SoundSaveProblem.TooMany
                    AddSoundResult.NoShow, null -> SoundSaveProblem.ShowGone
                    AddSoundResult.BadLength -> SoundSaveProblem.Failed
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                deps.log.w(TAG, "Saving a sound failed", e)
                SoundSaveProblem.Failed
            }
            if (problem == null) {
                deps.soundSaved()
                mutableState.value = MarkSoundUiState.Saved
            } else {
                updateReady { it.copy(saving = false, problem = problem) }
            }
        }
    }

    private inline fun updateReady(change: (MarkSoundUiState.Ready) -> MarkSoundUiState.Ready) {
        mutableState.update { current -> if (current is MarkSoundUiState.Ready) change(current) else current }
    }

    private companion object {
        const val TAG = "MarkSound"
        const val DEFAULT_TRIM_MS = 3_000L
    }
}
