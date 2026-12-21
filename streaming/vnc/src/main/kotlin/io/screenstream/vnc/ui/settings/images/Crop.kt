package io.screenstream.vnc.ui.settings.images

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import io.screenstream.capture.CropInsetsPx
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.ImageSettings
import io.screenstream.vnc.ui.settings.Setting
import io.screenstream.vnc.ui.settings.SettingEditor
import io.screenstream.vnc.ui.settings.SettingInfo
import io.screenstream.vnc.ui.settings.SettingNumberField
import io.screenstream.vnc.ui.settings.SettingTrailingSwitch
import io.screenstream.vnc.ui.settings.SettingsItem
import io.screenstream.vnc.ui.settings.rememberEditorNumberFormat
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus

@Composable
internal fun CropSettingItem(
    cropEnabled: Boolean,
    cropInsets: CropInsetsPx,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
) {
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    SettingsItem(
        setting = Setting.Crop,
        iconRes = R.drawable.vnc_icon_crop,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        trailingContent = {
            SettingTrailingSwitch(
                checked = cropEnabled,
                label = stringResource(R.string.vnc_pref_image_crop_enabled),
                onToggle = { onImageChange { copy(cropEnabled = !this.cropEnabled) } },
            )
        },
    )
    if (showEditor) {
        CropEditor(cropInsets, onImageChange) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
internal fun CropEditor(
    cropInsets: CropInsetsPx,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
    leftDraft: String? = null,
    onDismiss: () -> Unit,
) {
    val numberFormat = rememberEditorNumberFormat()
    val initialCropInsets = retain { cropInsets }
    // Preserve in-progress edits across sheet/dialog changes and settings updates.
    var leftInput by retain { mutableStateOf(TextFieldValue(leftDraft ?: numberFormat.format(initialCropInsets.left))) }
    var topInput by retain { mutableStateOf(TextFieldValue(numberFormat.format(initialCropInsets.top))) }
    var rightInput by retain { mutableStateOf(TextFieldValue(numberFormat.format(initialCropInsets.right))) }
    var bottomInput by retain { mutableStateOf(TextFieldValue(numberFormat.format(initialCropInsets.bottom))) }

    fun parseInsetPixels(text: String): Int? = numberFormat.parseInteger(text)

    fun cropErrorRes(text: String): Int? = when {
        parseInsetPixels(text) != null -> null
        text.isBlank() -> R.string.vnc_pref_image_crop_required
        else -> R.string.vnc_pref_image_crop_error
    }

    fun saveCropIfChanged() {
        val leftPixels = parseInsetPixels(leftInput.text) ?: return
        val topPixels = parseInsetPixels(topInput.text) ?: return
        val rightPixels = parseInsetPixels(rightInput.text) ?: return
        val bottomPixels = parseInsetPixels(bottomInput.text) ?: return
        val crop = CropInsetsPx(leftPixels, topPixels, rightPixels, bottomPixels)
        if (crop != initialCropInsets) onImageChange { copy(cropInsets = crop) }
    }

    SettingEditor(
        title = stringResource(Setting.Crop.titleRes),
        description = stringResource(Setting.Crop.summaryRes),
        onDismiss = {
            saveCropIfChanged()
            onDismiss()
        },
    ) {
        Text(stringResource(R.string.vnc_pref_image_crop_purpose), style = MaterialTheme.typography.bodyMedium)
        SettingInfo(stringResource(R.string.vnc_pref_image_crop_empty_warning))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Absolute.spacedBy(12.dp)) {
            SettingNumberField(
                value = leftInput,
                numberFormat = numberFormat,
                label = stringResource(R.string.vnc_pref_image_crop_left),
                imeAction = ImeAction.Next,
                modifier = Modifier.weight(1f),
                errorText = cropErrorRes(leftInput.text)?.let { stringResource(it) },
                onValueChange = { leftInput = it },
            )
            SettingNumberField(
                value = rightInput,
                numberFormat = numberFormat,
                label = stringResource(R.string.vnc_pref_image_crop_right),
                imeAction = ImeAction.Next,
                modifier = Modifier.weight(1f),
                errorText = cropErrorRes(rightInput.text)?.let { stringResource(it) },
                onValueChange = { rightInput = it },
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SettingNumberField(
                value = topInput,
                numberFormat = numberFormat,
                label = stringResource(R.string.vnc_pref_image_crop_top),
                imeAction = ImeAction.Next,
                modifier = Modifier.weight(1f),
                errorText = cropErrorRes(topInput.text)?.let { stringResource(it) },
                onValueChange = { topInput = it },
            )
            SettingNumberField(
                value = bottomInput,
                numberFormat = numberFormat,
                label = stringResource(R.string.vnc_pref_image_crop_bottom),
                modifier = Modifier.weight(1f),
                errorText = cropErrorRes(bottomInput.text)?.let { stringResource(it) },
                onValueChange = { bottomInput = it },
            )
        }
    }
}
