package io.screenstream.mjpeg.ui.main

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.annotation.DrawableRes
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
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.platform.LocalClipboard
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
import io.screenstream.core.module.StreamingModule.Ui.ModalHost
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.permission.PermissionState
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.ui.ExpandableCard
import io.screenstream.mjpeg.ui.UiController
import io.screenstream.shared.qr.generateQRBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid

@Composable
internal fun StreamAddressesContent(
    addressServers: List<UiController.AddressServer>,
    appliedPin: SecretValue?,
    hidePinOnCapture: Boolean,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onRetry: (Uuid) -> Unit,
    isDiscovering: Boolean = false,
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
                    painter = painterResource(R.drawable.mjpeg_icon_interfaces),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                )
                Text(
                    text = stringResource(R.string.mjpeg_address_list_title),
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        },
    ) {
        val needsPermission = addressServers.any { it.status == UiController.ServerStatus.PermissionRequired }
        val runtimePermissions = if (needsPermission) LocalRuntimePermissions.current else null
        val localNetworkPermissionState = runtimePermissions?.let { permissions ->
            val state = permissions.state(RuntimePermission.LocalNetwork).collectAsStateWithLifecycle().value
            if (permissions.isGranted(RuntimePermission.LocalNetwork)) null else state
        }
        val onRequestLocalNetworkPermission: () -> Unit = { runtimePermissions?.tryRequest(RuntimePermission.LocalNetwork) }

        if (addressServers.isEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isDiscovering) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                } else {
                    Icon(
                        painter = painterResource(R.drawable.mjpeg_icon_warning),
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = stringResource(if (isDiscovering) R.string.mjpeg_server_pending else R.string.mjpeg_address_list_empty),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        }
        addressServers.forEachIndexed { index, server ->
            key(server.ip, server.port) {
                StreamAddressRow(
                    server = server,
                    localNetworkPermissionState = localNetworkPermissionState,
                    onRequestLocalNetworkPermission = onRequestLocalNetworkPermission,
                    onRetry = onRetry,
                )
            }
            if (index != addressServers.lastIndex) {
                HorizontalDivider()
            }
        }
        appliedPin?.let { pin ->
            HorizontalDivider()
            StreamPinContent(
                pin = pin,
                hidePinOnCapture = hidePinOnCapture,
                showAccessHint = addressServers.any {
                    it.category != AddressCategory.Loopback && it.status == UiController.ServerStatus.Listening
                },
            )
        }
    }
}

