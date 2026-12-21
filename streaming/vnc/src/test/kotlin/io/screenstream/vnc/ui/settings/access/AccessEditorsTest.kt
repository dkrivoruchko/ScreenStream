package io.screenstream.vnc.ui.settings.access

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.vnc.R
import io.screenstream.vnc.access.CertificateDetails
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.settings.PasswordSettings
import io.screenstream.vnc.settings.SecretValue
import io.screenstream.vnc.ui.VncTestTheme
import io.screenstream.vnc.ui.dismissEditor
import io.screenstream.vnc.ui.newAttempt
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AccessEditorsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val original = PasswordSettings(permanent = true, password = SecretValue("Saved123"))
    private val access = AccessSettings(vncAuth = original)
    private val changes = mutableListOf<AccessSettings>()
    private val attempt = mutableStateOf<CaptureAttemptId?>(null)

    @Test
    fun manualPasswordIsSavedOnceOnDismissalWithPermanentPolicy() {
        openPassword()
        compose.onNode(hasSetTextAction()).performTextReplacement("Manual99")
        compose.runOnIdle { assertTrue(changes.isEmpty()) }
        compose.dismissEditor()
        compose.runOnIdle {
            val expected = PasswordSettings(permanent = true, password = SecretValue("Manual99"))
            assertEquals(access.copy(vncAuth = expected), changes.single())
        }
    }

    @Test
    fun automaticPolicyIgnoresTheManualDraftAndCommitsOnceOnDismiss() {
        openPassword()
        compose.onNode(hasSetTextAction()).performTextReplacement("Manual99")
        text(R.string.vnc_pref_access_policy_new_on_module_start_short).performScrollTo().performClick()
        compose.runOnIdle { assertTrue(changes.isEmpty()) }
        compose.dismissEditor()
        compose.runOnIdle { assertEquals(access.copy(vncAuth = original.copy(permanent = false)), changes.single()) }
    }

    @Test
    fun invalidPasswordIsDiscardedWhileClearingItRequestsAFreshCredential() {
        openPassword()
        compose.onNode(hasSetTextAction()).performTextReplacement("bad!")
        val error = compose.activity.getString(R.string.vnc_pref_access_password_vnc_auth_rule)
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Error, error)).assertExists()
        compose.dismissEditor()
        compose.runOnIdle { assertTrue(changes.isEmpty()) }
        text(R.string.vnc_pref_access_password).performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("")
        compose.dismissEditor()
        compose.runOnIdle {
            val changed = changes.single()
            val generated = assertNotNull(changed.active.password)
            assertNotEquals(original.password, generated)
            assertTrue(AccessProfile.VncAuth.isValidPassword(generated.value))
            assertEquals(access.copy(vncAuth = original.copy(password = generated)), changed)
        }
    }

    @Test
    fun maskedSelectionUsesCodePointsAndRejectsOffsetsPastTheLastBullet() {
        openPassword()
        val field = compose.onNode(hasSetTextAction())
        field.performTextReplacement("a\uD83D\uDCF1b")
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("•••")))
        field.performSemanticsAction(SemanticsActions.SetSelection) { select ->
            assertTrue(select(1, 2, false))
            assertFalse(select(1, 4, false))
        }
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(1, 2)))
        compose.dismissEditor()
        compose.runOnIdle { assertTrue(changes.isEmpty()) }
    }

    @Test
    fun captureDiscardsTheOpenDraftAndClearsVisibilityBeforeShowingReadOnlyCredentials() {
        openPassword()
        compose.onNode(hasSetTextAction()).performTextReplacement("Manual99")
        val show = compose.onNodeWithContentDescription(compose.activity.getString(R.string.vnc_password_show_description))
        show.performScrollTo().performClick()
        val field = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText))
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("Manual99")))
        compose.runOnIdle { attempt.value = newAttempt() }
        field.assert(!hasSetTextAction())
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("••••••••")))
        show.performScrollTo().performClick()
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("Saved123")))
        compose.dismissEditor()
        compose.runOnIdle { assertTrue(changes.isEmpty()) }
    }

    @Test
    fun lockingSetupDiscardsBlockDurationUntilAValidEditIsSubmittedAfterUnlock() {
        val editable = mutableStateOf(true)
        compose.setContent {
            VncTestTheme {
                LoginLimitSettingItem(access.limitFailedLogins, access.blockMinutes, editable.value, !editable.value) { change ->
                    changes += access.change()
                }
            }
        }
        text(R.string.vnc_pref_access_login_limit).performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("5")
        compose.runOnIdle { editable.value = false }
        compose.dismissEditor()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.vnc_pref_access_login_limit)).assertIsNotEnabled()
        compose.runOnIdle { assertTrue(changes.isEmpty()) }
        compose.runOnIdle { editable.value = true }
        text(R.string.vnc_pref_access_login_limit).performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("5")
        compose.runOnIdle { assertTrue(changes.isEmpty()) }
        compose.dismissEditor()
        compose.runOnIdle { assertEquals(access.copy(blockMinutes = 5), changes.single()) }
    }

    @Test
    fun replacingTheCertificateOrLosingSetupAccessInvalidatesConfirmation() {
        val current = mutableStateOf(CertificateDetails(0L, 86400000L, "01:AB", "sha256/abc", "pem"))
        val editable = mutableStateOf(true)
        var requests = 0
        compose.setContent {
            VncTestTheme {
                CertificateSettingItem(current.value, certificateWarning = null, setupEditable = editable.value) { requests++ }
            }
        }
        text(R.string.vnc_pref_access_certificate).performClick()
        val renew = text(R.string.vnc_pref_access_certificate_regenerate)
        val confirm = text(R.string.vnc_pref_access_certificate_replace)
        renew.performScrollTo().performClick()
        confirm.assertExists()
        compose.runOnIdle { current.value = current.value.copy(fingerprint = "02:CD") }
        confirm.assertDoesNotExist()
        renew.performScrollTo().performClick()
        compose.runOnIdle { editable.value = false }
        confirm.assertDoesNotExist()
        renew.assertIsNotEnabled()
        compose.runOnIdle { editable.value = true }
        renew.performScrollTo().performClick()
        confirm.performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    private fun openPassword() {
        compose.setContent {
            VncTestTheme {
                PasswordSettingItem(access, attempt.value == null, attempt.value) { change -> changes += access.change() }
            }
        }
        text(R.string.vnc_pref_access_password).performClick()
    }

    private fun text(id: Int) = compose.onNodeWithText(compose.activity.getString(id))
}
