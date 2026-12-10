package io.screenstream.vnc.ui.main

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.screenstream.core.compose.LocalRuntimePermissions
import io.screenstream.core.module.StreamingModule.Ui.ModalHost
import io.screenstream.core.permission.PermissionState
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.shared.qr.generateQRBitmap
import io.screenstream.vnc.R
import io.screenstream.vnc.VncState
import io.screenstream.vnc.networkaddress.AddressCategory
import io.screenstream.vnc.networkaddress.AddressFamily
import io.screenstream.vnc.networkaddress.InterfaceType
import io.screenstream.vnc.networkaddress.IpAddressKey
import io.screenstream.vnc.networkaddress.NetworkAddress
import io.screenstream.vnc.rfb.security.RfbTlsIdentity
import io.screenstream.vnc.ui.ExpandableCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun StreamAddressesContent(
    state: VncState,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onRetry: (NetworkAddress) -> Unit,
) {
    val eligibleAddresses = state.eligibleAddresses.associateBy { it.ipKey }
    val endpoints = state.bindings.endpoints.associateBy { IpAddressKey(it.address) }
    val pendingEndpoints = state.bindings.pendingEndpoints.associateBy { IpAddressKey(it.address) }
    val failedEndpoints = state.bindings.failedEndpoints.associateBy { IpAddressKey(it.address) }

    fun isBlockedByLocalNetworkPermission(address: NetworkAddress): Boolean =
        address.requiresLocalNetworkPermission && !state.localNetworkPermissionGranted && address.ipKey !in eligibleAddresses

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
                    modifier = Modifier.padding(start = 8.dp),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        },
    ) {
        val runtimePermissions = if (state.addresses.any(::isBlockedByLocalNetworkPermission)) LocalRuntimePermissions.current else null
        val localNetworkPermissionState = runtimePermissions?.let { permissions ->
            val permissionState = permissions.state(RuntimePermission.LocalNetwork).collectAsStateWithLifecycle().value
            if (permissions.isGranted(RuntimePermission.LocalNetwork)) null else permissionState
        }
        val onRequestLocalNetworkPermission: () -> Unit = { runtimePermissions?.tryRequest(RuntimePermission.LocalNetwork) }

        if (state.addresses.isEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(R.drawable.vnc_icon_warning),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(R.string.vnc_address_list_empty),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        }
        state.addresses.forEachIndexed { index, address ->
            key(address.ipKey) {
                val eligibleAddress = eligibleAddresses[address.ipKey]
                val endpoint = endpoints[address.ipKey]
                val pendingEndpoint = pendingEndpoints[address.ipKey]
                val failedEndpoint = failedEndpoints[address.ipKey]
                val status = when {
                    endpoint != null -> AddressStatus.Listening
                    isBlockedByLocalNetworkPermission(address) -> AddressStatus.PermissionDenied
                    failedEndpoint != null || (state.listenerFailed && eligibleAddress != null) -> AddressStatus.Failed
                    pendingEndpoint != null -> AddressStatus.Pending
                    else -> null
                }
                StreamAddressRow(
                    address = eligibleAddress ?: address,
                    port = (endpoint ?: pendingEndpoint ?: failedEndpoint)?.port ?: state.profile.port,
                    status = status,
                    localNetworkPermissionState = localNetworkPermissionState,
                    onRequestLocalNetworkPermission = onRequestLocalNetworkPermission,
                    onRetry = onRetry,
                )
            }
            if (index != state.addresses.lastIndex) {
                HorizontalDivider()
            }
        }
        state.appliedPassword?.let { password ->
            HorizontalDivider()
            StreamPasswordContent(password = password, maskRevision = state.passwordMaskRevision)
        }
        state.tlsIdentity?.let { identity ->
            HorizontalDivider()
            Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                CertificateDetails(identity)
            }
        }
    }
}

private enum class AddressStatus { Listening, Pending, PermissionDenied, Failed }

@Composable
private fun StreamAddressRow(
    address: NetworkAddress,
    port: Int,
    status: AddressStatus?,
    localNetworkPermissionState: PermissionState?,
    onRequestLocalNetworkPermission: () -> Unit,
    onRetry: (NetworkAddress) -> Unit,
) {
    val hostAddress = address.ip.hostAddress.orEmpty()
    val displayAddress = stringResource(R.string.vnc_endpoint, bracketIpv6(hostAddress), port)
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
            AddressCategory.Loopback, AddressCategory.LinkLocal -> R.string.vnc_network_ipv6
            AddressCategory.Private -> R.string.vnc_address_ipv6_ula
            AddressCategory.NonPrivate -> R.string.vnc_address_non_private_ipv6
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
    ) {
        SelectionContainer {
            Box(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    displayAddress,
                    style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Ltr),
                    color = MaterialTheme.colorScheme.primary,
                )
            }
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
            StreamAddressActions(displayAddress = displayAddress, uri = vncUri(hostAddress, port))
        }
        if (address.category == AddressCategory.Loopback) {
            Text(text = stringResource(R.string.vnc_address_same_device), style = MaterialTheme.typography.bodySmall)
        }
        when (status) {
            AddressStatus.Listening, null -> Unit
            AddressStatus.Pending -> Text(
                text = stringResource(R.string.vnc_server_pending),
                style = MaterialTheme.typography.bodySmall,
            )

            AddressStatus.PermissionDenied -> if (localNetworkPermissionState != null) {
                LocalNetworkPermissionButton(localNetworkPermissionState, onRequestLocalNetworkPermission)
            }

            AddressStatus.Failed -> StreamAddressFailure(displayAddress) { onRetry(address) }
        }
    }
}

