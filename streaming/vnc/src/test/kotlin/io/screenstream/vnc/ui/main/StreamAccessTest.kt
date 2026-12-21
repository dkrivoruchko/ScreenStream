package io.screenstream.vnc.ui.main

import android.content.ClipDescription
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.vnc.R
import io.screenstream.vnc.access.CertificateDetails
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.settings.PasswordSettings
import io.screenstream.vnc.settings.SecretValue
import io.screenstream.vnc.ui.RecordingClipboard
import io.screenstream.vnc.ui.VncTestTheme
import io.screenstream.vnc.ui.newAttempt
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class StreamAccessTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val secret = SecretValue("Screen42")
    private val credentials = PasswordSettings(password = secret)
    private val access = mutableStateOf(AccessSettings(vncAuth = credentials, x509Plain = credentials))
    private val attempt = mutableStateOf<CaptureAttemptId?>(null)
    private val warning = mutableStateOf<Int?>(null)
    private val clipboard = RecordingClipboard()
    private val certificate = CertificateDetails(0, 10, "10:AB:29", "sha256/pin", "pem")

    @Test
    fun hiddenPasswordCanBeCopiedSensitivelyAndIsHiddenAgainWhenTheAttemptChanges() {
        show()
        val hidden = description(R.string.vnc_stream_password_hidden)
        val spoken = compose.onNodeWithContentDescription("S c r e e n 4 2")
        hidden.assertExists()
        spoken.assertDoesNotExist()
        compose.onNodeWithText(secret.value, substring = true).assertDoesNotExist()
        description(R.string.vnc_stream_password_copy_description).performClick()
        compose.runOnIdle {
            val clip = checkNotNull(clipboard.writes.single()).clipData
            assertEquals(secret.value, clip.getItemAt(0).text.toString())
            assertTrue(checkNotNull(clip.description.extras).getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        }
        description(R.string.vnc_password_show_description).performClick()
        spoken.assertExists()
        compose.runOnIdle { attempt.value = newAttempt() }
        hidden.assertExists()
        spoken.assertDoesNotExist()
    }

    @Test
    fun optingOutPreservesRevealAcrossStartButNeverAcrossProfileOrCredentialChanges() {
        access.value = access.value.copy(hidePasswordOnCaptureStart = false)
        show()
        val reveal = description(R.string.vnc_password_show_description)
        reveal.performClick()
        compose.runOnIdle { attempt.value = newAttempt() }
        description(R.string.vnc_password_hide_description).assertExists()
        compose.runOnIdle { access.value = access.value.copy(profile = AccessProfile.X509Plain) }
        reveal.performClick()
        compose.runOnIdle { access.value = access.value.copy(x509Plain = PasswordSettings(password = SecretValue("Changed8"))) }
        description(R.string.vnc_stream_password_hidden).assertExists()
        compose.runOnIdle { access.value = access.value.copy(x509Plain = PasswordSettings()) }
        reveal.assertDoesNotExist()
        description(R.string.vnc_stream_password_copy_description).assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.vnc_stream_password_unavailable)).assertExists()
    }

    @Test
    fun tlsWarningSuppressesStaleFingerprintAndConnectionHintUntilRecovery() {
        access.value = access.value.copy(profile = AccessProfile.X509Plain)
        show()
        val fingerprint = compose.onNodeWithContentDescription(certificate.fingerprint)
        val hint = compose.onNodeWithText(compose.activity.getString(R.string.vnc_stream_access_hint_tls))
        fingerprint.assertExists()
        hint.assertExists()
        compose.runOnIdle { warning.value = R.string.vnc_certificate_deferred }
        fingerprint.assertDoesNotExist()
        hint.assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.vnc_certificate_deferred)).assertExists()
        compose.runOnIdle { warning.value = null }
        fingerprint.assertExists()
        hint.assertExists()
    }

    private fun description(id: Int) = compose.onNodeWithContentDescription(compose.activity.getString(id))

    private fun show() {
        compose.setContent {
            VncTestTheme {
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    StreamAccess(access.value, attempt.value, warning.value, certificate, showAccessHint = true)
                }
            }
        }
    }
}
