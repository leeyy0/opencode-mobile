package ai.opencode.feature.settings

import ai.opencode.core.diagnostics.HidesFromScreenshots
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.openCodeTapTarget
import ai.opencode.feature.voice.ReadAloudSpeed
import ai.opencode.feature.voice.ReadAloudVoice
import ai.opencode.feature.voice.VoiceSharedKeys
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp

/** Beneath the Read Aloud switch while it's on: Shotgun key, Azure voice and speed. */
@Composable
fun ReadAloudSettingsRows(send: (HomeSettingsFeature.Action) -> Unit) {
    val key by remember { shared(SharedKeys.shotgunAPIKey).flow }.collectAsState()
    val voice by remember { shared(VoiceSharedKeys.readAloudVoice).flow }.collectAsState()
    val speed by remember { shared(VoiceSharedKeys.readAloudSpeed).flow }.collectAsState()
    var editingKey by rememberSaveable { mutableStateOf(false) }
    var revealsKey by rememberSaveable { mutableStateOf(false) }
    val saved = !key.isNullOrBlank()
    val badge = stringResource(if (saved) R.string.settings_voice_key_saved else R.string.settings_voice_key_missing)
    Column(Modifier.fillMaxWidth()) {
        SettingsRow(
            title = stringResource(R.string.settings_read_aloud_key),
            symbol = null,
            value = badge,
            onClick = {
                editingKey = !editingKey
                if (!editingKey) revealsKey = false
            },
        )
        if (editingKey) {
            SettingsDivider()
            HidesFromScreenshots()
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                OpenCodeTextField(
                    value = key.orEmpty(),
                    onValueChange = { value ->
                        send(HomeSettingsFeature.Action.ReadAloudKeyChanged(value.trim().ifEmpty { null }))
                    },
                    placeholder = stringResource(R.string.settings_read_aloud_key_placeholder),
                    singleLine = true,
                    visualTransformation = if (revealsKey) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    textStyle = (if (revealsKey) {
                        OpenCodeTextStyles.subheadline.copy(fontFamily = OpenCodeFonts.monospace)
                    } else {
                        SettingsText.title
                    }).copy(textDirection = TextDirection.Ltr),
                    trailingIcon = {
                        val description = if (revealsKey) {
                            stringResource(R.string.settings_voice_key_hide_description)
                        } else {
                            stringResource(R.string.settings_voice_key_show_description)
                        }
                        Box(
                            Modifier
                                .clickable(role = Role.Button) { revealsKey = !revealsKey }
                                .openCodeTapTarget()
                                .semantics { contentDescription = description },
                            contentAlignment = Alignment.Center,
                        ) {
                            OpenCodeIcon(
                                if (revealsKey) SFSymbol.EyeSlash else SFSymbol.Eye,
                                contentDescription = null,
                                tint = OpenCodeTheme.colors.secondaryText,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        SettingsDivider()
        SettingsMenuRow(
            title = stringResource(R.string.settings_read_aloud_voice),
            value = voice.title,
            selection = voice,
            sections = listOf(null to ReadAloudVoice.entries.map { SettingsMenuOption(it, it.title) }),
            onSelect = { send(HomeSettingsFeature.Action.ReadAloudVoiceChanged(it)) },
        )
        SettingsDivider()
        SettingsMenuRow(
            title = stringResource(R.string.settings_read_aloud_speed),
            value = speed.title,
            selection = speed,
            sections = listOf(null to ReadAloudSpeed.entries.map { SettingsMenuOption(it, it.title) }),
            onSelect = { send(HomeSettingsFeature.Action.ReadAloudSpeedChanged(it)) },
        )
    }
}
