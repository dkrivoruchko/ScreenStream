package io.screenstream.mjpeg.ui.settings.access

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.autofill.FillableData
import androidx.compose.ui.autofill.createFromText
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDataType
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.fillableData
import androidx.compose.ui.semantics.hintText
import androidx.compose.ui.semantics.onFillData
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setSelection
import androidx.compose.ui.semantics.textSelectionRange
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.ui.settings.SettingEditor
import io.screenstream.mjpeg.ui.settings.SettingInfo
import io.screenstream.mjpeg.ui.settings.SettingNote
import io.screenstream.mjpeg.ui.settings.SettingSearchGroup
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.SettingsItem
import io.screenstream.mjpeg.ui.settings.rememberSettingOpenerFocus

internal object PinSearch {
    val fieldLabelRes: Int = R.string.mjpeg_pref_access_pin_label
    val regenerateLabelRes: Int = R.string.mjpeg_pref_access_pin_regenerate

    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Access,
        titleRes = R.string.mjpeg_pref_access_pin,
        summaryRes = R.string.mjpeg_pref_access_pin_summary,
        extraTermResIds = listOf(
            fieldLabelRes, regenerateLabelRes, R.string.mjpeg_pref_access_policy_label,
            R.string.mjpeg_pref_access_policy_new_on_module_start, R.string.mjpeg_pref_access_policy_permanent,
            R.string.mjpeg_pref_access_policy_new_on_module_start_short, R.string.mjpeg_pref_access_policy_permanent_short,
            R.string.mjpeg_pref_access_policy_new_on_module_start_help, R.string.mjpeg_pref_access_policy_permanent_help,
        ),
    )
}

