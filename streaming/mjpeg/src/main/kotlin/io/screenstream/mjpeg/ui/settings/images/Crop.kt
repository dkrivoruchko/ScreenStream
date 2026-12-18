package io.screenstream.mjpeg.ui.settings.images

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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import io.screenstream.capture.CropInsetsPx
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.ui.settings.SettingEditor
import io.screenstream.mjpeg.ui.settings.SettingInfo
import io.screenstream.mjpeg.ui.settings.SettingNumberField
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingTrailingSwitch
import io.screenstream.mjpeg.ui.settings.SettingsItem
import io.screenstream.mjpeg.ui.settings.parseSettingInteger
import io.screenstream.mjpeg.ui.settings.rememberSettingNumberFormat
import io.screenstream.mjpeg.ui.settings.rememberSettingOpenerFocus

internal object CropSearch {
    val enabledLabelRes = R.string.mjpeg_pref_image_crop_enabled
    val purposeRes = R.string.mjpeg_pref_image_crop_purpose
    val leftLabelRes = R.string.mjpeg_pref_image_crop_left
    val rightLabelRes = R.string.mjpeg_pref_image_crop_right
    val topLabelRes = R.string.mjpeg_pref_image_crop_top
    val bottomLabelRes = R.string.mjpeg_pref_image_crop_bottom

    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Image,
        titleRes = R.string.mjpeg_pref_image_crop,
        summaryRes = R.string.mjpeg_pref_image_crop_summary,
        extraTermResIds = listOf(enabledLabelRes, purposeRes, leftLabelRes, rightLabelRes, topLabelRes, bottomLabelRes),
    )
}

@Composable
internal fun CropSettingItem(
    cropEnabled: Boolean,
    cropInsets: CropInsetsPx,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
) {
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    SettingsItem(
        title = stringResource(CropSearch.info.titleRes),
        summary = stringResource(CropSearch.info.summaryRes),
        iconRes = R.drawable.mjpeg_icon_crop,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        trailingContent = {
            SettingTrailingSwitch(
                checked = cropEnabled,
                label = stringResource(CropSearch.enabledLabelRes),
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
private fun CropEditor(
    cropInsets: CropInsetsPx,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val currentLocale = LocalConfiguration.current.locales[0]
    val inputLocale = retain { currentLocale }
    val numberFormat = rememberSettingNumberFormat(inputLocale)
    val initialCropInsets = retain { cropInsets }
    // Preserve in-progress edits across sheet/dialog changes and settings updates.
    var leftInput by retain { mutableStateOf(TextFieldValue(numberFormat.format(initialCropInsets.left))) }
    var topInput by retain { mutableStateOf(TextFieldValue(numberFormat.format(initialCropInsets.top))) }
    var rightInput by retain { mutableStateOf(TextFieldValue(numberFormat.format(initialCropInsets.right))) }
    var bottomInput by retain { mutableStateOf(TextFieldValue(numberFormat.format(initialCropInsets.bottom))) }

    fun parseInsetPixels(text: String): Int? = parseSettingInteger(text, numberFormat)?.takeIf { it >= 0 }

    fun cropErrorRes(text: String): Int? = when {
        parseInsetPixels(text) != null -> null
        text.isBlank() -> R.string.mjpeg_pref_image_crop_required
        else -> R.string.mjpeg_pref_image_crop_error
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
        title = stringResource(CropSearch.info.titleRes),
        description = stringResource(CropSearch.info.summaryRes),
        onDismiss = {
            saveCropIfChanged()
            onDismiss()
        },
    ) {
        Text(stringResource(CropSearch.purposeRes), style = MaterialTheme.typography.bodyMedium)
        SettingInfo(stringResource(R.string.mjpeg_pref_image_crop_empty_warning))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SettingNumberField(
                value = leftInput,
                inputLocale = inputLocale,
                label = stringResource(CropSearch.leftLabelRes),
                imeAction = ImeAction.Next,
                modifier = Modifier.weight(1f),
                errorText = cropErrorRes(leftInput.text)?.let { stringResource(it) },
                onValueChange = { leftInput = it },
            )
            SettingNumberField(
                value = rightInput,
                inputLocale = inputLocale,
                label = stringResource(CropSearch.rightLabelRes),
                imeAction = ImeAction.Next,
                modifier = Modifier.weight(1f),
                errorText = cropErrorRes(rightInput.text)?.let { stringResource(it) },
                onValueChange = { rightInput = it },
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SettingNumberField(
                value = topInput,
                inputLocale = inputLocale,
                label = stringResource(CropSearch.topLabelRes),
                imeAction = ImeAction.Next,
                modifier = Modifier.weight(1f),
                errorText = cropErrorRes(topInput.text)?.let { stringResource(it) },
                onValueChange = { topInput = it },
            )
            SettingNumberField(
                value = bottomInput,
                inputLocale = inputLocale,
                label = stringResource(CropSearch.bottomLabelRes),
                modifier = Modifier.weight(1f),
                errorText = cropErrorRes(bottomInput.text)?.let { stringResource(it) },
                onValueChange = { bottomInput = it },
            )
        }
    }
}
