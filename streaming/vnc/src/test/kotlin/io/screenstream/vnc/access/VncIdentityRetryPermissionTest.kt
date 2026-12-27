package io.screenstream.vnc.access

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import io.screenstream.vnc.access.VncTlsIdentity.Retry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class VncIdentityRetryPermissionTest {
    private val cleanupErrors = mutableListOf<Throwable>()
    private val recovery = VncIdentityRecovery { cleanupErrors.add(it) }

    @Test
    fun unvalidatedNetworkDoesNotResumeRetry() = runTest {
        val context = mockk<Context>()
        val manager = mockk<ConnectivityManager>()
        val network = mockk<Network>()
        val capabilities = mockk<NetworkCapabilities>()
        val callback = slot<ConnectivityManager.NetworkCallback>()
        every { context.getSystemService(ConnectivityManager::class.java) } returns manager
        every { manager.registerDefaultNetworkCallback(capture(callback)) } just runs
        every { manager.unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>()) } just runs
        every { manager.activeNetwork } returns network
        every { manager.getNetworkCapabilities(network) } returns capabilities
        var validated = false
        every { capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } answers { validated }

        val wait = launch(start = CoroutineStart.UNDISPATCHED) { recovery.awaitRetryPermission(context, Retry.Connectivity) }
        callback.captured.onAvailable(network)
        testScheduler.runCurrent()
        assertTrue(wait.isActive)
        validated = true
        callback.captured.onCapabilitiesChanged(network, capabilities)
        testScheduler.runCurrent()
        assertTrue(wait.isCompleted)
        verify(exactly = 1) { manager.unregisterNetworkCallback(callback.captured) }
        assertFalse(recovery.cleanupFailed)
    }

    @Test
    fun unlockRetryFinishesOnlyAfterTheDeviceIsUnlocked() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val keyguard = shadowOf(checkNotNull(app.getSystemService(KeyguardManager::class.java)))
        keyguard.setIsDeviceLocked(true)
        val before = unlockReceivers()
        val wait = launch(start = CoroutineStart.UNDISPATCHED) { recovery.awaitRetryPermission(app, Retry.Unlock) }
        val receiver = (unlockReceivers() - before.toSet()).single()
        receiver.onReceive(app, Intent(Intent.ACTION_USER_PRESENT))
        testScheduler.runCurrent()
        assertTrue(wait.isActive)

        keyguard.setIsDeviceLocked(false)
        receiver.onReceive(app, Intent(Intent.ACTION_USER_PRESENT))
        testScheduler.runCurrent()
        assertTrue(wait.isCompleted)
        assertEquals(before, unlockReceivers())
    }

    @Test
    fun cancellingUnlockRetryReleasesTheReceiver() = runTest {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(checkNotNull(app.getSystemService(KeyguardManager::class.java))).setIsDeviceLocked(true)
        val before = unlockReceivers()
        val wait = launch(start = CoroutineStart.UNDISPATCHED) { recovery.awaitRetryPermission(app, Retry.Unlock) }
        assertTrue(wait.isActive)
        assertEquals(before.size + 1, unlockReceivers().size)
        wait.cancelAndJoin()
        assertEquals(before, unlockReceivers())
        assertFalse(recovery.cleanupFailed)
    }

    @Test
    fun unlockRegistrationFailureWaitsForTheNextPoll() = checkUnlockRollback(null, cleanupFailed = false)

    @Test
    fun registrationFailureBeforeTheReceiverIsRetainedStillAllowsPolling() =
        checkUnlockRollback(IllegalArgumentException("Not registered"), cleanupFailed = false)

    @Test
    fun failedUnlockRollbackIsReportedWithoutStoppingPolling() =
        checkUnlockRollback(IllegalStateException("Unregister failed"), cleanupFailed = true)

    @Test
    fun failedUnregistrationMarksCleanupFailed() = runTest {
        val context = mockk<Context>()
        val manager = mockk<ConnectivityManager>()
        val network = mockk<Network>()
        val capabilities = mockk<NetworkCapabilities>()
        val callback = slot<ConnectivityManager.NetworkCallback>()
        every { context.getSystemService(ConnectivityManager::class.java) } returns manager
        every { manager.registerDefaultNetworkCallback(capture(callback)) } just runs
        every { manager.activeNetwork } returns network
        every { manager.getNetworkCapabilities(network) } returns capabilities
        every { capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } returns true
        val failure = SecurityException()
        every { manager.unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>()) } throws failure

        recovery.awaitRetryPermission(context, Retry.Connectivity)
        verify(exactly = 1) { manager.unregisterNetworkCallback(callback.captured) }
        assertTrue(recovery.cleanupFailed)
        assertSame(failure, cleanupErrors.single())
    }

    private fun unlockReceivers(): List<BroadcastReceiver> = shadowOf(RuntimeEnvironment.getApplication()).registeredReceivers
        .filter { it.intentFilter.hasAction(Intent.ACTION_USER_PRESENT) }
        .map { it.broadcastReceiver }

    @OptIn(ExperimentalCoroutinesApi::class)
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun checkUnlockRollback(rollbackFailure: RuntimeException?, cleanupFailed: Boolean) = runTest {
        val context = mockk<Context>()
        val app = mockk<Context>()
        val keyguard = mockk<KeyguardManager>()
        every { context.applicationContext } returns app
        every { context.getSystemService(KeyguardManager::class.java) } returns keyguard
        var locked = true
        every { keyguard.isDeviceLocked } answers { locked }
        val receiver = slot<BroadcastReceiver>()
        every { app.registerReceiver(capture(receiver), any<IntentFilter>()) } throws SecurityException("Registration failed")
        every { app.unregisterReceiver(any()) } answers {
            assertSame(receiver.captured, firstArg<BroadcastReceiver>())
            if (rollbackFailure != null) throw rollbackFailure
        }

        val wait = launch(start = CoroutineStart.UNDISPATCHED) { recovery.awaitRetryPermission(context, Retry.Unlock) }
        locked = false
        testScheduler.advanceTimeBy(299_999L)
        testScheduler.runCurrent()
        assertTrue(wait.isActive)
        testScheduler.advanceTimeBy(1L)
        testScheduler.runCurrent()
        assertTrue(wait.isCompleted)
        verify(exactly = 1) { app.unregisterReceiver(any()) }
        assertEquals(cleanupFailed, recovery.cleanupFailed)
        if (cleanupFailed) assertSame<Throwable?>(rollbackFailure, cleanupErrors.single()) else assertTrue(cleanupErrors.isEmpty())
    }
}
