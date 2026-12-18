package io.screenstream.mjpeg.http

import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.SecretValue
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class HttpAccessTest {
    @Test
    fun openAccessRejectsProtectionWithoutASavedPin() {
        val access = HttpAccess()

        assertFalse(access.updateSettings(httpTestProtectedAccessSettings().copy(pinEnabled = false)))
        assertEquals(0L, access.credentialGeneration)
        assertTrue(access.allowsViewing(null, null))
        assertEquals(HttpAccess.PinResult.Authorized(null), access.verifyPin(null, "peer", 0))
        assertNull(access.exchangeToken("irrelevant"))
        assertFailsWith<IllegalArgumentException> {
            access.updateSettings(AccessSettings(pinEnabled = true))
        }
        assertTrue(access.allowsViewing(null, null))
    }

    @Test
    fun eitherCredentialAllowsViewingAndOnlyTheExactPinAuthorizesLogin() {
        val access = HttpAccess()
        access.updateSettings(httpTestProtectedAccessSettings().copy(limitWrongPins = false))
        val token = checkNotNull(access.token)
        val cookie = login(access, "123456")
        val wrongToken = changeLastCharacter(token.value)
        val wrongCookie = changeLastCharacter(cookie.value)

        assertFalse(access.allowsViewing(null, null))
        assertFalse(access.allowsViewing("wrong", "wrong"))
        assertFalse(access.allowsViewing(wrongToken, null))
        assertFalse(access.allowsViewing(null, wrongCookie))
        assertNull(access.exchangeToken(wrongToken))
        assertTrue(access.allowsViewing(token.value, null))
        assertTrue(access.allowsViewing(null, cookie.value))
        assertTrue(access.allowsViewing(token.value, wrongCookie))
        assertTrue(access.allowsViewing(wrongToken, cookie.value))
        for (pin in listOf(null, "", "12345", "1234567", "12345x", "１２３４５６", "654321")) {
            assertEquals(HttpAccess.PinResult.Wrong, access.verifyPin(pin, "peer", 0), "PIN shape length=${pin?.length}")
        }
        assertEquals(cookie, login(access, "123456"))
    }

    @Test
    fun linkExchangeDoesNotResetWrongPinCountOrRotateTheCookie() {
        val access = HttpAccess()
        access.updateSettings(httpTestProtectedAccessSettings())
        val token = checkNotNull(access.token)
        val cookie = login(access, "123456")
        val generation = access.credentialGeneration

        assertEquals(cookie, login(access, "123456"))
        recordWrongPins(access, count = 4)
        repeat(2) { assertEquals(cookie, access.exchangeToken(token.value)) }
        assertNull(access.exchangeToken(null))
        assertNull(access.exchangeToken("wrong"))
        assertEquals(generation, access.credentialGeneration)
        assertEquals(HttpAccess.PinResult.Blocked(60_000), access.verifyPin("wrong", "peer", 0))
        assertTrue(access.allowsViewing(null, cookie.value))
    }

    @Test
    fun equalPinAndPolicyChangesKeepTheSameGeneration() {
        val access = HttpAccess()
        val settings = httpTestProtectedAccessSettings()
        access.updateSettings(settings)
        val token = checkNotNull(access.token)
        val cookie = login(access, "123456")
        val generation = access.credentialGeneration
        val edited = settings.copy(
            pin = SecretValue(String(charArrayOf('1', '2', '3', '4', '5', '6'))),
            pinPolicy = AccessSettings.PinPolicy.Permanent,
            hidePinOnCaptureStart = false,
            limitWrongPins = false,
            blockMinutes = 3,
        )

        assertFalse(access.updateSettings(edited))
        assertEquals(generation, access.credentialGeneration)
        assertEquals(token, access.token)
        assertEquals(cookie, access.exchangeToken(token.value))
        assertTrue(access.allowsViewing(token.value, cookie.value))
    }

    @Test
    fun changingPinOrReenablingProtectionRevokesBothCredentials() {
        val access = HttpAccess()
        val settings = httpTestProtectedAccessSettings()
        assertTrue(access.updateSettings(settings))
        val oldToken = checkNotNull(access.token)
        val oldCookie = login(access, "123456")
        val generation = access.credentialGeneration
        val changedPin = settings.copy(pin = SecretValue("654321"))

        assertTrue(access.updateSettings(changedPin))
        assertEquals(generation + 1, access.credentialGeneration)
        assertFalse(access.allowsViewing(oldToken.value, null))
        assertFalse(access.allowsViewing(null, oldCookie.value))
        assertNull(access.exchangeToken(oldToken.value))
        val rotatedToken = checkNotNull(access.token)
        val rotatedCookie = login(access, "654321")
        assertTrue(access.allowsViewing(rotatedToken.value, null))
        assertTrue(access.allowsViewing(null, rotatedCookie.value))

        assertTrue(access.updateSettings(changedPin.copy(pinEnabled = false)))
        assertEquals(generation + 2, access.credentialGeneration)
        assertNull(access.token)
        assertNull(access.exchangeToken(rotatedToken.value))
        assertTrue(access.allowsViewing(null, null))
        assertTrue(access.updateSettings(changedPin))
        assertEquals(generation + 3, access.credentialGeneration)
        assertFalse(access.allowsViewing(rotatedToken.value, null))
        assertFalse(access.allowsViewing(null, rotatedCookie.value))
        assertTrue(access.allowsViewing(checkNotNull(access.token).value, null))
    }

    @Test
    fun fifthMistakeBlocksOnlyTheSubmittingPeer() {
        val access = HttpAccess()
        access.updateSettings(httpTestProtectedAccessSettings().copy(blockMinutes = 2))

        recordWrongPins(access, count = 4, nowMillis = 1_000)
        assertEquals(HttpAccess.PinResult.Wrong, access.verifyPin(null, "other-peer", 1_000))
        assertEquals(HttpAccess.PinResult.Blocked(120_000), access.verifyPin(null, "peer", 1_000))
        login(access, "123456", peer = "other-peer", nowMillis = 1_000)
        assertEquals(120_000L, access.pinRetryAfterMillis("peer", 1_000))
    }

    @Test
    fun neitherCorrectNorWrongPinMovesAnActiveDeadlineOrInterruptsViewing() {
        val access = HttpAccess()
        access.updateSettings(httpTestProtectedAccessSettings())
        val token = checkNotNull(access.token)
        val cookie = login(access, "123456")
        recordWrongPins(access, count = 4, nowMillis = 1_000)
        assertEquals(HttpAccess.PinResult.Blocked(60_000), access.verifyPin("wrong", "peer", 1_000))

        assertEquals(HttpAccess.PinResult.Blocked(50_000), access.verifyPin("123456", "peer", 11_000))
        assertEquals(HttpAccess.PinResult.Blocked(40_000), access.verifyPin("wrong", "peer", 21_000))
        assertEquals(1L, access.pinRetryAfterMillis("peer", 60_999))
        assertTrue(access.allowsViewing(token.value, null))
        assertTrue(access.allowsViewing(null, cookie.value))
    }

    @Test
    fun successfulLoginRestoresTheEntireBudget() {
        val access = HttpAccess()
        access.updateSettings(httpTestProtectedAccessSettings())
        recordWrongPins(access, count = 4)

        login(access, "123456")

        recordWrongPins(access, count = 4)
        assertEquals(HttpAccess.PinResult.Blocked(60_000), access.verifyPin("wrong", "peer", 0))
    }

    @Test
    fun verificationAtOrAfterExpiryStartsWithFiveAttempts() {
        for (verificationTime in listOf(61_000L, 61_001L)) {
            val access = HttpAccess()
            access.updateSettings(httpTestProtectedAccessSettings())
            recordWrongPins(access, count = 4, nowMillis = 1_000)
            assertEquals(HttpAccess.PinResult.Blocked(60_000), access.verifyPin("wrong", "peer", 1_000))
            assertEquals(HttpAccess.PinResult.Blocked(1), access.verifyPin("123456", "peer", 60_999))

            recordWrongPins(access, count = 4, nowMillis = verificationTime)
            assertEquals(0L, access.pinRetryAfterMillis("peer", verificationTime))
            assertEquals(HttpAccess.PinResult.Blocked(60_000), access.verifyPin("wrong", "peer", verificationTime))
        }
    }

    @Test
    fun rotationPreservesFailuresAndOnlyNewBlocksUseTheEditedDuration() {
        val access = HttpAccess()
        val settings = httpTestProtectedAccessSettings()
        access.updateSettings(settings)
        recordWrongPins(access, count = 4, nowMillis = 1_000)
        val rotated = settings.copy(pin = SecretValue("654321"))

        access.updateSettings(rotated)
        assertEquals(HttpAccess.PinResult.Blocked(60_000), access.verifyPin("wrong", "peer", 1_000))
        access.updateSettings(rotated.copy(pin = SecretValue("111111"), blockMinutes = 3))
        assertEquals(HttpAccess.PinResult.Blocked(50_000), access.verifyPin("111111", "peer", 11_000))

        recordWrongPins(access, count = 4, nowMillis = 61_000)
        assertEquals(HttpAccess.PinResult.Blocked(180_000), access.verifyPin("wrong", "peer", 61_000))
    }

    @Test
    fun disablingEitherProtectionOrLimitingForgetsAllAttempts() {
        for (hadBlock in listOf(false, true)) {
            for (openAccess in listOf(false, true)) {
                val access = HttpAccess()
                val settings = httpTestProtectedAccessSettings()
                access.updateSettings(settings)
                recordWrongPins(access, count = 4)
                if (hadBlock) {
                    assertEquals(HttpAccess.PinResult.Blocked(60_000), access.verifyPin("wrong", "peer", 0))
                }

                access.updateSettings(if (openAccess) settings.copy(pinEnabled = false) else settings.copy(limitWrongPins = false))
                assertEquals(0L, access.pinRetryAfterMillis("peer", 0))
                repeat(6) {
                    val expected = if (openAccess) HttpAccess.PinResult.Authorized(null) else HttpAccess.PinResult.Wrong
                    assertEquals(expected, access.verifyPin("wrong", "peer", 0))
                }
                access.updateSettings(settings)
                recordWrongPins(access, count = 4)
                assertEquals(HttpAccess.PinResult.Blocked(60_000), access.verifyPin("wrong", "peer", 0))
            }
        }
    }

    @Test
    fun blockEndsAtSaturatedDeadline() {
        val access = HttpAccess()
        access.updateSettings(httpTestProtectedAccessSettings().copy(blockMinutes = 2))
        val now = Long.MAX_VALUE - 1_000
        recordWrongPins(access, count = 4, nowMillis = now)

        assertEquals(HttpAccess.PinResult.Blocked(1_000), access.verifyPin("wrong", "peer", now))
        assertEquals(HttpAccess.PinResult.Blocked(1), access.verifyPin("123456", "peer", Long.MAX_VALUE - 1))
        assertEquals(0L, access.pinRetryAfterMillis("peer", Long.MAX_VALUE))
        login(access, "123456", nowMillis = Long.MAX_VALUE)
    }

    @Test
    fun onlyWrongEntriesRestartTheFifteenMinuteIdleWindow() {
        val access = HttpAccess()
        access.updateSettings(httpTestProtectedAccessSettings())
        recordWrongPins(access, 3, 0)
        assertEquals(HttpAccess.PinResult.Wrong, access.verifyPin("wrong", "peer", 899_999))
        assertEquals(0L, access.pinRetryAfterMillis("peer", 1_799_998))
        assertEquals(HttpAccess.PinResult.Blocked(60_000), access.verifyPin("wrong", "peer", 1_799_998))
        val fresh = HttpAccess()
        fresh.updateSettings(httpTestProtectedAccessSettings())
        recordWrongPins(fresh, 4, 0)
        assertEquals(0L, fresh.pinRetryAfterMillis("peer", 899_999))
        assertEquals(HttpAccess.PinResult.Wrong, fresh.verifyPin("wrong", "peer", 900_000))
        recordWrongPins(fresh, 3, 900_000)
        assertEquals(HttpAccess.PinResult.Blocked(60_000), fresh.verifyPin("wrong", "peer", 900_000))
    }

    @Test
    fun fullTableWaitsForEarliestExpiryUnlessAnExistingPeerLogsIn() {
        val access = HttpAccess()
        access.updateSettings(httpTestProtectedAccessSettings())
        val token = checkNotNull(access.token).value
        repeat(1_024) { peer ->
            assertEquals(HttpAccess.PinResult.Wrong, access.verifyPin("wrong", "peer$peer", peer.toLong()))
        }
        repeat(3) { assertEquals(HttpAccess.PinResult.Wrong, access.verifyPin("wrong", "peer1", 1_024)) }
        assertEquals(HttpAccess.PinResult.Blocked(60_000), access.verifyPin("wrong", "peer1", 1_024))
        assertEquals(HttpAccess.PinResult.Blocked(60_000), access.verifyPin("123456", "new", 1_024))
        assertEquals(HttpAccess.PinResult.Blocked(59_999), access.verifyPin("wrong", "new", 1_025))
        assertEquals(59_999L, access.pinRetryAfterMillis("new", 1_025))
        assertEquals(59_999L, access.pinRetryAfterMillis("peer1", 1_025))
        assertTrue(access.allowsViewing(token, null))
        login(access, "123456", "peer0", 1_025)
        login(access, "123456", "new", 1_025)
        assertEquals(HttpAccess.PinResult.Wrong, access.verifyPin("wrong", "new", 1_025))
        assertEquals(59_999L, access.pinRetryAfterMillis("peer1", 1_025))
    }

    @Test
    fun expiredEntriesFreeCapacityExactlyAtIdleDeadline() {
        val access = HttpAccess()
        access.updateSettings(httpTestProtectedAccessSettings())
        repeat(1_024) { assertEquals(HttpAccess.PinResult.Wrong, access.verifyPin("wrong", "peer$it", 0)) }
        assertEquals(HttpAccess.PinResult.Blocked(1), access.verifyPin("123456", "new", 899_999))
        login(access, "123456", "new", 900_000)
    }

    @Test
    fun idleRecordSurvivesUntilTheLastRepresentableMillisecond() {
        val access = HttpAccess()
        access.updateSettings(httpTestProtectedAccessSettings())
        val late = Long.MAX_VALUE - 1_000
        recordWrongPins(access, 4, late)
        assertEquals(HttpAccess.PinResult.Blocked(1), access.verifyPin("wrong", "peer", Long.MAX_VALUE - 1))
        assertEquals(HttpAccess.PinResult.Wrong, access.verifyPin("wrong", "peer", Long.MAX_VALUE))
    }

    @Test
    fun pinWithLeadingZeroAndExchangedLinkGrantTheSameCookie() {
        val access = HttpAccess()
        access.updateSettings(httpTestProtectedAccessSettings("001234"))
        val token = assertNotNull(access.token).value
        assertTrue(token.matches(Regex("[A-Za-z0-9_-]{32}")))
        val cookie = assertNotNull(access.exchangeToken(token))
        assertTrue(cookie.value.matches(Regex("[0-9a-f]{64}")))
        assertEquals(HttpAccess.PinResult.Wrong, access.verifyPin("1234", "peer", 0))
        assertEquals(cookie, login(access, "001234"))
        assertFailsWith<IllegalArgumentException> { access.updateSettings(AccessSettings(pinEnabled = true)) }
        assertEquals(cookie, access.exchangeToken(token))
    }

    private fun changeLastCharacter(value: String) = value.dropLast(1) + if (value.endsWith('0')) "1" else "0"

    private fun login(access: HttpAccess, pin: String, peer: String = "peer", nowMillis: Long = 0): SecretValue {
        val result = access.verifyPin(pin, peer, nowMillis)
        return assertNotNull(assertIs<HttpAccess.PinResult.Authorized>(result).cookie)
    }

    private fun recordWrongPins(access: HttpAccess, count: Int, nowMillis: Long = 0) {
        repeat(count) { assertEquals(HttpAccess.PinResult.Wrong, access.verifyPin("wrong", "peer", nowMillis)) }
    }
}
