package io.screenstream.vnc.ui.settings.access

import android.widget.Toast
import androidx.annotation.StringRes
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
import androidx.compose.material3.LocalContentColor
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
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import io.screenstream.core.module.StreamingModule
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.settings.PasswordSettings
import io.screenstream.vnc.settings.SecretValue
import io.screenstream.vnc.ui.settings.ChoiceSettingItem
import io.screenstream.vnc.ui.settings.Setting
import io.screenstream.vnc.ui.settings.SettingEditor
import io.screenstream.vnc.ui.settings.SettingInfo
import io.screenstream.vnc.ui.settings.SettingNote
import io.screenstream.vnc.ui.settings.SettingsItem
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus

@get:StringRes
internal val AccessProfile.labelRes: Int
    get() = when (this) {
        AccessProfile.VncAuth -> R.string.vnc_profile_vnc_auth
        AccessProfile.X509Plain -> R.string.vnc_profile_x509_plain
    }

@Composable
internal fun ProfileSettingItem(profile: AccessProfile, enabled: Boolean, onSelect: (AccessProfile) -> Unit) {
    ChoiceSettingItem(
        setting = Setting.Profile,
        iconRes = R.drawable.vnc_icon_person_shield,
        selected = profile,
        default = null,
        options = AccessProfile.entries,
        label = { stringResource(it.labelRes) },
        enabled = enabled,
        onSelect = { if (it != profile) onSelect(it) },
    )
}

