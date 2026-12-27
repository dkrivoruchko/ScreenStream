package io.screenstream.vnc.ui.settings.connection

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.NetworkSettings
import io.screenstream.vnc.ui.settings.Setting
import io.screenstream.vnc.ui.settings.SettingEditor
import io.screenstream.vnc.ui.settings.SettingInfo
import io.screenstream.vnc.ui.settings.SettingNote
import io.screenstream.vnc.ui.settings.SettingsItem
import io.screenstream.vnc.ui.settings.connection.NetworkFilterLabels.selectedLabels
import io.screenstream.vnc.ui.settings.rememberSettingOpenerFocus

internal object NetworkFilterLabels {
    val familyLabelResIds: Map<AddressFamily, Int> = mapOf(
        AddressFamily.Ipv4 to R.string.vnc_network_ipv4,
        AddressFamily.Ipv6 to R.string.vnc_network_ipv6,
    )
    val interfaceLabelResIds: Map<InterfaceType, Int> = mapOf(
        InterfaceType.Wifi to R.string.vnc_network_wifi,
        InterfaceType.Ethernet to R.string.vnc_network_ethernet,
        InterfaceType.Mobile to R.string.vnc_network_mobile,
        InterfaceType.Vpn to R.string.vnc_network_vpn,
        InterfaceType.Other to R.string.vnc_network_other,
    )
    val categoryLabelResIds: Map<AddressCategory, Int> = mapOf(
        AddressCategory.Private to R.string.vnc_pref_connection_filter_private,
        AddressCategory.NonPrivate to R.string.vnc_pref_connection_filter_non_private,
        AddressCategory.Loopback to R.string.vnc_network_loopback,
        AddressCategory.LinkLocal to R.string.vnc_network_ipv4_link_local,
    )

    fun <T> Resources.selectedLabels(labelResIds: Map<T, Int>, selected: Set<T>): String =
        labelResIds.filterKeys { it in selected }.values.joinToString { getString(it) }
}

