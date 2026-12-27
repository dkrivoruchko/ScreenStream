package io.screenstream.mjpeg.ui.settings.images

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.ui.settings.SettingEditor
import io.screenstream.mjpeg.ui.settings.SettingInfo
import io.screenstream.mjpeg.ui.settings.SettingNumberField
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingSearchOptionText
import io.screenstream.mjpeg.ui.settings.SettingsValueItem
import io.screenstream.mjpeg.ui.settings.parseSettingDecimal
import io.screenstream.mjpeg.ui.settings.parseSettingInteger
import io.screenstream.mjpeg.ui.settings.rememberEditorNumberFormat
import io.screenstream.mjpeg.ui.settings.rememberSettingNumberFormat
import io.screenstream.mjpeg.ui.settings.rememberSettingOpenerFocus
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import io.screenstream.capture.FrameRate as CaptureFrameRate

internal object FrameRateSearch {
    val automaticOption = SettingSearchOptionText(R.string.mjpeg_pref_value_automatic, R.string.mjpeg_pref_image_rate_auto_description)
    val fpsLimitOption = SettingSearchOptionText(R.string.mjpeg_pref_image_rate_fps, R.string.mjpeg_pref_image_rate_fps_description)
    val intervalOption = SettingSearchOptionText(R.string.mjpeg_pref_image_rate_interval, R.string.mjpeg_pref_image_rate_interval_description)
    val fpsFieldLabelRes: Int = R.string.mjpeg_pref_image_rate_fps_label
    val intervalFieldLabelRes: Int = R.string.mjpeg_pref_image_rate_interval_label
    val fpsHelpRes: Int = R.string.mjpeg_pref_image_rate_fps_help
    val intervalHelpRes: Int = R.string.mjpeg_pref_image_rate_interval_help

    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Image,
        titleRes = R.string.mjpeg_pref_image_rate,
        summaryRes = R.string.mjpeg_pref_image_rate_summary,
        extraTermResIds = listOf(automaticOption, fpsLimitOption, intervalOption).flatMap { listOf(it.labelRes, it.descriptionRes) } +
                listOf(fpsFieldLabelRes, intervalFieldLabelRes, fpsHelpRes, intervalHelpRes),
    )
}

