package ai.opencode.feature.session

import ai.opencode.core.R as CoreR
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.observe
import ai.opencode.core.ui.OpenCodeNotice
import ai.opencode.core.ui.OpenCodeNoticeTone
import ai.opencode.core.ui.SFSymbol
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.voice.ReadAloudFailure
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

@Composable
internal fun ReadAloudBar(store: StoreOf<SessionFeature.State, Action>) {
    val readAloud by store.observe { it.readAloud }
    when (readAloud.status) {
        ReadAloudStatus.idle -> Unit
        ReadAloudStatus.preparing, ReadAloudStatus.speaking -> OpenCodeNotice(
            title = stringResource(
                if (readAloud.status == ReadAloudStatus.preparing) R.string.session_read_aloud_preparing else R.string.session_read_aloud_speaking,
            ),
            tone = OpenCodeNoticeTone.progress,
            action = stringResource(R.string.session_read_aloud_stop),
            onClickLabel = stringResource(R.string.session_read_aloud_stop),
            onClick = { store.send(Action.ReadAloudStopTapped) },
            modifier = Modifier.fillMaxWidth(),
        )
        ReadAloudStatus.failed -> OpenCodeNotice(
            title = stringResource(R.string.session_read_aloud_failed_title),
            detail = readAloudFailureMessage(readAloud.failure),
            tone = OpenCodeNoticeTone.failure,
            symbol = SFSymbol.ExclamationmarkCircleFill,
            action = stringResource(CoreR.string.common_dismiss),
            onClickLabel = stringResource(CoreR.string.common_dismiss),
            onClick = { store.send(Action.ReadAloudStopTapped) },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun readAloudFailureMessage(failure: ReadAloudFailure?): String = stringResource(
    when (failure) {
        ReadAloudFailure.MissingKey -> R.string.session_read_aloud_error_missing_key
        ReadAloudFailure.Unauthorized -> R.string.session_read_aloud_error_unauthorized
        ReadAloudFailure.RateLimited -> R.string.session_read_aloud_error_rate_limited
        ReadAloudFailure.Unavailable -> R.string.session_read_aloud_error_unavailable
        ReadAloudFailure.InvalidResponse -> R.string.session_read_aloud_error_invalid_response
        ReadAloudFailure.Playback -> R.string.session_read_aloud_error_playback
        null -> R.string.session_read_aloud_error_unavailable
    },
)
