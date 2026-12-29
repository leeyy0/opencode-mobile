package ai.opencode.feature.session

import ai.opencode.core.experiments.ExperimentalFeature
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.cancellable
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.CancelID
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.feature.transcript.spokenReplyText
import ai.opencode.feature.voice.ReadAloudException
import ai.opencode.feature.voice.ReadAloudFailure
import ai.opencode.feature.voice.ReadAloudRequest
import ai.opencode.feature.voice.VoiceSharedKeys
import kotlinx.coroutines.CancellationException

enum class ReadAloudStatus {
    idle,
    preparing,
    speaking,
    failed,
}

data class ReadAloudState(
    val status: ReadAloudStatus = ReadAloudStatus.idle,
    val chunkIndex: Int = 0,
    val chunkCount: Int = 0,
    val failure: ReadAloudFailure? = null,
    val generation: Int = 0,
    val replyID: String? = null,
) {
    val isActive: Boolean get() = status == ReadAloudStatus.preparing || status == ReadAloudStatus.speaking
}

internal fun SessionFeature.reduceReadAloud(state: State, action: Action): Reduced<State, Action>? = when (action) {
    is Action.ReadAloudTapped -> toggleReadAloud(state, action)
    is Action.ReadAloudChunkStarted -> {
        val current = state.readAloud
        if (action.generation != current.generation || !current.isActive) {
            Reduced(state)
        } else {
            Reduced(
                state.copy(
                    readAloud = current.copy(
                        status = ReadAloudStatus.speaking,
                        chunkIndex = action.index,
                        chunkCount = action.total,
                    ),
                ),
            )
        }
    }
    is Action.ReadAloudFinished -> {
        val current = state.readAloud
        if (action.generation != current.generation || !current.isActive) {
            Reduced(state)
        } else {
            Reduced(state.copy(readAloud = current.copy(status = ReadAloudStatus.idle, chunkIndex = 0, chunkCount = 0, failure = null, replyID = null)))
        }
    }
    is Action.ReadAloudFailed -> {
        val current = state.readAloud
        if (action.generation != current.generation || !current.isActive) {
            Reduced(state)
        } else {
            Reduced(state.copy(readAloud = current.copy(status = ReadAloudStatus.failed, failure = action.failure)))
        }
    }
    Action.ReadAloudStopTapped -> stopReadAloud(state)
    else -> null
}

private fun SessionFeature.toggleReadAloud(state: State, action: Action.ReadAloudTapped): Reduced<State, Action> {
    if (!experimentalFeatures(ExperimentalFeature.readAloud)) return Reduced(state)
    val current = state.readAloud
    if (current.isActive && current.replyID == action.replyID) return stopReadAloud(state)
    return startReadAloud(state, action.replyID, action.texts)
}

private fun SessionFeature.startReadAloud(state: State, replyID: String, texts: List<String>): Reduced<State, Action> {
    val spoken = spokenReplyText(texts)
    if (spoken.isBlank()) return Reduced(state)
    val current = state.readAloud
    val apiKey = shared(SharedKeys.shotgunAPIKey).value.orEmpty().trim()
    val voice = shared(VoiceSharedKeys.readAloudVoice).value
    val speed = shared(VoiceSharedKeys.readAloudSpeed).value
    val generation = current.generation + 1
    val request = ReadAloudRequest(text = spoken, voice = voice, speed = speed, apiKey = apiKey)
    val reading = state.copy(
        readAloud = current.copy(
            status = ReadAloudStatus.preparing,
            chunkIndex = 0,
            chunkCount = 0,
            failure = null,
            generation = generation,
            replyID = replyID,
        ),
    )
    val client = readAloudClient
    return Reduced(
        reading,
        Effect.run<Action> { send ->
            try {
                client.play(request) { index, total ->
                    send(Action.ReadAloudChunkStarted(generation, index, total))
                }
                send(Action.ReadAloudFinished(generation))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ReadAloudException) {
                send(Action.ReadAloudFailed(generation, error.failure))
            } catch (_: Exception) {
                send(Action.ReadAloudFailed(generation, ReadAloudFailure.Unavailable))
            }
        }.cancellable(CancelID.ReadAloud, cancelInFlight = true),
    )
}

internal fun SessionFeature.stopReadAloud(state: State, reset: Boolean = false): Reduced<State, Action> {
    val current = state.readAloud
    if (reset) {
        val cleared = ReadAloudState()
        if (current == cleared) return Reduced(state)
        return Reduced(state.copy(readAloud = cleared), if (current.isActive) Effect.cancel(CancelID.ReadAloud) else Effect.none())
    }
    val wasActive = current.isActive
    val stopped = current.copy(
        status = ReadAloudStatus.idle,
        chunkIndex = 0,
        chunkCount = 0,
        failure = null,
        replyID = null,
        generation = if (wasActive || current.status == ReadAloudStatus.failed) current.generation + 1 else current.generation,
    )
    if (stopped == current) return Reduced(state)
    return Reduced(state.copy(readAloud = stopped), if (wasActive) Effect.cancel(CancelID.ReadAloud) else Effect.none())
}

internal fun SessionFeature.onReadAloudRunningChanged(old: Boolean, new: Boolean, state: State): Reduced<State, Action> =
    if (!old && new) stopReadAloud(state) else Reduced(state)

internal fun SessionFeature.onReadAloudAudioConflictChanged(old: Boolean, new: Boolean, state: State): Reduced<State, Action> =
    if (!old && new) stopReadAloud(state) else Reduced(state)

internal fun SessionFeature.onReadAloudVisibilityChanged(old: Boolean, new: Boolean, state: State): Reduced<State, Action> =
    if (old && !new) stopReadAloud(state) else Reduced(state)

internal fun SessionFeature.onReadAloudTaskChanged(state: State): Reduced<State, Action> =
    stopReadAloud(state, reset = true)