@Composable
internal fun PasswordSettingItem(
    access: AccessSettings,
    setupEditable: Boolean,
    attempt: StreamingModule.CaptureAttemptId?,
    onChange: (AccessSettings.() -> AccessSettings) -> Unit,
) {
    val lockedByStream = attempt != null
    val canView = !lockedByStream || access.active.password != null
    val enabled = setupEditable || (lockedByStream && canView)
    // A temporary setup lock prevents opening the editor without discarding an existing draft.
    var editing by remember(access.profile, access.active, canView) { mutableStateOf(false) }
    val opener = rememberSettingOpenerFocus(editing)
    SettingsItem(
        setting = Setting.Password,
        iconRes = R.drawable.vnc_icon_password,
        onClick = { editing = true },
        modifier = Modifier.focusRequester(opener.requester),
        enabled = enabled,
        valueContent = {
            Text(
                text = stringResource(if (access.active.permanent) R.string.vnc_pref_access_policy_permanent else R.string.vnc_pref_access_policy_new_on_module_start),
                color = when {
                    setupEditable -> MaterialTheme.colorScheme.primary
                    enabled -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> LocalContentColor.current
                },
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        trailingContent = {
            Icon(
                painterResource(R.drawable.vnc_icon_chevron),
                contentDescription = null,
                tint = if (enabled) MaterialTheme.colorScheme.primary else LocalContentColor.current,
            )
        },
    )
    if (editing) {
        // Discard drafts, undo history and pending reveal presses across capture transitions.
        key(attempt) {
            PasswordEditor(access, setupEditable, lockedByStream, onChange) {
                editing = false
                opener.markDismissed()
            }
        }
    }
}

@Composable
internal fun PasswordEditor(
    access: AccessSettings,
    setupEditable: Boolean = true,
    lockedByStream: Boolean = !setupEditable,
    onChange: (AccessSettings.() -> AccessSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    // Keep credentials and undo history out of saved and retained state.
    var permanent by remember { mutableStateOf(access.active.permanent) }
    var revealed by remember(permanent) { mutableStateOf(false) }
    var staged by remember { mutableStateOf(access.active.password) }
    var draft by remember { mutableStateOf(TextFieldState(staged?.value.orEmpty())) }

    fun savePassword() {
        if (lockedByStream) return
        // Read the last edit directly. Clearing a saved password also requests a new one.
        val password = editorPassword(permanent, draft, staged)?.takeUnless { it.value.isEmpty() }
        if (password != null) {
            if (!access.profile.isValidPassword(password.value)) return
            if (permanent == access.active.permanent && password == access.active.password) return
        }
        if (!setupEditable) {
            Toast.makeText(context, R.string.vnc_pref_access_save_error, Toast.LENGTH_SHORT).show()
            return
        }
        val replacement = access.active.copy(permanent = permanent, password = password ?: access.profile.generatePassword(access.active.password))
        // Apply policy and password together so generation never disconnects viewers mid-edit.
        onChange { replaceActivePassword(access.profile, access.active, replacement) }
    }

    PasswordEditorContent(
        access = access,
        setupEditable = setupEditable,
        permanent = permanent,
        staged = staged,
        draft = draft,
        revealed = revealed,
        onToggleVisibility = { revealed = !revealed },
        onPolicyChange = { permanent = it },
        onRegenerate = {
            var next: SecretValue
            do {
                next = access.profile.generatePassword(access.active.password)
            } while (next == staged || draft.text.contentEquals(next.value))
            staged = next
            draft = TextFieldState(next.value)
        },
        onDismiss = {
            savePassword()
            onDismiss()
        },
    )
}

// Automatic can only use the saved or generated credential, never text from the editable field.
private fun editorPassword(permanent: Boolean, draft: TextFieldState, staged: SecretValue?): SecretValue? =
    if (permanent) SecretValue(draft.text.toString()) else staged

@Composable
internal fun PasswordEditorContent(
    access: AccessSettings,
    setupEditable: Boolean,
    permanent: Boolean,
    staged: SecretValue?,
    draft: TextFieldState,
    revealed: Boolean,
    onToggleVisibility: () -> Unit,
    onPolicyChange: (Boolean) -> Unit,
    onRegenerate: () -> Unit,
    onDismiss: () -> Unit,
) {
    val password = editorPassword(permanent, draft, staged)
    val valid = password != null && access.profile.isValidPassword(password.value)

    SettingEditor(
        title = stringResource(Setting.Password.titleRes),
        description = stringResource(Setting.Password.summaryRes),
        onDismiss = onDismiss,
    ) {
        val focusManager = LocalFocusManager.current
        val defaultPolicy =
            if (PasswordSettings().permanent) R.string.vnc_pref_access_policy_permanent_short else R.string.vnc_pref_access_policy_new_on_module_start_short
        SettingNote(stringResource(R.string.vnc_pref_default_value, stringResource(defaultPolicy)))
        PasswordPolicy(permanent, enabled = setupEditable) {
            if (!setupEditable) return@PasswordPolicy
            focusManager.clearFocus()
            onPolicyChange(it)
        }
        SettingInfo(stringResource(if (permanent) R.string.vnc_pref_access_policy_permanent_help else R.string.vnc_pref_access_policy_new_on_module_start_help))

        // Regeneration cancels pending presses and preserves visibility. Switching policy resets visibility.
        key(permanent, staged) {
            val visibilityButton: @Composable () -> Unit = {
                val action = stringResource(if (revealed) R.string.vnc_password_hide_description else R.string.vnc_password_show_description)
                TextButton(
                    onClick = onToggleVisibility,
                    enabled = revealed || !password?.value.isNullOrEmpty(),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .semantics { contentDescription = action },
                ) {
                    Text(stringResource(if (revealed) R.string.vnc_password_hide_label else R.string.vnc_password_show_label))
                }
            }
            PasswordField(
                draft = if (permanent) draft else remember { TextFieldState(staged?.value.orEmpty()) },
                profile = access.profile,
                editable = setupEditable && permanent,
                revealed = revealed,
                valid = valid,
                visibilityButton = visibilityButton,
            )
        }
        if (setupEditable) {
            SettingInfo(stringResource(R.string.vnc_pref_access_password_change_effect), iconRes = R.drawable.vnc_icon_warning)
        }
        OutlinedButton(
            onClick = {
                if (!setupEditable) return@OutlinedButton
                focusManager.clearFocus()
                onRegenerate()
            },
            enabled = setupEditable,
        ) {
            Text(stringResource(R.string.vnc_pref_access_password_regenerate))
        }
    }
}

@Composable
private fun PasswordPolicy(permanent: Boolean, enabled: Boolean, onSelect: (Boolean) -> Unit) {
    val labels =
        listOf(stringResource(R.string.vnc_pref_access_policy_new_on_module_start_short), stringResource(R.string.vnc_pref_access_policy_permanent_short))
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
                // Material measures the label before reserving the 18 dp checkmark and 8 dp gap.
                contentPadding = PaddingValues(horizontal = 25.dp, vertical = 8.dp),
                label = { Text(label, textAlign = TextAlign.Center) },
            )
        }
    }
}

