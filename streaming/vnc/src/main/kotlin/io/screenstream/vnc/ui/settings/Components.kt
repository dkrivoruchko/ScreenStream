package io.screenstream.vnc.ui.settings

import androidx.annotation.DrawableRes
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SelectableDropdownMenuItem
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import io.screenstream.vnc.R
import io.screenstream.vnc.ui.ExpandableCard
import java.text.DecimalFormat
import java.text.NumberFormat
import java.text.ParsePosition
import java.util.Locale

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
    searching: Boolean,
    group: SettingGroup,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val headerContent: @Composable BoxScope.() -> Unit = {
        Row(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(start = if (searching) 16.dp else 48.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(group.iconRes), contentDescription = null)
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
    setting: Setting,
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
            val summary = stringResource(setting.summaryRes)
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
        content = { Text(stringResource(setting.titleRes), style = MaterialTheme.typography.titleMedium) },
    )
}

@Composable
internal fun SettingsValueItem(
    setting: Setting,
    @DrawableRes iconRes: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueContent: @Composable (stacked: Boolean) -> Unit,
) {
    BoxWithConstraints {
        val valueFontSize = MaterialTheme.typography.bodyMedium.fontSize
        val em = with(LocalDensity.current) { valueFontSize.toDp() }
        // Allow for ListItem padding, icon and gaps, then about 9 em for the title and 7 em for the value.
        val stacked = maxWidth < 80.dp + em * 16
        val value: @Composable () -> Unit = {
            Box(if (stacked) Modifier else Modifier.widthIn(max = 128.dp)) { valueContent(stacked) }
        }
        SettingsItem(
            setting = setting,
            iconRes = iconRes,
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            valueContent = if (stacked) value else null,
            trailingContent = if (stacked) null else value,
        )
    }
}

@Composable
internal fun SettingSwitchItem(
    setting: Setting,
    @DrawableRes iconRes: Int,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    SettingsItem(
        setting = setting,
        iconRes = iconRes,
        onClick = onToggle,
        modifier = Modifier.semantics {
            role = Role.Switch
            toggleableState = ToggleableState(checked)
        },
        trailingContent = { SettingSwitch(checked = checked, compact = true) },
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
            painterResource(R.drawable.vnc_icon_chevron),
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
    setting: Setting,
    @DrawableRes iconRes: Int,
    selected: T,
    default: T?,
    options: List<T>,
    label: @Composable (T) -> String,
    enabled: Boolean = true,
    onSelect: (T) -> Unit,
) {
    var expanded by retain(enabled) { mutableStateOf(false) }
    val opener = rememberSettingOpenerFocus(expanded)
    fun dismiss() {
        expanded = false
        opener.markDismissed()
    }
    SettingsValueItem(
        setting = setting,
        enabled = enabled,
        iconRes = iconRes,
        onClick = { expanded = true },
        modifier = Modifier.focusRequester(opener.requester),
    ) {
        Text(
            label(selected),
            color = if (enabled) MaterialTheme.colorScheme.primary else LocalContentColor.current,
            style = MaterialTheme.typography.bodyMedium,
        )
        DropdownMenu(
            expanded = expanded && enabled,
            onDismissRequest = ::dismiss,
            modifier = Modifier.selectableGroup(),
            containerColor = Color.Transparent,
            shadowElevation = 0.dp,
        ) {
            ChoiceMenuItems(selected, default, options, label, enabled) { option ->
                onSelect(option)
                dismiss()
            }
        }
    }
}

@Composable
private fun <T> ChoiceMenuItems(
    selected: T,
    default: T?,
    options: List<T>,
    label: @Composable (T) -> String,
    enabled: Boolean,
    onSelect: (T) -> Unit,
) {
    val menuColors = MenuDefaults.selectableItemColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
        selectedTextColor = MaterialTheme.colorScheme.onSecondaryContainer,
    )
    options.forEachIndexed { index, option ->
        SelectableDropdownMenuItem(
            selected = selected == option,
            onClick = { onSelect(option) },
            enabled = enabled,
            text = {
                val name = label(option)
                Text(
                    text = if (default != null && option == default) stringResource(R.string.vnc_pref_default_option, name) else name,
                    fontWeight = FontWeight.Normal,
                )
            },
            modifier = Modifier.padding(vertical = 2.dp),
            shapes = MenuDefaults.itemShape(index, options.size),
            colors = menuColors,
        )
    }
}

