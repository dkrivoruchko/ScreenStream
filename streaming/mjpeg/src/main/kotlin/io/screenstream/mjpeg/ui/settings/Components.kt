package io.screenstream.mjpeg.ui.settings

import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Label
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.SelectableDropdownMenuItem
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hintText
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.screenstream.core.module.StreamingModule.Ui.ModalHost
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.ui.ExpandableCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.DecimalFormat
import java.text.NumberFormat
import java.text.ParsePosition
import java.util.Locale

@Composable
internal fun rememberMjpegSettingsSave(
    settings: MjpegSettings,
    logTag: String,
    logMessage: String,
    @StringRes errorMessageRes: Int,
    editPolicy: MjpegSettings.EditPolicy = MjpegSettings.EditPolicy.All,
    onSavingChange: (Boolean) -> Unit = {},
): (MjpegSettings.Data.() -> MjpegSettings.Data) -> Unit {
    val currentEditPolicy by rememberUpdatedState(editPolicy)
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    return remember(settings, coroutineScope, context, logTag, logMessage, errorMessageRes, onSavingChange) {
        { transform: MjpegSettings.Data.() -> MjpegSettings.Data ->
            // Enter the save transaction before the settings group can leave composition.
            coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                onSavingChange(true)
                try {
                    settings.updateData {
                        val proposed = transform()
                        // The UI policy is advisory; the controller independently freezes running setup.
                        currentEditPolicy.resolveUiEdit(this, proposed)
                    }
                    settings.onUiSaveResult(logTag, logMessage)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    settings.onUiSaveResult(logTag, logMessage, failure)
                    if (isActive) Toast.makeText(context, errorMessageRes, Toast.LENGTH_SHORT).show()
                } finally {
                    onSavingChange(false)
                }
            }
        }
    }
}

internal class SettingOpenerFocus {
    val requester: FocusRequester = FocusRequester()
    private var restorationPending = false

    fun markDismissed() {
        restorationPending = true
    }

    fun restoreIfPending() {
        if (restorationPending) {
            requester.requestFocus()
            restorationPending = false
        }
    }
}

@Composable
internal fun rememberSettingOpenerFocus(editorVisible: Boolean): SettingOpenerFocus {
    val openerFocus = remember { SettingOpenerFocus() }
    SideEffect(editorVisible) {
        if (!editorVisible) openerFocus.restoreIfPending()
    }
    return openerFocus
}

@Composable
internal fun SettingsGroupCard(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    entries: List<SettingSearchInfo>,
    visibleSettings: Set<SettingSearchInfo>?,
    group: SettingSearchGroup,
    @DrawableRes iconRes: Int,
    modifier: Modifier = Modifier,
    itemContent: @Composable (SettingSearchInfo) -> Unit,
) {
    val searching = visibleSettings != null
    val content: @Composable ColumnScope.() -> Unit = {
        entries
            .filter { visibleSettings == null || it in visibleSettings }
            .forEachIndexed { index, searchInfo ->
                key(searchInfo) {
                    if (index > 0) HorizontalDivider()
                    itemContent(searchInfo)
                }
            }
    }
    val headerContent: @Composable BoxScope.() -> Unit = {
        Row(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(start = if (searching) 16.dp else 48.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(iconRes), contentDescription = null)
            Text(
                stringResource(group.titleRes),
                Modifier
                    .padding(start = 8.dp)
                    .semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
            )
        }
    }
    if (searching) {
        ElevatedCard(modifier = modifier) {
            Box(Modifier.fillMaxWidth(), content = headerContent)
            HorizontalDivider()
            content()
        }
    } else {
        ExpandableCard(
            expanded = expanded,
            onExpandedChange = onExpandedChange,
            headerContent = headerContent,
            modifier = modifier,
            content = content,
        )
    }
}

