package io.screenstream.vnc.settings

import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.vnc.settings.VncSettings.EditPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal class VncSettingsPolicyTest {
    private val initial = AccessSettings(
        vncAuth = PasswordSettings(permanent = true, password = SecretValue("Alpha123")),
        x509Plain = PasswordSettings(password = SecretValue("Beta4567Beta4567")),
    )

    @Test
    fun streamingAcceptsLiveChangesButKeepsSetup() {
        val current = VncSettings.Data(name = "Before", access = initial)
        val filter = NetworkAddressFilter(setOf(AddressFamily.Ipv6), setOf(InterfaceType.Vpn), setOf(AddressCategory.NonPrivate))
        val proposed = VncSettings.Data(
            name = "After",
            image = ImageSettings(scalePercent = 125.0),
            network = NetworkSettings(filter = filter, port = 6000),
            access = AccessSettings(
                profile = AccessProfile.X509Plain,
                vncAuth = PasswordSettings(password = SecretValue("Changed1")),
                x509Plain = PasswordSettings(permanent = true, password = SecretValue("Changed2")),
                hidePasswordOnCaptureStart = false,
                limitFailedLogins = false,
                blockMinutes = 9,
            ),
            behavior = StreamBehaviorSettings(stopOnScreenOff = true),
        )
        val live = current.copy(
            name = "After",
            image = proposed.image,
            network = current.network.copy(filter = filter),
            access = initial.copy(hidePasswordOnCaptureStart = false),
            behavior = proposed.behavior,
        )
        assertEquals(live, EditPolicy.LiveOnly.resolveForStream(current, proposed))
        assertEquals(proposed, EditPolicy.All.resolveForStream(current, proposed))
    }

    @Test
    fun activationRotatesOnlyAutomaticPasswords() {
        for (profile in AccessProfile.entries) {
            for (vncPermanent in listOf(false, true)) {
                for (x509Permanent in listOf(false, true)) {
                    val before = initial.copy(
                        profile = profile,
                        vncAuth = initial.vncAuth.copy(permanent = vncPermanent),
                        x509Plain = initial.x509Plain.copy(permanent = x509Permanent),
                    )
                    val after = before.withRotatedAutomaticPasswords()
                    assertEquals(profile, after.profile)
                    assertRotation(before.vncAuth, after.vncAuth, 8)
                    assertRotation(before.x509Plain, after.x509Plain, 16)
                }
            }
        }
    }

    @Test
    fun passwordEditRejectsAStaleDraft() {
        val replacement = PasswordSettings(permanent = true, password = SecretValue("NewKey09"))
        for (profile in AccessProfile.entries) {
            // Equal secrets isolate a profile switch from a simultaneous password change.
            val draft = initial.copy(profile = profile, x509Plain = initial.vncAuth)
            val other = AccessProfile.entries.single { it != profile }
            assertFailsWith<IllegalStateException> {
                draft.copy(profile = other).replaceActivePassword(profile, draft.active, replacement)
            }
            assertFailsWith<IllegalStateException> {
                draft.replaceActivePassword(profile, draft.active.copy(permanent = false), replacement)
            }
            assertFailsWith<IllegalStateException> {
                draft.replaceActivePassword(profile, draft.active.copy(password = SecretValue("Other123")), replacement)
            }
        }
    }

    @Test
    fun passwordEditChangesOnlyTheSelectedProfile() {
        val replacement = PasswordSettings(permanent = true, password = SecretValue("NewKey09"))
        for (profile in AccessProfile.entries) {
            val draft = initial.copy(profile = profile, vncAuth = initial.vncAuth.copy(permanent = false))
            val current = draft.copy(hidePasswordOnCaptureStart = false, limitFailedLogins = false, blockMinutes = 9)
            assertFailsWith<IllegalArgumentException> {
                current.replaceActivePassword(profile, draft.active, replacement.copy(password = SecretValue("Invalid!")))
            }
            val manual = current.replaceActivePassword(profile, draft.active, replacement)
            val regenerated = manual.withGeneratedPassword()
            when (profile) {
                AccessProfile.VncAuth -> {
                    assertEquals(current.copy(vncAuth = replacement), manual)
                    assertEquals(manual.copy(vncAuth = regenerated.vncAuth), regenerated)
                    assertRegenerated(replacement, regenerated.vncAuth, 8)
                }

                AccessProfile.X509Plain -> {
                    assertEquals(current.copy(x509Plain = replacement), manual)
                    assertEquals(manual.copy(x509Plain = regenerated.x509Plain), regenerated)
                    assertRegenerated(replacement, regenerated.x509Plain, 16)
                }
            }
        }
    }

    @Test
    fun passwordRulesMatchEachProfile() {
        for (profile in AccessProfile.entries) {
            assertTrue(profile.isValidPassword("Ab09xyZ1"))
            assertFalse(profile.isValidPassword("Ab09xyZ"))
            assertFalse(profile.isValidPassword("Ab09xyZ１"))
            assertFalse(profile.isValidPassword("Ab09xyZ!"))
            assertFalse(profile.isValidPassword("a".repeat(17)))
        }
        assertFalse(AccessProfile.VncAuth.isValidPassword("a".repeat(9)))
        assertTrue(AccessProfile.X509Plain.isValidPassword("a".repeat(16)))
    }

    @Test
    fun settingsTextRedactsBothPasswords() {
        val description = VncSettings.Data(access = initial, name = "Tablet").toString()
        assertFalse("Alpha123" in description)
        assertFalse("Beta4567Beta4567" in description)
        assertTrue("<redacted>" in description)
    }

    private fun assertRotation(before: PasswordSettings, after: PasswordSettings, length: Int) {
        if (before.permanent) assertEquals(before, after)
        else assertRegenerated(before, after, length)
    }

    private fun assertRegenerated(before: PasswordSettings, after: PasswordSettings, length: Int) {
        assertEquals(before.permanent, after.permanent)
        val secret = assertNotNull(after.password)
        assertNotEquals(before.password, secret)
        assertEquals(length, secret.value.length)
        assertTrue(secret.value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' })
    }
}