@Composable
private fun StreamAddressRow(
    server: UiController.AddressServer,
    localNetworkPermissionState: PermissionState?,
    onRequestLocalNetworkPermission: () -> Unit,
    onRetry: (Uuid) -> Unit,
) {
    val displayUrl = server.publicUrl
    val actionUrl = server.accessUrl?.value ?: displayUrl
    val context = LocalContext.current
    val onOpen: () -> Unit = {
        try {
            val intent = Intent(Intent.ACTION_VIEW, displayUrl.toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, R.string.mjpeg_address_error_browser_not_found, Toast.LENGTH_SHORT).show()
        } catch (_: SecurityException) {
            Toast.makeText(context, R.string.mjpeg_address_error_open, Toast.LENGTH_SHORT).show()
        }
    }

    val interfaceLabelRes = if (server.category == AddressCategory.Loopback) {
        R.string.mjpeg_network_loopback
    } else {
        when (server.interfaceType) {
            InterfaceType.Wifi -> R.string.mjpeg_network_wifi
            InterfaceType.Ethernet -> R.string.mjpeg_network_ethernet
            InterfaceType.Mobile -> R.string.mjpeg_network_mobile
            InterfaceType.Vpn -> R.string.mjpeg_network_vpn
            InterfaceType.Other -> R.string.mjpeg_network_other
        }
    }
    val addressScopeLabelRes = when (server.family) {
        AddressFamily.Ipv4 -> when (server.category) {
            AddressCategory.Loopback -> R.string.mjpeg_network_ipv4
            AddressCategory.LinkLocal -> R.string.mjpeg_network_ipv4_link_local
            AddressCategory.Private -> R.string.mjpeg_address_private_ipv4
            AddressCategory.NonPrivate -> R.string.mjpeg_address_non_private_ipv4
        }

        AddressFamily.Ipv6 -> when (server.category) {
            AddressCategory.Loopback -> R.string.mjpeg_network_ipv6
            AddressCategory.Private -> R.string.mjpeg_address_ipv6_ula
            AddressCategory.NonPrivate, AddressCategory.LinkLocal -> R.string.mjpeg_address_non_private_ipv6
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
    ) {
        TextButton(
            onClick = onOpen,
            enabled = server.status == UiController.ServerStatus.Listening,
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
                    R.string.mjpeg_address_network_details,
                    stringResource(interfaceLabelRes),
                    stringResource(addressScopeLabelRes),
                ),
                modifier = Modifier.padding(end = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            StreamAddressActions(
                displayUrl = displayUrl,
                actionUrl = actionUrl,
            )
        }
        if (server.category == AddressCategory.Loopback) {
            Text(text = stringResource(R.string.mjpeg_address_same_device), style = MaterialTheme.typography.bodySmall)
        }

        when (val status = server.status) {
            UiController.ServerStatus.Listening -> Unit
            UiController.ServerStatus.Pending -> PendingAddressMessage()
            UiController.ServerStatus.PermissionRequired -> {
                if (localNetworkPermissionState != null) {
                    LocalNetworkPermissionButton(localNetworkPermissionState, onRequestLocalNetworkPermission)
                } else {
                    // The permission grant can reach the UI before the controller updates the server plan.
                    PendingAddressMessage()
                }
            }

            is UiController.ServerStatus.Failed -> key(server.serverId) {
                StreamAddressFailure(status.reason, displayUrl) { server.serverId?.let(onRetry) }
            }
        }
    }
}

@Composable
private fun PendingAddressMessage() {
    Text(
        text = stringResource(R.string.mjpeg_server_pending),
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun StreamAddressActions(
    displayUrl: String,
    actionUrl: String,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val copyLabel = stringResource(R.string.mjpeg_address_link)
    val shareTitle = stringResource(R.string.mjpeg_address_share)
    var showCopyMenu by remember(actionUrl) { mutableStateOf(false) }
    var showQrCode by retain(actionUrl) { mutableStateOf(false) }
    val copyLink: (String) -> Unit = { url ->
        scope.launch {
            clipboard.setClipEntry(sensitiveClipEntry(copyLabel, url))
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                Toast.makeText(context, R.string.mjpeg_address_copied, Toast.LENGTH_SHORT).show()
            }
        }
    }

    val actionShape = MaterialTheme.shapes.medium
    val iconColors = IconButtonDefaults.filledTonalIconButtonColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val shareLink: () -> Unit = {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, actionUrl)
            }
            val chooser = Intent.createChooser(intent, shareTitle)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, R.string.mjpeg_address_error_share, Toast.LENGTH_SHORT).show()
        } catch (_: SecurityException) {
            Toast.makeText(context, R.string.mjpeg_address_error_share, Toast.LENGTH_SHORT).show()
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
                    onClick = { copyLink(actionUrl) },
                    shape = actionShape,
                    colors = iconColors,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.mjpeg_icon_copy),
                        contentDescription = stringResource(R.string.mjpeg_address_copy_description, displayUrl),
                    )
                }
            },
            trailingButton = {
                Box {
                    val menuStateDescription = stringResource(if (showCopyMenu) R.string.mjpeg_expanded else R.string.mjpeg_collapsed)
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
                            painter = painterResource(R.drawable.mjpeg_icon_arrow_drop_down),
                            contentDescription = stringResource(R.string.mjpeg_address_copy_options_description, displayUrl),
                            modifier = Modifier.graphicsLayer { rotationZ = arrowRotation.value },
                        )
                    }
                    DropdownMenu(expanded = showCopyMenu, onDismissRequest = { showCopyMenu = false }) {
                        listOf(
                            R.string.mjpeg_address_copy_page to "/",
                            R.string.mjpeg_address_copy_mjpeg to "/mjpeg",
                            R.string.mjpeg_address_copy_jpeg to "/jpeg",
                        ).forEach { (labelRes, path) ->
                            DropdownMenuItem(
                                text = { Text(stringResource(labelRes)) },
                                onClick = {
                                    showCopyMenu = false
                                    copyLink(actionUrl.toUri().buildUpon().path(path).build().toString())
                                },
                            )
                        }
                    }
                }
            },
        )
        Row {
            FilledTonalIconButton(onClick = shareLink, shape = actionShape, colors = iconColors) {
                Icon(
                    painter = painterResource(R.drawable.mjpeg_icon_share),
                    contentDescription = stringResource(R.string.mjpeg_address_share_description, displayUrl),
                )
            }
            FilledTonalIconButton(onClick = { showQrCode = true }, shape = actionShape, colors = iconColors) {
                Icon(
                    painter = painterResource(R.drawable.mjpeg_icon_qr),
                    contentDescription = stringResource(R.string.mjpeg_address_qr_code_description, displayUrl),
                )
            }
        }
    }
    if (showQrCode) {
        QrCodeDialog(url = actionUrl) { showQrCode = false }
    }
}

