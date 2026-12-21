package io.screenstream.mjpeg.ui.settings.images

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
import io.screenstream.capture.Rotation
import io.screenstream.capture.SourceRegion
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.ui.settings.SettingEditor
import io.screenstream.mjpeg.ui.settings.SettingInfo
import io.screenstream.mjpeg.ui.settings.SettingNote
import io.screenstream.mjpeg.ui.settings.SettingNumberField
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingSwitch
import io.screenstream.mjpeg.ui.settings.SettingsValueItem
import io.screenstream.mjpeg.ui.settings.parseSettingDecimal
import io.screenstream.mjpeg.ui.settings.parseSettingInteger
import io.screenstream.mjpeg.ui.settings.rememberEditorNumberFormat
import io.screenstream.mjpeg.ui.settings.rememberSettingNumberFormat
import io.screenstream.mjpeg.ui.settings.rememberSettingOpenerFocus
import kotlin.math.floor

internal object SizeSearch {
    val modeLabelResIds = mapOf(
        ImageSettings.OutputSelection.Scale to R.string.mjpeg_pref_image_size_scale,
        ImageSettings.OutputSelection.TargetSize to R.string.mjpeg_pref_image_size_target,
    )
    val scaleLabelRes = R.string.mjpeg_pref_image_size_scale_label
    val widthLabelRes = R.string.mjpeg_pref_image_size_width_label
    val heightLabelRes = R.string.mjpeg_pref_image_size_height_label
    val stretchLabelRes = R.string.mjpeg_pref_image_size_stretch

    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Image,
        titleRes = R.string.mjpeg_pref_image_size,
        summaryRes = R.string.mjpeg_pref_image_size_summary,
        extraTermResIds = modeLabelResIds.values.toList() + listOf(
            scaleLabelRes, widthLabelRes, heightLabelRes, stretchLabelRes, R.string.mjpeg_pref_image_size_fit_description,
            R.string.mjpeg_pref_image_size_stretch_value, R.string.mjpeg_pref_image_size_stretch_description,
        ),
    )
}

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
            R.string.mjpeg_pref_image_size_scale_value,
            numberFormat.format(imageSettings.scalePercent),
        )

        ImageSettings.OutputSelection.TargetSize -> selectedTarget?.let {
            imageDimensions(it.widthPx, it.heightPx)
        } ?: stringResource(R.string.mjpeg_pref_value_not_set)
    }
    SettingsValueItem(
        title = stringResource(SizeSearch.info.titleRes),
        summary = stringResource(SizeSearch.info.summaryRes),
        iconRes = R.drawable.mjpeg_icon_resize,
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
                        stringResource(R.string.mjpeg_pref_image_size_stretch_value),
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
internal fun SizeEditor(
    imageSettings: ImageSettings,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val numberFormat = rememberEditorNumberFormat()
    val labelAbove = LocalDensity.current.fontScale > 1f
    val context = LocalContext.current
    val initialImageSettings = retain { imageSettings }
    val configuration = LocalConfiguration.current
    val screenSize = remember(context, configuration) {
        val bounds = WindowMetricsCalculator.getOrCreate().computeMaximumWindowMetrics(context).bounds
        IntSize(bounds.width(), bounds.height())
    }
    val initialWidthPixels = initialImageSettings.targetSize?.widthPx
        ?: screenSize.width.takeIf { it > 0 && screenSize.height > 0 }?.let(ImageSettings::uiDefaultTargetDimensionPx)
    val initialHeightPixels = initialImageSettings.targetSize?.heightPx
        ?: screenSize.height.takeIf { it > 0 && screenSize.width > 0 }?.let(ImageSettings::uiDefaultTargetDimensionPx)
    var outputSelection by retain { mutableStateOf(initialImageSettings.outputSelection) }
    val initialScaleText = retain { numberFormat.format(initialImageSettings.scalePercent) }
    var scaleInput by retain { mutableStateOf(TextFieldValue(initialScaleText)) }
    var widthInput by retain { mutableStateOf(TextFieldValue(initialWidthPixels?.let { numberFormat.format(it) }.orEmpty())) }
    var heightInput by retain { mutableStateOf(TextFieldValue(initialHeightPixels?.let { numberFormat.format(it) }.orEmpty())) }
    var scaleInputEdited by retain { mutableStateOf(false) }
    var widthInputEdited by retain { mutableStateOf(false) }
    var heightInputEdited by retain { mutableStateOf(false) }
    var contentMode by retain { mutableStateOf(initialImageSettings.targetSize?.contentMode ?: ImageSettings.UI_DEFAULT_TARGET_CONTENT_MODE) }

    val maxScaleIntegerDigits = 3
    val scaleRange = 0.01..200.0
    fun parseScalePercent(text: String): Double? {
        // An out-of-range scale can round to a valid boundary. Only an explicit edit may correct it.
        val saved = initialImageSettings.scalePercent
        val percent = if (text == initialScaleText && (!scaleInputEdited || saved in scaleRange)) {
            saved
        } else parseSettingDecimal(text, numberFormat, maxScaleIntegerDigits) ?: return null
        return percent.takeIf { it in scaleRange }
    }

    fun parseDimensionPixels(text: String): Int? =
        parseSettingInteger(text, numberFormat)?.takeIf { it in 1..8192 }

    val parsedScalePercent = parseScalePercent(scaleInput.text)
    val parsedWidthPixels = parseDimensionPixels(widthInput.text)
    val parsedHeightPixels = parseDimensionPixels(heightInput.text)
    val outputSizePolicy = when (outputSelection) {
        ImageSettings.OutputSelection.Scale -> parsedScalePercent?.let { OutputSize.ScaleFactor(it / 100.0) }
        ImageSettings.OutputSelection.TargetSize -> if (parsedWidthPixels != null && parsedHeightPixels != null) {
            OutputSize.TargetSize(parsedWidthPixels, parsedHeightPixels, contentMode)
        } else null
    }
    val estimatedImageSize = estimateImageSize(screenSize, imageSettings, outputSizePolicy)
    val showEnlargementWarning = when (outputSelection) {
        ImageSettings.OutputSelection.Scale -> parsedScalePercent != null && parsedScalePercent > 100.0
        ImageSettings.OutputSelection.TargetSize -> {
            val sourceSize = estimateImageSize(screenSize, imageSettings, OutputSize.ScaleFactor(1.0))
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
        title = stringResource(SizeSearch.info.titleRes),
        description = stringResource(SizeSearch.info.summaryRes),
        onDismiss = {
            saveSizeIfChanged()
            onDismiss()
        },
    ) {
        SettingNote(
            stringResource(
                R.string.mjpeg_pref_image_size_default,
                stringResource(SizeSearch.modeLabelResIds.getValue(ImageSettings.DEFAULT_OUTPUT_SELECTION)),
                when (ImageSettings.DEFAULT_OUTPUT_SELECTION) {
                    ImageSettings.OutputSelection.Scale -> stringResource(
                        R.string.mjpeg_pref_image_size_scale_value,
                        numberFormat.format(ImageSettings.DEFAULT_SCALE_PERCENT),
                    )

                    ImageSettings.OutputSelection.TargetSize -> ImageSettings.DEFAULT_TARGET_SIZE?.let {
                        stringResource(R.string.mjpeg_pref_image_size_value, it.widthPx, it.heightPx)
                    } ?: stringResource(R.string.mjpeg_pref_value_not_set)
                },
            ),
        )
        SingleChoiceSegmentedButtonRow(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .height(IntrinsicSize.Min),
        ) {
            SizeSearch.modeLabelResIds.entries.forEachIndexed { index, (mode, labelRes) ->
                SegmentedButton(
                    selected = outputSelection == mode,
                    onClick = { outputSelection = mode },
                    shape = SegmentedButtonDefaults.itemShape(index, SizeSearch.modeLabelResIds.size),
                    modifier = Modifier.fillMaxHeight(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    label = { Text(stringResource(labelRes), textAlign = TextAlign.Center) },
                )
            }
        }
        if (outputSelection == ImageSettings.OutputSelection.Scale) {
            val scaleErrorText = stringResource(R.string.mjpeg_pref_image_size_scale_error)
            SettingNumberField(
                value = scaleInput,
                onValueChange = {
                    if (it.text != scaleInput.text) scaleInputEdited = true
                    scaleInput = it
                },
                numberFormat = numberFormat,
                label = stringResource(SizeSearch.scaleLabelRes),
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
            val dimensionErrorText = stringResource(R.string.mjpeg_pref_image_size_dimension_error)
            val widthErrorText = dimensionErrorText.takeIf { (widthInputEdited || widthInput.text.isNotEmpty()) && parsedWidthPixels == null }
            val heightErrorText = dimensionErrorText.takeIf { (heightInputEdited || heightInput.text.isNotEmpty()) && parsedHeightPixels == null }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingNumberField(
                    value = widthInput,
                    numberFormat = numberFormat,
                    label = stringResource(SizeSearch.widthLabelRes),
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
                    label = stringResource(SizeSearch.heightLabelRes),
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
                                R.string.mjpeg_pref_image_size_stretch_description
                            } else {
                                R.string.mjpeg_pref_image_size_fit_description
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                },
                trailingContent = { SettingSwitch(checked = isStretch) },
                content = { Text(stringResource(SizeSearch.stretchLabelRes), style = MaterialTheme.typography.titleMedium) },
            )
        }
        if (showEnlargementWarning) {
            SettingInfo(stringResource(R.string.mjpeg_pref_image_size_enlargement_warning), iconRes = R.drawable.mjpeg_icon_warning)
        }
        Row(
            Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SizeSummary(
                label = stringResource(R.string.mjpeg_pref_image_size_source, "").trimEnd(),
                size = screenSize.takeIf { it.width > 0 && it.height > 0 },
                modifier = Modifier.weight(1f),
            )
            VerticalDivider()
            SizeSummary(
                label = stringResource(R.string.mjpeg_pref_image_size_result, "").trimEnd(),
                size = estimatedImageSize,
                modifier = Modifier.weight(1f),
            )
        }
        SettingInfo(stringResource(R.string.mjpeg_pref_image_size_estimate_note), centered = true)
    }
}

@Composable
private fun imageDimensions(width: Int, height: Int): String =
    stringResource(R.string.mjpeg_pref_image_size_value, width, height).keepWidthBeforeHeight()

private fun String.keepWidthBeforeHeight(): String {
    val firstDigit = indexOfFirst { it.isDigit() }
    if (firstDigit < 0 || Character.getDirectionality(this[firstDigit]) != Character.DIRECTIONALITY_ARABIC_NUMBER) return this

    // A neutral separator joins Arabic numbers into an RTL run even in an LTR paragraph.
    var endOfWidth = firstDigit + 1
    while (endOfWidth < length && this[endOfWidth].isDigit()) endOfWidth++
    return replaceRange(endOfWidth, endOfWidth, "\u200E")
}

@Composable
private fun SizeSummary(label: String, size: IntSize?, modifier: Modifier = Modifier) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        Text(
            size?.let { imageDimensions(it.width, it.height) }
                ?: stringResource(R.string.mjpeg_value_unavailable),
            modifier = Modifier.fillMaxWidth(),
            style = if (size != null) {
                MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr)
            } else MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
    }
}

private fun estimateImageSize(screenSize: IntSize, imageSettings: ImageSettings, outputSizePolicy: OutputSize?): IntSize? {
    if (screenSize.width <= 0 || screenSize.height <= 0 || outputSizePolicy == null) return null
    if (imageSettings.sourceRegion != SourceRegion.Full && screenSize.width < 2) return null
    val regionWidth = when (imageSettings.sourceRegion) {
        SourceRegion.Full -> screenSize.width
        SourceRegion.LeftHalf -> screenSize.width / 2
        SourceRegion.RightHalf -> screenSize.width - screenSize.width / 2
    }
    val cropInsets = imageSettings.effectiveCropInsets
    val croppedWidth = regionWidth.toLong() - cropInsets.left - cropInsets.right
    val croppedHeight = screenSize.height.toLong() - cropInsets.top - cropInsets.bottom
    if (croppedWidth <= 0 || croppedHeight <= 0) return null
    val swapsDimensions = imageSettings.rotation == Rotation.Degrees90 || imageSettings.rotation == Rotation.Degrees270
    val orientedWidth = if (swapsDimensions) croppedHeight else croppedWidth
    val orientedHeight = if (swapsDimensions) croppedWidth else croppedHeight
    return when (outputSizePolicy) {
        is OutputSize.ScaleFactor -> {
            val roundedWidth = floor(orientedWidth.toDouble() * outputSizePolicy.factor + 0.5)
            val roundedHeight = floor(orientedHeight.toDouble() * outputSizePolicy.factor + 0.5)
            if (roundedWidth !in 0.0..Int.MAX_VALUE.toDouble() || roundedHeight !in 0.0..Int.MAX_VALUE.toDouble()) return null
            IntSize(roundedWidth.toInt().coerceAtLeast(1), roundedHeight.toInt().coerceAtLeast(1))
        }

        is OutputSize.TargetSize -> when (outputSizePolicy.contentMode) {
            OutputSize.ContentMode.Stretch -> IntSize(outputSizePolicy.widthPx, outputSizePolicy.heightPx)
            OutputSize.ContentMode.AspectFit -> {
                val targetWidth = outputSizePolicy.widthPx
                val targetHeight = outputSizePolicy.heightPx
                val widthProduct = targetWidth.toLong() * orientedHeight
                val heightProduct = targetHeight.toLong() * orientedWidth
                if (widthProduct <= heightProduct) {
                    val fittedHeight = ((widthProduct + orientedWidth / 2) / orientedWidth).coerceIn(1L, targetHeight.toLong())
                    IntSize(targetWidth, fittedHeight.toInt())
                } else {
                    val fittedWidth = ((heightProduct + orientedHeight / 2) / orientedHeight).coerceIn(1L, targetWidth.toLong())
                    IntSize(fittedWidth.toInt(), targetHeight)
                }
            }
        }
    }
}
