package io.screenstream.vnc.ui.main

import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SplitButtonLayout
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.screenstream.core.compose.LocalRuntimePermissions
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.Ui.ModalHost
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.permission.PermissionState
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.shared.qr.generateQRBitmap
import io.screenstream.vnc.R
import io.screenstream.vnc.access.CertificateDetails
import io.screenstream.vnc.server.VncServer.FailureReason
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.ui.ExpandableCard
import io.screenstream.vnc.ui.UiController.Address
import io.screenstream.vnc.ui.UiController.ListenerStatus
import io.screenstream.vnc.ui.rememberCopyToClipboard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun StreamAddressesContent(
    addresses: List<Address>,
    discovering: Boolean,
    access: AccessSettings,
    attempt: StreamingModule.CaptureAttemptId?,
    @StringRes certificateWarning: Int?,
    certificate: CertificateDetails?,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onRetry: (Address) -> Unit,
) {
    ExpandableCard(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        modifier = Modifier.fillMaxWidth(),
        contentModifier = Modifier
            .fillMaxWidth()
            .background(ListItemDefaults.containerColor),
        headerContent = {
            Row(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 48.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(R.drawable.vnc_icon_interfaces),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                )
                Text(
                    text = stringResource(R.string.vnc_address_list_title),
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        },
    ) {
        val runtimePermissions = if (addresses.any { it.status == ListenerStatus.PermissionRequired }) LocalRuntimePermissions.current else null
        val localNetworkPermissionState = runtimePermissions?.let { permissions ->
            val state = permissions.state(RuntimePermission.LocalNetwork).collectAsStateWithLifecycle().value
            if (permissions.isGranted(RuntimePermission.LocalNetwork)) null else state
        }
        val onRequestLocalNetworkPermission: () -> Unit = { runtimePermissions?.tryRequest(RuntimePermission.LocalNetwork) }

        if (addresses.isEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (discovering) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                } else {
                    Icon(
                        painter = painterResource(R.drawable.vnc_icon_warning),
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = stringResource(if (discovering) R.string.vnc_server_pending else R.string.vnc_address_list_empty),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
            HorizontalDivider()
        }
        for (address in addresses) {
            // A new failed attempt invalidates the retry button, but keeps an unchanged link’s menu or QR open.
            key(address.addressId, address.interfaceName, address.url) {
                StreamAddressRow(
                    address = address,
                    localNetworkPermissionState = localNetworkPermissionState,
                    onRequestLocalNetworkPermission = onRequestLocalNetworkPermission,
                    onRetry = onRetry,
                )
            }
            HorizontalDivider()
        }
        StreamAccess(
            access = access,
            attempt = attempt,
            certificateWarning = certificateWarning,
            certificate = certificate,
            showAccessHint = addresses.any { it.category != AddressCategory.Loopback && it.status == ListenerStatus.Listening },
        )
    }
}

@Composable
private fun StreamAddressRow(
    address: Address,
    localNetworkPermissionState: PermissionState?,
    onRequestLocalNetworkPermission: () -> Unit,
    onRetry: (Address) -> Unit,
) {
    val displayUrl = address.url
    val context = LocalContext.current
    val onOpen: () -> Unit = {
        try {
            val intent = Intent(Intent.ACTION_VIEW, displayUrl.toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, R.string.vnc_address_error_viewer_not_found, Toast.LENGTH_SHORT).show()
        } catch (_: SecurityException) {
            Toast.makeText(context, R.string.vnc_address_error_open, Toast.LENGTH_SHORT).show()
        }
    }

    val interfaceLabelRes = if (address.category == AddressCategory.Loopback) {
        R.string.vnc_network_loopback
    } else {
        when (address.interfaceType) {
            InterfaceType.Wifi -> R.string.vnc_network_wifi
            InterfaceType.Ethernet -> R.string.vnc_network_ethernet
            InterfaceType.Mobile -> R.string.vnc_network_mobile
            InterfaceType.Vpn -> R.string.vnc_network_vpn
            InterfaceType.Other -> R.string.vnc_network_other
        }
    }
    val addressScopeLabelRes = when (address.family) {
        AddressFamily.Ipv4 -> when (address.category) {
            AddressCategory.Loopback -> R.string.vnc_network_ipv4
            AddressCategory.LinkLocal -> R.string.vnc_network_ipv4_link_local
            AddressCategory.Private -> R.string.vnc_address_private_ipv4
            AddressCategory.NonPrivate -> R.string.vnc_address_non_private_ipv4
        }

        AddressFamily.Ipv6 -> when (address.category) {
            AddressCategory.Loopback -> R.string.vnc_network_ipv6
            AddressCategory.Private -> R.string.vnc_address_ipv6_ula
            AddressCategory.NonPrivate, AddressCategory.LinkLocal -> R.string.vnc_address_non_private_ipv6
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
    ) {
        TextButton(
            onClick = onOpen,
            enabled = address.status == ListenerStatus.Listening,
            shape = ButtonDefaults.squareShape,
            colors = ButtonDefaults.textButtonColors(disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant),
            contentPadding = PaddingValues(vertical = 4.dp),
        ) {
            Text(displayUrl, style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr))
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(
                    R.string.vnc_address_network_details,
                    stringResource(interfaceLabelRes),
                    stringResource(addressScopeLabelRes),
                ),
                modifier = Modifier.padding(end = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            StreamAddressActions(address)
        }
        if (address.category == AddressCategory.Loopback) {
            Text(text = stringResource(R.string.vnc_address_same_device), style = MaterialTheme.typography.bodySmall)
        }

        when (val status = address.status) {
            // Access failures are explained once in the credential section.
            ListenerStatus.Listening, ListenerStatus.AccessBlocked -> Unit
            ListenerStatus.PermissionRequired, ListenerStatus.Pending -> {
                // A live grant can reach the UI before listener reconciliation.
                if (status == ListenerStatus.PermissionRequired && localNetworkPermissionState != null) {
                    LocalNetworkPermissionButton(localNetworkPermissionState, onRequestLocalNetworkPermission)
                } else {
                    Text(text = stringResource(R.string.vnc_server_pending), style = MaterialTheme.typography.bodySmall)
                }
            }

            is ListenerStatus.Failed -> key(status.failure.id) {
                val message = when (status.failure.reason) {
                    FailureReason.AddressUnavailable -> R.string.vnc_server_address_unavailable
                    FailureReason.PermissionDenied -> R.string.vnc_server_permission_denied
                    FailureReason.IoFailure -> R.string.vnc_server_io_failure
                    FailureReason.Unknown -> R.string.vnc_server_unknown_failure
                }
                val retryLabel = stringResource(R.string.vnc_server_retry_description, displayUrl)
                AddressWarningButton(
                    onClick = { onRetry(address) },
                    modifier = Modifier.semantics { onClick(label = retryLabel, action = null) },
                    title = stringResource(message),
                    titleColor = MaterialTheme.colorScheme.error,
                    warningIcon = R.drawable.vnc_icon_warning,
                    actionIcon = R.drawable.vnc_icon_retry,
                )
            }
        }
    }
}

@Composable
private fun StreamAddressActions(address: Address) {
    val context = LocalContext.current
    val copy = rememberCopyToClipboard()
    val copyLabel = stringResource(R.string.vnc_address_link)
    val shareTitle = stringResource(R.string.vnc_address_share)
    val url = address.url
    var showCopyMenu by remember { mutableStateOf(false) }
    var showQrCode by retain(address.addressId, address.interfaceName, url) { mutableStateOf(false) }

    val actionShape = MaterialTheme.shapes.medium
    val iconColors = IconButtonDefaults.filledTonalIconButtonColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val shareLink: () -> Unit = {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, url)
            }
            val chooser = Intent.createChooser(intent, shareTitle)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, R.string.vnc_address_error_share, Toast.LENGTH_SHORT).show()
        } catch (_: SecurityException) {
            Toast.makeText(context, R.string.vnc_address_error_share, Toast.LENGTH_SHORT).show()
        }
    }

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        SplitButtonLayout(
            leadingButton = {
                FilledTonalIconButton(
                    onClick = { copy(url, copyLabel) },
                    shape = actionShape,
                    colors = iconColors,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.vnc_icon_copy),
                        contentDescription = stringResource(R.string.vnc_address_copy_description, url),
                    )
                }
            },
            trailingButton = {
                Box {
                    val menuStateDescription = stringResource(if (showCopyMenu) R.string.vnc_expanded else R.string.vnc_collapsed)
                    val arrowRotation = animateFloatAsState(
                        targetValue = if (showCopyMenu) 180f else 0f,
                        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                        label = "CopyMenuArrowRotation",
                    )
                    FilledTonalIconButton(
                        onClick = { showCopyMenu = true },
                        modifier = Modifier.semantics { stateDescription = menuStateDescription },
                        shape = actionShape,
                        colors = iconColors,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.vnc_icon_arrow_drop_down),
                            contentDescription = stringResource(R.string.vnc_address_copy_options_description, url),
                            modifier = Modifier.graphicsLayer { rotationZ = arrowRotation.value },
                        )
                    }
                    DropdownMenu(expanded = showCopyMenu, onDismissRequest = { showCopyMenu = false }) {
                        AddressCopyMenuItems(address) { value, label ->
                            showCopyMenu = false
                            copy(value, label)
                        }
                    }
                }
            },
        )
        Row {
            FilledTonalIconButton(onClick = shareLink, shape = actionShape, colors = iconColors) {
                Icon(
                    painter = painterResource(R.drawable.vnc_icon_share),
                    contentDescription = stringResource(R.string.vnc_address_share_description, url),
                )
            }
            FilledTonalIconButton(onClick = { showQrCode = true }, shape = actionShape, colors = iconColors) {
                Icon(
                    painter = painterResource(R.drawable.vnc_icon_qr),
                    contentDescription = stringResource(R.string.vnc_address_qr_code_description, url),
                )
            }
        }
    }
    if (showQrCode) {
        QrCodeDialog(url = url, onDismiss = { showQrCode = false })
    }
}

