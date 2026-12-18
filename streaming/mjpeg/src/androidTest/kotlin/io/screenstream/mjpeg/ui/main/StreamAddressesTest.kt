package io.screenstream.mjpeg.ui.main

import android.view.KeyEvent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.mjpeg.DeviceCaptureDriver
import io.screenstream.mjpeg.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
internal class StreamAddressesDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun readyLoopbackAddressRendersQrInANativeDialogAndBackDismissesIt(): Unit = with(DeviceCaptureDriver(compose)) {
        openHost().use { fixture ->
            val address = "http://127.0.0.1:${fixture.host.port}/"
            val addressesTitle = context.getString(R.string.mjpeg_address_list_title)
            val qrButton = context.getString(R.string.mjpeg_address_qr_code_description, address)
            val qrImage = hasContentDescription(context.getString(R.string.mjpeg_address_qr_image_description)) and
                    hasAnyAncestor(isDialog())
            val dialog = compose.onNode(isDialog())
            val sections = compose.onNode(hasScrollToIndexAction())
            sections.performScrollToNode(hasText(addressesTitle))
            compose.waitUntilExactlyOneExists(hasText(address), timeoutMillis = 5_000)
            sections.performScrollToNode(hasContentDescription(qrButton))
            compose.onNodeWithContentDescription(qrButton).assertIsDisplayed().performClick()
            compose.waitUntilExactlyOneExists(qrImage, timeoutMillis = 5_000, useUnmergedTree = true)
            dialog.assertIsDisplayed()
            compose.onNode(qrImage, useUnmergedTree = true).assertIsDisplayed()

            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            compose.waitUntilDoesNotExist(isDialog(), timeoutMillis = 5_000)
            compose.onNodeWithContentDescription(qrButton).assertIsDisplayed()
        }
    }
}
