package io.screenstream.vnc.ui.settings.images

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
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.ImageSettings
import io.screenstream.vnc.ui.settings.Setting
import io.screenstream.vnc.ui.settings.SettingEditor
import io.screenstream.vnc.ui.settings.SettingInfo
import io.screenstream.vnc.ui.settings.SettingNumberField
import io.screenstream.vnc.ui.settings.SettingsValueItem
import io.screenstream.vnc.ui.settings.rememberEditorNumberFormat
import io.screenstream.vnc.ui.settings.rememberSettingNumberFormat
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import io.screenstream.capture.FrameRate as CaptureFrameRate

@Composable
internal fun FrameRateSettingItem(
    rate: CaptureFrameRate,
    onImageChange: (ImageSettings.() -> ImageSettings) -> Unit,
) {
    val numberFormat = rememberSettingNumberFormat()
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    val valueText = when (rate) {
        CaptureFrameRate.Auto -> stringResource(R.string.vnc_pref_value_automatic)
        is CaptureFrameRate.MaxFps -> stringResource(R.string.vnc_pref_image_rate_fps_value, rate.fps)
        is CaptureFrameRate.SamplingInterval -> stringResource(
            R.string.vnc_pref_image_rate_interval_value,
            numberFormat.format(rate.interval.toDouble(DurationUnit.SECONDS)),
        )
    }
    SettingsValueItem(
        setting = Setting.FrameRate,
        iconRes = R.drawable.vnc_icon_burst_mode,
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
    fpsDraft: String? = null,
    intervalDraft: String? = null,
    onDismiss: () -> Unit,
) {
    val numberFormat = rememberEditorNumberFormat()
    val initialFrameRate = retain { rate }
    // Only the variant matters here; numeric values live in the input drafts.
    var selectedFrameRate by retain { mutableStateOf(initialFrameRate) }
    var fpsInput by retain {
        val initialFps = (initialFrameRate as? CaptureFrameRate.MaxFps)?.fps ?: ImageSettings.UI_DEFAULT_MANUAL_FPS
        mutableStateOf(TextFieldValue(fpsDraft ?: numberFormat.format(initialFps)))
    }
    val initialInterval = (initialFrameRate as? CaptureFrameRate.SamplingInterval)?.interval ?: ImageSettings.UI_DEFAULT_SAMPLING_INTERVAL
    val initialIntervalText = retain { numberFormat.format(initialInterval.toDouble(DurationUnit.SECONDS)) }
    var intervalInput by retain { mutableStateOf(TextFieldValue(intervalDraft ?: initialIntervalText)) }

    fun validFps(): Int? = numberFormat.parseInteger(fpsInput.text)?.takeIf { it in CaptureFrameRate.MAX_FPS_RANGE }

    val maxIntervalIntegerDigits = 4
    fun validInterval(): Duration? {
        // The editor displays hundredths, but an unchanged interval may be more precise.
        if (intervalInput.text == initialIntervalText) return initialInterval
        return numberFormat.parseDecimal(intervalInput.text, maxIntervalIntegerDigits)?.seconds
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
        title = stringResource(Setting.FrameRate.titleRes),
        description = stringResource(Setting.FrameRate.summaryRes),
        onDismiss = {
            saveRateIfChanged()
            onDismiss()
        },
    ) {
        // The selected icon can wrap the default label after the row measures its intrinsic height.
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
                    FrameRateLabel(
                        labelRes = R.string.vnc_pref_value_automatic,
                        isDefault = ImageSettings.DEFAULT_FRAME_RATE == CaptureFrameRate.Auto,
                    )
                },
            )
            SegmentedButton(
                selected = selectedFrameRate is CaptureFrameRate.MaxFps,
                onClick = { selectedFrameRate = CaptureFrameRate.MaxFps(ImageSettings.UI_DEFAULT_MANUAL_FPS) },
                shape = SegmentedButtonDefaults.itemShape(1, 3),
                modifier = Modifier.fillMaxHeight(),
                label = {
                    FrameRateLabel(
                        labelRes = R.string.vnc_pref_image_rate_fps,
                        isDefault = ImageSettings.DEFAULT_FRAME_RATE is CaptureFrameRate.MaxFps,
                    )
                },
            )
            SegmentedButton(
                selected = selectedFrameRate is CaptureFrameRate.SamplingInterval,
                onClick = { selectedFrameRate = CaptureFrameRate.SamplingInterval(ImageSettings.UI_DEFAULT_SAMPLING_INTERVAL) },
                shape = SegmentedButtonDefaults.itemShape(2, 3),
                modifier = Modifier.fillMaxHeight(),
                label = {
                    FrameRateLabel(
                        labelRes = R.string.vnc_pref_image_rate_interval,
                        isDefault = ImageSettings.DEFAULT_FRAME_RATE is CaptureFrameRate.SamplingInterval,
                    )
                },
            )
        }
        when (selectedFrameRate) {
            CaptureFrameRate.Auto -> SettingInfo(stringResource(R.string.vnc_pref_image_rate_auto_description))
            is CaptureFrameRate.MaxFps -> {
                Text(
                    stringResource(R.string.vnc_pref_image_rate_fps_description),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
                SettingNumberField(
                    value = fpsInput,
                    numberFormat = numberFormat,
                    label = stringResource(R.string.vnc_pref_image_rate_fps_label),
                    modifier = Modifier.fillMaxWidth(),
                    errorText = if (validFps() == null) stringResource(R.string.vnc_pref_image_rate_fps_error) else null,
                    onValueChange = { fpsInput = it },
                )
                SettingInfo(stringResource(R.string.vnc_pref_image_rate_fps_help))
            }

            is CaptureFrameRate.SamplingInterval -> {
                Text(
                    stringResource(R.string.vnc_pref_image_rate_interval_description),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
                SettingNumberField(
                    value = intervalInput,
                    numberFormat = numberFormat,
                    label = stringResource(R.string.vnc_pref_image_rate_interval_label),
                    modifier = Modifier.fillMaxWidth(),
                    maxDigitsBeforeSeparator = maxIntervalIntegerDigits,
                    errorText = if (validInterval() == null) stringResource(R.string.vnc_pref_image_rate_interval_error) else null,
                    onValueChange = { intervalInput = it },
                )
                SettingInfo(stringResource(R.string.vnc_pref_image_rate_interval_help))
            }
        }
    }
}

@Composable
private fun FrameRateLabel(@StringRes labelRes: Int, isDefault: Boolean) {
    val label = stringResource(labelRes)
    Text(
        text = if (isDefault) stringResource(R.string.vnc_pref_default_option, label) else label,
        textAlign = TextAlign.Center,
    )
}