@Composable
internal fun NetworkFilterSettingItem(
    filter: NetworkAddressFilter,
    onFilterChange: (NetworkAddressFilter) -> Unit,
) {
    var showEditor by retain { mutableStateOf(false) }
    val openerFocus = rememberSettingOpenerFocus(editorVisible = showEditor)
    val resources = LocalResources.current
    val configuration = LocalConfiguration.current
    val familySummary = remember(filter.families, resources, configuration) {
        resources.selectedLabels(NetworkFilterLabels.familyLabelResIds, filter.families)
    }
    val interfaceSummary = remember(filter.interfaceTypes, resources, configuration) {
        resources.selectedLabels(NetworkFilterLabels.interfaceLabelResIds, filter.interfaceTypes)
    }
    val categorySummary = remember(filter.categories, resources, configuration) {
        resources.selectedLabels(NetworkFilterLabels.categoryLabelResIds, filter.categories)
    }
    SettingsItem(
        setting = Setting.NetworkFilter,
        iconRes = R.drawable.vnc_icon_filter_alt,
        onClick = { showEditor = true },
        modifier = Modifier.focusRequester(openerFocus.requester),
        valueContent = {
            Text(
                "$familySummary · $interfaceSummary · $categorySummary",
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        trailingContent = {
            Icon(painterResource(R.drawable.vnc_icon_chevron), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        },
    )
    if (showEditor) {
        NetworkFilterEditor(filter, onFilterChange) {
            showEditor = false
            openerFocus.markDismissed()
        }
    }
}

@Composable
internal fun NetworkFilterEditor(
    filter: NetworkAddressFilter,
    onFilterChange: (NetworkAddressFilter) -> Unit,
    onDismiss: () -> Unit,
) {
    val resources = LocalResources.current
    val initialFilter = retain { filter }
    var draftFilter by retain { mutableStateOf(initialFilter) }
    SettingEditor(
        title = stringResource(Setting.NetworkFilter.titleRes),
        description = stringResource(Setting.NetworkFilter.summaryRes),
        onDismiss = {
            val nextFilter = draftFilter
            if (nextFilter != initialFilter) onFilterChange(nextFilter)
            onDismiss()
        },
    ) {
        SettingNote(
            stringResource(
                R.string.vnc_pref_connection_filter_default,
                resources.selectedLabels(NetworkFilterLabels.familyLabelResIds, NetworkSettings.DEFAULT_FILTER.families),
                resources.selectedLabels(NetworkFilterLabels.interfaceLabelResIds, NetworkSettings.DEFAULT_FILTER.interfaceTypes),
                resources.selectedLabels(NetworkFilterLabels.categoryLabelResIds, NetworkSettings.DEFAULT_FILTER.categories),
            ),
        )
        Text(stringResource(R.string.vnc_pref_connection_filter_selection_help), style = MaterialTheme.typography.bodyMedium)
        NetworkFilterGroups(draftFilter) { transform -> draftFilter = draftFilter.transform() }
        SettingInfo(stringResource(R.string.vnc_pref_connection_filter_help))
    }
}

@Composable
private fun NetworkFilterGroups(
    filter: NetworkAddressFilter,
    onFilterChange: (NetworkAddressFilter.() -> NetworkAddressFilter) -> Unit,
) {
    // Recheck the current draft so rapid edits cannot empty a group.
    fun <T> Set<T>.toggleFilterOption(option: T): Set<T> = when {
        option !in this -> this + option
        size > 1 -> this - option
        else -> this
    }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        NetworkFilterOptionGroup(
            titleRes = R.string.vnc_pref_connection_filter_ip_version,
            optionLabelResIds = NetworkFilterLabels.familyLabelResIds,
            selectedOptions = filter.families,
            onOptionToggle = { family ->
                onFilterChange {
                    NetworkAddressFilter(
                        families = families.toggleFilterOption(family),
                        interfaceTypes = interfaceTypes,
                        categories = categories,
                    )
                }
            },
        )
        NetworkFilterOptionGroup(
            titleRes = R.string.vnc_pref_connection_filter_network_type,
            optionLabelResIds = NetworkFilterLabels.interfaceLabelResIds,
            selectedOptions = filter.interfaceTypes,
            onOptionToggle = { type ->
                onFilterChange {
                    NetworkAddressFilter(
                        families = families,
                        interfaceTypes = interfaceTypes.toggleFilterOption(type),
                        categories = categories,
                    )
                }
            },
        )
        NetworkFilterOptionGroup(
            titleRes = R.string.vnc_pref_connection_filter_address_type,
            optionLabelResIds = NetworkFilterLabels.categoryLabelResIds,
            selectedOptions = filter.categories,
            onOptionToggle = { category ->
                onFilterChange {
                    NetworkAddressFilter(
                        families = families,
                        interfaceTypes = interfaceTypes,
                        categories = categories.toggleFilterOption(category),
                    )
                }
            },
        )
    }
}

@Composable
private fun <T> NetworkFilterOptionGroup(
    @StringRes titleRes: Int,
    optionLabelResIds: Map<T, Int>,
    selectedOptions: Set<T>,
    onOptionToggle: (T) -> Unit,
) {
    Column {
        Text(stringResource(titleRes), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val chipColors = FilterChipDefaults.filterChipColors(
                disabledSelectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                disabledLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                disabledLeadingIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            for ((option, labelRes) in optionLabelResIds) {
                val isSelected = option in selectedOptions
                val isOnlySelectedOption = isSelected && selectedOptions.size == 1
                FilterChip(
                    selected = isSelected,
                    onClick = { onOptionToggle(option) },
                    enabled = !isOnlySelectedOption,
                    label = { Text(stringResource(labelRes)) },
                    leadingIcon = if (isSelected) {
                        {
                            Icon(
                                painterResource(R.drawable.vnc_icon_check),
                                contentDescription = null,
                                modifier = Modifier.size(FilterChipDefaults.IconSize),
                            )
                        }
                    } else {
                        null
                    },
                    colors = chipColors,
                )
            }
        }
    }
}
