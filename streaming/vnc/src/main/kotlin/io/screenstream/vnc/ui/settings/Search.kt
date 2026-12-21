package io.screenstream.vnc.ui.settings

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.hintText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import io.screenstream.vnc.R
import java.text.Normalizer

private object SettingSearchIndex {
    private val separators = Regex("[\\s\\p{Z}\\p{Pd}]+")

    fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)
        .lowercase()
        .replace('ı', 'i')
        // Ignore the combining dot from İ and common Arabic tashkeel in search.
        .filterNot { it == '\u0307' || it in '\u064B'..'\u0652' }
        .replace('ё', 'е')
        .replace('\u02BB', '\'')
        .replace('\u2018', '\'')
        .replace('\u2019', '\'')
        .replace(separators, " ")
        .trim()

    fun match(index: Map<Setting, String>, tokens: List<String>): Set<Setting> = index
        .filterValues { text -> tokens.all { token -> token in text } }
        .keys
}

/** Returns null for inactive search and an empty set for no matches. */
@Composable
internal fun rememberMatchingSettings(query: String): Set<Setting>? {
    val normalizedQuery = SettingSearchIndex.normalize(query)
    if (normalizedQuery.isEmpty()) return null

    val resources = LocalResources.current
    val configuration = LocalConfiguration.current
    val index = remember(resources, configuration) {
        Setting.entries.associateWith { setting ->
            val termResIds = listOf(setting.group.titleRes, setting.titleRes, setting.summaryRes) + setting.extraTermResIds
            SettingSearchIndex.normalize(termResIds.joinToString(" ") { resources.getString(it) })
        }
    }
    return remember(index, normalizedQuery) { SettingSearchIndex.match(index, normalizedQuery.split(' ')) }
}

@Composable
internal fun SearchSettingsField(query: TextFieldState, modifier: Modifier = Modifier) {
    val focusManager = LocalFocusManager.current
    val placeholder = stringResource(R.string.vnc_pref_search_placeholder)
    val containerColor = MaterialTheme.colorScheme.surface

    OutlinedTextField(
        state = query,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .semantics { hintText = placeholder },
        placeholder = { Text(placeholder, Modifier.semantics { hideFromAccessibility() }) },
        leadingIcon = { Icon(painterResource(R.drawable.vnc_icon_search), contentDescription = null) },
        trailingIcon = if (query.text.isNotEmpty()) {
            {
                IconButton(onClick = { query.clearText() }, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
                    Icon(painterResource(R.drawable.vnc_icon_close), contentDescription = stringResource(R.string.vnc_pref_search_clear))
                }
            }
        } else null,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        onKeyboardAction = { focusManager.clearFocus() },
        lineLimits = TextFieldLineLimits.SingleLine,
        shape = SearchBarDefaults.inputFieldShape,
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = containerColor,
            unfocusedContainerColor = containerColor,
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
    )
}
