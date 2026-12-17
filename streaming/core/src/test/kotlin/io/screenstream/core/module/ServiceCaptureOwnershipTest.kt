package io.screenstream.core.module

import android.content.pm.ServiceInfo
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.StreamingModuleManager
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    shadows = [ServicePlatformShadow::class, ServiceNotificationShadow::class, ServiceAppOpsShadow::class],
)
@LooperMode(LooperMode.Mode.PAUSED)
internal class ServiceCaptureOwnershipTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun exactOwnerRejectsOverlapAndIgnoresOtherAttemptReleaseAndPresentation(): Unit = runBlocking {
        withHost { host ->
            val first = host.attempt()
            val other = host.attempt()
            assertTrue(host.service.enterCaptureForeground(first, requiresMicrophoneType = false))
            val before = host.foregroundEffectCounts()
            val foreign = first.copy(instanceId = StreamingModule.InstanceId(first.instanceId.moduleId))
            assertFailsWith<IllegalStateException> { host.service.enterCaptureForeground(first, requiresMicrophoneType = false) }
            assertFailsWith<IllegalStateException> { host.service.enterCaptureForeground(other, requiresMicrophoneType = false) }
            assertFalse(host.service.enterCaptureForeground(foreign, requiresMicrophoneType = false))
            for (stale in listOf(other, foreign)) {
                host.service.leaveCaptureForeground(stale)
                host.service.updateCaptureNotification(stale, showStopAction = true)
            }
            assertEquals(before, host.foregroundEffectCounts())
            val delivered = host.posts.successful.size
            host.service.updateCaptureNotification(first.copy(), showStopAction = true)
            assertEquals(delivered + 1, host.posts.successful.size)
            assertIs<StreamingModuleNotifications.ForegroundAction.StopStream>(host.lastPostedAction())
            host.service.leaveCaptureForeground(first.copy())
            val released = host.foregroundEffectCounts()
            host.service.leaveCaptureForeground(first)
            assertEquals(released, host.foregroundEffectCounts())
            assertTrue(host.service.enterCaptureForeground(other, requiresMicrophoneType = false))
            host.service.updateCaptureNotification(other, showStopAction = true)
            val nextStop = assertIs<StreamingModuleNotifications.ForegroundAction.StopStream>(host.lastPostedAction())
            assertSame(host.notifications.buildAttempts.last(), nextStop)
            nextStop.pendingIntent.send()
            host.drainMain()
            assertEquals(listOf(other to true), host.controller.stopRequests)
            assertEquals(host.notifications.builtTitles.last(), host.posts.attempts.last().title)
            host.service.leaveCaptureForeground(other)
            host.service.closeForegroundAdmission()
            assertFalse(host.service.enterCaptureForeground(first, requiresMicrophoneType = false))
        }
    }

    @Test
    fun rollbackBeforePromotionAndWrongInstancePromotionHaveNoEffects(): Unit = runBlocking {
        withHost { host ->
            val wrong = StreamingModule.CaptureAttemptId(StreamingModule.InstanceId(host.controller.instanceId.moduleId))
            assertFalse(host.service.enterCaptureForeground(wrong, requiresMicrophoneType = true))
            val foreign = host.controller.instanceId.copy(moduleId = StreamingModule.Id("another"))
            assertFalse(host.service.enterCaptureForeground(StreamingModule.CaptureAttemptId(foreign), requiresMicrophoneType = true))
            host.service.updateCaptureNotification(host.attempt(), showStopAction = true)
            host.service.leaveCaptureForeground(host.attempt())
            assertEquals(1, host.platform.promotionAttempts.size)
            assertEquals(1, host.notifications.builtTitles.size)
            assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(host.notifications.buildAttempts.single())
            assertFalse(host.platform.isForegroundStopped)
        }
    }

    @Test
    fun closedForegroundAdmissionSkipsConstruction() = checkClosedAdmission(exit = false)

    @Test
    fun revokedInstanceSkipsConstruction() = checkClosedAdmission(exit = true)

    private fun checkClosedAdmission(exit: Boolean): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            val before = host.foregroundEffectCounts()
            if (exit) assertTrue(host.manager.exit()) else repeat(2) { host.service.closeForegroundAdmission() }
            host.notifications.buildFailure = IllegalStateException("Construction must not start")

            assertFalse(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            host.service.updateCaptureNotification(attempt, showStopAction = true)
            repeat(2) { host.service.leaveCaptureForeground(attempt) }
            host.appOps.emit(null)
            host.drainMain()

            assertEquals(before, host.foregroundEffectCounts())
            assertTrue(host.platform.isLastForegroundNotificationAttached)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, host.service.foregroundServiceType)
            assertEquals(!exit, host.controller.handle.isAdmitted())
            assertEquals(exit, host.controller.shutdownRequested.isCompleted)
        }
    }

    @Test
    fun alreadyCancelledReleaseIgnoresAnotherAttemptAndRestoresWaitingForItsOwner(): Unit = runBlocking {
        withHost { host ->
            val owner = host.attempt()
            val next = host.attempt()
            assertTrue(host.service.enterCaptureForeground(owner, requiresMicrophoneType = false))
            val promotions = host.platform.promotionAttempts.size
            val builds = host.notifications.buildAttempts.size

            val wrongCaller = launch(start = CoroutineStart.UNDISPATCHED) {
                currentCoroutineContext().cancel()
                host.service.leaveCaptureForeground(next)
            }
            withTimeout(5.seconds) { wrongCaller.join() }
            assertEquals(builds, host.notifications.buildAttempts.size)
            assertEquals(promotions, host.platform.promotionAttempts.size)

            val ownerCaller = launch(start = CoroutineStart.UNDISPATCHED) {
                currentCoroutineContext().cancel()
                host.service.leaveCaptureForeground(owner)
            }
            withTimeout(5.seconds) { ownerCaller.join() }
            assertTrue(ownerCaller.isCancelled)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, host.platform.promotionAttempts.drop(promotions).single().types)
            assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(host.notifications.buildAttempts.last())
            assertTrue(host.service.enterCaptureForeground(next, requiresMicrophoneType = false))
            host.service.leaveCaptureForeground(next)
        }
    }

    @Test
    fun cancelledQueuedReleaseRestoresWaiting() = checkQueuedRelease(exitBeforeMain = false)

    @Test
    fun exitBeforeCancelledQueuedReleaseSkipsConstruction() = checkQueuedRelease(exitBeforeMain = true)

    private fun checkQueuedRelease(exitBeforeMain: Boolean): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            val promotions = host.platform.promotionAttempts.size
            val builds = host.notifications.buildAttempts.size
            host.withQueuedWorker({ host.service.leaveCaptureForeground(attempt) }) { caller ->
                assertEquals(promotions, host.platform.promotionAttempts.size)
                assertEquals(builds, host.notifications.buildAttempts.size)
                if (exitBeforeMain) host.manager.exit()
                caller.cancel()
                assertFalse(caller.isCompleted)
                host.drainMain()
                withTimeout(5.seconds) { caller.join() }

                assertTrue(caller.isCancelled)
                if (exitBeforeMain) {
                    assertEquals(promotions, host.platform.promotionAttempts.size)
                    host.service.leaveCaptureForeground(attempt)
                    assertEquals(builds, host.notifications.buildAttempts.size)
                } else {
                    assertEquals(builds + 1, host.notifications.buildAttempts.size)
                    assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, host.platform.promotionAttempts.drop(promotions).single().types)
                    val next = host.attempt()
                    assertTrue(host.service.enterCaptureForeground(next, requiresMicrophoneType = false))
                    host.service.leaveCaptureForeground(next)
                }
            }
        }
    }

    @Test
    fun queuedUpdatePostsOnMainForTheOwner() = checkQueuedUpdate()

    @Test
    fun queuedUpdateSkipsARevokedInstance() = checkQueuedUpdate { host, _ -> assertTrue(host.manager.exit()) }

    @Test
    fun queuedUpdateCannotReplaceTheNextOwnersContent() = checkQueuedUpdate { host, previous ->
        host.service.leaveCaptureForeground(previous)
        assertTrue(host.service.enterCaptureForeground(host.attempt(), requiresMicrophoneType = false))
    }

    private fun checkQueuedUpdate(
        invalidate: (suspend (ServiceTestHost, StreamingModule.CaptureAttemptId) -> Unit)? = null,
    ): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            val before = host.foregroundEffectCounts()
            host.withQueuedWorker({ host.service.updateCaptureNotification(attempt, showStopAction = true) }) { worker ->
                assertFalse(worker.isCompleted)
                assertEquals(before, host.foregroundEffectCounts())
                invalidate?.invoke(host, attempt)
                val queued = host.foregroundEffectCounts()
                val posts = host.posts.successful.size
                host.drainMain()
                withTimeout(5.seconds) { worker.await() }
                if (invalidate == null) {
                    assertEquals(posts + 1, host.posts.successful.size)
                    assertEquals(true, host.posts.postOnMain)
                    assertIs<StreamingModuleNotifications.ForegroundAction.StopStream>(host.lastPostedAction())
                } else assertEquals(queued, host.foregroundEffectCounts())
            }
        }
    }

    private enum class Operation { Enter, Update, Release }

    @Test
    fun enterSkipsPlatformCallOnClosureDuringConstruction() =
        checkRevokedBuild(Operation.Enter, exit = false, throwAfter = false)

    @Test
    fun enterPropagatesBuildFailureOnClosureDuringConstruction() =
        checkRevokedBuild(Operation.Enter, exit = false, throwAfter = true)

    @Test
    fun enterSkipsPlatformCallOnExitDuringConstruction() =
        checkRevokedBuild(Operation.Enter, exit = true, throwAfter = false)

    @Test
    fun enterPropagatesBuildFailureOnExitDuringConstruction() =
        checkRevokedBuild(Operation.Enter, exit = true, throwAfter = true)

    @Test
    fun updateSkipsPlatformCallOnClosureDuringConstruction() =
        checkRevokedBuild(Operation.Update, exit = false, throwAfter = false)

    @Test
    fun updatePropagatesBuildFailureOnClosureDuringConstruction() =
        checkRevokedBuild(Operation.Update, exit = false, throwAfter = true)

    @Test
    fun updateSkipsPlatformCallOnExitDuringConstruction() =
        checkRevokedBuild(Operation.Update, exit = true, throwAfter = false)

    @Test
    fun updatePropagatesBuildFailureOnExitDuringConstruction() =
        checkRevokedBuild(Operation.Update, exit = true, throwAfter = true)

    @Test
    fun releaseSkipsPlatformCallOnClosureDuringConstruction() =
        checkRevokedBuild(Operation.Release, exit = false, throwAfter = false)

    @Test
    fun releasePropagatesBuildFailureOnClosureDuringConstruction() =
        checkRevokedBuild(Operation.Release, exit = false, throwAfter = true)

    @Test
    fun releaseSkipsPlatformCallOnExitDuringConstruction() =
        checkRevokedBuild(Operation.Release, exit = true, throwAfter = false)

    @Test
    fun releasePropagatesBuildFailureOnExitDuringConstruction() =
        checkRevokedBuild(Operation.Release, exit = true, throwAfter = true)

    private fun checkRevokedBuild(operation: Operation, exit: Boolean, throwAfter: Boolean): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            if (operation != Operation.Enter) assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            val promotions = host.platform.promotionAttempts.size
            val posts = host.posts.attempts.size
            val builds = host.notifications.buildAttempts.size
            val failure = IllegalStateException("Construction interrupted")
            var revoked = false
            host.notifications.onNextForegroundBuild = {
                revoked = if (exit) {
                    host.manager.exit()
                } else {
                    host.service.closeForegroundAdmission()
                    true
                }
                if (throwAfter) throw failure
            }
            val result = runCatching {
                when (operation) {
                    Operation.Enter -> assertFalse(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
                    Operation.Update -> host.service.updateCaptureNotification(attempt, showStopAction = true)
                    Operation.Release -> host.service.leaveCaptureForeground(attempt)
                }
            }
            if (throwAfter) assertCause(failure, result.exceptionOrNull()) else result.getOrThrow()
            assertTrue(revoked)
            host.service.leaveCaptureForeground(attempt)
            host.scheduler.runCurrent()
            assertEquals(promotions, host.platform.promotionAttempts.size)
            assertEquals(posts, host.posts.attempts.size)
            assertEquals(builds + 1, host.notifications.buildAttempts.size)
            assertEquals(!exit, host.controller.handle.isAdmitted())
            assertEquals(exit, host.controller.shutdownRequested.isCompleted)
            if (exit) assertEquals(StreamingModuleManager.State.Closing, host.manager.state.value)
            else assertIs<StreamingModuleManager.State.Running>(host.manager.state.value)
        }
    }

    @Test
    fun nestedReleasePreservesNewOwner() = checkNestedRelease(failOuterBuild = false)

    @Test
    fun failedOuterReleasePreservesNewOwner() = checkNestedRelease(failOuterBuild = true)

    private fun checkNestedRelease(failOuterBuild: Boolean): Unit = runBlocking {
        withHost { host ->
            val first = host.attempt()
            val next = host.attempt()
            assertTrue(host.service.enterCaptureForeground(first, requiresMicrophoneType = false))
            val promotions = host.platform.promotionAttempts.size
            val failure = IllegalStateException("Superseded waiting Exit construction")
            var postsAfterTakeover = 0
            lateinit var nestedStop: ServiceNotificationShadow.Post
            host.notifications.onNextForegroundBuild = {
                val reentry = async(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                    host.service.leaveCaptureForeground(first)
                    assertTrue(host.service.enterCaptureForeground(next, requiresMicrophoneType = false))
                    assertEquals(promotions + 2, host.platform.promotionAttempts.size)
                    val delivered = host.posts.successful.size
                    host.service.updateCaptureNotification(next, showStopAction = true)
                    nestedStop = host.posts.successful.drop(delivered).single()
                    assertIs<StreamingModuleNotifications.ForegroundAction.StopStream>(host.lastPostedAction())
                    postsAfterTakeover = host.posts.attempts.size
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
                host.platform.promotionAttempts.drop(promotions).map { it.types },
            )
            assertTrue(host.controller.handle.isAdmitted())
            assertFalse(host.controller.shutdownRequested.isCompleted)
            assertEquals(postsAfterTakeover, host.posts.attempts.size)
            val beforeDuplicate = host.foregroundEffectCounts()
            host.service.updateCaptureNotification(next, showStopAction = true)
            assertEquals(beforeDuplicate, host.foregroundEffectCounts())

            val delivered = host.posts.successful.size
            host.appOps.emit(null)
            host.drainMain()
            assertEquals(listOf(nestedStop), host.posts.successful.drop(delivered))
            host.service.updateCaptureNotification(next, showStopAction = false)
            assertEquals(delivered + 2, host.posts.successful.size)
            assertIs<StreamingModuleNotifications.ForegroundAction.Exit>(host.lastPostedAction())
            host.service.leaveCaptureForeground(next)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, host.service.foregroundServiceType)
        }
    }

    @Test
    fun entryAbortedByReleaseKeepsWaitingContent() = checkStaleEntry(replaceOwner = false)

    @Test
    fun entryAbortedByTakeoverKeepsNewContent() = checkStaleEntry(replaceOwner = true)

    private fun checkStaleEntry(replaceOwner: Boolean): Unit = runBlocking {
        withHost { host ->
            val first = host.attempt()
            val next = host.attempt()
            val promotions = host.platform.promotionAttempts.size
            var postsAfterReentry = host.posts.attempts.size
            var currentTitle = host.notifications.builtTitles.last()
            host.notifications.onNextForegroundBuild = {
                val reentry = async(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                    host.service.leaveCaptureForeground(first)
                    if (replaceOwner) assertTrue(host.service.enterCaptureForeground(next, requiresMicrophoneType = false))
                    postsAfterReentry = host.posts.attempts.size
                    currentTitle = host.notifications.builtTitles.last()
                }
                assertTrue(reentry.isCompleted && !reentry.isCancelled)
            }

            assertFalse(host.service.enterCaptureForeground(first, requiresMicrophoneType = true))

            val expectedTypes = buildList {
                add(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                if (replaceOwner) add(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            }
            assertEquals(expectedTypes, host.platform.promotionAttempts.drop(promotions).map { it.types })
            assertEquals(expectedTypes.last(), host.service.foregroundServiceType)
            assertEquals(postsAfterReentry, host.posts.attempts.size)
            host.appOps.emit(null)
            host.drainMain()
            assertEquals(postsAfterReentry + 1, host.posts.attempts.size)
            assertEquals(currentTitle, host.posts.attempts.last().title)

            if (replaceOwner) {
                val delivered = host.posts.successful.size
                host.service.updateCaptureNotification(next, showStopAction = true)
                assertEquals(delivered + 1, host.posts.successful.size)
                val stop = assertIs<StreamingModuleNotifications.ForegroundAction.StopStream>(host.lastPostedAction())
                assertSame(host.notifications.buildAttempts.last(), stop)
                stop.pendingIntent.send()
                host.drainMain()
                assertEquals(listOf(next to true), host.controller.stopRequests)
            }
        }
    }

    @Test
    fun stopUpdateDiscardedAfterRelease() = checkStaleUpdate(showStopAction = true, replaceOwner = false)

    @Test
    fun stopUpdateDiscardedAfterTakeover() = checkStaleUpdate(showStopAction = true, replaceOwner = true)

    @Test
    fun exitUpdateDiscardedAfterRelease() = checkStaleUpdate(showStopAction = false, replaceOwner = false)

    @Test
    fun exitUpdateDiscardedAfterTakeover() = checkStaleUpdate(showStopAction = false, replaceOwner = true)

    private fun checkStaleUpdate(showStopAction: Boolean, replaceOwner: Boolean): Unit = runBlocking {
        withHost { host ->
            val first = host.attempt()
            val next = host.attempt()
            assertTrue(host.service.enterCaptureForeground(first, requiresMicrophoneType = false))
            host.service.updateCaptureNotification(first, showStopAction = !showStopAction)
            val promotions = host.platform.promotionAttempts.size
            var postsAfterReentry = host.posts.attempts.size
            var currentTitle = host.notifications.builtTitles.last()
            host.notifications.onNextForegroundBuild = {
                val reentry = async(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                    host.service.leaveCaptureForeground(first)
                    if (replaceOwner) {
                        assertTrue(host.service.enterCaptureForeground(next, requiresMicrophoneType = false))
                        host.service.updateCaptureNotification(next, showStopAction = !showStopAction)
                    }
                    postsAfterReentry = host.posts.attempts.size
                    currentTitle = host.notifications.builtTitles.last()
                }
                assertTrue(reentry.isCompleted && !reentry.isCancelled)
            }

            host.service.updateCaptureNotification(first, showStopAction)

            val expectedTypes = buildList {
                add(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                if (replaceOwner) add(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            }
            assertEquals(expectedTypes, host.platform.promotionAttempts.drop(promotions).map { it.types })
            assertEquals(postsAfterReentry, host.posts.attempts.size)
            host.appOps.emit(null)
            host.drainMain()
            assertEquals(postsAfterReentry + 1, host.posts.attempts.size)
            assertEquals(currentTitle, host.posts.attempts.last().title)
            if (replaceOwner) {
                host.service.updateCaptureNotification(next, showStopAction = !showStopAction)
                assertEquals(postsAfterReentry + 1, host.posts.attempts.size)
                host.service.updateCaptureNotification(next, showStopAction)
                assertEquals(postsAfterReentry + 2, host.posts.attempts.size)
            }
        }
    }

    @Test
    fun captureUpdateSkipsDuplicateWhenConstructionPostsSamePresentationInline(): Unit = runBlocking {
        withHost { host ->
            val attempt = host.attempt()
            assertTrue(host.service.enterCaptureForeground(attempt, requiresMicrophoneType = false))
            val posts = host.posts.attempts.size
            var postedTitle = host.notifications.builtTitles.last()
            host.notifications.onNextForegroundBuild = {
                val reentry = async(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                    host.service.updateCaptureNotification(attempt, showStopAction = true)
                    postedTitle = host.notifications.builtTitles.last()
                }
                assertTrue(reentry.isCompleted && !reentry.isCancelled)
            }

            host.service.updateCaptureNotification(attempt, showStopAction = true)

            assertEquals(posts + 1, host.posts.attempts.size)
            assertEquals(postedTitle, host.posts.attempts.last().title)
        }
    }

    private inline fun <T> withHost(startImmediately: Boolean = true, block: (ServiceTestHost) -> T): T =
        ServiceTestHost(temporaryFolder.newFolder()).withService(startImmediately, block)
}
