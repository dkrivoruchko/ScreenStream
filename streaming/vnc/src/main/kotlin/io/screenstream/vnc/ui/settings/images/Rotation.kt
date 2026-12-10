package io.screenstream.vnc.ui.settings.images

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.ImageSettings
import io.screenstream.vnc.ui.settings.SettingDropdownMenu
import io.screenstream.vnc.ui.settings.SettingSearchGroup
import io.screenstream.vnc.ui.settings.SettingSearchInfo
import io.screenstream.vnc.ui.settings.SettingsItem
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus
import io.screenstream.capture.Rotation as CaptureRotation

internal object RotationSearch {
    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Image,
        titleRes = R.string.vnc_pref_image_rotation,
        summaryRes = R.string.vnc_pref_image_rotation_summary,
    )
}

@Composable
internal fun RotationSettingItem(
    rotation: CaptureRotation,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
) {
    var menuExpanded by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = menuExpanded)
    SettingsItem(
        title = stringResource(RotationSearch.info.titleRes),
        summary = stringResource(RotationSearch.info.summaryRes),
        iconRes = R.drawable.vnc_icon_rotate_90_degrees_cw,
        onClick = { menuExpanded = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        trailingContent = {
            Box {
                Text(
                    stringResource(R.string.vnc_pref_image_rotation_option, rotation.degrees),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodyMedium,
                )
                SettingDropdownMenu(
                    expanded = menuExpanded,
                    selectedValue = rotation,
                    options = CaptureRotation.entries,
                    optionLabel = { option ->
                        val label = stringResource(R.string.vnc_pref_image_rotation_option, option.degrees)
                        if (option == ImageSettings.DEFAULT_ROTATION) stringResource(R.string.vnc_pref_default_option, label) else label
                    },
                    onSelectOption = { selected -> onImageChange { copy(rotation = selected) } },
                    onDismissRequest = {
                        menuExpanded = false
                        openerFocus.markDismissed()
                    },
                )
            }
        },
    )
}
