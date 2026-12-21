package io.screenstream.vnc.ui.settings.images

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.window.layout.WindowMetricsCalculator
import io.screenstream.capture.OutputSize
import io.screenstream.vnc.R
import io.screenstream.vnc.VncCaptureImage
import io.screenstream.vnc.settings.ImageSettings
import io.screenstream.vnc.ui.settings.Setting
import io.screenstream.vnc.ui.settings.SettingEditor
import io.screenstream.vnc.ui.settings.SettingInfo
import io.screenstream.vnc.ui.settings.SettingNote
import io.screenstream.vnc.ui.settings.SettingNumberField
import io.screenstream.vnc.ui.settings.SettingSwitch
import io.screenstream.vnc.ui.settings.SettingsValueItem
import io.screenstream.vnc.ui.settings.rememberEditorNumberFormat
import io.screenstream.vnc.ui.settings.rememberSettingNumberFormat
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus

@Composable
internal fun SizeSettingItem(
    imageSettings: ImageSettings,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
) {
    val numberFormat = rememberSettingNumberFormat()
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    val selectedTarget = imageSettings.targetSize.takeIf { imageSettings.outputSelection == ImageSettings.OutputSelection.TargetSize }
    val valueText = when (imageSettings.outputSelection) {
        ImageSettings.OutputSelection.Scale -> stringResource(
            R.string.vnc_pref_image_size_scale_value,
            numberFormat.format(imageSettings.scalePercent),
        )

        ImageSettings.OutputSelection.TargetSize -> selectedTarget?.let {
            imageDimensions(it.widthPx, it.heightPx)
        } ?: stringResource(R.string.vnc_pref_value_not_set)
    }
    SettingsValueItem(
        setting = Setting.Size,
        iconRes = R.drawable.vnc_icon_resize,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        valueContent = { stacked ->
            Column(horizontalAlignment = if (stacked) Alignment.Start else Alignment.End) {
                Text(
                    valueText,
                    color = MaterialTheme.colorScheme.primary,
                    style = if (selectedTarget != null) {
                        MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr)
                    } else MaterialTheme.typography.bodyMedium,
                    maxLines = if (imageSettings.outputSelection == ImageSettings.OutputSelection.TargetSize) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (selectedTarget?.contentMode == OutputSize.ContentMode.Stretch) {
                    Text(
                        stringResource(R.string.vnc_pref_image_size_stretch_value),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
    )
    if (showEditor) {
        SizeEditor(imageSettings, onImageChange) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
private fun rememberScreenSize(): IntSize {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(context, configuration) {
        try {
            val bounds = WindowMetricsCalculator.getOrCreate().computeMaximumWindowMetrics(context).bounds
            IntSize(bounds.width(), bounds.height())
        } catch (_: IllegalArgumentException) {
            IntSize.Zero
        }
    }
}

@Composable
internal fun SizeEditor(
    imageSettings: ImageSettings,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
    screenSize: IntSize = rememberScreenSize(),
    scaleDraft: String? = null,
    widthDraft: String? = null,
    heightDraft: String? = null,
    onDismiss: () -> Unit,
) {
    val modeLabels = remember {
        mapOf(
            ImageSettings.OutputSelection.Scale to R.string.vnc_pref_image_size_scale,
            ImageSettings.OutputSelection.TargetSize to R.string.vnc_pref_image_size_target,
        )
    }
    val numberFormat = rememberEditorNumberFormat()
    val labelAbove = LocalDensity.current.fontScale > 1f
    val initialImageSettings = retain { imageSettings }
    val initialWidthPixels = initialImageSettings.targetSize?.widthPx
        ?: screenSize.width.takeIf { it > 0 && screenSize.height > 0 }?.let(ImageSettings::uiDefaultTargetDimensionPx)
    val initialHeightPixels = initialImageSettings.targetSize?.heightPx
        ?: screenSize.height.takeIf { it > 0 && screenSize.width > 0 }?.let(ImageSettings::uiDefaultTargetDimensionPx)
    var outputSelection by retain { mutableStateOf(initialImageSettings.outputSelection) }
    val initialScaleText = retain { numberFormat.format(initialImageSettings.scalePercent) }
    var scaleInput by retain { mutableStateOf(TextFieldValue(scaleDraft ?: initialScaleText)) }
    var widthInput by retain { mutableStateOf(TextFieldValue(widthDraft ?: initialWidthPixels?.let { numberFormat.format(it) }.orEmpty())) }
    var heightInput by retain { mutableStateOf(TextFieldValue(heightDraft ?: initialHeightPixels?.let { numberFormat.format(it) }.orEmpty())) }
    var widthInputEdited by retain { mutableStateOf(widthDraft != null) }
    var heightInputEdited by retain { mutableStateOf(heightDraft != null) }
    var contentMode by retain { mutableStateOf(initialImageSettings.targetSize?.contentMode ?: ImageSettings.UI_DEFAULT_TARGET_CONTENT_MODE) }

    val maxScaleIntegerDigits = 3
    fun parseScalePercent(text: String): Double? {
        // Reopening the editor must not round an unchanged stored scale.
        if (text == initialScaleText) return initialImageSettings.scalePercent
        return numberFormat.parseDecimal(text, maxScaleIntegerDigits)?.takeIf { it in 0.01..200.0 }
    }

    fun parseDimensionPixels(text: String): Int? =
        numberFormat.parseInteger(text)?.takeIf { it in 1..8192 }

    val parsedScalePercent = parseScalePercent(scaleInput.text)
    val parsedWidthPixels = parseDimensionPixels(widthInput.text)
    val parsedHeightPixels = parseDimensionPixels(heightInput.text)
    val outputSizePolicy = when (outputSelection) {
        ImageSettings.OutputSelection.Scale -> parsedScalePercent?.let { OutputSize.ScaleFactor(it / 100.0) }
        ImageSettings.OutputSelection.TargetSize -> if (parsedWidthPixels != null && parsedHeightPixels != null) {
            OutputSize.TargetSize(parsedWidthPixels, parsedHeightPixels, contentMode)
        } else null
    }
    val captureImage = remember(imageSettings) { VncCaptureImage(imageSettings) }
    val estimatedImageSize = outputSizePolicy
        ?.let { captureImage.estimateSize(screenSize.width, screenSize.height, it) }
        ?.let { IntSize(it.width, it.height) }
    val showEnlargementWarning = when (outputSelection) {
        ImageSettings.OutputSelection.Scale -> parsedScalePercent != null && parsedScalePercent > 100.0
        ImageSettings.OutputSelection.TargetSize -> {
            val sourceSize = captureImage.estimateSize(screenSize.width, screenSize.height, OutputSize.ScaleFactor(1.0))
            estimatedImageSize != null && sourceSize != null &&
                    estimatedImageSize.width.toLong() * estimatedImageSize.height > sourceSize.width.toLong() * sourceSize.height
        }
    }

    fun saveSizeIfChanged() {
        when (outputSelection) {
            ImageSettings.OutputSelection.Scale -> {
                val percent = parseScalePercent(scaleInput.text) ?: return
                if (initialImageSettings.outputSelection != outputSelection || initialImageSettings.scalePercent != percent) {
                    onImageChange { copy(outputSelection = ImageSettings.OutputSelection.Scale, scalePercent = percent) }
                }
            }

            ImageSettings.OutputSelection.TargetSize -> {
                val widthPixels = parseDimensionPixels(widthInput.text) ?: return
                val heightPixels = parseDimensionPixels(heightInput.text) ?: return
                val target = OutputSize.TargetSize(widthPixels, heightPixels, contentMode)
                if (initialImageSettings.outputSelection != outputSelection || initialImageSettings.targetSize != target) {
                    onImageChange { copy(outputSelection = ImageSettings.OutputSelection.TargetSize, targetSize = target) }
                }
            }
        }
    }

    SettingEditor(
        title = stringResource(Setting.Size.titleRes),
        description = stringResource(Setting.Size.summaryRes),
        onDismiss = {
            saveSizeIfChanged()
            onDismiss()
        },
    ) {
        SettingNote(
            stringResource(
                R.string.vnc_pref_image_size_default,
                stringResource(modeLabels.getValue(ImageSettings.DEFAULT_OUTPUT_SELECTION)),
                when (ImageSettings.DEFAULT_OUTPUT_SELECTION) {
                    ImageSettings.OutputSelection.Scale -> stringResource(
                        R.string.vnc_pref_image_size_scale_value,
                        numberFormat.format(ImageSettings.DEFAULT_SCALE_PERCENT),
                    )

                    ImageSettings.OutputSelection.TargetSize -> ImageSettings.DEFAULT_TARGET_SIZE?.let {
                        stringResource(R.string.vnc_pref_image_size_value, it.widthPx, it.heightPx)
                    } ?: stringResource(R.string.vnc_pref_value_not_set)
                },
            ),
        )
        SingleChoiceSegmentedButtonRow(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .height(IntrinsicSize.Min),
        ) {
            modeLabels.entries.forEachIndexed { index, (mode, labelRes) ->
                SegmentedButton(
                    selected = outputSelection == mode,
                    onClick = { outputSelection = mode },
                    shape = SegmentedButtonDefaults.itemShape(index, modeLabels.size),
                    modifier = Modifier.fillMaxHeight(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    label = { Text(stringResource(labelRes), textAlign = TextAlign.Center) },
                )
            }
        }
        if (outputSelection == ImageSettings.OutputSelection.Scale) {
            val scaleErrorText = stringResource(R.string.vnc_pref_image_size_scale_error)
            SettingNumberField(
                value = scaleInput,
                onValueChange = { scaleInput = it },
                numberFormat = numberFormat,
                label = stringResource(R.string.vnc_pref_image_size_scale_label),
                labelAbove = labelAbove,
                modifier = Modifier.fillMaxWidth(),
                maxDigitsBeforeSeparator = maxScaleIntegerDigits,
                errorText = scaleErrorText.takeIf { parsedScalePercent == null },
                showSupportingError = false,
            )
            if (parsedScalePercent == null) {
                Text(
                    scaleErrorText,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clearAndSetSemantics {},
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            val dimensionErrorText = stringResource(R.string.vnc_pref_image_size_dimension_error)
            val widthErrorText = dimensionErrorText.takeIf { (widthInputEdited || widthInput.text.isNotEmpty()) && parsedWidthPixels == null }
            val heightErrorText = dimensionErrorText.takeIf { (heightInputEdited || heightInput.text.isNotEmpty()) && parsedHeightPixels == null }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingNumberField(
                    value = widthInput,
                    numberFormat = numberFormat,
                    label = stringResource(R.string.vnc_pref_image_size_width_label),
                    labelAbove = labelAbove,
                    modifier = Modifier.weight(1f),
                    imeAction = ImeAction.Next,
                    errorText = widthErrorText,
                    showSupportingError = false,
                    onValueChange = {
                        if (it.text != widthInput.text) widthInputEdited = true
                        widthInput = it
                    },
                )
                SettingNumberField(
                    value = heightInput,
                    numberFormat = numberFormat,
                    label = stringResource(R.string.vnc_pref_image_size_height_label),
                    labelAbove = labelAbove,
                    modifier = Modifier.weight(1f),
                    errorText = heightErrorText,
                    showSupportingError = false,
                    onValueChange = {
                        if (it.text != heightInput.text) heightInputEdited = true
                        heightInput = it
                    },
                )
            }
            if (widthErrorText != null || heightErrorText != null) {
                Text(
                    dimensionErrorText,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clearAndSetSemantics {},
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                )
            }
            val isStretch = contentMode == OutputSize.ContentMode.Stretch
            ListItem(
                contentPadding = PaddingValues(
                    top = ListItemDefaults.ContentPadding.calculateTopPadding(),
                    bottom = ListItemDefaults.ContentPadding.calculateBottomPadding(),
                ),
                verticalAlignment = Alignment.CenterVertically,
                colors = ListItemDefaults.colors(
                    containerColor = Color.Transparent,
                    disabledContainerColor = Color.Transparent,
                ),
                onClick = {
                    contentMode = if (contentMode == OutputSize.ContentMode.Stretch) OutputSize.ContentMode.AspectFit else OutputSize.ContentMode.Stretch
                },
                modifier = Modifier.semantics {
                    role = Role.Switch
                    toggleableState = ToggleableState(isStretch)
                },
                supportingContent = {
                    Text(
                        stringResource(
                            if (isStretch) {
                                R.string.vnc_pref_image_size_stretch_description
                            } else {
                                R.string.vnc_pref_image_size_fit_description
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                },
                trailingContent = { SettingSwitch(checked = isStretch) },
                content = { Text(stringResource(R.string.vnc_pref_image_size_stretch), style = MaterialTheme.typography.titleMedium) },
            )
        }
        if (showEnlargementWarning) {
            SettingInfo(stringResource(R.string.vnc_pref_image_size_enlargement_warning), iconRes = R.drawable.vnc_icon_warning)
        }
        Row(
            Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SizeSummary(
                label = stringResource(R.string.vnc_pref_image_size_source, "").trimEnd(),
                size = screenSize.takeIf { it.width > 0 && it.height > 0 },
                modifier = Modifier.weight(1f),
            )
            VerticalDivider()
            SizeSummary(
                label = stringResource(R.string.vnc_pref_image_size_result, "").trimEnd(),
                size = estimatedImageSize,
                modifier = Modifier.weight(1f),
            )
        }
        SettingInfo(stringResource(R.string.vnc_pref_image_size_estimate_note), centered = true)
    }
}

@Composable
private fun imageDimensions(width: Int, height: Int): String {
    val value = stringResource(R.string.vnc_pref_image_size_value, width, height)
    val firstDigit = value.indexOfFirst { it.isDigit() }
    if (firstDigit < 0 || Character.getDirectionality(value[firstDigit]) != Character.DIRECTIONALITY_ARABIC_NUMBER) return value

    // A neutral separator joins Arabic numbers into an RTL run even in an LTR paragraph.
    var endOfWidth = firstDigit + 1
    while (endOfWidth < value.length && value[endOfWidth].isDigit()) endOfWidth++
    return value.replaceRange(endOfWidth, endOfWidth, "\u200E")
}

@Composable
private fun SizeSummary(label: String, size: IntSize?, modifier: Modifier = Modifier) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        Text(
            size?.let { imageDimensions(it.width, it.height) }
                ?: stringResource(R.string.vnc_value_unavailable),
            modifier = Modifier.fillMaxWidth(),
            style = if (size != null) {
                MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr)
            } else MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
    }
}