@Composable
internal fun SettingsItem(
    title: String,
    summary: String,
    @DrawableRes iconRes: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueContent: @Composable (() -> Unit)? = null,
    trailingContent: @Composable (() -> Unit)? = null,
) {
    ListItem(
        enabled = enabled,
        onClick = onClick,
        modifier = modifier,
        shapes = ListItemShapes(
            shape = RectangleShape,
            selectedShape = RectangleShape,
            pressedShape = RectangleShape,
            focusedShape = RectangleShape,
            hoveredShape = RectangleShape,
            draggedShape = RectangleShape,
        ),
        verticalAlignment = Alignment.CenterVertically,
        leadingContent = { Icon(painterResource(iconRes), contentDescription = null) },
        supportingContent = {
            if (valueContent == null) {
                Text(summary, style = MaterialTheme.typography.bodySmall)
            } else {
                Column {
                    Text(summary, style = MaterialTheme.typography.bodySmall)
                    valueContent()
                }
            }
        },
        trailingContent = trailingContent,
        content = { Text(title, style = MaterialTheme.typography.titleMedium) },
    )
}

@Composable
internal fun SettingsValueItem(
    title: String,
    summary: String,
    @DrawableRes iconRes: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    valueContent: @Composable (stacked: Boolean) -> Unit,
) {
    BoxWithConstraints {
        val valueFontSize = MaterialTheme.typography.bodyMedium.fontSize
        val em = with(LocalDensity.current) { valueFontSize.toDp() }
        // Allow for ListItem padding, icon and gaps, then about 7 em for the description and 6 em for the value.
        val stacked = maxWidth < 80.dp + em * 13
        val value: @Composable () -> Unit = {
            Box(if (stacked) Modifier else Modifier.widthIn(max = 128.dp)) { valueContent(stacked) }
        }
        SettingsItem(
            title = title,
            summary = summary,
            iconRes = iconRes,
            onClick = onClick,
            modifier = modifier,
            valueContent = if (stacked) value else null,
            trailingContent = if (stacked) null else value,
        )
    }
}

@Composable
internal fun SettingSwitchItem(
    info: SettingSearchInfo,
    @DrawableRes iconRes: Int,
    checked: Boolean,
    enabled: Boolean = true,
    onToggle: () -> Unit,
) {
    SettingsItem(
        title = stringResource(info.titleRes),
        summary = stringResource(info.summaryRes),
        iconRes = iconRes,
        enabled = enabled,
        onClick = { if (enabled) onToggle() },
        modifier = Modifier.semantics {
            role = Role.Switch
            toggleableState = ToggleableState(checked)
        },
        trailingContent = { SettingSwitch(checked = checked, enabled = enabled, compact = true) },
    )
}

@Composable
internal fun SettingTrailingSwitch(
    checked: Boolean,
    label: String,
    enabled: Boolean = true,
    onToggle: () -> Unit,
) {
    val switchInteractions = remember { MutableInteractionSource() }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            painterResource(R.drawable.mjpeg_icon_chevron),
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        VerticalDivider(Modifier.height(32.dp))
        Box(
            modifier = Modifier
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Switch,
                    interactionSource = switchInteractions,
                    indication = null,
                    onValueChange = { if (enabled) onToggle() },
                )
                .semantics { contentDescription = label },
            contentAlignment = Alignment.CenterEnd,
        ) {
            SettingSwitch(
                checked = checked,
                enabled = enabled,
                interactionSource = switchInteractions,
                compact = true,
            )
        }
    }
}