@Composable
private fun PasswordField(
    draft: TextFieldState,
    profile: AccessProfile,
    editable: Boolean,
    revealed: Boolean,
    valid: Boolean,
    visibilityButton: @Composable () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val colors = OutlinedTextFieldDefaults.colors()
    val passwordHint = stringResource(R.string.vnc_password)
    val isError = editable && draft.text.isNotEmpty() && !valid
    val rule = stringResource(
        if (profile == AccessProfile.VncAuth) R.string.vnc_pref_access_password_vnc_auth_rule else R.string.vnc_pref_access_password_x509_plain_rule,
    )
    val emptyAutofillValue = remember { FillableData.createFromText("") }
    // Foundation can deliver a drop even to a read-only field.
    val blockEdits = remember { InputTransformation { if (changes.changeCount != 0) revertAllChanges() } }
    CompositionLocalProvider(LocalTextSelectionColors provides colors.textSelectionColors) {
        BasicSecureTextField(
            state = draft,
            modifier = Modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) {
                    hintText = passwordHint
                    if (isError) error(rule)
                    // Foundation obfuscates drawing separately from accessibility and Autofill.
                    if (!revealed) {
                        val text = draft.text
                        val length = Character.codePointCount(text, 0, text.length)
                        editableText = AnnotatedString("•".repeat(length))
                        if (length != text.length) {
                            // Invalid drafts may contain supplementary characters. Map mask offsets to UTF-16.
                            val selection = draft.selection
                            textSelectionRange = TextRange(
                                Character.codePointCount(text, 0, selection.start),
                                Character.codePointCount(text, 0, selection.end),
                            )
                            setSelection { start, end, _ ->
                                val current = draft.text
                                val count = Character.codePointCount(current, 0, current.length)
                                if (start !in 0..count || end !in 0..count) return@setSelection false
                                draft.edit {
                                    this.selection = TextRange(
                                        Character.offsetByCodePoints(current, 0, start),
                                        Character.offsetByCodePoints(current, 0, end),
                                    )
                                }
                                true
                            }
                        }
                    }
                    contentDataType = ContentDataType.None
                    emptyAutofillValue?.let { fillableData = it }
                    onFillData { false }
                }
                .defaultMinSize(minHeight = OutlinedTextFieldDefaults.MinHeight),
            readOnly = !editable,
            inputTransformation = if (editable) null else blockEdits,
            textStyle = LocalTextStyle.current.copy(
                color = colors.textColor(enabled = true, isError = isError, focused = focused),
                textDirection = TextDirection.Ltr,
            ),
            keyboardOptions = KeyboardOptions(
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
            ),
            onKeyboardAction = { focusManager.clearFocus() },
            interactionSource = interactionSource,
            cursorBrush = SolidColor(colors.cursorColor(isError)),
            decorator = OutlinedTextFieldDefaults.decorator(
                state = draft,
                enabled = true,
                lineLimits = TextFieldLineLimits.SingleLine,
                outputTransformation = null,
                interactionSource = interactionSource,
                trailingIcon = visibilityButton,
                supportingText = if (isError) {
                    { Text(rule) }
                } else null,
                isError = isError,
                colors = colors,
            ),
            textObfuscationMode = if (revealed) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
            textObfuscationCharacter = '•',
        )
    }
}