@Composable
internal fun FrameRateSettingItem(
    rate: CaptureFrameRate,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
) {
    val numberFormat = rememberSettingNumberFormat()
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    val valueText = when (rate) {
        CaptureFrameRate.Auto -> stringResource(FrameRateSearch.automaticOption.labelRes)
        is CaptureFrameRate.MaxFps -> stringResource(R.string.mjpeg_pref_image_rate_fps_value, rate.fps)
        is CaptureFrameRate.SamplingInterval -> stringResource(
            R.string.mjpeg_pref_image_rate_interval_value,
            numberFormat.format(rate.interval.toDouble(DurationUnit.SECONDS)),
        )
    }
    SettingsValueItem(
        title = stringResource(FrameRateSearch.info.titleRes),
        summary = stringResource(FrameRateSearch.info.summaryRes),
        iconRes = R.drawable.mjpeg_icon_burst_mode,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        valueContent = {
            Text(
                valueText,
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
    )
    if (showEditor) {
        FrameRateEditor(rate, onImageChange) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
internal fun FrameRateEditor(
    rate: CaptureFrameRate,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val numberFormat = rememberEditorNumberFormat()
    val initialFrameRate = retain { rate }
    // Only the variant matters here; numeric values live in the input drafts.
    var selectedFrameRate by retain { mutableStateOf(initialFrameRate) }
    var fpsInput by retain {
        val initialFps = (initialFrameRate as? CaptureFrameRate.MaxFps)?.fps ?: ImageSettings.UI_DEFAULT_MANUAL_FPS
        mutableStateOf(TextFieldValue(numberFormat.format(initialFps)))
    }
    val initialInterval = (initialFrameRate as? CaptureFrameRate.SamplingInterval)?.interval ?: ImageSettings.UI_DEFAULT_SAMPLING_INTERVAL
    val initialIntervalText = retain { numberFormat.format(initialInterval.toDouble(DurationUnit.SECONDS)) }
    var intervalInput by retain { mutableStateOf(TextFieldValue(initialIntervalText)) }

    fun validFps(): Int? = parseSettingInteger(fpsInput.text, numberFormat)?.takeIf { it in CaptureFrameRate.MAX_FPS_RANGE }

    val maxIntervalIntegerDigits = 4
    fun validInterval(): Duration? {
        // Opening and closing the editor must not round a more precise saved interval.
        if (intervalInput.text == initialIntervalText) return initialInterval
        return parseSettingDecimal(intervalInput.text, numberFormat, maxIntervalIntegerDigits)?.seconds
            ?.takeIf { it in CaptureFrameRate.SAMPLING_INTERVAL_RANGE }
    }

    fun saveRateIfChanged() {
        val nextRate = when (selectedFrameRate) {
            CaptureFrameRate.Auto -> CaptureFrameRate.Auto
            is CaptureFrameRate.MaxFps -> validFps()?.let { CaptureFrameRate.MaxFps(it) }
            is CaptureFrameRate.SamplingInterval -> validInterval()?.let { CaptureFrameRate.SamplingInterval(it) }
        } ?: return
        if (nextRate != initialFrameRate) onImageChange { copy(frameRate = nextRate) }
    }

    SettingEditor(
        title = stringResource(FrameRateSearch.info.titleRes),
        description = stringResource(FrameRateSearch.info.summaryRes),
        onDismiss = {
            saveRateIfChanged()
            onDismiss()
        },
    ) {
        // Reserve space for a two-line default label.
        val labelLineHeight = with(LocalDensity.current) { MaterialTheme.typography.labelLarge.lineHeight.toDp() }
        SingleChoiceSegmentedButtonRow(
            Modifier
                .fillMaxWidth()
                .heightIn(min = maxOf(48.dp, labelLineHeight * 2 + 16.dp))
                .height(IntrinsicSize.Min),
        ) {
            SegmentedButton(
                selected = selectedFrameRate == CaptureFrameRate.Auto,
                onClick = { selectedFrameRate = CaptureFrameRate.Auto },
                shape = SegmentedButtonDefaults.itemShape(0, 3),
                modifier = Modifier.fillMaxHeight(),
                label = {
                    FrameRateLabel(FrameRateSearch.automaticOption.labelRes, isDefault = ImageSettings.DEFAULT_FRAME_RATE == CaptureFrameRate.Auto)
                },
            )
            SegmentedButton(
                selected = selectedFrameRate is CaptureFrameRate.MaxFps,
                onClick = { selectedFrameRate = CaptureFrameRate.MaxFps(ImageSettings.UI_DEFAULT_MANUAL_FPS) },
                shape = SegmentedButtonDefaults.itemShape(1, 3),
                modifier = Modifier.fillMaxHeight(),
                label = {
                    FrameRateLabel(FrameRateSearch.fpsLimitOption.labelRes, isDefault = ImageSettings.DEFAULT_FRAME_RATE is CaptureFrameRate.MaxFps)
                },
            )
            SegmentedButton(
                selected = selectedFrameRate is CaptureFrameRate.SamplingInterval,
                onClick = { selectedFrameRate = CaptureFrameRate.SamplingInterval(ImageSettings.UI_DEFAULT_SAMPLING_INTERVAL) },
                shape = SegmentedButtonDefaults.itemShape(2, 3),
                modifier = Modifier.fillMaxHeight(),
                label = {
                    FrameRateLabel(FrameRateSearch.intervalOption.labelRes, isDefault = ImageSettings.DEFAULT_FRAME_RATE is CaptureFrameRate.SamplingInterval)
                },
            )
        }
        when (selectedFrameRate) {
            CaptureFrameRate.Auto -> SettingInfo(stringResource(FrameRateSearch.automaticOption.descriptionRes))
            is CaptureFrameRate.MaxFps -> {
                Text(
                    stringResource(FrameRateSearch.fpsLimitOption.descriptionRes),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
                SettingNumberField(
                    value = fpsInput,
                    numberFormat = numberFormat,
                    label = stringResource(FrameRateSearch.fpsFieldLabelRes),
                    modifier = Modifier.fillMaxWidth(),
                    errorText = if (validFps() == null) stringResource(R.string.mjpeg_pref_image_rate_fps_error) else null,
                    onValueChange = { fpsInput = it },
                )
                SettingInfo(stringResource(FrameRateSearch.fpsHelpRes))
            }

            is CaptureFrameRate.SamplingInterval -> {
                Text(
                    stringResource(FrameRateSearch.intervalOption.descriptionRes),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
                SettingNumberField(
                    value = intervalInput,
                    numberFormat = numberFormat,
                    label = stringResource(FrameRateSearch.intervalFieldLabelRes),
                    modifier = Modifier.fillMaxWidth(),
                    maxDigitsBeforeSeparator = maxIntervalIntegerDigits,
                    errorText = if (validInterval() == null) stringResource(R.string.mjpeg_pref_image_rate_interval_error) else null,
                    onValueChange = { intervalInput = it },
                )
                SettingInfo(stringResource(FrameRateSearch.intervalHelpRes))
            }
        }
    }
}

@Composable
private fun FrameRateLabel(@StringRes labelRes: Int, isDefault: Boolean) {
    val label = stringResource(labelRes)
    Text(
        if (isDefault) stringResource(R.string.mjpeg_pref_default_option, label) else label,
        textAlign = TextAlign.Center,
    )
}
