package io.screenstream.vnc.ui.settings.access

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.autofill.FillableData
import androidx.compose.ui.autofill.createFromText
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDataType
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.fillableData
import androidx.compose.ui.semantics.inputText
import androidx.compose.ui.semantics.onFillData
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setSelection
import androidx.compose.ui.semantics.textSelectionRange
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.screenstream.vnc.R
import io.screenstream.vnc.rfb.security.VncPassword
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.ui.settings.SettingEditor
import io.screenstream.vnc.ui.settings.SettingInfo
import io.screenstream.vnc.ui.settings.SettingSearchGroup
import io.screenstream.vnc.ui.settings.SettingSearchInfo
import io.screenstream.vnc.ui.settings.SettingsItem
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus

private const val MAX_PASSWORD_DRAFT_LENGTH = 64

internal object PasswordSearch {
    val fieldLabelRes: Int = R.string.vnc_pref_access_password_label
    val regenerateLabelRes: Int = R.string.vnc_password_regenerate
    val permanentHelpRes: Int = R.string.vnc_pref_access_password_permanent_help

    val info: SettingSearchInfo = SettingSearchInfo(
        group = SettingSearchGroup.Access,
        titleRes = R.string.vnc_password,
        summaryRes = R.string.vnc_password_summary,
        extraTermResIds = listOf(fieldLabelRes, regenerateLabelRes, permanentHelpRes),
    )
}