@Composable
private fun StreamAddressFailure(
    reason: HttpDelivery.ServerFailure,
    displayUrl: String,
    onRetry: () -> Unit,
) {
    val retryLabel = stringResource(R.string.mjpeg_server_retry_description, displayUrl)
    AddressWarningButton(
        onClick = onRetry,
        modifier = Modifier.semantics { onClick(label = retryLabel, action = null) },
        title = stringResource(
            when (reason) {
                HttpDelivery.ServerFailure.AddressUnavailable -> R.string.mjpeg_server_address_unavailable
                HttpDelivery.ServerFailure.PermissionDenied -> R.string.mjpeg_server_permission_denied
                HttpDelivery.ServerFailure.IoFailure -> R.string.mjpeg_server_io_failure
                HttpDelivery.ServerFailure.Unknown -> R.string.mjpeg_server_unknown_failure
            },
        ),
        titleColor = MaterialTheme.colorScheme.error,
        warningIcon = R.drawable.mjpeg_icon_warning,
        actionIcon = R.drawable.mjpeg_icon_retry,
    )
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
            if (opensSettings) R.string.mjpeg_local_network_permission_open_settings else R.string.mjpeg_local_network_permission_request,
        ),
        supportingText = stringResource(R.string.mjpeg_local_network_permission_required),
        warningIcon = R.drawable.mjpeg_icon_permission_warning,
        actionIcon = if (opensSettings) R.drawable.mjpeg_icon_open else R.drawable.mjpeg_icon_arrow_forward,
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
                modifier = Modifier
                    .sizeIn(maxWidth = 208.dp, maxHeight = 208.dp)
                    .aspectRatio(1f)
                    .onSizeChanged { qrCodeSizePx = it.width },
                contentAlignment = Alignment.Center,
            ) {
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
                    val bitmap = qrResult?.getOrNull()
                    when {
                        qrResult == null -> CircularProgressIndicator(modifier = Modifier.size(32.dp))

                        bitmap == null -> Text(
                            text = stringResource(R.string.mjpeg_address_error_qr_generation),
                            modifier = Modifier.padding(horizontal = 16.dp),
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.error,
                        )

                        else -> Image(
                            bitmap = bitmap,
                            contentDescription = stringResource(R.string.mjpeg_address_qr_image_description),
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.None,
                            filterQuality = FilterQuality.None,
                        )
                    }
                }
            }
        }
    }
}