@Composable
internal fun SettingEditor(
    title: String,
    onDismiss: () -> Unit,
    description: String = "",
    content: @Composable () -> Unit,
) {
    val scroll = rememberScrollState()
    ModalHost.current.Modal(title = title, onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(scroll)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (description.isNotEmpty()) {
                Text(description, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            content()
        }
    }
}

@Composable
internal fun <T> ChoiceSettingItem(
    info: SettingSearchInfo,
    @DrawableRes iconRes: Int,
    selected: T,
    default: T,
    options: List<T>,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
) {
    var menuExpanded by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = menuExpanded)
    SettingsValueItem(
        title = stringResource(info.titleRes),
        summary = stringResource(info.summaryRes),
        iconRes = iconRes,
        onClick = { menuExpanded = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
    ) {
        Text(label(selected), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
        SettingDropdownMenu(
            expanded = menuExpanded,
            selectedValue = selected,
            options = options,
            optionLabel = { option ->
                val text = label(option)
                if (option == default) stringResource(R.string.mjpeg_pref_default_option, text) else text
            },
            // The displayed choice can lag a queued save that this selection should override.
            onSelectOption = onSelect,
            onDismissRequest = {
                menuExpanded = false
                openerFocus.markDismissed()
            },
        )
    }
}

@Composable
internal fun <T> SettingDropdownMenu(
    expanded: Boolean,
    selectedValue: T,
    options: List<T>,
    optionLabel: @Composable (T) -> String,
    onSelectOption: (T) -> Unit,
    onDismissRequest: () -> Unit,
    enabled: Boolean = true,
    optionSupportingText: (@Composable (T) -> Unit)? = null,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = Modifier.selectableGroup(),
        containerColor = Color.Transparent,
        shadowElevation = 0.dp,
    ) {
        val menuColors = MenuDefaults.selectableItemColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
            selectedTextColor = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        options.forEachIndexed { index, option ->
            SelectableDropdownMenuItem(
                selected = selectedValue == option,
                onClick = {
                    onSelectOption(option)
                    onDismissRequest()
                },
                text = { Text(optionLabel(option), fontWeight = FontWeight.Normal) },
                supportingText = if (optionSupportingText != null) {
                    { optionSupportingText(option) }
                } else null,
                modifier = Modifier.padding(vertical = if (optionSupportingText == null) 2.dp else 0.dp),
                shapes = MenuDefaults.itemShape(index, options.size),
                enabled = enabled,
                colors = menuColors,
            )
        }
    }
}

@Composable
internal fun SettingNumberField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    label: String,
    errorText: String?,
    numberFormat: NumberFormat,
    modifier: Modifier = Modifier,
    maxDigitsBeforeSeparator: Int? = null,
    imeAction: ImeAction = ImeAction.Done,
    showSupportingError: Boolean = true,
    enabled: Boolean = true,
    labelAbove: Boolean = false,
) {
    val focusManager = LocalFocusManager.current
    val field: @Composable (Modifier) -> Unit = { fieldModifier ->
        OutlinedTextField(
            value = value,
            onValueChange = { next ->
                if (!enabled) return@OutlinedTextField
                when {
                    next.text == value.text -> onValueChange(next)
                    maxDigitsBeforeSeparator != null -> {
                        val text = decimalDraft(next.text, numberFormat, maxDigitsBeforeSeparator) ?: return@OutlinedTextField
                        onValueChange(if (text == next.text) next else next.copy(text = text))
                    }

                    acceptsIntegerDraft(next.text, numberFormat) -> onValueChange(next)
                }
            },
            modifier = fieldModifier.semantics {
                if (errorText != null) error(errorText)
                if (labelAbove) hintText = label
            },
            enabled = enabled,
            label = if (labelAbove) null else ({ Text(label) }),
            isError = errorText != null,
            supportingText = if (showSupportingError && errorText != null) {
                { Text(errorText) }
            } else null,
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                keyboardType = if (maxDigitsBeforeSeparator != null) KeyboardType.Decimal else KeyboardType.Number,
                imeAction = imeAction,
            ),
            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }, onNext = { focusManager.moveFocus(FocusDirection.Next) }),
        )
    }
    if (labelAbove) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                label,
                modifier = Modifier
                    .padding(horizontal = 4.dp)
                    .clearAndSetSemantics {},
                color = if (errorText != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            field(Modifier.fillMaxWidth())
        }
    } else {
        field(modifier)
    }
}