private fun bracketIpv6(address: String): String = if (':' in address) "[$address]" else address

private fun vncUri(hostAddress: String, port: Int): String {
    val zoneStart = hostAddress.indexOf('%')
    val uriHost = if (zoneStart >= 0) {
        "${hostAddress.substring(0, zoneStart)}%25${Uri.encode(hostAddress.substring(zoneStart + 1))}"
    } else {
        hostAddress
    }
    return "vnc://${bracketIpv6(uriHost)}:$port"
}

@Composable
private fun StreamAddressActions(displayAddress: String, uri: String) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val copyLabel = stringResource(R.string.vnc_address_copy_url)
    val shareTitle = stringResource(R.string.vnc_address_share)
    var showQrCode by remember(uri) { mutableStateOf(false) }
    val copyAddress: () -> Unit = {
        scope.launch {
            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(copyLabel, uri)))
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                Toast.makeText(context, R.string.vnc_address_copied, Toast.LENGTH_SHORT).show()
            }
        }
    }

    val actionShape = MaterialTheme.shapes.medium
    val iconColors = IconButtonDefaults.filledTonalIconButtonColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val shareAddress: () -> Unit = {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, uri)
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
        FilledTonalIconButton(onClick = copyAddress, shape = actionShape, colors = iconColors) {
            Icon(
                painter = painterResource(R.drawable.vnc_icon_copy),
                contentDescription = stringResource(R.string.vnc_address_copy_description, displayAddress),
            )
        }
        Row {
            FilledTonalIconButton(onClick = shareAddress, shape = actionShape, colors = iconColors) {
                Icon(
                    painter = painterResource(R.drawable.vnc_icon_share),
                    contentDescription = stringResource(R.string.vnc_address_share_description, displayAddress),
                )
            }
            FilledTonalIconButton(onClick = { showQrCode = true }, shape = actionShape, colors = iconColors) {
                Icon(
                    painter = painterResource(R.drawable.vnc_icon_qr),
                    contentDescription = stringResource(R.string.vnc_address_qr_code_description, displayAddress),
                )
            }
        }
    }
    if (showQrCode) {
        QrCodeDialog(url = uri, onDismiss = { showQrCode = false })
    }
}

@Composable
private fun StreamAddressFailure(displayAddress: String, onRetry: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.vnc_icon_warning),
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = MaterialTheme.colorScheme.error,
        )
        Text(
            text = stringResource(R.string.vnc_server_io_failure),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
        IconButton(onClick = onRetry, modifier = Modifier.size(48.dp)) {
            Icon(
                painter = painterResource(R.drawable.vnc_icon_retry),
                contentDescription = stringResource(R.string.vnc_server_retry_description, displayAddress),
            )
        }
    }
}

@Composable
private fun LocalNetworkPermissionButton(
    permissionState: PermissionState,
    onClick: () -> Unit,
) {
    val opensSettings = permissionState == PermissionState.SettingsSuggested

    FilledTonalButton(
        onClick = onClick,
        enabled = permissionState != PermissionState.Requesting,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Icon(
            painter = painterResource(R.drawable.vnc_icon_permission_warning),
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
            Text(
                text = stringResource(if (opensSettings) R.string.vnc_local_network_permission_open_settings else R.string.vnc_local_network_permission_request),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.vnc_local_network_permission_required),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Icon(
            painter = painterResource(if (opensSettings) R.drawable.vnc_icon_open else R.drawable.vnc_icon_arrow_forward),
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
            color = Color.White,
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
                    val qrCode = produceState<Result<ImageBitmap>?>(initialValue = null) {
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
                    val bitmap = qrCode?.getOrNull()
                    when {
                        qrCode == null -> CircularProgressIndicator(modifier = Modifier.size(32.dp))

                        bitmap == null -> Text(
                            text = stringResource(R.string.vnc_address_error_qr_generation),
                            color = MaterialTheme.colorScheme.error,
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
    }
}

@Composable
private fun CertificateDetails(identity: RfbTlsIdentity) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val certificateName = stringResource(R.string.vnc_certificate)
    var showingVerification by rememberSaveable { mutableStateOf(false) }

    TextButton(onClick = { showingVerification = true }) {
        Text(stringResource(R.string.vnc_verify_certificate))
    }
    TextButton(onClick = {
        scope.launch {
            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(certificateName, identity.certificatePem)))
        }
    }) {
        Text(stringResource(R.string.vnc_copy_certificate))
    }
    if (showingVerification) {
        val scrollState = rememberScrollState()
        ModalHost.current.Modal(certificateName, onDismissRequest = { showingVerification = false }) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.vnc_certificate_instruction))
                SelectionContainer {
                    Text(stringResource(R.string.vnc_certificate_fingerprint, identity.certificateFingerprintSha256))
                }
                val copyFingerprint = stringResource(R.string.vnc_copy_fingerprint)
                TextButton(onClick = {
                    scope.launch {
                        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(copyFingerprint, identity.certificateFingerprintSha256)))
                    }
                }) {
                    Text(copyFingerprint)
                }
                SelectionContainer {
                    Text(stringResource(R.string.vnc_public_key_pin, identity.publicKeyPinSha256))
                }
                val copyPin = stringResource(R.string.vnc_copy_pin)
                TextButton(onClick = {
                    scope.launch {
                        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(copyPin, identity.publicKeyPinSha256)))
                    }
                }) {
                    Text(copyPin)
                }
            }
        }
    }
}
