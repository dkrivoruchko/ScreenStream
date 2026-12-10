package io.screenstream.vnc.ui.settings.access

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.settings.VncSettings
import io.screenstream.vnc.ui.settings.SettingSearchGroup
import io.screenstream.vnc.ui.settings.SettingSearchInfo
import io.screenstream.vnc.ui.settings.SettingsGroupCard

internal val accessSettingSearchEntries: List<SettingSearchInfo> = listOf(
    EncryptionSearch.info,
    PasswordProtectionSearch.info,
    PasswordSearch.info,
    LimitPasswordAttemptsSearch.info,
    HidePasswordWhenCaptureStartsSearch.info,
)

@Composable
internal fun AccessSettingsGroup(
    accessSettings: AccessSettings,
    password: String,
    editPolicy: VncSettings.EditPolicy,
    onAccessChange: (AccessSettings.() -> AccessSettings) -> Unit,
    onToggleHidePassword: () -> Unit,
    onPasswordChange: (String) -> Unit,
    onRegeneratePassword: () -> Unit,
    visibleSettings: Set<SettingSearchInfo>?,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
) {
    SettingsGroupCard(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        searching = visibleSettings != null,
        group = SettingSearchGroup.Access,
        iconRes = R.drawable.vnc_icon_access,
        modifier = Modifier.fillMaxWidth(),
    ) {
        accessSettingSearchEntries
            .filter { visibleSettings == null || it in visibleSettings }
            .forEachIndexed { index, searchInfo ->
                key(searchInfo) {
                    if (index > 0) HorizontalDivider()
                    when (searchInfo) {
                        EncryptionSearch.info -> EncryptionSettingItem(
                            accessSettings.encryption,
                            editPolicy.canEditStreamSetup,
                            onAccessChange,
                        )

                        PasswordProtectionSearch.info -> PasswordProtectionSettingItem(
                            accessSettings.passwordEnabled,
                            accessSettings.passwordPolicy,
                            editPolicy.canEditStreamSetup,
                            onAccessChange,
                        )

                        PasswordSearch.info -> PasswordSettingItem(
                            password,
                            accessSettings.passwordPolicy,
                            editPolicy.canEditStreamSetup,
                            onPasswordChange,
                            onRegeneratePassword,
                        )

                        LimitPasswordAttemptsSearch.info -> LimitPasswordAttemptsSettingItem(
                            accessSettings.limitWrongPasswords,
                            accessSettings.blockMinutes,
                            editPolicy.canEditStreamSetup,
                            onAccessChange,
                        )

                        HidePasswordWhenCaptureStartsSearch.info -> HidePasswordWhenCaptureStartsSettingItem(
                            accessSettings.hidePasswordOnCaptureStart,
                            onToggleHidePassword,
                        )

                        else -> Unit
                    }
                }
            }
    }
}