@Composable
internal fun PinSettingItem(
    pin: SecretValue?,
    pinPolicy: AccessSettings.PinPolicy,
    pinEnabled: Boolean,
    canEditStreamSetup: Boolean,
    hidePinOnCapture: Boolean,
    onAccessChange: (AccessSettings.() -> AccessSettings) -> Unit,
) {
    // A conflicting update closes the editor without submitting its stale draft.
    var showEditor by remember(pinPolicy, pin) { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    SettingsItem(
        title = stringResource(PinSearch.info.titleRes),
        summary = stringResource(PinSearch.info.summaryRes),
        iconRes = R.drawable.mjpeg_icon_dialpad,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        valueContent = {
            Text(
                stringResource(
                    if (pinPolicy == AccessSettings.PinPolicy.Permanent) R.string.mjpeg_pref_access_policy_permanent
                    else R.string.mjpeg_pref_access_policy_new_on_module_start,
                ),
                color = if (canEditStreamSetup) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        trailingContent = {
            Icon(painterResource(R.drawable.mjpeg_icon_chevron), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        },
    )
    if (showEditor) {
        PinEditor(
            pin,
            pinPolicy,
            pinEnabled = pinEnabled,
            canEditStreamSetup = canEditStreamSetup,
            hidePinOnCapture = hidePinOnCapture,
            onAccessChange = onAccessChange,
        ) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
internal fun PinEditor(
    pin: SecretValue?,
    pinPolicy: AccessSettings.PinPolicy,
    pinEnabled: Boolean,
    canEditStreamSetup: Boolean,
    hidePinOnCapture: Boolean,
    onAccessChange: (AccessSettings.() -> AccessSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    // Lock transitions discard the entire draft, including the generated PIN and undo history.
    var selectedPolicy by remember(canEditStreamSetup) { mutableStateOf(pinPolicy) }
    var staged by remember(canEditStreamSetup) { mutableStateOf(pin) }
    var draft by remember(canEditStreamSetup) { mutableStateOf(TextFieldState(pin?.value.orEmpty())) }
    val isPermanentPin = selectedPolicy == AccessSettings.PinPolicy.Permanent
    var pinRevealed by remember(selectedPolicy, hidePinOnCapture) { mutableStateOf(false) }
    val canEditPin = isPermanentPin && canEditStreamSetup
    // Switching to automatic never exposes or commits a manual draft.
    val pinInput = if (isPermanentPin) draft else remember(staged) { TextFieldState(staged?.value.orEmpty()) }
    val errorText = if (canEditPin && pinInput.text.isNotEmpty() && !AccessSettings.isValidPin(pinInput.text.toString())) {
        stringResource(R.string.mjpeg_pref_access_pin_error)
    } else null

    SettingEditor(
        title = stringResource(PinSearch.info.titleRes),
        description = stringResource(PinSearch.info.summaryRes),
        onDismiss = {
            // Read the last edit directly, even if the UI has not recomposed yet.
            val policy = selectedPolicy
            val value = if (policy == AccessSettings.PinPolicy.Permanent) draft.text.toString() else staged?.value.orEmpty()
            val changed = value.isEmpty() || policy != pinPolicy || value != pin?.value
            if (canEditStreamSetup && changed && (value.isEmpty() || AccessSettings.isValidPin(value))) {
                val originalPolicy = pinPolicy
                val originalPin = pin
                onAccessChange {
                    // Recheck both edited values after earlier queued writes have completed.
                    when {
                        this.pinPolicy != originalPolicy || this.pin != originalPin -> this
                        value.isEmpty() -> withGeneratedPin().copy(pinPolicy = policy)
                        else -> copy(pinPolicy = policy, pin = SecretValue(value))
                    }
                }
            }
            onDismiss()
        },
    ) {
        val focusManager = LocalFocusManager.current
        val defaultPolicy = if (AccessSettings.DEFAULT_PIN_POLICY == AccessSettings.PinPolicy.Permanent) {
            R.string.mjpeg_pref_access_policy_permanent_short
        } else {
            R.string.mjpeg_pref_access_policy_new_on_module_start_short
        }
        SettingNote(stringResource(R.string.mjpeg_pref_default_value, stringResource(defaultPolicy)))
        PinPolicySelector(isPermanentPin, enabled = canEditStreamSetup) { permanent ->
            if (!canEditStreamSetup) return@PinPolicySelector
            focusManager.clearFocus()
            selectedPolicy = if (permanent) AccessSettings.PinPolicy.Permanent else AccessSettings.PinPolicy.NewOnModuleStart
        }
        SettingInfo(
            stringResource(
                if (isPermanentPin) R.string.mjpeg_pref_access_policy_permanent_help
                else R.string.mjpeg_pref_access_policy_new_on_module_start_help,
            ),
        )
        val obfuscationCharacter = '•'
        val interactionSource = remember { MutableInteractionSource() }
        val focused by interactionSource.collectIsFocusedAsState()
        val colors = OutlinedTextFieldDefaults.colors()
        val isError = errorText != null
        val pinHint = stringResource(PinSearch.info.titleRes)
        val revealActionDescription = stringResource(if (pinRevealed) R.string.mjpeg_pin_hide_description else R.string.mjpeg_pin_show_description)
        val inputTransformation = remember(canEditPin) {
            InputTransformation {
                if (changes.changeCount == 0) return@InputTransformation
                val sameText = asCharSequence().contentEquals(originalText)
                if (canEditPin && !sameText) return@InputTransformation
                // Foundation 1.13 can send a drop to a read-only field.
                val nextSelection = selection
                revertAllChanges()
                // Preserve the new selection when a replacement leaves the text unchanged.
                if (sameText) selection = nextSelection
            }
        }
        val emptyAutofillValue = remember { FillableData.createFromText("") }

        CompositionLocalProvider(LocalTextSelectionColors provides colors.textSelectionColors) {
            BasicSecureTextField(
                state = pinInput,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) {
                        hintText = pinHint
                        if (errorText != null) error(errorText)
                        // Foundation 1.13 obfuscates drawing separately from the accessibility text.
                        if (!pinRevealed) {
                            val text = pinInput.text
                            val maskLength = Character.codePointCount(text, 0, text.length)
                            editableText = AnnotatedString(obfuscationCharacter.toString().repeat(maskLength))
                            if (maskLength != text.length) {
                                // Only supplementary characters need offsets translated for the mask.
                                val selection = pinInput.selection
                                textSelectionRange = TextRange(
                                    Character.codePointCount(text, 0, selection.start),
                                    Character.codePointCount(text, 0, selection.end),
                                )
                                setSelection { start, end, _ ->
                                    val currentText = pinInput.text
                                    val length = Character.codePointCount(currentText, 0, currentText.length)
                                    if (start !in 0..length || end !in 0..length) return@setSelection false
                                    pinInput.edit {
                                        this.selection = TextRange(
                                            Character.offsetByCodePoints(currentText, 0, start),
                                            Character.offsetByCodePoints(currentText, 0, end),
                                        )
                                    }
                                    true
                                }
                            }
                        }
                        // The local stream PIN does not participate in Android Autofill.
                        contentDataType = ContentDataType.None
                        emptyAutofillValue?.let { fillableData = it }
                        onFillData { false }
                    }
                    .defaultMinSize(minHeight = OutlinedTextFieldDefaults.MinHeight),
                readOnly = !canEditPin,
                inputTransformation = inputTransformation,
                textStyle = LocalTextStyle.current.copy(color = colors.textColor(enabled = true, isError = isError, focused = focused)),
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.NumberPassword,
                    imeAction = ImeAction.Done,
                ),
                onKeyboardAction = { focusManager.clearFocus() },
                interactionSource = interactionSource,
                cursorBrush = SolidColor(colors.cursorColor(isError)),
                decorator = OutlinedTextFieldDefaults.decorator(
                    state = pinInput,
                    enabled = true,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    outputTransformation = null,
                    interactionSource = interactionSource,
                    trailingIcon = {
                        // Cancel the press without replacing the field or its draft.
                        key(hidePinOnCapture, pinInput) {
                            TextButton(
                                onClick = { pinRevealed = !pinRevealed },
                                enabled = pinRevealed || pinInput.text.isNotEmpty(),
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .semantics { contentDescription = revealActionDescription },
                            ) {
                                Text(stringResource(if (pinRevealed) R.string.mjpeg_pin_hide_label else R.string.mjpeg_pin_show_label))
                            }
                        }
                    },
                    supportingText = if (errorText != null) {
                        { Text(errorText) }
                    } else null,
                    isError = isError,
                    colors = colors,
                ),
                textObfuscationMode = if (pinRevealed) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
                textObfuscationCharacter = obfuscationCharacter,
            )
        }
        if (canEditStreamSetup && pinEnabled) {
            SettingInfo(stringResource(R.string.mjpeg_pref_access_pin_change_effect), iconRes = R.drawable.mjpeg_icon_warning)
        }
        OutlinedButton(
            onClick = {
                if (!canEditStreamSetup) return@OutlinedButton
                focusManager.clearFocus()
                // Generate locally and replace the draft and its undo history without changing live access.
                val saved = AccessSettings(pin = pin)
                var next: SecretValue
                do {
                    next = checkNotNull(saved.withGeneratedPin().pin)
                } while (next == staged || draft.text.contentEquals(next.value))
                staged = next
                draft = TextFieldState(next.value)
            },
            enabled = canEditStreamSetup,
        ) {
            Text(stringResource(PinSearch.regenerateLabelRes))
        }
    }
}

@Composable
private fun PinPolicySelector(permanent: Boolean, enabled: Boolean, onSelect: (Boolean) -> Unit) {
    val labels =
        listOf(stringResource(R.string.mjpeg_pref_access_policy_new_on_module_start_short), stringResource(R.string.mjpeg_pref_access_policy_permanent_short))
    SingleChoiceSegmentedButtonRow(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .height(IntrinsicSize.Min),
    ) {
        labels.forEachIndexed { index, label ->
            val isPermanent = index == 1
            SegmentedButton(
                selected = permanent == isPermanent,
                enabled = enabled,
                onClick = { onSelect(isPermanent) },
                shape = SegmentedButtonDefaults.itemShape(index, labels.size),
                modifier = Modifier.fillMaxHeight(),
                // Leaves 12 dp at the edges after Material adds the checkmark and its gap.
                contentPadding = PaddingValues(horizontal = 25.dp, vertical = 8.dp),
                label = { Text(label, textAlign = TextAlign.Center) },
            )
        }
    }
}