@Composable
private fun AddressCopyMenuItems(
    address: Address,
    onCopy: (value: String, label: String) -> Unit,
) {
    val host = if (address.family == AddressFamily.Ipv6) "[${address.host}]" else address.host
    // A double colon identifies the TCP port explicitly in viewers that accept display numbers.
    listOf(
        R.string.vnc_address_copy_host_port to "$host:${address.port}",
        R.string.vnc_address_copy_host_double_colon_port to "$host::${address.port}",
    ).forEach { (labelRes, value) ->
        val label = stringResource(labelRes)
        DropdownMenuItem(
            text = { Text(label) },
            onClick = { onCopy(value, label) },
        )
    }
}

@Composable
private fun LocalNetworkPermissionButton(
    permissionState: PermissionState,
    onClick: () -> Unit,
) {
    val opensSettings = permissionState == PermissionState.SettingsSuggested

    AddressWarningButton(
        onClick = onClick,
        enabled = permissionState != PermissionState.Requesting,
        title = stringResource(
            if (opensSettings) R.string.vnc_local_network_permission_open_settings else R.string.vnc_local_network_permission_request,
        ),
        supportingText = stringResource(R.string.vnc_local_network_permission_required),
        warningIcon = R.drawable.vnc_icon_permission_warning,
        actionIcon = if (opensSettings) R.drawable.vnc_icon_open else R.drawable.vnc_icon_arrow_forward,
    )
}

