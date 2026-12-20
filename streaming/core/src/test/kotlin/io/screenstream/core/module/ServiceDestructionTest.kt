package io.screenstream.core.module

import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.StreamingModuleManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    shadows = [ServicePlatformShadow::class, ServiceNotificationShadow::class, ServiceAppOpsShadow::class],
)
@LooperMode(LooperMode.Mode.PAUSED)
internal class ServiceDestructionTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun workerStopRequestDispatchesToMainAndReceiptWaitsForDestruction(): Unit = runBlocking {
        withHost { host ->
            host.withQueuedWorker({ host.service.stopAndAwaitDestruction() }) { receipt ->
                val stoppedBeforeMain = host.platform.isStoppedBySelf
                val enteredBeforeMain = runCatching { host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false) }
                host.drainMain()
                assertFalse(stoppedBeforeMain)
                assertFalse(enteredBeforeMain.getOrThrow())
                assertEquals(true, host.platform.stopOnMain)
                assertTrue(host.platform.isStoppedBySelf)
                assertFalse(host.destroyed)
                assertFalse(host.controller.destructionHookEntered.isCompleted)
                assertFalse(receipt.isCompleted)
                assertTrue(host.platform.isLastForegroundNotificationAttached)
                host.destroy()
                assertTrue(withTimeout(5.seconds) { receipt.await() })
                assertFalse(host.platform.isLastForegroundNotificationAttached)
                assertTrue(host.controller.destructionHookEntered.isCompleted)
                assertFalse(host.controller.cleanup.isCompleted) // Separate supplied Controller-cleanup input.
            }
        }
    }

    @Test
    fun independentlyQueuedDestructionRunsBeforePendingWorkerStop(): Unit = runBlocking {
        data class DestructionObservation(
            val stopEvents: List<String>,
            val receiptCompleted: Boolean,
            val cleanupCompleted: Boolean,
        )

        withHost { host ->
            val original = host.controller
            val main = Looper.getMainLooper()
            val looper = shadowOf(main)
            looper.idle()
            assertTrue(Handler(main).post { host.destroy() })
            host.withQueuedWorker({ host.service.stopAndAwaitDestruction() }) { receipt ->
                val observations = mutableListOf<DestructionObservation>()
                original.onDestroyed = {
                    observations.add(
                        DestructionObservation(host.platform.events.toList(), receipt.isCompleted, original.cleanup.isCompleted)
                    )
                }
                val destroyedBeforeDrain = host.destroyed
                val receiptCompletedBeforeDrain = receipt.isCompleted
                val stopEventsBeforeDrain = host.platform.events.toList()
                val captureAdmissionBeforeDrain = runCatching {
                    host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false)
                }

                looper.idle()
                withTimeout(5.seconds) { receipt.join() }

                assertFalse(destroyedBeforeDrain)
                assertFalse(receiptCompletedBeforeDrain)
                assertTrue(stopEventsBeforeDrain.isEmpty())
                assertFalse(captureAdmissionBeforeDrain.getOrThrow())
                assertEquals(listOf(DestructionObservation(emptyList(), receiptCompleted = false, cleanupCompleted = false)), observations)
                assertTrue(original.destructionHookEntered.isCompleted)
                assertTrue(host.platform.events.isEmpty())
                assertFalse(host.platform.isStoppedBySelf)
                assertFalse(original.cleanup.isCompleted)
                assertFalse(receipt.await())
            }
        }
    }

    @Test
    fun mainStopPrecedesIndependentlyQueuedDestructionAndReturnsTrueAfterCallback(): Unit = runBlocking {
        withHost { host ->
            val main = Looper.getMainLooper()
            val looper = shadowOf(main)
            looper.idle()
            assertTrue(Handler(main).post { host.destroy() })
            val receipt = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { host.service.stopAndAwaitDestruction() }
            var receiptCompletedInCallback: Boolean? = null
            host.controller.onDestroyed = { receiptCompletedInCallback = receipt.isCompleted }

            assertEquals(listOf("stop"), host.platform.events)
            assertFalse(host.destroyed)
            looper.idle()

            assertEquals(false, receiptCompletedInCallback)
            assertTrue(withTimeout(5.seconds) { receipt.await() })
            assertFalse(host.controller.cleanup.isCompleted)
        }
    }

    @Test
    fun unexpectedDestructionWithExitActionFailsAfterControllerHook() = checkDestruction(showStopAction = false, requestStop = false)

    @Test
    fun unexpectedDestructionWithStopActionFailsAfterControllerHook() = checkDestruction(showStopAction = true, requestStop = false)

    @Test
    fun serviceStopWithExitActionCompletesAfterControllerHook() = checkDestruction(showStopAction = false, requestStop = true)

    @Test
    fun serviceStopWithStopActionCompletesAfterControllerHook() = checkDestruction(showStopAction = true, requestStop = true)

    private fun checkDestruction(showStopAction: Boolean, requestStop: Boolean): Unit = runBlocking {
        withHost { host ->
            val controller = host.controller
            val attempt = host.attempt()
            assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            if (showStopAction) host.service.updateCaptureNotification(attempt, showStopAction = true)
            val before = host.foregroundEffectCounts()
            val receipt = if (requestStop) async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                host.service.stopAndAwaitDestruction()
            } else null

            suspend fun exerciseClosedService() {
                assertFalse(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
                host.service.updateCaptureNotification(attempt, showStopAction = false)
                host.service.updateCaptureNotification(attempt, showStopAction = true)
                repeat(2) { host.service.leaveCaptureForeground(attempt) }
            }

            // Stopping the Service alone leaves the manager admitted until the hook returns.
            val events = mutableListOf<String>()
            val admissionAtShutdown = mutableListOf<Boolean>()
            var receiptCompletedAtShutdown: Boolean? = null
            controller.onShutdown = {
                admissionAtShutdown.add(controller.handle.isAdmitted())
                receiptCompletedAtShutdown = receipt?.isCompleted
                events.add("shutdown")
            }
            controller.onDestroyed = {
                events.add("hook")
                assertTrue(controller.handle.isAdmitted())
                assertFalse(controller.shutdownRequested.isCompleted)
                if (receipt != null) assertFalse(receipt.isCompleted)
                val reentrant = async(start = CoroutineStart.UNDISPATCHED) { exerciseClosedService() }
                assertTrue(reentrant.isCompleted && !reentrant.isCancelled)
                assertEquals(before, host.foregroundEffectCounts())
                if (receipt != null) assertFalse(receipt.isCompleted)
                assertFalse(controller.cleanup.isCompleted)
                events.add("hook returned")
            }
            host.destroy()
            assertEquals(listOf("hook", "hook returned", "shutdown"), events.take(3))
            assertEquals(1, events.count { it == "hook" })
            assertFalse(admissionAtShutdown.first())
            if (receipt != null) assertEquals(false, receiptCompletedAtShutdown)
            assertTrue(controller.destructionHookEntered.isCompleted)
            assertFalse(controller.handle.isAdmitted())
            assertTrue(controller.shutdownRequested.isCompleted)
            exerciseClosedService()
            assertEquals(before, host.foregroundEffectCounts())
            if (receipt != null) {
                assertTrue(withTimeout(5.seconds) { receipt.await() })
                assertEquals(listOf("stop"), host.platform.events)
            } else {
                assertFalse(withTimeout(5.seconds) { host.service.stopAndAwaitDestruction() })
                assertTrue(host.platform.events.isEmpty())
            }
            host.scheduler.runCurrent()
            assertEquals(StreamingModuleManager.State.Failed(controller.instanceId), host.manager.state.value)
            assertFalse(controller.cleanup.isCompleted)
        }
    }

    @Test
    fun failedStopRequestStillWaitsForDestructionAndReturnsFalse(): Unit = runBlocking {
        withHost { host ->
            host.platform.stopFailure = IllegalStateException("Stop request")
            val receipt = async(start = CoroutineStart.UNDISPATCHED) { host.service.stopAndAwaitDestruction() }
            assertEquals(listOf("stop"), host.platform.events)
            assertFalse(host.platform.isStoppedBySelf)
            assertFalse(receipt.isCompleted)
            host.destroy()
            assertFalse(withTimeout(5.seconds) { receipt.await() })
        }
    }

    @Test
    fun cancellingTheOnlyStopCallerEndsItsWaitWithoutPretendingServiceWasDestroyed(): Unit = runBlocking {
        withHost { host ->
            var cancellationObserved = false
            val receipt = async(start = CoroutineStart.UNDISPATCHED) {
                try {
                    host.service.stopAndAwaitDestruction()
                } catch (cancelled: CancellationException) {
                    cancellationObserved = true
                    throw cancelled
                }
            }
            assertTrue(host.platform.isStoppedBySelf)
            assertFalse(receipt.isCompleted)
            withTimeout(5.seconds) { receipt.cancelAndJoin() }
            assertTrue(cancellationObserved)
            assertTrue(receipt.isCancelled)
            assertFalse(host.controller.destructionHookEntered.isCompleted)
            assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
            host.destroy()
            assertTrue(host.controller.destructionHookEntered.isCompleted)
        }
    }

    @Test
    fun alreadyCancelledCallerAttemptsStopBeforeThrowingCancellation(): Unit = runBlocking {
        withHost { host ->
            var stopEventsAtCancellation: List<String>? = null
            val caller = launch(start = CoroutineStart.UNDISPATCHED) {
                currentCoroutineContext().cancel()
                assertFailsWith<CancellationException> { host.service.stopAndAwaitDestruction() }
                stopEventsAtCancellation = host.platform.events.toList()
            }

            withTimeout(5.seconds) { caller.join() }
            assertEquals(listOf("stop"), stopEventsAtCancellation)
            assertFalse(host.destroyed)
        }
    }

    @Test
    fun cancellingWorkerBeforeMainRunsStillAttemptsStopBeforeThrowingCancellation(): Unit = runBlocking {
        withHost { host ->
            val looper = shadowOf(Looper.getMainLooper())
            val stopEventsAtCancellation = CompletableDeferred<List<String>>()
            host.withQueuedWorker(
                operation = {
                    assertFailsWith<CancellationException> { host.service.stopAndAwaitDestruction() }
                    stopEventsAtCancellation.complete(host.platform.events.toList())
                },
            ) { caller ->
                assertTrue(host.platform.events.isEmpty())
                assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))

                caller.cancel()
                assertFalse(caller.isCompleted)
                looper.idle()

                withTimeout(5.seconds) { caller.join() }
                assertEquals(listOf("stop"), withTimeout(5.seconds) { stopEventsAtCancellation.await() })
                assertEquals(listOf("stop"), host.platform.events)
                assertFalse(host.destroyed)
            }
        }
    }

    @Test
    fun alreadyCancelledCallerWithCompletedDestructionThrowsWithoutCallingStop(): Unit = runBlocking {
        withHost { host ->
            host.destroy()
            var sawCancellation = false
            val caller = launch(start = CoroutineStart.UNDISPATCHED) {
                currentCoroutineContext().cancel()
                assertFailsWith<CancellationException> { host.service.stopAndAwaitDestruction() }
                sawCancellation = true
            }

            withTimeout(5.seconds) { caller.join() }
            assertTrue(sawCancellation)
            assertTrue(host.platform.events.isEmpty())
        }
    }

    @Test
    fun expectedStopIgnoresLateFailure() = checkExpectedStop(throwInHook = false)

    @Test
    fun expectedStopStillCompletesAfterThrowingHook() = checkExpectedStop(throwInHook = true)

    private fun checkExpectedStop(throwInHook: Boolean): Unit = runBlocking {
        withHost { host ->
            val original = host.controller
            assertTrue(host.manager.exit())
            assertTrue(original.shutdownRequested.isCompleted)
            assertFalse(original.handle.isAdmitted())
            val receipt = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { host.service.stopAndAwaitDestruction() }
            val events = mutableListOf<String>()
            var receiptCompletedAtShutdown: Boolean? = null
            original.onShutdown = {
                receiptCompletedAtShutdown = receipt.isCompleted
                events.add("shutdown")
            }
            original.onDestroyed = {
                events.add("hook")
                assertFalse(original.handle.isAdmitted())
                assertFalse(receipt.isCompleted)
                if (throwInHook) throw IllegalStateException("Destruction hook")
            }
            host.destroy()
            assertEquals(listOf("hook", "shutdown"), events.take(2))
            assertEquals(false, receiptCompletedAtShutdown)
            assertTrue(withTimeout(5.seconds) { receipt.await() })
            assertTrue(original.destructionHookEntered.isCompleted)
            assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
            host.scheduler.runCurrent()
            assertEquals(StreamingModuleManager.State.Closing, host.manager.state.value)
            original.cleanup.complete(true)
            host.awaitClosed()
        }
    }

    @Test
    fun managerDeadlineDoesNotCompleteServiceStopOrControllerCleanup(): Unit = runBlocking {
        withHost { host ->
            assertTrue(host.manager.exit())
            host.scheduler.runCurrent()
            val receipt = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { host.service.stopAndAwaitDestruction() }
            assertEquals(StreamingModuleManager.State.Closing, host.manager.state.value)
            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(3))
            // A repeated Exit wakes the waiter without accepting another transition.
            assertFalse(host.manager.exit())
            host.scheduler.runCurrent()
            assertEquals(StreamingModuleManager.State.Closed, host.manager.state.value)
            assertFalse(receipt.isCompleted)
            assertFalse(host.controller.cleanup.isCompleted)
            host.destroy()
            assertTrue(withTimeout(5.seconds) { receipt.await() })
            assertFalse(host.controller.cleanup.isCompleted)
            host.controller.cleanup.complete(true)
            host.awaitClosed()
        }
    }

    @Test
    fun destructionPreservesTheFirstTerminalFailure() {
        withHost { host ->
            host.controller.handle.reportTerminalFailure(android.R.string.cancel)
            host.scheduler.runCurrent()
            val failed = StreamingModuleManager.State.Failed(host.controller.instanceId, android.R.string.cancel)
            assertEquals(failed, host.manager.state.value)
            host.destroy()
            host.scheduler.runCurrent()
            assertEquals(failed, host.manager.state.value)
        }
    }

    @Test
    fun throwingDestructionHookStillTriggersShutdown() = checkThrowingHook(IllegalStateException("Destruction hook"))

    @Test
    fun cancellationInDestructionHookStillTriggersShutdown() = checkThrowingHook(CancellationException("Destruction hook"))

    private fun checkThrowingHook(failure: Exception): Unit = runBlocking {
        withHost { host ->
            val original = host.controller
            var admittedInHook = false
            original.onDestroyed = {
                admittedInHook = original.handle.isAdmitted() && !original.shutdownRequested.isCompleted
                throw failure
            }
            host.destroy()
            assertTrue(admittedInHook)
            assertTrue(original.destructionHookEntered.isCompleted)
            assertFalse(original.handle.isAdmitted())
            assertTrue(original.shutdownRequested.isCompleted)
            host.scheduler.runCurrent()
            assertEquals(StreamingModuleManager.State.Failed(original.instanceId), host.manager.state.value)
            assertFalse(withTimeout(5.seconds) { host.service.stopAndAwaitDestruction() })
            assertTrue(host.platform.events.isEmpty())
        }
    }

    // Supplied callbacks qualify defensive response, not Android's natural timeout enforcement.
    @Test
    @Config(sdk = [34, 35])
    fun timeoutRequestsPlatformStopBeforeControllerShutdownAndMakesReceiptFalse() = checkTimeoutStopAndReceipt(stopFails = false)

    @Test
    @Config(sdk = [34, 35])
    fun throwingTimeoutStopStillRequestsOriginalControllerShutdownAndMakesReceiptFalse() = checkTimeoutStopAndReceipt(stopFails = true)

    @Test
    fun timeoutWhileCleanupStopIsPendingVetoesSuccessfulReceipt(): Unit = runBlocking {
        withHost { host ->
            assertTrue(host.manager.exit())
            val receipt = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { host.service.stopAndAwaitDestruction() }
            assertEquals(listOf("stop"), host.platform.events)
            assertTrue(host.platform.isStoppedBySelf)
            host.service.onTimeout(1)
            assertFalse(receipt.isCompleted)
            host.destroy()
            assertFalse(withTimeout(5.seconds) { receipt.await() })
        }
    }

    private fun checkTimeoutStopAndReceipt(stopFails: Boolean): Unit = runBlocking {
        withHost { host ->
            host.controller.onShutdown = { host.platform.events.add("shutdown") }
            if (stopFails) host.platform.stopFailure = IllegalStateException("Timeout stop request")
            try {
                if (Build.VERSION.SDK_INT >= 35) {
                    host.service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
                } else {
                    host.service.onTimeout(1)
                }
            } finally {
                host.platform.stopFailure = null
            }
            assertEquals("stop", host.platform.events.first())
            assertTrue(host.platform.events.indexOf("shutdown") > 0)
            assertEquals(!stopFails, host.platform.isStoppedBySelf)
            assertTrue(host.controller.shutdownRequested.isCompleted)
            assertFalse(host.controller.handle.isAdmitted())
            assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
            host.scheduler.runCurrent()
            assertEquals(StreamingModuleManager.State.Failed(host.controller.instanceId), host.manager.state.value)
            val beforeOrdinaryStop = host.platform.events.toList()
            val receipt = async(start = CoroutineStart.UNDISPATCHED) { host.service.stopAndAwaitDestruction() }
            assertEquals(beforeOrdinaryStop + "stop", host.platform.events)
            assertTrue(host.platform.isStoppedBySelf)
            assertFalse(receipt.isCompleted)
            host.destroy()
            assertFalse(withTimeout(5.seconds) { receipt.await() })
        }
    }

    private inline fun <T> withHost(startImmediately: Boolean = true, block: (ServiceTestHost) -> T): T =
        ServiceTestHost(temporaryFolder.newFolder()).withService(startImmediately, block)
}
