package io.screenstream.vnc

import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.vnc.access.VncTlsIdentity
import io.screenstream.vnc.server.VncServer
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.ui.UiController.ListenerStatus
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class VncListenerCoordinatorLossTest {
    private val attempt = captureAttempt()

    @Test
    fun onlyAnActiveCaptureCountsDownAfterDiscovery() = VncListenerFixture().run {
        observe(discovering = true)
        reconcile(attempt = attempt)
        assertNull(coordinator.remainingSeconds())
        observe()
        reconcile()
        assertNull(coordinator.remainingSeconds())

        reconcile(attempt = attempt)
        assertEquals(60, coordinator.remainingSeconds())
        every { attempt.stopping } returns true
        reconcile(attempt = attempt)
        assertNull(coordinator.remainingSeconds())
        assertEquals(Long.MAX_VALUE, coordinator.millisUntilAddressCheck())
    }

    @Test
    fun pendingAndFailedBindsDoNotPostponeTheStop() = VncListenerFixture().run {
        observe()
        reconcile(attempt = attempt)
        advance(1_001)
        observe(wifi)
        reconcile(attempt = attempt)
        assertEquals(59, coordinator.remainingSeconds())

        failed(VncServer.ListenerFailure(1, VncServer.FailureReason.IoFailure))
        advance(58_998)
        reconcile(attempt = attempt)
        assertEquals(1L, coordinator.millisUntilAddressCheck())
        assertEquals(1, coordinator.remainingSeconds())
        verify(exactly = 0) { attempt.requestStop() }

        advance(1)
        snapshot.value = VncServer.Snapshot(appliedRevision = revision)
        reconcile(attempt = attempt)
        verify(exactly = 1) { attempt.requestStop() }
    }

    @Test
    fun aNewCaptureDoesNotInheritThePreviousDeadline() = VncListenerFixture().run {
        observe()
        reconcile(attempt = attempt)
        advance(52_000)
        val next = captureAttempt()
        reconcile(attempt = next)
        assertEquals(60_000L, coordinator.millisUntilAddressCheck())

        advance(8_000)
        reconcile(attempt = next)
        assertEquals(52, coordinator.remainingSeconds())
        verify(exactly = 0) { next.requestStop() }
    }

    @Test
    fun aListenerThatRecoversAtTheDeadlineKeepsCaptureRunningWithoutViewers() = VncListenerFixture().run {
        observe(wifi)
        reconcile(attempt = attempt)
        advance(60_000)

        // The selector publishes a successful bind between the deadline check and the final read.
        val recovered = MutableStateFlow(listening())
        every { server.snapshot } returnsMany listOf(snapshot, recovered)
        reconcile(attempt = attempt)
        assertNull(coordinator.remainingSeconds())
        verify(exactly = 0) { attempt.requestStop() }

        recovered.value = VncServer.Snapshot(appliedRevision = revision)
        reconcile(attempt = attempt)
        assertEquals(60, coordinator.remainingSeconds())
    }

    @Test
    fun aPendingNameChangeDoesNotStartTheLossTimer() = VncListenerFixture().run {
        observe(wifi)
        reconcile()
        snapshot.value = listening()

        reconcile(settings.copy(name = "Tablet"), attempt)
        assertFalse(coordinator.isApplied(snapshot.value))
        assertFalse(coordinator.canStart(snapshot.value, monitor))
        assertNull(coordinator.remainingSeconds())
    }

    @Test
    @Config(sdk = [37])
    fun revokingPermissionBlocksStartAndRetryUntilTheListenerRecovers() {
        val context = LocalNetworkContext()
        VncListenerFixture(context).run {
            observe(wifi)
            reconcile()
            val ready = listening()
            val row = failed()
            context.granted = false
            assertFalse(coordinator.canStart(ready, monitor))
            coordinator.retryListener(server, monitor, row) { error("Permission revoked") }
            verify(exactly = 0) { server.retryListener(any(), any(), any(), any()) }

            coordinator.refreshPermission()
            reconcile(attempt = attempt)
            assertTrue(configuration.permitted.isEmpty())
            assertEquals(ListenerStatus.PermissionRequired, coordinator.addressRows(ready).single().status)
            assertEquals(60, coordinator.remainingSeconds())

            context.granted = true
            coordinator.refreshPermission()
            reconcile(attempt = attempt)
            assertEquals(60, coordinator.remainingSeconds())
            snapshot.value = listening()
            reconcile(attempt = attempt)
            assertTrue(coordinator.canStart(snapshot.value, monitor))
            assertNull(coordinator.remainingSeconds())
        }
    }

    @Test
    fun anUnavailableTlsKeyStartsTheCountdownEvenWithAConnectedViewer() = VncListenerFixture().run {
        val access = settings.access.copy(profile = AccessProfile.X509Plain, x509Plain = settings.access.vncAuth)
        val secure = settings.copy(access = access)
        val identity = mockk<VncTlsIdentity> { every { available } returns true }
        observe(wifi)
        reconcile(secure, identity = identity)
        val ready = listening().copy(viewers = listOf(VncServer.ViewerInfo(1, "192.168.1.9")))
        snapshot.value = ready
        reconcile(secure, attempt, identity)
        assertTrue(coordinator.canStart(ready, monitor))
        assertNull(coordinator.remainingSeconds())

        every { identity.available } returns false
        assertFalse(coordinator.canStart(ready, monitor))
        reconcile(secure, attempt, identity)
        assertFalse(configuration.keyAvailable)
        assertEquals(ready.listening, configuration.permitted)
        snapshot.value = ready.copy(appliedRevision = revision)
        assertEquals(ListenerStatus.AccessBlocked, coordinator.addressRows(snapshot.value).single().status)
        assertEquals(60, coordinator.remainingSeconds())

        advance(60_000)
        reconcile(secure, attempt, identity)
        verify(exactly = 1) { attempt.requestStop() }
    }

    @Test
    fun changingTheTimeoutIncludesElapsedSleepButChangingTheFilterRestartsTheTimer() = VncListenerFixture().run {
        observe()
        reconcile(attempt = attempt)
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(12))
        val shorter = settings.copy(behavior = settings.behavior.copy(addressLossTimeoutSeconds = 20))
        reconcile(shorter, attempt)
        assertEquals(8_000L, coordinator.millisUntilAddressCheck())

        val mobile = NetworkAddressFilter(interfaceTypes = setOf(InterfaceType.Mobile))
        val changed = shorter.copy(network = settings.network.copy(filter = mobile))
        reconcile(changed, attempt)
        assertEquals(20_000L, coordinator.millisUntilAddressCheck())

        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(21))
        reconcile(changed, attempt)
        verify(exactly = 1) { attempt.requestStop() }
    }

    private fun captureAttempt() = mockk<VncCaptureAttempt> {
        every { stopping } returns false
        every { requestStop() } just runs
    }

    private fun advance(millis: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(millis))
}