@Composable
internal fun SettingNumberField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    label: String,
    errorText: String?,
    numberFormat: SettingNumberFormat,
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
                        val text = numberFormat.decimalDraft(next.text, maxDigitsBeforeSeparator) ?: return@OutlinedTextField
                        onValueChange(if (text == next.text) next else next.copy(text = text))
                    }

                    next.text.isEmpty() || numberFormat.parseInteger(next.text) != null -> onValueChange(next)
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
                    painterResource(R.drawable.vnc_icon_check),
                    contentDescription = null,
                    modifier = Modifier.size(SwitchDefaults.IconSize),
                )
            }
        } else null,
    )
}

@Composable
internal fun SettingNote(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun SettingInfo(
    text: String,
    @DrawableRes iconRes: Int = R.drawable.vnc_icon_info,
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
internal fun rememberSettingNumberFormat(locale: Locale = LocalConfiguration.current.locales[0]): SettingNumberFormat =
    remember(locale) { SettingNumberFormat(locale) }

@Composable
internal fun rememberEditorNumberFormat(): SettingNumberFormat {
    // Parse an in-progress draft with the locale it was formatted in.
    val currentLocale = LocalConfiguration.current.locales[0]
    return rememberSettingNumberFormat(retain { currentLocale })
}

/** A numeric editor and its fields share one locale for formatting, intermediate drafts and validation. */
internal class SettingNumberFormat(locale: Locale) {
    private val formatter = NumberFormat.getNumberInstance(locale).apply {
        isGroupingUsed = false
        maximumFractionDigits = 2
    }
    private val decimalSeparator = (formatter as? DecimalFormat)?.decimalFormatSymbols?.decimalSeparator ?: '.'

    fun format(value: Number): String = formatter.format(value)

    /** Validate the entire edit before localizing the separator so an invalid paste never changes the value. */
    fun decimalDraft(text: String, maxDigitsBeforeSeparator: Int): String? {
        val maxFractionDigits = formatter.maximumFractionDigits
        if (text.length > maxDigitsBeforeSeparator + 1 + maxFractionDigits) return null
        val index = text.indexOfFirst { !it.isDigit() }
        if (index < 0) return text.takeIf { it.length <= maxDigitsBeforeSeparator }
        if (index > maxDigitsBeforeSeparator || text.lastIndex - index > maxFractionDigits) return null
        if (text.substring(index + 1).any { !it.isDigit() }) return null

        val enteredSeparator = text[index]
        if (enteredSeparator == decimalSeparator) return text
        if (enteredSeparator !in ".,\u066B") return null
        return text.replace(enteredSeparator, decimalSeparator)
    }

    private fun parseNumber(text: String): Number? {
        if (text.isEmpty()) return null
        val position = ParsePosition(0)
        val parsed = formatter.parse(text, position) ?: return null
        return parsed.takeIf { position.index == text.length && position.errorIndex < 0 }
    }

    fun parseInteger(text: String): Int? {
        if (text.any { !it.isDigit() }) return null
        val parsed = parseNumber(text) as? Long ?: return null
        return parsed.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()
    }

    fun parseDecimal(text: String, maxDigitsBeforeSeparator: Int): Double? {
        val draft = decimalDraft(text, maxDigitsBeforeSeparator) ?: return null
        if (draft.none { it.isDigit() }) return null
        return parseNumber(draft)?.toDouble()
    }
}
