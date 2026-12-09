package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.Rgba8888Layout
import io.screenstream.capture.sink.RgbaPreparation
import io.screenstream.capture.sink.RgbaSession
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionLayoutRetirementTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun shutdownCompletesBeforeLayoutRetirementButCloseWaitsForIt() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RetiringLayoutSink()
        withFrameSession(platform, sink, workerThreadCount = 2) { harness ->
            sink.worker = harness.workerDispatcher
            val oldLayout = checkNotNull(sink.installed.get())
            var cleanup: ControlledNonInlineDispatcher.TaskHandle? = null
            AutoCloseable {
                sink.allowRetirement.countDown()
                cleanup?.awaitSuccessfulCompletion()
            }.use {
                platform.deliverCapturedContentResize(widthPx = 6, heightPx = 4)
                harness.driveUntil { sink.worker.pendingCount() > 0 }
                cleanup = checkNotNull(harness.enterNextWorker())
                assertTrue(sink.retirementStarted.await(5, TimeUnit.SECONDS))
                assertIs<ScreenCaptureState.Reconfiguring>(harness.session.state.value)

                platform.deliverSourceFrame(rgbaSeed = 41)
                harness.drainAcceptedWork()
                sink.assertNoSuccessorOrEarlyClose()

                harness.session.requestStop()
                val stopped = assertIs<ScreenCaptureState.Stopped>(harness.drainAndAwaitShutdown())
                assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
                assertEquals(1, platform.projectionStopCount())
                assertEquals(1, platform.projectionStopReturnCount())
                assertSame(oldLayout, sink.installed.get())
                assertSame(oldLayout, sink.preparedLayouts.first())
                val replacement = sink.preparedLayouts.drop(1).single()
                assertEquals(6, replacement.widthPx)
                assertEquals(4, replacement.heightPx)
                assertTrue(sink.cutoff.await(5, TimeUnit.SECONDS))
                assertNull(sink.retired.get())
                assertNull(sink.closedAfterRetiring.get())
                sink.assertNoSuccessorOrEarlyClose()
            }
            harness.drainAcceptedWork()
            assertSame(oldLayout, sink.retired.get())
            assertSame(oldLayout, sink.closedAfterRetiring.get())
            assertNull(sink.installed.get())
            sink.assertNoSuccessorOrEarlyClose()
        }
    }

    /** Hold the old layout on a worker while Control can finish shutdown on the other lane. */
    private class RetiringLayoutSink : RgbaSession {
        lateinit var worker: ControlledNonInlineDispatcher
        val retirementStarted = CountDownLatch(1)
        val allowRetirement = CountDownLatch(1)
        val cutoff = CountDownLatch(1)
        val installed = AtomicReference<Rgba8888Layout?>()
        val retired = AtomicReference<Rgba8888Layout?>()
        val closedAfterRetiring = AtomicReference<Rgba8888Layout?>()
        val preparedLayouts = CopyOnWriteArrayList<Rgba8888Layout>()
        private val prematureClose = AtomicBoolean()
        private val borrowAttempted = AtomicBoolean()
        private val successorStarted = AtomicBoolean()

        override fun prepare(input: RgbaPreparation) {
            val layout = input.layout
            preparedLayouts += layout
            val oldLayout = installed.get()
            if (oldLayout == null) {
                if (cutoff.count == 0L) successorStarted.set(true)
                installed.set(layout)
                input.ready(::unexpectedBorrow)
                return
            }
            check(worker.tryDispatch {
                retirementStarted.countDown()
                check(allowRetirement.await(5, TimeUnit.SECONDS)) { "Old layout retirement was never released" }
                check(installed.compareAndSet(oldLayout, null))
                retired.set(oldLayout)
                if (cutoff.count == 0L) {
                    input.reject(InputFailure(ScreenCaptureProblem.InternalFailure))
                } else {
                    successorStarted.set(true)
                    installed.set(layout)
                    input.ready(::unexpectedBorrow)
                }
            })
        }

        private fun unexpectedBorrow(): BorrowResult {
            borrowAttempted.set(true)
            return BorrowResult.Busy
        }

        override fun requestCutoff() {
            cutoff.countDown()
        }

        override fun requestClose() {
            val released = retired.get()
            if (released == null || installed.get() != null || !closedAfterRetiring.compareAndSet(null, released)) {
                prematureClose.set(true)
            }
        }

        fun assertNoSuccessorOrEarlyClose() {
            assertFalse(borrowAttempted.get(), "A loan was requested while replacing the layout")
            assertFalse(successorStarted.get(), "The sink started the replacement after cutoff")
            assertFalse(prematureClose.get(), "Close arrived before retirement or more than once")
        }
    }
}
