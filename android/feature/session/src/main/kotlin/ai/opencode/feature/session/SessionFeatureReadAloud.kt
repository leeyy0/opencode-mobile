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
import ai.opencode.server.model.OpenCodeTranscriptItem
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
    val handledReplyKey: String? = null,
    val suppressRunEnd: Boolean = false,
) {
    val isActive: Boolean get() = status == ReadAloudStatus.preparing || status == ReadAloudStatus.speaking
}

internal fun SessionFeature.reduceReadAloud(state: State, action: Action): Reduced<State, Action>? = when (action) {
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
            Reduced(state.copy(readAloud = current.copy(status = ReadAloudStatus.idle, chunkIndex = 0, chunkCount = 0, failure = null)))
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

internal fun SessionFeature.stopReadAloud(
    state: State,
    reset: Boolean = false,
    suppressRunEnd: Boolean = state.readAloud.suppressRunEnd,
): Reduced<State, Action> {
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
        generation = if (wasActive || current.status == ReadAloudStatus.failed) current.generation + 1 else current.generation,
        suppressRunEnd = suppressRunEnd,
    )
    if (stopped == current) return Reduced(state)
    return Reduced(state.copy(readAloud = stopped), if (wasActive) Effect.cancel(CancelID.ReadAloud) else Effect.none())
}

internal fun SessionFeature.onReadAloudRunningChanged(old: Boolean, new: Boolean, state: State): Reduced<State, Action> =
    if (!old && new) stopReadAloud(state, suppressRunEnd = false) else Reduced(state)

internal fun SessionFeature.onReadAloudInterruptingChanged(old: Boolean, new: Boolean, state: State): Reduced<State, Action> = when {
    !old && new -> if (experimentalFeatures(ExperimentalFeature.readAloud)) {
        stopReadAloud(state, suppressRunEnd = true)
    } else {
        Reduced(state)
    }
    old && !new && state.isRunning && state.readAloud.suppressRunEnd -> stopReadAloud(state, suppressRunEnd = false)
    else -> Reduced(state)
}

internal fun SessionFeature.onReadAloudAudioConflictChanged(old: Boolean, new: Boolean, state: State): Reduced<State, Action> =
    if (!old && new) stopReadAloud(state) else Reduced(state)

internal fun SessionFeature.onReadAloudVisibilityChanged(old: Boolean, new: Boolean, state: State): Reduced<State, Action> =
    if (old && !new) stopReadAloud(state) else Reduced(state)

internal fun SessionFeature.onReadAloudTaskChanged(state: State): Reduced<State, Action> =
    stopReadAloud(state, reset = true)

private data class AssistantReply(val key: String, val texts: List<String>)

private fun latestAssistantReply(items: List<OpenCodeTranscriptItem>): AssistantReply? {
    val texts = ArrayList<String>()
    var assistantID: String? = null
    var userID: String? = null
    for (item in items.asReversed()) {
        when (item) {
            is OpenCodeTranscriptItem.AssistantMarkdown -> {
                if (item.text.isNotBlank()) {
                    texts += item.text
                    if (assistantID == null) assistantID = item.id
                }
            }
            is OpenCodeTranscriptItem.UserText -> {
                userID = item.id
                break
            }
            is OpenCodeTranscriptItem.UserImages -> {
                userID = item.id.removeSuffix("-images")
                break
            }
            is OpenCodeTranscriptItem.UserFiles -> {
                userID = item.id.removeSuffix("-files")
                break
            }
            else -> {}
        }
    }
    if (texts.isEmpty()) return null
    return AssistantReply(key = "${userID.orEmpty()}|${assistantID.orEmpty()}", texts = texts.asReversed())
}

internal fun SessionFeature.maybeAutoRead(state: State): Reduced<State, Action> {
    if (!experimentalFeatures(ExperimentalFeature.readAloud)) return Reduced(state)
    val reply = latestAssistantReply(state.items) ?: return Reduced(state)
    val current = state.readAloud
    val suppressed = current.suppressRunEnd
    val handled = state.copy(
        readAloud = current.copy(
            suppressRunEnd = false,
            handledReplyKey = reply.key,
        ),
    )
    if (reply.key == current.handledReplyKey) return Reduced(handled)
    if (suppressed) return Reduced(handled)
    val session = state.session ?: return Reduced(handled)
    if (session.parentID != null) return Reduced(handled)
    if (!state.watchesTranscript || state.isRunning || state.callOwnsAudio) return Reduced(handled)
    if (state.hasLiveDictation || state.dictationHold != null) return Reduced(handled)
    if (current.isActive) return Reduced(handled)
    val apiKey = shared(SharedKeys.shotgunAPIKey).value.orEmpty().trim()
    if (apiKey.isEmpty()) return Reduced(handled)
    val spoken = spokenReplyText(reply.texts)
    if (spoken.isBlank()) return Reduced(handled)
    val voice = shared(VoiceSharedKeys.readAloudVoice).value
    val speed = shared(VoiceSharedKeys.readAloudSpeed).value
    val generation = current.generation + 1
    val request = ReadAloudRequest(text = spoken, voice = voice, speed = speed, apiKey = apiKey)
    val reading = handled.copy(
        readAloud = handled.readAloud.copy(
            status = ReadAloudStatus.preparing,
            chunkIndex = 0,
            chunkCount = 0,
            failure = null,
            generation = generation,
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