/** Validate the entire edit before localizing the separator so an invalid paste never changes the value. */
private fun decimalDraft(text: String, numberFormat: NumberFormat, maxDigitsBeforeSeparator: Int): String? {
    val maxFractionDigits = numberFormat.maximumFractionDigits
    if (text.length > maxDigitsBeforeSeparator + 1 + maxFractionDigits) return null
    val index = text.indexOfFirst { !it.isDigit() }
    if (index < 0) return text.takeIf { it.length <= maxDigitsBeforeSeparator }
    if (index > maxDigitsBeforeSeparator || text.lastIndex - index > maxFractionDigits) return null
    if (text.substring(index + 1).any { !it.isDigit() }) return null

    val separator = (numberFormat as? DecimalFormat)?.decimalFormatSymbols?.decimalSeparator ?: '.'
    val enteredSeparator = text[index]
    if (enteredSeparator == separator) return text
    if (enteredSeparator !in ".,\u066B") return null
    return text.replace(enteredSeparator, separator)
}

@Composable
internal fun SettingSwitch(
    checked: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource? = null,
    compact: Boolean = false,
) {
    val switchModifier = if (compact) {
        val switchTransformOrigin = TransformOrigin(if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1f else 0f, 0.5f)
        modifier.graphicsLayer {
            scaleX = 0.75f
            scaleY = 0.75f
            transformOrigin = switchTransformOrigin
        }
    } else modifier
    Switch(
        checked = checked,
        enabled = enabled,
        onCheckedChange = null,
        modifier = switchModifier,
        interactionSource = interactionSource,
        thumbContent = if (checked) {
            {
                Icon(
                    painterResource(R.drawable.mjpeg_icon_check),
                    contentDescription = null,
                    modifier = Modifier.size(SwitchDefaults.IconSize),
                )
            }
        } else null,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingSliderThumb(
    valueText: String,
    interactionSource: MutableInteractionSource,
    isPersistent: Boolean,
    color: Color,
) {
    Label(
        interactionSource = interactionSource,
        isPersistent = isPersistent,
        label = {
            PlainTooltip(
                shape = CircleShape,
                caretShape = TooltipDefaults.caretShape(),
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ) {
                Box(
                    Modifier.defaultMinSize(minWidth = 24.dp, minHeight = 32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(valueText)
                }
            }
        },
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .hoverable(interactionSource)
                .indication(interactionSource, ripple(bounded = false, radius = 20.dp, color = color))
                .background(color, CircleShape),
        )
    }
}

@Composable
internal fun SettingNote(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun SettingInfo(
    text: String,
    @DrawableRes iconRes: Int = R.drawable.mjpeg_icon_info,
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(iconRes),
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text,
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall.copy(
                lineBreak = LineBreak.Simple.copy(strategy = LineBreak.Strategy.Balanced),
            ),
            textAlign = TextAlign.Start,
        )
    }
}

@Composable
internal fun rememberSettingNumberFormat(locale: Locale = LocalConfiguration.current.locales[0]): NumberFormat = remember(locale) {
    NumberFormat.getNumberInstance(locale).apply {
        isGroupingUsed = false
        maximumFractionDigits = 2
    }
}

@Composable
internal fun rememberEditorNumberFormat(): NumberFormat {
    // Parse an in-progress draft with the locale it was formatted in.
    val currentLocale = LocalConfiguration.current.locales[0]
    return rememberSettingNumberFormat(retain { currentLocale })
}

private fun parseSettingNumber(text: String, numberFormat: NumberFormat): Number? {
    if (text.isEmpty()) return null
    val position = ParsePosition(0)
    val parsed = numberFormat.parse(text, position) ?: return null
    return parsed.takeIf { position.index == text.length && position.errorIndex < 0 }
}

internal fun parseSettingInteger(text: String, numberFormat: NumberFormat): Int? {
    if (text.any { !it.isDigit() }) return null
    val parsed = parseSettingNumber(text, numberFormat) as? Long ?: return null
    return parsed.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()
}

internal fun parseSettingDecimal(text: String, numberFormat: NumberFormat, maxDigitsBeforeSeparator: Int): Double? {
    val draft = decimalDraft(text, numberFormat, maxDigitsBeforeSeparator) ?: return null
    if (draft.none { it.isDigit() }) return null
    return parseSettingNumber(draft, numberFormat)?.toDouble()
}

/** Allows an empty integer draft while editing. */
private fun acceptsIntegerDraft(text: String, numberFormat: NumberFormat): Boolean =
    text.isEmpty() || parseSettingInteger(text, numberFormat) != null