@Composable
internal fun PasswordSettingItem(
    password: String,
    passwordPolicy: AccessSettings.PasswordPolicy,
    canEditStreamSetup: Boolean,
    onPasswordChange: (String) -> Unit,
    onRegeneratePassword: () -> Unit,
) {
    var passwordRevealed by remember(password) { mutableStateOf(false) }
    var showEditor by remember { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    val revealActionDescription = stringResource(
        if (passwordRevealed) R.string.vnc_password_hide_description else R.string.vnc_password_show_description,
    )
    SettingsItem(
        title = stringResource(PasswordSearch.info.titleRes),
        summary = stringResource(PasswordSearch.info.summaryRes),
        iconRes = R.drawable.vnc_icon_dialpad,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        valueContent = {
            Text(
                if (passwordRevealed) password else stringResource(R.string.vnc_password_mask),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        trailingContent = {
            TextButton(
                onClick = { passwordRevealed = !passwordRevealed },
                modifier = Modifier
                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .offset(x = 8.dp)
                    .semantics { contentDescription = revealActionDescription },
                contentPadding = PaddingValues(0.dp),
            ) {
                Text(stringResource(if (passwordRevealed) R.string.vnc_password_hide_label else R.string.vnc_password_show_label))
            }
        },
    )
    if (showEditor) {
        PasswordEditor(password, passwordPolicy, canEditStreamSetup, onPasswordChange, onRegeneratePassword) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
private fun PasswordEditor(
    password: String,
    passwordPolicy: AccessSettings.PasswordPolicy,
    canEditStreamSetup: Boolean,
    onPasswordChange: (String) -> Unit,
    onRegeneratePassword: () -> Unit,
    onDismiss: () -> Unit,
) {
    var passwordRevealed by remember { mutableStateOf(false) }
    val isPermanentPassword = passwordPolicy == AccessSettings.PasswordPolicy.Permanent
    val passwordInput = remember(passwordPolicy) { TextFieldState(password) }
    var lastAppliedPassword by remember(passwordPolicy) { mutableStateOf(password) }

    fun hasManualEdit(): Boolean =
        !passwordInput.text.contentEquals(lastAppliedPassword) || passwordInput.undoState.canUndo || passwordInput.undoState.canRedo

    fun followCurrentPassword() {
        if (!passwordInput.text.contentEquals(password)) {
            passwordInput.setTextAndPlaceCursorAtEnd(password)
        }
        passwordInput.undoState.clearHistory()
        lastAppliedPassword = password
    }

    // An edit followed by Undo still owns the draft. Selection changes alone leave the history empty.
    SideEffect(password, passwordInput) {
        if (!isPermanentPassword || !hasManualEdit()) followCurrentPassword()
    }
    val canEditPassword = isPermanentPassword && canEditStreamSetup
    val errorText = if (canEditPassword && !VncPassword.isValid(passwordInput.text.toString())) {
        stringResource(R.string.vnc_password_format)
    } else null
    SettingEditor(
        title = stringResource(PasswordSearch.info.titleRes),
        description = stringResource(PasswordSearch.info.summaryRes),
        onDismiss = {
            val draft = passwordInput.text.toString()
            if (canEditPassword && hasManualEdit() && draft != password && VncPassword.isValid(draft)) {
                onPasswordChange(draft)
            }
            onDismiss()
        },
    ) {
        val focusManager = LocalFocusManager.current
        val obfuscationCharacter = '•'
        val interactionSource = remember { MutableInteractionSource() }
        val focused by interactionSource.collectIsFocusedAsState()
        val colors = OutlinedTextFieldDefaults.colors()
        val isError = errorText != null
        val labelPadding = with(LocalDensity.current) { MaterialTheme.typography.bodySmall.lineHeight.toDp() / 2 }
        val revealActionDescription = stringResource(
            if (passwordRevealed) R.string.vnc_password_hide_description else R.string.vnc_password_show_description,
        )
        val inputTransformation = remember(canEditPassword) {
            InputTransformation {
                if (changes.changeCount == 0) return@InputTransformation
                val sameText = asCharSequence().contentEquals(originalText)
                if (canEditPassword && !sameText) {
                    if (length > MAX_PASSWORD_DRAFT_LENGTH) {
                        // Keep overlong drafts invalid while bounding the text retained from a paste.
                        replace(MAX_PASSWORD_DRAFT_LENGTH, length, "")
                    }
                    return@InputTransformation
                }
                // Foundation 1.13 can send a drop to a read-only field.
                val nextSelection = selection
                revertAllChanges()
                // A same-text replacement may move the cursor without claiming the draft.
                if (sameText) selection = nextSelection
            }
        }
        val emptyAutofillValue = remember { FillableData.createFromText("") }

        CompositionLocalProvider(LocalTextSelectionColors provides colors.textSelectionColors) {
            BasicSecureTextField(
                state = passwordInput,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) {
                        if (errorText != null) error(errorText)
                        // Foundation 1.13 obfuscates drawing separately from the accessibility text.
                        if (!passwordRevealed) {
                            val text = passwordInput.text
                            val maskLength = Character.codePointCount(text, 0, text.length)
                            val maskedText = AnnotatedString(obfuscationCharacter.toString().repeat(maskLength))
                            inputText = maskedText
                            editableText = maskedText
                            if (maskLength != text.length) {
                                // Only supplementary characters need offsets translated for the mask.
                                val selection = passwordInput.selection
                                textSelectionRange = TextRange(
                                    Character.codePointCount(text, 0, selection.start),
                                    Character.codePointCount(text, 0, selection.end),
                                )
                                setSelection { start, end, _ ->
                                    val currentText = passwordInput.text
                                    val length = Character.codePointCount(currentText, 0, currentText.length)
                                    if (start !in 0..length || end !in 0..length) return@setSelection false
                                    passwordInput.edit {
                                        this.selection = TextRange(
                                            Character.offsetByCodePoints(currentText, 0, start),
                                            Character.offsetByCodePoints(currentText, 0, end),
                                        )
                                    }
                                    true
                                }
                            }
                        }
                        // The VNC password does not participate in Android Autofill.
                        contentDataType = ContentDataType.None
                        emptyAutofillValue?.let { fillableData = it }
                        onFillData { false }
                    }
                    .padding(top = labelPadding)
                    .defaultMinSize(minHeight = OutlinedTextFieldDefaults.MinHeight),
                readOnly = !canEditPassword,
                inputTransformation = inputTransformation,
                textStyle = LocalTextStyle.current.copy(color = colors.textColor(enabled = true, isError = isError, focused = focused)),
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                onKeyboardAction = { focusManager.clearFocus() },
                interactionSource = interactionSource,
                cursorBrush = SolidColor(colors.cursorColor(isError)),
                decorator = OutlinedTextFieldDefaults.decorator(
                    state = passwordInput,
                    enabled = true,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    outputTransformation = null,
                    interactionSource = interactionSource,
                    label = { Text(stringResource(PasswordSearch.fieldLabelRes)) },
                    trailingIcon = {
                        TextButton(
                            onClick = { passwordRevealed = !passwordRevealed },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .semantics { contentDescription = revealActionDescription },
                        ) {
                            Text(stringResource(if (passwordRevealed) R.string.vnc_password_hide_label else R.string.vnc_password_show_label))
                        }
                    },
                    supportingText = if (errorText != null) {
                        { Text(errorText) }
                    } else null,
                    isError = isError,
                    colors = colors,
                ),
                textObfuscationMode = if (passwordRevealed) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
                textObfuscationCharacter = obfuscationCharacter,
            )
        }
        when {
            !canEditStreamSetup -> SettingInfo(stringResource(R.string.vnc_pref_setup_locked))
            !isPermanentPassword -> SettingInfo(stringResource(PasswordSearch.permanentHelpRes), iconRes = R.drawable.vnc_icon_warning)
        }
        OutlinedButton(
            onClick = {
                if (!canEditStreamSetup) return@OutlinedButton
                focusManager.clearFocus()
                followCurrentPassword()
                onRegeneratePassword()
            },
            enabled = canEditStreamSetup,
        ) {
            Text(stringResource(PasswordSearch.regenerateLabelRes))
        }
    }
}
