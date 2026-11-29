package io.screenstream.core.module

import android.app.Service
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    shadows = [ServicePlatformShadow::class, ServiceNotificationShadow::class, ServiceAppOpsShadow::class],
)
@LooperMode(LooperMode.Mode.PAUSED)
internal class StreamingModuleServiceTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    // Cases: CORE-SVC-01
    @Test
    @Config(sdk = [24, 33, 34])
    fun initialWaitingForegroundStartsControllerWithPlatformSupportedType() {
        withHost { host ->
            val promotion = host.platform.promotions.single()
            assertEquals(417, promotion.id)
            if (Build.VERSION.SDK_INT >= 29) {
                val expected = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
                assertEquals(expected, host.service.foregroundServiceType)
            }
            val state = assertIs<StreamingModuleManager.State.Running>(host.manager.state.value)
            assertEquals(host.controller.instanceId, state.instanceId)
        }
    }

    // Cases: CORE-SVC-01
    @Test
    fun bindingIsUnsupportedAndStartCommandsAreNotSticky() {
        withHost(startImmediately = false) { host ->
            assertNull(host.service.onBind(host.startIntent))
            assertFalse(host.controllerCreated)
            assertTrue(host.platform.promotions.isEmpty())

            assertEquals(Service.START_NOT_STICKY, host.service.onStartCommand(host.startIntent, 0, 1))
            host.scheduler.runCurrent()
            assertTrue(host.controller.started)
            assertEquals(Service.START_NOT_STICKY, host.service.onStartCommand(null, 0, 2))
            assertEquals(1, host.platform.promotions.size)
            assertFalse(host.platform.isStoppedBySelf)
        }
    }

    // Cases: CORE-SVC-03
    @Test
    fun initialPromotionWithoutConfirmedTypeFailsBeforeControllerCreation() {
        withHost(startImmediately = false) { host ->
            host.platform.ignoreTypedForegroundPromotion = true
            host.deliverStart()

            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, host.platform.promotions.single().types)
            assertEquals(0, host.service.foregroundServiceType)
            assertFalse(host.controllerCreated)
            assertTrue(host.platform.isStoppedBySelf)
            assertEquals(1, host.platform.stopSelfResultId)
            val state = assertIs<StreamingModuleManager.State.Failed>(host.manager.state.value)
            assertEquals(ServiceDescriptor.id, state.instanceId.moduleId)
            assertNull(state.messageResource)
        }
    }

    // Cases: CORE-SVC-01
    @Test
    @Config(sdk = [24, 29, 34])
    fun capturePromotionKeepsExitUntilConfirmationAndReturnsToWaitingForeground(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(host.notifications.actions.single())
            assertEquals(417, host.platform.lastForegroundNotificationId)
            if (Build.VERSION.SDK_INT >= 29) {
                assertEquals(if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0, host.service.foregroundServiceType)
            }
            // Foreground content is required even when delivery is blocked.
            host.notifications.enabled = false
            assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            assertEquals(417, host.platform.lastForegroundNotificationId)
            assertTrue(host.platform.isLastForegroundNotificationAttached)
            assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(host.notifications.actions.last())
            if (Build.VERSION.SDK_INT >= 29) assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, host.service.foregroundServiceType)

            host.service.updateCaptureNotification(attempt, active = true)
            val action = assertIs<StreamingModuleNotifications.ForegroundAction.StopStream>(host.notifications.actions.last())
            action.pendingIntent.send()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(attempt to true), host.controller.stopRequests)
            host.service.leaveCaptureForeground(attempt)
            assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(host.notifications.actions.last())
            assertFalse(host.platform.isForegroundStopped)
            if (Build.VERSION.SDK_INT >= 29) {
                assertEquals(if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0, host.service.foregroundServiceType)
            }
            assertEquals(3, host.platform.promotions.size)
            assertTrue(host.platform.promotions.all { it.id == 417 })
        }
    }

    // Cases: CORE-SVC-01
    @Test
    @Config(sdk = [29, 30])
    fun microphoneTypeIsAddedOnlyWhenRequiredAndSupported(): Unit = runBlocking {
        withHost { host ->
            val withMicrophone = host.attempt()
            assertTrue(host.service.enterCaptureForeground(withMicrophone, requiresMicrophoneType = true))
            val expected = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            assertEquals(expected, host.service.foregroundServiceType)
            host.service.leaveCaptureForeground(withMicrophone)
            assertTrue(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, host.service.foregroundServiceType)
        }
    }

    // Cases: CORE-SVC-01
    @Test
    fun contentChangesKeepExactMaskAndSlotWithoutPromotingAndRepeatedPresentationIsInert(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            host.service.enterCaptureForeground(attempt, requiresMicrophoneType = true)
            val promotions = host.platform.promotions.size
            val posts = host.posts.posts.size
            val builds = host.notifications.builtTitles.size
            host.service.updateCaptureNotification(attempt, active = false)
            assertEquals(builds, host.notifications.builtTitles.size)
            assertEquals(posts, host.posts.posts.size)
            host.service.updateCaptureNotification(attempt, active = true)
            assertEquals(host.notifications.builtTitles.last(), host.posts.posts.last().title)
            host.service.updateCaptureNotification(attempt, active = true)
            assertEquals(builds + 1, host.notifications.builtTitles.size)
            assertEquals(posts + 1, host.posts.posts.size)
            host.service.updateCaptureNotification(attempt, active = false)
            assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(host.notifications.actions.last())
            assertEquals(host.notifications.builtTitles.last(), host.posts.posts.last().title)
            host.service.updateCaptureNotification(attempt, active = false)
            assertEquals(builds + 2, host.notifications.builtTitles.size)
            assertEquals(posts + 2, host.posts.posts.size)
            assertTrue(host.posts.posts.drop(posts).all { it.id == 417 })
            assertEquals(promotions, host.platform.promotions.size)
            assertEquals(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                host.service.foregroundServiceType
            )
        }
    }

    // Cases: CORE-SVC-02
    @Test
    fun exactOwnerRejectsOverlapAndIgnoresOtherAttemptReleaseAndPresentation(): Unit = runBlocking {
        withHost { host ->
            val first = host.attempt()
            val other = host.attempt()
            assertTrue(host.service.enterCaptureForeground(first, requiresMicrophoneType = false))
            val builds = host.notifications.builtTitles.size
            val posts = host.posts.posts.size
            assertFailsWith<IllegalStateException> { host.service.enterCaptureForeground(other, requiresMicrophoneType = false) }
            host.service.leaveCaptureForeground(other)
            host.service.updateCaptureNotification(other, active = true)
            assertEquals(builds, host.notifications.builtTitles.size)
            assertEquals(posts, host.posts.posts.size)
            host.service.updateCaptureNotification(first, active = true)
            assertIs<StreamingModuleNotifications.ForegroundAction.StopStream>(host.notifications.actions.last())
            host.service.leaveCaptureForeground(first)
            assertTrue(host.service.enterCaptureForeground(other, requiresMicrophoneType = false))
            host.service.updateCaptureNotification(other, active = true)
            val nextStop = assertIs<StreamingModuleNotifications.ForegroundAction.StopStream>(host.notifications.actions.last())
            nextStop.pendingIntent.send()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(other to true), host.controller.stopRequests)
            assertEquals(host.notifications.builtTitles.last(), host.posts.posts.last().title)
            host.service.leaveCaptureForeground(other)
            host.service.closeForegroundAdmission()
            assertFalse(host.service.enterCaptureForeground(first, requiresMicrophoneType = false))
        }
    }

    // Cases: CORE-SVC-02
    @Test
    fun rollbackBeforePromotionAndWrongInstancePromotionHaveNoEffects(): Unit = runBlocking {
        withHost { host ->
            val wrong = StreamingModule.CaptureAttemptId(StreamingModule.InstanceId(host.controller.instanceId.moduleId))
            assertFalse(host.service.enterCaptureForeground(wrong, requiresMicrophoneType = true))
            host.service.leaveCaptureForeground(host.attempt())
            assertEquals(1, host.platform.promotions.size)
            assertEquals(1, host.notifications.builtTitles.size)
            assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(host.notifications.actions.single())
            assertFalse(host.platform.isForegroundStopped)
        }
    }

    // Cases: CORE-SVC-02, CORE-SVC-03
    @Test
    fun closedAdmissionBuildsChangedContentBeforeSkippingPostAndStillPropagatesBuildFailure(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false)
            val posts = host.posts.posts.size
            val builds = host.notifications.builtTitles.size
            host.service.closeForegroundAdmission()
            assertTrue(host.controller.handle.isCurrent())
            val promotions = host.platform.promotions.size
            assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
            assertEquals(promotions, host.platform.promotions.size)
            host.service.updateCaptureNotification(attempt, active = true)
            assertEquals(builds + 1, host.notifications.builtTitles.size)
            assertEquals(posts, host.posts.posts.size)
            val failure = IllegalStateException("Closed content construction")
            host.notifications.buildFailure = failure
            assertCause(failure, assertFailsWith<IllegalStateException> { host.service.updateCaptureNotification(attempt, active = true) })
            assertFalse(host.controller.shutdown.isCompleted)
        }
    }

    // Cases: CORE-SVC-02
    @Test
    fun staleInstanceBuildsChangedContentButCannotPostPromoteOrRestoreWaiting(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false)
            val promotions = host.platform.promotions.size
            val posts = host.posts.posts.size
            val builds = host.notifications.builtTitles.size
            host.manager.exit()
            assertFalse(host.controller.handle.isCurrent())
            host.service.updateCaptureNotification(attempt, active = true)
            assertEquals(builds + 1, host.notifications.builtTitles.size)
            assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
            host.service.leaveCaptureForeground(attempt)
            assertEquals(promotions, host.platform.promotions.size)
            assertEquals(posts, host.posts.posts.size)
            val afterRelease = host.notifications.builtTitles.size
            host.service.leaveCaptureForeground(attempt)
            assertEquals(afterRelease, host.notifications.builtTitles.size)
        }
    }

    // Cases: CORE-SVC-02
    @Test
    fun alreadyCancelledReleaseIgnoresAnotherAttemptAndRestoresWaitingForItsOwner(): Unit = runBlocking {
        withHost { host ->
            val owner = host.attempt()
            val next = host.attempt()
            assertTrue(host.service.enterCaptureForeground(owner, requiresMicrophoneType = false))
            val promotions = host.platform.promotions.size
            val builds = host.notifications.actions.size

            val wrongCaller = launch(start = CoroutineStart.UNDISPATCHED) {
                currentCoroutineContext().cancel()
                host.service.leaveCaptureForeground(next)
            }
            withTimeout(5.seconds) { wrongCaller.join() }
            assertEquals(builds, host.notifications.actions.size)
            assertEquals(promotions, host.platform.promotions.size)

            val ownerCaller = launch(start = CoroutineStart.UNDISPATCHED) {
                currentCoroutineContext().cancel()
                host.service.leaveCaptureForeground(owner)
            }
            withTimeout(5.seconds) { ownerCaller.join() }
            assertTrue(ownerCaller.isCancelled)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, host.platform.promotions.drop(promotions).single().types)
            assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(host.notifications.actions.last())
            assertTrue(host.service.enterCaptureForeground(next, requiresMicrophoneType = false))
            host.service.leaveCaptureForeground(next)
        }
    }

    // Cases: CORE-SVC-02
    @Test
    fun cancellationWhileReleaseWaitsForMainStillReleasesAndRechecksAdmission(): Unit = runBlocking {
        val testScope = this
        for (exitBeforeMain in listOf(false, true)) {
            withHost { host ->
                val attempt = host.attempt()
                assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
                val promotions = host.platform.promotions.size
                val builds = host.notifications.actions.size
                var pendingCaller: Job? = null

                try {
                    val caller = withTimeout(5.seconds) {
                        withContext(Dispatchers.Default) {
                            // Return once the worker has queued its Main continuation.
                            testScope.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                                host.service.leaveCaptureForeground(attempt)
                            }.also { pendingCaller = it }
                        }
                    }
                    assertEquals(promotions, host.platform.promotions.size)
                    assertEquals(builds, host.notifications.actions.size)
                    if (exitBeforeMain) host.manager.exit()
                    caller.cancel()
                    assertFalse(caller.isCompleted)
                    host.drainRefresh()
                    withTimeout(5.seconds) { caller.join() }

                    assertEquals(builds + 1, host.notifications.actions.size)
                    if (exitBeforeMain) {
                        assertEquals(promotions, host.platform.promotions.size)
                        host.service.leaveCaptureForeground(attempt)
                        assertEquals(builds + 1, host.notifications.actions.size)
                    } else {
                        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, host.platform.promotions.drop(promotions).single().types)
                        val next = host.attempt()
                        assertTrue(host.service.enterCaptureForeground(next, requiresMicrophoneType = false))
                        host.service.leaveCaptureForeground(next)
                    }
                } finally {
                    pendingCaller?.cancel()
                    host.drainRefresh()
                }
            }
        }
    }

    // Cases: CORE-SVC-03
    @Test
    fun capturePromotionFailureRetainsCauseClosesAdmissionAndRequestsOriginalControllerShutdown(): Unit = runBlocking {
        withHost { host ->
            val failure = IllegalStateException("Capture promotion")
            host.platform.setThrowInStartForeground(failure)
            val attempt = host.attempt()
            assertCause(failure, assertFailsWith<IllegalStateException> { host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false) })
            assertTrue(host.controller.shutdown.isCompleted)
            assertFalse(host.controller.handle.isCurrent())
            host.scheduler.runCurrent()
            assertIs<StreamingModuleManager.State.Failed>(host.manager.state.value)
            assertFalse(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            host.service.leaveCaptureForeground(attempt)
        }
    }

    // Cases: CORE-SVC-03
    @Test
    fun waitingRestorationFailureRetainsCauseClosesAdmissionAndClearsAttemptOwnership(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false)
            val failure = IllegalStateException("Waiting restoration")
            host.platform.setThrowInStartForeground(failure)
            assertCause(failure, assertFailsWith<IllegalStateException> { host.service.leaveCaptureForeground(attempt) })
            assertTrue(host.controller.shutdown.isCompleted)
            assertFalse(host.controller.handle.isCurrent())
            assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
            val builds = host.notifications.builtTitles.size
            host.service.leaveCaptureForeground(attempt)
            assertEquals(builds, host.notifications.builtTitles.size)
        }
    }

    // Cases: CORE-SVC-03
    @Test
    fun waitingExitBuildFailureRetiresOwnerBeforeShutdownAndControllerStopsOriginalService(): Unit = runBlocking {
        withHost { host ->
            val original = host.controller
            val attempt = host.attempt()
            assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            host.service.updateCaptureNotification(attempt, active = true)
            val promotions = host.platform.promotions.size
            val posts = host.posts.posts.size
            val builds = host.notifications.actions.size
            val failure = IllegalStateException("Waiting Exit construction")
            val reentrantReleases = mutableListOf<Job>()
            val mediaCleanupSettled = CompletableDeferred<Unit>()
            val receipt = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                original.shutdown.await()
                mediaCleanupSettled.await()
                host.service.stopAndAwaitDestruction()
            }
            try {
                assertFalse(original.shutdown.isCompleted)
                assertTrue(host.platform.events.isEmpty())
                assertFalse(receipt.isCompleted)
                original.onShutdown = {
                    reentrantReleases.add(async(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                        host.service.leaveCaptureForeground(attempt)
                        assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
                    })
                }
                host.notifications.buildFailure = failure

                assertCause(failure, assertFailsWith<IllegalStateException> { host.service.leaveCaptureForeground(attempt) })
                assertTrue(reentrantReleases.isNotEmpty())
                assertTrue(reentrantReleases.all { it.isCompleted && !it.isCancelled })
                original.onShutdown = {}
                assertTrue(original.shutdown.isCompleted)
                assertFalse(original.handle.isCurrent())
                assertTrue(host.platform.events.isEmpty())
                assertFalse(receipt.isCompleted)
                assertEquals(promotions, host.platform.promotions.size)
                assertEquals(posts, host.posts.posts.size)
                assertEquals(builds + 1, host.notifications.actions.size)
                assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(host.notifications.actions.last())
                host.service.leaveCaptureForeground(attempt)
                assertEquals(builds + 1, host.notifications.actions.size)
                host.appOps.emit(null)
                host.drainRefresh()
                assertTrue(host.notifications.channelChecks.isEmpty())
                assertEquals(posts, host.posts.posts.size)
                host.scheduler.runCurrent()
                assertEquals(StreamingModuleManager.State.Failed(original.instanceId), host.manager.state.value)

                mediaCleanupSettled.complete(Unit)
                assertEquals(listOf("stop"), host.platform.events)
                assertFalse(receipt.isCompleted)
                var completedDuringDestruction: Boolean? = null
                original.onDestroyed = { completedDuringDestruction = receipt.isCompleted }
                host.destroy()

                assertEquals(false, completedDuringDestruction)
                assertTrue(withTimeout(5.seconds) { receipt.await() })
                assertTrue(original.destroyed.isCompleted)
                assertFalse(host.platform.isLastForegroundNotificationAttached)
                assertFalse(original.cleanup.isCompleted)
            } finally {
                original.onShutdown = {}
                receipt.cancel()
                host.drainRefresh()
                host.destroy()
            }
        }
    }

    // Cases: CORE-SVC-03
    @Test
    fun waitingExitBuildFailureAfterAdmissionClosesStillPropagatesWithoutFailingInstance(): Unit = runBlocking {
        for (closeDuringBuild in listOf(false, true)) {
            withHost { host ->
                val attempt = host.attempt()
                assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
                val promotions = host.platform.promotions.size
                val posts = host.posts.posts.size
                val builds = host.notifications.actions.size
                val failure = IllegalStateException("Closed waiting Exit construction")
                if (closeDuringBuild) {
                    host.notifications.onNextForegroundBuild = { host.service.closeForegroundAdmission() }
                } else {
                    host.service.closeForegroundAdmission()
                }
                host.notifications.buildFailure = failure

                assertCause(failure, assertFailsWith<IllegalStateException> { host.service.leaveCaptureForeground(attempt) })
                assertTrue(host.controller.handle.isCurrent())
                assertFalse(host.controller.shutdown.isCompleted)
                assertEquals(promotions, host.platform.promotions.size)
                assertEquals(posts, host.posts.posts.size)
                assertEquals(builds + 1, host.notifications.actions.size)
                host.service.leaveCaptureForeground(attempt)
                assertEquals(builds + 1, host.notifications.actions.size)
            }
        }
    }

    // Cases: CORE-SVC-02, CORE-SVC-03
    @Test
    fun reentrantExitConstructionLeavesNewAttemptOwnedAfterOuterBuildReturnsOrThrows(): Unit = runBlocking {
        for (failOuterBuild in listOf(false, true)) {
            withHost { host ->
                val first = host.attempt()
                val next = host.attempt()
                assertTrue(host.service.enterCaptureForeground(first, requiresMicrophoneType = false))
                val promotions = host.platform.promotions.size
                val failure = IllegalStateException("Superseded waiting Exit construction")
                host.notifications.onNextForegroundBuild = {
                    val reentry = async(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                        host.service.leaveCaptureForeground(first)
                        assertTrue(host.service.enterCaptureForeground(next, requiresMicrophoneType = false))
                    }
                    assertTrue(reentry.isCompleted && !reentry.isCancelled)
                    if (failOuterBuild) throw failure
                }

                if (failOuterBuild) {
                    assertCause(failure, assertFailsWith<IllegalStateException> { host.service.leaveCaptureForeground(first) })
                } else {
                    host.service.leaveCaptureForeground(first)
                }
                assertEquals(
                    listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION),
                    host.platform.promotions.drop(promotions).map { it.types },
                )
                assertTrue(host.controller.handle.isCurrent())
                assertFalse(host.controller.shutdown.isCompleted)
                host.service.updateCaptureNotification(next, active = true)
                assertIs<StreamingModuleNotifications.ForegroundAction.StopStream>(host.notifications.actions.last())
                host.service.leaveCaptureForeground(next)
                assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, host.service.foregroundServiceType)
            }
        }
    }

    // Cases: CORE-SVC-02
    @Test
    fun captureEntrySkipsPromotionWhenConstructionReleasesItsOwner(): Unit = runBlocking {
        for (replaceOwner in listOf(false, true)) {
            withHost { host ->
                val first = host.attempt()
                val next = host.attempt()
                val promotions = host.platform.promotions.size
                var postsAfterReentry = host.posts.posts.size
                var currentTitle = host.notifications.builtTitles.last()
                host.notifications.onNextForegroundBuild = {
                    val reentry = async(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                        host.service.leaveCaptureForeground(first)
                        if (replaceOwner) assertTrue(host.service.enterCaptureForeground(next, requiresMicrophoneType = false))
                        postsAfterReentry = host.posts.posts.size
                        currentTitle = host.notifications.builtTitles.last()
                    }
                    assertTrue(reentry.isCompleted && !reentry.isCancelled)
                }

                assertFalse(host.service.enterCaptureForeground(first, requiresMicrophoneType = true))

                val expectedTypes = buildList {
                    add(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                    if (replaceOwner) add(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                }
                assertEquals(expectedTypes, host.platform.promotions.drop(promotions).map { it.types })
                assertEquals(expectedTypes.last(), host.service.foregroundServiceType)
                assertEquals(postsAfterReentry, host.posts.posts.size)
                val appOps = host.appOps
                val watch = appOps.watches.single { it.listener !in appOps.removals }
                watch.listener.onOpChanged(watch.op, null)
                host.drainRefresh()
                assertEquals(postsAfterReentry + 1, host.posts.posts.size)
                assertEquals(currentTitle, host.posts.posts.last().title)
            }
        }
    }

    // Cases: CORE-SVC-02
    @Test
    fun captureUpdateSkipsStopAndExitPostsWhenConstructionReleasesItsOwner(): Unit = runBlocking {
        for (active in listOf(false, true)) {
            for (replaceOwner in listOf(false, true)) {
                withHost { host ->
                    val first = host.attempt()
                    val next = host.attempt()
                    assertTrue(host.service.enterCaptureForeground(first, requiresMicrophoneType = false))
                    host.service.updateCaptureNotification(first, active = !active)
                    var postsAfterReentry = host.posts.posts.size
                    var currentTitle = host.notifications.builtTitles.last()
                    host.notifications.onNextForegroundBuild = {
                        val reentry = async(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                            host.service.leaveCaptureForeground(first)
                            if (replaceOwner) {
                                assertTrue(host.service.enterCaptureForeground(next, requiresMicrophoneType = false))
                                host.service.updateCaptureNotification(next, active = !active)
                            }
                            postsAfterReentry = host.posts.posts.size
                            currentTitle = host.notifications.builtTitles.last()
                        }
                        assertTrue(reentry.isCompleted && !reentry.isCancelled)
                    }

                    host.service.updateCaptureNotification(first, active)

                    assertEquals(postsAfterReentry, host.posts.posts.size)
                    val appOps = host.appOps
                    val watch = appOps.watches.single { it.listener !in appOps.removals }
                    watch.listener.onOpChanged(watch.op, null)
                    host.drainRefresh()
                    assertEquals(postsAfterReentry + 1, host.posts.posts.size)
                    assertEquals(currentTitle, host.posts.posts.last().title)
                    if (replaceOwner) {
                        host.service.updateCaptureNotification(next, active = !active)
                        assertEquals(postsAfterReentry + 1, host.posts.posts.size)
                        host.service.updateCaptureNotification(next, active)
                        assertEquals(postsAfterReentry + 2, host.posts.posts.size)
                    }
                }
            }
        }
    }

    // Cases: CORE-SVC-02
    @Test
    fun captureUpdateSkipsDuplicateWhenConstructionPostsSamePresentationInline(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            val posts = host.posts.posts.size
            var postedTitle = host.notifications.builtTitles.last()
            host.notifications.onNextForegroundBuild = {
                val reentry = async(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                    host.service.updateCaptureNotification(attempt, active = true)
                    postedTitle = host.notifications.builtTitles.last()
                }
                assertTrue(reentry.isCompleted && !reentry.isCancelled)
            }

            host.service.updateCaptureNotification(attempt, active = true)

            assertEquals(posts + 1, host.posts.posts.size)
            assertEquals(postedTitle, host.posts.posts.last().title)
        }
    }

    // Cases: CORE-SVC-03
    @Test
    @Config(sdk = [29, 34])
    fun ignoredCapturePromotionFailsInstanceAndClosesForegroundAdmission(): Unit = runBlocking {
        withHost { host ->
            val original = host.controller

            @Suppress("DEPRECATION")
            val waitingType = if (Build.VERSION.SDK_INT >= 34) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
            }
            assertEquals(waitingType, host.service.foregroundServiceType)
            val promotions = host.platform.promotions.size
            val attempt = host.attempt()
            host.platform.ignoreTypedForegroundPromotion = true

            assertFailsWith<IllegalStateException> { host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false) }
            val rejected = host.platform.promotions.drop(promotions).single()
            assertEquals(ServiceDescriptor.foregroundSlot.id, rejected.id)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, rejected.types)
            assertEquals(waitingType, host.service.foregroundServiceType)
            assertTrue(original.shutdown.isCompleted)
            assertFalse(original.handle.isCurrent())
            host.scheduler.runCurrent()
            assertEquals(StreamingModuleManager.State.Failed(original.instanceId), host.manager.state.value)

            assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
            host.service.leaveCaptureForeground(attempt)
            assertEquals(promotions + 1, host.platform.promotions.size)
        }
    }

    // Cases: CORE-SVC-03
    @Test
    @Config(sdk = [29, 34])
    fun ignoredWaitingRestorationFailsInstanceAndRetiresCaptureOwnership(): Unit = runBlocking {
        withHost { host ->
            val original = host.controller
            val attempt = host.attempt()
            assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, host.service.foregroundServiceType)
            val promotions = host.platform.promotions.size
            val posts = host.posts.posts.size
            host.platform.ignoreTypedForegroundPromotion = true

            assertFailsWith<IllegalStateException> { host.service.leaveCaptureForeground(attempt) }
            val rejected = host.platform.promotions.drop(promotions).single()

            @Suppress("DEPRECATION")
            val waitingType = if (Build.VERSION.SDK_INT >= 34) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
            }
            assertEquals(ServiceDescriptor.foregroundSlot.id, rejected.id)
            assertEquals(waitingType, rejected.types)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, host.service.foregroundServiceType)
            assertTrue(original.shutdown.isCompleted)
            assertFalse(original.handle.isCurrent())
            host.scheduler.runCurrent()
            assertEquals(StreamingModuleManager.State.Failed(original.instanceId), host.manager.state.value)

            val builds = host.notifications.actions.size
            assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
            host.service.leaveCaptureForeground(attempt)
            assertEquals(builds, host.notifications.actions.size)
            assertEquals(posts, host.posts.posts.size)
            assertEquals(promotions + 1, host.platform.promotions.size)
        }
    }

    // Cases: CORE-SVC-03
    @Test
    fun captureEntryBuildFailurePropagatesAndCallerRollbackAllowsAnotherAttempt(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            val nextAttempt = host.attempt()
            val promotions = host.platform.promotions.size
            val posts = host.posts.posts.size
            val failure = IllegalStateException("Capture foreground content construction")
            host.notifications.buildFailure = failure
            try {
                val thrown = assertFailsWith<IllegalStateException> {
                    host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false)
                }
                assertSame(failure, thrown)
                host.notifications.buildFailure = null
                val buildsAfterFailedEntry = host.notifications.actions.size
                assertFailsWith<IllegalStateException> {
                    host.service.enterCaptureForeground(nextAttempt, requiresMicrophoneType = false)
                }
                assertEquals(buildsAfterFailedEntry, host.notifications.actions.size)
                assertEquals(promotions, host.platform.promotions.size)
                assertEquals(posts, host.posts.posts.size)
                assertTrue(host.controller.handle.isCurrent())
                assertFalse(host.controller.shutdown.isCompleted)
            } finally {
                host.notifications.buildFailure = null
                host.service.leaveCaptureForeground(attempt)
            }

            assertTrue(host.service.enterCaptureForeground(nextAttempt, requiresMicrophoneType = false))
            host.service.leaveCaptureForeground(nextAttempt)
        }
    }

    // Cases: CORE-SVC-03
    @Test
    fun contentBuildFailureDoesNotCloseAdmissionAndSamePresentationCanBeRetried(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false)
            val posts = host.posts.posts.size
            val failure = IllegalStateException("Content construction")
            host.notifications.buildFailure = failure
            assertCause(failure, assertFailsWith<IllegalStateException> { host.service.updateCaptureNotification(attempt, active = true) })
            assertEquals(posts, host.posts.posts.size)
            assertTrue(host.controller.handle.isCurrent())
            assertFalse(host.controller.shutdown.isCompleted)
            host.notifications.buildFailure = null
            host.service.updateCaptureNotification(attempt, active = true)
            assertEquals(posts + 1, host.posts.posts.size)
            assertIs<StreamingModuleNotifications.ForegroundAction.StopStream>(host.notifications.actions.last())
        }
    }

    // Cases: CORE-SVC-03
    @Test
    fun contentPostingFailureClosesAdmissionReportsFailureAndPreservesPlatformCause(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false)
            val failure = IllegalStateException("Content posting")
            host.posts.postFailure = failure // Initial foreground promotion has already posted.
            assertCause(failure, assertFailsWith<IllegalStateException> { host.service.updateCaptureNotification(attempt, active = true) })
            assertTrue(host.controller.shutdown.isCompleted)
            assertFalse(host.controller.handle.isCurrent())
            assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
            val posts = host.posts.posts.size
            host.posts.postFailure = null
            host.service.updateCaptureNotification(attempt, active = true)
            assertEquals(posts, host.posts.posts.size)
        }
    }

    // Cases: CORE-SVC-04
    @Test
    @Config(sdk = [32, 33])
    fun notificationPermissionWatchIsRegisteredAndRemovedOnlyFromApi33() {
        withHost { host ->
            if (Build.VERSION.SDK_INT >= 33) {
                val watch = host.appOps.watches.single()
                assertEquals("android:post_notification", watch.op)
                assertEquals(host.service.packageName, watch.packageName)
                host.destroy()
                assertEquals(listOf(watch.listener), host.appOps.removals)
            } else {
                assertTrue(host.appOps.watches.isEmpty())
                host.destroy()
                assertTrue(host.appOps.removals.isEmpty())
            }
        }
    }

    // Cases: CORE-SVC-04
    @Test
    fun permissionCallbacksFilterPackageAndChannelAndRepostCurrentContentWithoutRebuilding(): Unit = runBlocking {
        withHost { host ->
            var posts = host.posts.posts.size
            host.appOps.emit("another.package")
            host.drainRefresh()
            assertEquals(posts, host.posts.posts.size)
            assertTrue(host.notifications.channelChecks.isEmpty())
            host.appOps.emit(host.service.packageName)
            assertEquals(posts, host.posts.posts.size) // Listener only enqueues Main work.
            host.drainRefresh()
            assertEquals(++posts, host.posts.posts.size)
            assertEquals(host.notifications.builtTitles.first(), host.posts.posts.last().title)
            val attempt = host.attempt()
            host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false)
            host.service.updateCaptureNotification(attempt, active = true)
            posts = host.posts.posts.size
            val builds = host.notifications.builtTitles.size
            host.appOps.emit(null)
            host.drainRefresh()
            assertEquals(++posts, host.posts.posts.size)
            assertEquals(host.notifications.builtTitles.last(), host.posts.posts.last().title)
            assertEquals(417, host.posts.posts.last().id)
            assertEquals(builds, host.notifications.builtTitles.size)
            host.notifications.enabled = false
            host.appOps.emit(host.service.packageName)
            host.drainRefresh()
            assertEquals(posts, host.posts.posts.size)
            assertEquals(List(3) { StreamingModuleNotifications.Channel.Streaming }, host.notifications.channelChecks)
        }
    }

    // Cases: CORE-SVC-04
    @Test
    fun permissionRefreshSkipsClosedAdmission() {
        withHost { host ->
            val posts = host.posts.posts.size
            host.service.closeForegroundAdmission()
            host.appOps.emit(host.service.packageName)
            host.drainRefresh()
            assertEquals(posts, host.posts.posts.size)
            assertTrue(host.notifications.channelChecks.isEmpty())
        }
    }

    // Cases: CORE-SVC-04
    @Test
    fun permissionRefreshSkipsStaleInstance() {
        withHost { host ->
            val posts = host.posts.posts.size
            host.manager.exit()
            assertFalse(host.controller.handle.isCurrent())
            host.appOps.emit(host.service.packageName)
            host.drainRefresh()
            assertEquals(posts, host.posts.posts.size)
            assertTrue(host.notifications.channelChecks.isEmpty())
        }
    }

    // Cases: CORE-SVC-04
    @Test
    fun permissionRefreshSkipsPostWhenProviderClosesForegroundAdmission() {
        withHost { host ->
            val posts = host.posts.posts.size
            host.notifications.onNextStreamingChannelCheck = { host.service.closeForegroundAdmission() }

            host.appOps.emit(null)
            host.drainRefresh()

            assertEquals(listOf(StreamingModuleNotifications.Channel.Streaming), host.notifications.channelChecks)
            assertEquals(posts, host.posts.posts.size)
            assertTrue(host.controller.handle.isCurrent())
        }
    }

    // Cases: CORE-SVC-04
    @Test
    fun permissionRefreshSkipsPostWhenProviderExitsCurrentInstance() {
        withHost { host ->
            val original = host.controller
            val posts = host.posts.posts.size
            host.notifications.onNextStreamingChannelCheck = { assertTrue(host.manager.exit(original.instanceId)) }

            host.appOps.emit(null)
            host.drainRefresh()

            assertEquals(listOf(StreamingModuleNotifications.Channel.Streaming), host.notifications.channelChecks)
            assertFalse(original.handle.isCurrent())
            assertEquals(posts, host.posts.posts.size)
        }
    }

    // Cases: CORE-SVC-04
    @Test
    fun permissionRefreshPostsLatestContentWhenProviderPublishesStopInline(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            val posts = host.posts.posts.size
            val builds = host.notifications.builtTitles.size
            host.notifications.onNextStreamingChannelCheck = {
                val update = async(start = CoroutineStart.UNDISPATCHED) {
                    host.service.updateCaptureNotification(attempt, active = true)
                }
                assertTrue(update.isCompleted)
                assertFalse(update.isCancelled)
            }

            host.appOps.emit(null)
            host.drainRefresh()

            assertEquals(listOf(StreamingModuleNotifications.Channel.Streaming), host.notifications.channelChecks)
            assertEquals(builds + 1, host.notifications.builtTitles.size)
            assertIs<StreamingModuleNotifications.ForegroundAction.StopStream>(host.notifications.actions.last())
            val stopPost = ServiceNotificationShadow.Post(ServiceDescriptor.foregroundSlot.id, host.notifications.builtTitles.last())
            assertEquals(listOf(stopPost, stopPost), host.posts.posts.drop(posts))
        }
    }

    // Cases: CORE-SVC-04
    @Test
    fun destructionRemovesQueuedRefreshAndLateCallbackCannotRepost() {
        withHost { host ->
            host.drainRefresh()
            val looper = shadowOf(Looper.getMainLooper())
            val posts = host.posts.posts.size
            var queueIdleInCallback = false
            // ServiceController.destroy() drains Main after the destruction callback returns.
            host.controller.onDestroyed = { queueIdleInCallback = looper.isIdle }
            assertTrue(looper.isIdle)
            host.appOps.emit(host.service.packageName)
            assertFalse(looper.isIdle)
            host.destroy()
            assertTrue(queueIdleInCallback)
            host.appOps.emit(null) // Supplied late delivery of the original callback.
            host.drainRefresh()
            assertEquals(posts, host.posts.posts.size)
            assertTrue(host.notifications.channelChecks.isEmpty())
            assertTrue(host.controller.destroyed.isCompleted)
        }
    }

    // Cases: CORE-SVC-04
    @Test
    fun registrationFailureIsBestEffortAndDoesNotBlockForegroundOrControllerStartup() {
        ServiceAppOpsShadow.watchFailure = IllegalStateException("Watch registration")
        try {
            withHost { host ->
                assertEquals(1, host.appOps.watches.size)
                assertTrue(host.controller.started)
                assertTrue(host.controller.handle.isCurrent())
                assertFalse(host.controller.shutdown.isCompleted)
                assertEquals(1, host.platform.promotions.size)
            }
        } finally {
            ServiceAppOpsShadow.watchFailure = null
        }
    }

    @Test
    fun serviceCreationFailureStillDestroysServiceClosesManagerAndRestoresFactory() {
        val failure = AssertionError("Service creation failed during watch registration")
        val previousFactory = CoreServiceHost.factory
        val host = ServiceTestHost(temporaryFolder.newFolder())
        ServiceAppOpsShadow.watchFailure = failure
        try {
            assertCause(failure, assertFails {
                host.withService { error("Service startup unexpectedly succeeded") }
            })

            val watch = host.appOps.watches.single()
            assertSame(watch.listener, host.appOps.removals.single())
            assertEquals(StreamingModuleManager.State.Closed, host.manager.state.value)
            assertSame(previousFactory, CoreServiceHost.factory)
        } finally {
            ServiceAppOpsShadow.watchFailure = null
        }
    }

    // Cases: CORE-SVC-04, CORE-SVC-05
    @Test
    fun unregistrationFailureStillRemovesQueuedRefreshNotifiesControllerAndCompletesReceipt(): Unit = runBlocking {
        withHost { host ->
            host.drainRefresh()
            val receipt = async(start = CoroutineStart.UNDISPATCHED) { host.service.stopAndAwaitDestruction() }
            host.appOps.unwatchFailure = IllegalStateException("Watch removal")
            val looper = shadowOf(Looper.getMainLooper())
            var queueIdleInCallback = false
            host.controller.onDestroyed = { queueIdleInCallback = looper.isIdle }
            assertTrue(looper.isIdle)
            host.appOps.emit(host.service.packageName)
            assertFalse(looper.isIdle)
            host.destroy()
            assertTrue(queueIdleInCallback)
            assertTrue(host.controller.destroyed.isCompleted)
            assertTrue(withTimeout(5.seconds) { receipt.await() })
        }
    }

    // Cases: CORE-SVC-04
    @Test
    fun refreshProviderAndPostingFailuresRemainBestEffortAndLaterRefreshCanSucceed() {
        withHost { host ->
            var posts = host.posts.posts.size
            host.notifications.availabilityFailure = IllegalStateException("Channel lookup")
            host.appOps.emit(null)
            host.drainRefresh()
            assertEquals(posts, host.posts.posts.size)
            assertTrue(host.controller.handle.isCurrent())
            assertFalse(host.controller.shutdown.isCompleted)
            host.notifications.availabilityFailure = null
            host.posts.postFailure = IllegalStateException("Refresh posting")
            host.appOps.emit(null)
            host.drainRefresh()
            assertEquals(++posts, host.posts.posts.size)
            assertTrue(host.controller.handle.isCurrent())
            assertFalse(host.controller.shutdown.isCompleted)
            host.posts.postFailure = null
            host.notifications.onNextStreamingChannelCheck = { throw IOException("Channel lookup") }
            host.appOps.emit(null)
            host.drainRefresh()
            assertEquals(posts, host.posts.posts.size)
            assertTrue(host.controller.handle.isCurrent())
            assertFalse(host.controller.shutdown.isCompleted)
            host.appOps.emit(null)
            host.drainRefresh()
            assertEquals(++posts, host.posts.posts.size)
            assertEquals(host.notifications.builtTitles.single(), host.posts.posts.last().title)
        }
    }

    // Cases: CORE-SVC-05
    @Test
    fun workerStopRequestDispatchesToMainAndReceiptWaitsForDestruction(): Unit = runBlocking {
        val testScope = this
        withHost { host ->
            val receipt = withTimeout(5.seconds) {
                withContext(Dispatchers.Default) {
                    // Return after the worker call has run to its first suspension.
                    testScope.async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        host.service.stopAndAwaitDestruction()
                    }
                }
            }
            assertFalse(host.platform.isStoppedBySelf)
            assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(host.platform.isStoppedBySelf)
            assertFalse(host.destroyed)
            assertFalse(host.controller.destroyed.isCompleted)
            assertFalse(receipt.isCompleted)
            assertTrue(host.platform.isLastForegroundNotificationAttached)
            host.destroy()
            assertTrue(withTimeout(5.seconds) { receipt.await() })
            assertFalse(host.platform.isLastForegroundNotificationAttached)
            assertTrue(host.controller.destroyed.isCompleted)
            assertFalse(host.controller.cleanup.isCompleted) // Separate supplied Controller-cleanup input.
        }
    }

    // Cases: CORE-SVC-05
    @Test
    fun independentlyQueuedDestructionRunsBeforePendingWorkerStop(): Unit = runBlocking {
        data class DestructionObservation(
            val stopEvents: List<String>,
            val receiptCompleted: Boolean,
            val cleanupCompleted: Boolean,
        )

        val testScope = this
        withHost { host ->
            val original = host.controller
            val main = Looper.getMainLooper()
            val looper = shadowOf(main)
            looper.idle()
            assertTrue(Handler(main).post { host.destroy() })
            val receipt = withTimeout(5.seconds) {
                withContext(Dispatchers.Default) {
                    testScope.async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        host.service.stopAndAwaitDestruction()
                    }
                }
            }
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

            // Drain Main before asserting so a failed check cannot strand the worker's queued continuation.
            try {
                looper.idle()
                withTimeout(5.seconds) { receipt.join() }
            } finally {
                if (!receipt.isCompleted) {
                    receipt.cancel()
                    looper.idle()
                }
            }

            assertFalse(destroyedBeforeDrain)
            assertFalse(receiptCompletedBeforeDrain)
            assertTrue(stopEventsBeforeDrain.isEmpty())
            assertFalse(captureAdmissionBeforeDrain.getOrThrow())
            assertEquals(listOf(DestructionObservation(emptyList(), receiptCompleted = false, cleanupCompleted = false)), observations)
            assertTrue(original.destroyed.isCompleted)
            assertTrue(host.platform.events.isEmpty())
            assertFalse(host.platform.isStoppedBySelf)
            assertFalse(original.cleanup.isCompleted)
            assertFalse(receipt.await())
        }
    }

    // Cases: CORE-SVC-05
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

    // Cases: CORE-SVC-05
    @Test
    fun unexpectedDestructionNotifiesOriginalControllerAndLaterStopReceiptIsFalse(): Unit = runBlocking {
        for (confirmed in listOf(false, true)) {
            withHost { host ->
                val attempt = host.attempt()
                host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false)
                if (confirmed) host.service.updateCaptureNotification(attempt, active = true)
                val builds = host.notifications.actions.size
                val posts = host.posts.posts.size
                val promotions = host.platform.promotions.size
                var callbacks = 0
                host.controller.onDestroyed = {
                    callbacks++
                    assertFalse(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
                    val reentrant = async(start = CoroutineStart.UNDISPATCHED) {
                        host.service.updateCaptureNotification(attempt, active = false)
                        host.service.updateCaptureNotification(attempt, active = true)
                        host.service.leaveCaptureForeground(attempt)
                        host.service.leaveCaptureForeground(attempt)
                    }
                    assertTrue(reentrant.isCompleted)
                    assertFalse(reentrant.isCancelled)
                    assertEquals(builds, host.notifications.actions.size)
                    assertEquals(posts, host.posts.posts.size)
                    assertEquals(promotions, host.platform.promotions.size)
                }
                host.destroy()
                assertEquals(1, callbacks)
                assertTrue(host.controller.destroyed.isCompleted)
                assertFalse(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
                host.service.updateCaptureNotification(attempt, active = false)
                host.service.updateCaptureNotification(attempt, active = true)
                host.service.leaveCaptureForeground(attempt)
                host.service.leaveCaptureForeground(attempt)
                assertEquals(builds, host.notifications.actions.size)
                assertEquals(posts, host.posts.posts.size)
                assertEquals(promotions, host.platform.promotions.size)
                assertFalse(withTimeout(5.seconds) { host.service.stopAndAwaitDestruction() })
                assertTrue(host.platform.events.isEmpty()) // No stop request can precede an already completed destruction.
                assertFalse(host.controller.shutdown.isCompleted) // The callback's policy belongs to the module.
                assertFalse(host.controller.cleanup.isCompleted)
            }
        }
    }

    // Cases: CORE-SVC-05
    @Test
    fun destructionRetiresCapturePresentationBeforeControllerCallbackAndCompletesReceiptAfterward(): Unit = runBlocking {
        for (confirmed in listOf(false, true)) {
            withHost { host ->
                val attempt = host.attempt()
                host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false)
                if (confirmed) host.service.updateCaptureNotification(attempt, active = true)
                val builds = host.notifications.actions.size
                val posts = host.posts.posts.size
                val promotions = host.platform.promotions.size
                val receipt = async(start = CoroutineStart.UNDISPATCHED) { host.service.stopAndAwaitDestruction() }
                assertFalse(receipt.isCompleted)
                host.controller.onDestroyed = {
                    assertFalse(receipt.isCompleted)
                    val reentrant = async(start = CoroutineStart.UNDISPATCHED) {
                        host.service.updateCaptureNotification(attempt, active = false)
                        host.service.updateCaptureNotification(attempt, active = true)
                        host.service.leaveCaptureForeground(attempt)
                        host.service.leaveCaptureForeground(attempt)
                    }
                    assertTrue(reentrant.isCompleted)
                    assertFalse(reentrant.isCancelled)
                    assertFalse(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
                    assertEquals(builds, host.notifications.actions.size)
                    assertEquals(posts, host.posts.posts.size)
                    assertEquals(promotions, host.platform.promotions.size)
                    assertFalse(receipt.isCompleted)
                    assertFalse(host.controller.cleanup.isCompleted)
                }
                host.destroy()
                assertTrue(withTimeout(5.seconds) { receipt.await() })
                assertTrue(host.controller.destroyed.isCompleted)
                assertFalse(host.controller.cleanup.isCompleted)
            }
        }
    }

    // Cases: CORE-SVC-05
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

    // Cases: CORE-SVC-05
    @Test
    fun cancellingTheOnlyStopCallerEndsItsWaitWithoutPretendingServiceWasDestroyed(): Unit = runBlocking {
        withHost { host ->
            val receipt = async(start = CoroutineStart.UNDISPATCHED) { host.service.stopAndAwaitDestruction() }
            assertTrue(host.platform.isStoppedBySelf)
            assertFalse(receipt.isCompleted)
            receipt.cancelAndJoin()
            assertTrue(receipt.isCancelled)
            assertFalse(host.controller.destroyed.isCompleted)
            assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
            host.destroy()
            assertTrue(host.controller.destroyed.isCompleted)
        }
    }

    // Cases: CORE-SVC-05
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

    // Cases: CORE-SVC-05
    @Test
    fun cancellingWorkerBeforeMainRunsStillAttemptsStopBeforeThrowingCancellation(): Unit = runBlocking {
        val testScope = this
        withHost { host ->
            val looper = shadowOf(Looper.getMainLooper())
            val stopEventsAtCancellation = CompletableDeferred<List<String>>()
            var pendingCaller: Job? = null
            try {
                val caller = withTimeout(5.seconds) {
                    withContext(Dispatchers.Default) {
                        // Start on the worker and return only after the Main continuation is queued.
                        testScope.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                            assertFailsWith<CancellationException> { host.service.stopAndAwaitDestruction() }
                            stopEventsAtCancellation.complete(host.platform.events.toList())
                        }.also { pendingCaller = it }
                    }
                }
                assertTrue(host.platform.events.isEmpty())
                assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))

                caller.cancel()
                assertFalse(caller.isCompleted)
                looper.idle()

                withTimeout(5.seconds) { caller.join() }
                assertEquals(listOf("stop"), withTimeout(5.seconds) { stopEventsAtCancellation.await() })
                assertEquals(listOf("stop"), host.platform.events)
                assertFalse(host.destroyed)
            } finally {
                pendingCaller?.cancel()
                looper.idle()
            }
        }
    }

    // Cases: CORE-SVC-05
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

    // Cases: CORE-SVC-05
    // Defensive callback fault; a conforming controller closes admission promptly.
    @Test
    fun throwingControllerDestructionCallbackStillCompletesServiceReceipt(): Unit = runBlocking {
        withHost { host ->
            val failure = IllegalStateException("Controller destruction callback")
            val receipt = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                host.service.stopAndAwaitDestruction()
            }
            try {
                var receiptCompletedInCallback: Boolean? = null
                host.controller.onDestroyed = {
                    receiptCompletedInCallback = receipt.isCompleted
                    throw failure
                }

                host.destroy()
                assertEquals(false, receiptCompletedInCallback)
                assertTrue(withTimeout(5.seconds) { receipt.await() })
                assertTrue(host.controller.destroyed.isCompleted)
                assertFalse(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
            } finally {
                if (!receipt.isCompleted) {
                    receipt.cancel()
                    shadowOf(Looper.getMainLooper()).idle()
                }
            }
        }
    }

    // Cases: CORE-SVC-05
    // Defensive callback fault before the controller can report failure or request shutdown.
    @Test
    fun throwingControllerCallbackDuringUnexpectedDestructionFailsInstanceAndRequestsShutdown(): Unit = runBlocking {
        withHost { host ->
            val original = host.controller
            original.onDestroyed = { throw CancellationException("Controller destruction callback") }

            host.destroy()

            assertTrue(original.destroyed.isCompleted)
            assertFalse(original.handle.isCurrent())
            assertTrue(original.shutdown.isCompleted)
            host.scheduler.runCurrent()
            assertEquals(StreamingModuleManager.State.Failed(original.instanceId), host.manager.state.value)
            assertFalse(withTimeout(5.seconds) { host.service.stopAndAwaitDestruction() })
            assertTrue(host.platform.events.isEmpty())
        }
    }

    // Cases: CORE-SVC-06
    // Supplied callbacks qualify defensive response, not Android's natural timeout enforcement.
    @Test
    @Config(sdk = [34, 35])
    fun timeoutRequestsPlatformStopBeforeControllerShutdownAndMakesReceiptFalse() = timeoutHistory(stopFails = false)

    // Cases: CORE-SVC-06
    @Test
    fun throwingTimeoutStopStillRequestsOriginalControllerShutdownAndMakesReceiptFalse() = timeoutHistory(stopFails = true)

    private fun timeoutHistory(stopFails: Boolean) = runBlocking {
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
            assertTrue(host.controller.shutdown.isCompleted)
            assertFalse(host.controller.handle.isCurrent())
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

    private fun assertCause(expected: Throwable, actual: Throwable?) {
        assertNotNull(actual)
        assertTrue(generateSequence(actual) { it.cause }.any { it === expected })
    }
}