@Composable
private fun AddressWarningButton(
    onClick: () -> Unit,
    title: String,
    @DrawableRes warningIcon: Int,
    @DrawableRes actionIcon: Int,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    supportingText: String? = null,
    titleColor: Color = Color.Unspecified,
) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .padding(end = 8.dp)
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Icon(
            painter = painterResource(warningIcon),
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = MaterialTheme.colorScheme.error,
        )
        Spacer(Modifier.width(8.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            horizontalAlignment = Alignment.Start,
        ) {
            Text(text = title, style = MaterialTheme.typography.titleMedium, color = titleColor)
            if (supportingText != null) {
                Text(text = supportingText, style = MaterialTheme.typography.bodySmall)
            }
        }
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Icon(
            painter = painterResource(actionIcon),
            contentDescription = null,
            modifier = Modifier.size(24.dp),
        )
    }
}

/** The producer is composition-owned; cancellation discards any late encoding result. */
@Composable
private fun QrCodeDialog(
    url: String,
    onDismiss: () -> Unit,
) {
    var qrCodeSizePx by remember { mutableIntStateOf(0) }
    ModalHost.current.ContentDialog(onDismissRequest = onDismiss) {
        val imageSizePx = qrCodeSizePx
        key(url, imageSizePx) {
            val qrResult = produceState<Result<ImageBitmap>?>(initialValue = null) {
                if (imageSizePx <= 0) return@produceState
                value = try {
                    val bitmap = withContext(Dispatchers.Default) {
                        url.generateQRBitmap(imageSizePx).asImageBitmap()
                    }
                    Result.success(bitmap)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
            }.value
            AddressQrContent(
                qrResult = qrResult,
                onDismiss = onDismiss,
                modifier = Modifier.onSizeChanged { qrCodeSizePx = it.width },
            )
        }
    }
}

@Composable
internal fun AddressQrContent(
    qrResult: Result<ImageBitmap>?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = Modifier.semantics(mergeDescendants = true) {
            dismiss {
                onDismiss()
                true
            }
        },
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Box(
            modifier = modifier
                .sizeIn(maxWidth = 208.dp, maxHeight = 208.dp)
                .aspectRatio(1f),
            contentAlignment = Alignment.Center,
        ) {
            val bitmap = qrResult?.getOrNull()
            when {
                qrResult == null -> CircularProgressIndicator(modifier = Modifier.size(32.dp))

                bitmap == null -> Text(
                    text = stringResource(R.string.vnc_address_error_qr_generation),
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )

                else -> Image(
                    bitmap = bitmap,
                    contentDescription = stringResource(R.string.vnc_address_qr_image_description),
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.None,
                    filterQuality = FilterQuality.None,
                )
            }
        }
    }
}
