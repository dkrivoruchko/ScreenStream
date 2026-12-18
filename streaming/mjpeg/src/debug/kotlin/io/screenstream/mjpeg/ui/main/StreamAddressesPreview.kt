package io.screenstream.mjpeg.ui.main

import android.content.res.Configuration
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.screenstream.mjpeg.networkaddress.AddressFamily
import io.screenstream.mjpeg.networkaddress.InterfaceType
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.ui.UiController
import kotlin.uuid.Uuid

@Preview(name = "RU 360", widthDp = 360, locale = "ru")
@Preview(name = "AR 280", widthDp = 280, locale = "ar", fontScale = 1.3f, uiMode = Configuration.UI_MODE_NIGHT_YES or Configuration.UI_MODE_TYPE_NORMAL)
@Preview(name = "RU 280 200%", widthDp = 280, heightDp = 1100, locale = "ru", fontScale = 2f)
@Composable
private fun AddressesPreview() {
    val expanded = remember { mutableStateOf(true) }
    val host = "2001:db8:abcd:1234:5678:9abc:def0:1234"
    val server = UiController.AddressServer(
        addressId = 1L,
        serverId = Uuid.parse("00000000-0000-4000-8000-000000000001"),
        interfaceName = "wlan0",
        interfaceType = InterfaceType.Wifi,
        family = AddressFamily.Ipv6,
        isPrivate = false,
        address = host,
        port = 8080,
        status = UiController.ServerStatus.Listening,
        accessUrl = SecretValue("http://[$host]:8080/?token=preview-only"),
        isLoopback = false,
        isLinkLocal = false,
    )
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        Surface(color = MaterialTheme.colorScheme.background) {
            Box(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                StreamAddressesContent(
                    addressServers = listOf(server),
                    appliedPin = SecretValue("012345"),
                    hidePinOnCapture = false,
                    expanded = expanded.value,
                    onExpandedChange = { expanded.value = it },
                    onRetry = {},
                )
            }
        }
    }
}
