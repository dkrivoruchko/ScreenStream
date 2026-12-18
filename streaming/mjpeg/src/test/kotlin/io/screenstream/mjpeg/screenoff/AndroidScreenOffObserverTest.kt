package io.screenstream.mjpeg.screenoff

import android.content.BroadcastReceiver
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import android.os.PowerManager
import io.screenstream.mjpeg.MjpegKoinTestRule
import io.screenstream.mjpeg.screenoff.AndroidScreenOffObserver.RegistrationResult
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
internal class AndroidScreenOffObserverTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun nonInteractiveDeviceSkipsRegistration() = withObserver { observer ->
        setInteractive(false)
        beforeInstall = { error("The device was already asleep") }
        assertEquals(RegistrationResult.ScreenOff, observer.register(Uuid.random()) {})

        beforeInstall = {}
        setInteractive(true)
        assertEquals(RegistrationResult.Registered, observer.register(Uuid.random()) {})
    }

    @Test
    fun interactivityLostDuringRegistrationRemovesReceiver() = withObserver { observer ->
        var installed = false
        beforeInstall = { setInteractive(false) }
        afterInstall = { installed = true }
        assertEquals(RegistrationResult.ScreenOff, observer.register(Uuid.random()) {})
        assertTrue(installed)
        assertTrue(registeredReceivers.isEmpty())

        beforeInstall = {}
        setInteractive(true)
        assertEquals(RegistrationResult.Registered, observer.register(Uuid.random()) {})
    }

    @Test
    fun staleUnregisterCannotRemoveTheReplacement() = withObserver { observer ->
        val first = Uuid.random()
        val second = Uuid.random()
        val notifications = mutableListOf<Uuid>()
        assertEquals(RegistrationResult.Registered, observer.register(first) { notifications += first })
        assertFailsWith<IllegalStateException> { observer.register(second) {} }
        observer.unregister(second)
        setInteractive(false)
        idleMain()
        assertEquals(listOf(first), notifications)

        setInteractive(true)
        idleMain()
        assertEquals(listOf(first), notifications)
        observer.unregister(first)
        assertEquals(RegistrationResult.Registered, observer.register(second) { notifications += second })
        observer.unregister(first)
        setInteractive(false)
        idleMain()
        assertEquals(listOf(first, second), notifications)

        observer.unregister(second)
        observer.unregister(second)
        setInteractive(true)
        setInteractive(false)
        idleMain()
        assertTrue(registeredReceivers.isEmpty())
        assertEquals(listOf(first, second), notifications)
    }

    @Test
    fun failureBeforeInstallAllowsRetry() = withObserver { observer ->
        val denied = SecurityException("Registration denied")
        beforeInstall = { throw denied }
        assertSame(denied, assertFailsWith<SecurityException> { observer.register(Uuid.random()) {} })
        assertTrue(registeredReceivers.isEmpty())
        beforeInstall = {}
        assertEquals(RegistrationResult.Registered, observer.register(Uuid.random()) {})
    }

    @Test
    fun failureAfterInstallRemovesReceiverAndAllowsRetry() = withObserver { observer ->
        val denied = SecurityException("Registration failed after installation")
        afterInstall = { throw denied }
        assertSame(denied, assertFailsWith<SecurityException> { observer.register(Uuid.random()) {} })
        assertTrue(registeredReceivers.isEmpty())
        afterInstall = {}
        assertEquals(RegistrationResult.Registered, observer.register(Uuid.random()) {})
    }

    @Test
    fun rollbackFailurePreservesRegistrationError() = withObserver { observer ->
        val denied = SecurityException("Registration failed after installation")
        val rollbackFailure = IllegalStateException("Could not remove receiver")
        afterInstall = { throw denied }
        unregisterFailure = rollbackFailure
        assertSame(denied, assertFailsWith<SecurityException> { observer.register(Uuid.random()) {} })
        assertSame(rollbackFailure, denied.suppressed.single())
        assertSame(rollbackFailure, assertFailsWith<IllegalStateException> { observer.register(Uuid.random()) {} })
        assertFalse(observer.close())
    }

    @Test
    fun failedUnregisterPreventsReuse() = withObserver { observer ->
        val id = Uuid.random()
        assertEquals(RegistrationResult.Registered, observer.register(id) {})
        // "Receiver not registered" is benign only when installation did not return normally.
        val failure = IllegalArgumentException("Receiver not registered")
        unregisterFailure = failure
        assertSame(failure, assertFailsWith<IllegalArgumentException> { observer.unregister(id) })
        assertSame(failure, assertFailsWith<IllegalArgumentException> { observer.register(Uuid.random()) {} })
        assertFalse(observer.close())
        assertFalse(observer.close())
    }

    @Test
    fun closeReportsReceiverRemovalFailure() = withObserver { observer ->
        assertEquals(RegistrationResult.Registered, observer.register(Uuid.random()) {})
        unregisterFailure = IllegalStateException("Could not remove receiver")
        assertFalse(observer.close())
    }

    @Test
    fun closeBeforeRegistrationRejectsInstallation() = withObserver { observer ->
        beforeInstall = { error("Closed observer attempted registration") }
        assertTrue(observer.close())
        assertEquals(RegistrationResult.Rejected, observer.register(Uuid.random()) {})
    }

    @Test
    fun admissionClosesBeforeReceiverCleanup() = withObserver { observer ->
        val id = Uuid.random()
        assertEquals(RegistrationResult.Registered, observer.register(id) {})
        observer.closeAdmission()
        assertEquals(1, registeredReceivers.size)
        assertEquals(RegistrationResult.Rejected, observer.register(Uuid.random()) {})
        assertTrue(observer.close())
        assertTrue(registeredReceivers.isEmpty())
    }

    @Test
    fun closingAdmissionDoesNotWaitForRegistration() = withObserver { observer ->
        val installed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val admissionClosed = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        afterInstall = {
            installed.countDown()
            check(release.await(10, SECONDS))
            events += "installation released"
        }
        afterRemoval = { events += "removed" }
        val workers = Executors.newFixedThreadPool(2)
        try {
            val registration = workers.submit<RegistrationResult> { observer.register(Uuid.random()) {} }
            assertTrue(installed.await(5, SECONDS))
            val cleanup = workers.submit<Boolean> {
                observer.closeAdmission()
                admissionClosed.countDown()
                val result = observer.close()
                events += "closed"
                result
            }
            assertTrue(admissionClosed.await(5, SECONDS))
            assertEquals(1, registeredReceivers.size)
            release.countDown()
            assertEquals(RegistrationResult.Registered, registration.get(5, SECONDS))
            assertTrue(cleanup.get(5, SECONDS))
            assertEquals(listOf("installation released", "removed", "closed"), events.toList())
            assertTrue(registeredReceivers.isEmpty())
            assertEquals(RegistrationResult.Rejected, observer.register(Uuid.random()) {})
        } finally {
            release.countDown()
            workers.shutdownNow()
            check(workers.awaitTermination(5, SECONDS))
        }
    }

    private fun withObserver(test: RecordingReceiverContext.(AndroidScreenOffObserver) -> Unit) {
        RecordingReceiverContext().use { context ->
            val observer = AndroidScreenOffObserver(context)
            try {
                context.test(observer)
            } finally {
                observer.close()
            }
        }
    }

    private class RecordingReceiverContext : ContextWrapper(RuntimeEnvironment.getApplication()), AutoCloseable {
        val registeredReceivers = CopyOnWriteArrayList<BroadcastReceiver>()
        var beforeInstall: () -> Unit = {}
        var afterInstall: () -> Unit = {}
        var afterRemoval: () -> Unit = {}
        var unregisterFailure: RuntimeException? = null
        private val power = checkNotNull(getSystemService(PowerManager::class.java))
        private val initialInteractivity = power.isInteractive

        init {
            setInteractive(true)
        }

        fun setInteractive(interactive: Boolean) = shadowOf(power).turnScreenOn(interactive)

        fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

        override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? {
            beforeInstall()
            val result = super.registerReceiver(receiver, filter)
            registeredReceivers += checkNotNull(receiver)
            afterInstall()
            return result
        }

        override fun unregisterReceiver(receiver: BroadcastReceiver) {
            unregisterFailure?.let { throw it }
            super.unregisterReceiver(receiver)
            registeredReceivers -= receiver
            afterRemoval()
        }

        override fun close() {
            // A simulated unregister failure leaves the real receiver installed.
            registeredReceivers.forEach { super.unregisterReceiver(it) }
            setInteractive(initialInteractivity)
            idleMain()
        }
    }
}
