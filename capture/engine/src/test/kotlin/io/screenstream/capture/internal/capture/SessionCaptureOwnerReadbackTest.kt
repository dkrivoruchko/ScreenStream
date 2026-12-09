package io.screenstream.capture.internal.capture

import android.graphics.SurfaceTexture
import android.hardware.DataSpace
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.spyk
import io.mockk.verify
import io.screenstream.capture.ColorMode
import io.screenstream.capture.ImageRect
import io.screenstream.capture.Mirror
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.EncoderInputEvents
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import io.screenstream.capture.internal.runtime.HandlerTaskPoster
import io.screenstream.capture.testutil.RecordingRgbaEncoderSession
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionCaptureOwnerReadbackTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    // Verification: P3-01
    @Test
    fun exactDisplayP3ConsumesSourceThenSuccessorSrgbReusesOwner() {
        val clockReads = AtomicInteger()
        val fixture = OwnerFixture(
            readbackClock = ElapsedRealtimeClock {
                when (clockReads.getAndIncrement()) {
                    0 -> 100L
                    1 -> 109L
                    else -> throw AssertionError("Unexpected readback clock sample")
                }
            },
        )
        val carrier = ByteBuffer.allocateDirect(fixture.plan.rgbaCarrierByteCount)
        repeat(carrier.capacity()) { index -> carrier.put(index, CARRIER_SENTINEL) }
        val bytesBefore = carrierBytes(carrier)

        try {
            fixture.owner.adoptProjection(fixture.projection)
            assertSame(SessionCaptureOwner.PostResult.Accepted, fixture.owner.postOpen(fixture.plan))
            fixture.enterPostedCommands()
            val opened = (fixture.factPort.openResult.get() as? CaptureOpenResult.Opened)
                ?: error("Capture owner did not open")

            fixture.deliverSourceFrame()
            assertEquals(1, fixture.factPort.sourceIdentityEvents.size)
            assertSame(opened.sourceIdentity, fixture.factPort.sourceIdentityEvents.single())
            val returned = AtomicReference<CaptureReadResult?>()
            assertSame(
                SessionCaptureOwner.PostResult.Accepted,
                fixture.owner.postRead(fixture.plan, opened.sourceIdentity, carrier) { result ->
                    check(returned.compareAndSet(null, result))
                },
            )
            fixture.enterPostedCommands()

            val failed = returned.get() as? CaptureReadResult.Failed
                ?: error("Display P3 read did not return Failed")
            assertSame(ScreenCaptureProblem.UnsupportedColorSpace, failed.problem)
            assertTrue(failed.sourceMayHaveBeenConsumed)
            assertSame(CaptureFailureScope.OperationLocal, failed.scope)
            assertContentEquals(bytesBefore, carrierBytes(carrier))
            assertEquals(0, carrier.position())
            assertEquals(carrier.capacity(), carrier.limit())
            assertEquals(0, fixture.readPixelsCount)
            assertNull(fixture.factPort.captureFailure.get())
            assertEquals(1, fixture.factPort.sourceIdentityEvents.size)
            assertSame(opened.sourceIdentity, fixture.factPort.sourceIdentityEvents.single())

            val noNewFrame = mutableListOf<CaptureReadResult>()
            assertSame(
                SessionCaptureOwner.PostResult.Accepted,
                fixture.owner.postRead(fixture.plan, opened.sourceIdentity, carrier) { noNewFrame += it },
            )
            fixture.enterPostedCommands()
            val noOpportunity = assertIs<CaptureReadResult.Failed>(noNewFrame.single())
            assertSame(ScreenCaptureProblem.InternalFailure, noOpportunity.problem)
            assertSame(CaptureFailureScope.OperationLocal, noOpportunity.scope)
            assertFalse(noOpportunity.sourceMayHaveBeenConsumed)
            assertFalse(noOpportunity.sourceOpportunityAvailable)
            assertEquals(0, fixture.readPixelsCount)
            assertContentEquals(bytesBefore, carrierBytes(carrier))

            fixture.dataSpace = DataSpace.DATASPACE_SRGB
            fixture.deliverSourceFrame()
            assertEquals(2, fixture.factPort.sourceIdentityEvents.size)
            assertSame(opened.sourceIdentity, fixture.factPort.sourceIdentityEvents[0])
            assertSame(opened.sourceIdentity, fixture.factPort.sourceIdentityEvents[1])
            val successor = AtomicReference<CaptureReadResult?>()
            assertSame(
                SessionCaptureOwner.PostResult.Accepted,
                fixture.owner.postRead(fixture.plan, opened.sourceIdentity, carrier) { result ->
                    check(successor.compareAndSet(null, result))
                },
            )
            fixture.enterPostedCommands()

            val filled = successor.get() as? CaptureReadResult.Filled
                ?: error("Successor sRGB read did not return Filled")
            assertEquals(9L, filled.readbackDurationNanos)
            assertContentEquals(ByteArray(carrier.capacity()) { it.toByte() }, carrierBytes(carrier))
            assertNull(fixture.factPort.captureFailure.get())
            assertEquals(2, fixture.factPort.sourceIdentityEvents.size)
            assertSame(opened.sourceIdentity, fixture.factPort.sourceIdentityEvents[0])
            assertSame(opened.sourceIdentity, fixture.factPort.sourceIdentityEvents[1])

            fixture.owner.requestRetirement()
            fixture.enterPostedCommands()
            assertNull(fixture.factPort.captureFailure.get())
        } finally {
            fixture.owner.requestRetirement()
            fixture.enterPostedCommands()
        }
    }

    // Verification: CAP-02
    // Verification: CAP-03
    // Verification: CAP-04
    // Verification: TGT-02
    @Test
    fun glReadFailureConsumesSourcePoisonsOwnerAndRetiresNamespaceOnce() {
        val readFailure = IllegalStateException("expected glReadPixels failure")
        val fixture = OwnerFixture(
            dataSpace = DataSpace.DATASPACE_SRGB,
            readbackClock = { FIXED_CLOCK_SAMPLE_NANOS },
            readPixelsFailure = readFailure,
        )
        val carrier = ByteBuffer.allocateDirect(fixture.plan.rgbaCarrierByteCount)
        repeat(carrier.capacity()) { index -> carrier.put(index, CARRIER_SENTINEL) }
        val bytesBefore = carrierBytes(carrier)

        try {
            fixture.owner.adoptProjection(fixture.projection)
            assertSame(SessionCaptureOwner.PostResult.Accepted, fixture.owner.postOpen(fixture.plan))
            fixture.enterPostedCommands()
            val opened = fixture.factPort.openResult.get() as? CaptureOpenResult.Opened
                ?: error("Capture owner did not open")

            fixture.deliverSourceFrame()
            val first = AtomicReference<CaptureReadResult?>()
            assertSame(
                SessionCaptureOwner.PostResult.Accepted,
                fixture.owner.postRead(fixture.plan, opened.sourceIdentity, carrier) { result ->
                    check(first.compareAndSet(null, result))
                    fixture.signalCurrentFrame()
                },
            )
            fixture.enterPostedCommands()

            val readFailureResult = first.get() as? CaptureReadResult.Failed
                ?: error("GL read failure did not return Failed")
            assertSame(ScreenCaptureProblem.InternalFailure, readFailureResult.problem)
            assertSame(readFailure, readFailureResult.cause)
            assertTrue(readFailureResult.sourceMayHaveBeenConsumed)
            assertSame(CaptureFailureScope.OwnerInvalidated, readFailureResult.scope)
            assertFalse(readFailureResult.sourceOpportunityAvailable)
            assertEquals(1, fixture.readPixelsCount)
            assertContentEquals(bytesBefore, carrierBytes(carrier))
            assertSame(opened.sourceIdentity, fixture.factPort.sourceIdentityEvents.single())

            fixture.deliverSourceFrame()
            assertSame(opened.sourceIdentity, fixture.factPort.sourceIdentityEvents.single())
            val reuse = AtomicReference<CaptureReadResult?>()
            assertSame(
                SessionCaptureOwner.PostResult.Accepted,
                fixture.owner.postRead(fixture.plan, opened.sourceIdentity, carrier) { result ->
                    check(reuse.compareAndSet(null, result))
                },
            )
            fixture.enterPostedCommands()
            val rejectedReuse = reuse.get() as? CaptureReadResult.Failed
                ?: error("Poisoned owner reuse did not return Failed")
            assertSame(ScreenCaptureProblem.InternalFailure, rejectedReuse.problem)
            assertFalse(rejectedReuse.sourceMayHaveBeenConsumed)
            assertSame(CaptureFailureScope.OwnerInvalidated, rejectedReuse.scope)
            assertFalse(rejectedReuse.sourceOpportunityAvailable)
            assertEquals(1, fixture.readPixelsCount)
            assertEquals(1, fixture.sourceAcquisitionCount)
            assertContentEquals(bytesBefore, carrierBytes(carrier))
            assertEquals(0, carrier.position())
            assertEquals(carrier.capacity(), carrier.limit())

            assertSame(SessionCaptureOwner.PostResult.Accepted, fixture.owner.postApply(capturePlan(densityDpi = 2)))
            fixture.enterPostedCommands()
            val applyFailure = assertIs<CaptureApplyResult.Failed>(fixture.factPort.applyResults.single())
            assertSame(ScreenCaptureProblem.InternalFailure, applyFailure.problem)
            assertSame(CaptureFailureScope.OwnerInvalidated, applyFailure.scope)
            fixture.assertDisplayConfigurationUnchanged()

            val deletionsBeforeRetirement = fixture.glNameDeletionCount
            fixture.retirementEvents.clear()
            fixture.owner.requestRetirement()
            fixture.enterPostedCommands()

            assertEquals(deletionsBeforeRetirement, fixture.glNameDeletionCount)
            fixture.assertTargetRetiredAfterListenerFence()
            fixture.assertEglRetired()
            fixture.assertProjectionRetiredOnce()
            assertEquals(1, fixture.retirementEvents.count { it == "display-detach" })
            assertEquals(1, fixture.retirementEvents.count { it == "display-release" })
            fixture.assertQuitRequestedOnce()
            assertEquals("capture-quit", fixture.retirementEvents.last())
            assertNull(fixture.factPort.captureFailure.get())
            val rejection = assertIs<SessionCaptureOwner.PostResult.Rejected>(
                fixture.owner.postRead(fixture.plan, opened.sourceIdentity, carrier) { fail("Unexpected Read return") },
            )
            assertNull(rejection.cause)
            rejection.acknowledgeSettlement()
            val retiredEvents = fixture.retirementEvents.toList()
            fixture.owner.requestRetirement()
            fixture.enterPostedCommands()
            assertEquals(retiredEvents, fixture.retirementEvents)
        } finally {
            fixture.owner.requestRetirement()
            fixture.enterPostedCommands()
        }
    }

    // Verification: CAP-03
    // Verification: CAP-04
    @Test
    fun contextLossAfterPixelReadReturnsFailureAndAllowsDiscardOfTheExactInput() {
        val fixture = OwnerFixture(
            dataSpace = DataSpace.DATASPACE_SRGB,
            readbackClock = { FIXED_CLOCK_SAMPLE_NANOS },
        )
        val encoder = preparedEncoder(fixture.plan.rgbaLayout)
        val input = encoder.tryBorrow()
        val carrier = input.buffer
        val returns = mutableListOf<CaptureReadResult>()

        try {
            fixture.owner.adoptProjection(fixture.projection)
            assertSame(SessionCaptureOwner.PostResult.Accepted, fixture.owner.postOpen(fixture.plan))
            fixture.enterPostedCommands()
            val opened = assertIs<CaptureOpenResult.Opened>(fixture.factPort.openResult.get())

            fixture.deliverSourceFrame()
            fixture.readbackBindingError = EGL14.EGL_CONTEXT_LOST
            assertSame(
                SessionCaptureOwner.PostResult.Accepted,
                fixture.owner.postRead(fixture.plan, opened.sourceIdentity, carrier) { returns += it },
            )
            fixture.enterPostedCommands()

            val failure = assertIs<CaptureReadResult.Failed>(returns.single())
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertSame(CaptureFailureScope.OwnerInvalidated, failure.scope)
            assertTrue(failure.sourceMayHaveBeenConsumed)
            assertFalse(failure.sourceOpportunityAvailable)
            assertEquals(1, fixture.readPixelsCount)
            assertContentEquals(ByteArray(carrier.capacity()) { it.toByte() }, carrierBytes(carrier))
            assertEquals(0, carrier.position())
            assertEquals(carrier.capacity(), carrier.limit())
            input.discard()
            assertSame(input, encoder.discarded.single())
            assertNull(fixture.factPort.captureFailure.get())
        } finally {
            fixture.owner.requestRetirement()
            fixture.enterPostedCommands()
        }
        assertEquals(1, returns.size)
    }

    // Verification: CAP-05
    @Test
    fun acceptedUnenteredReadReturnsCutoffOnceAndRetirementRejectsReuse() {
        val fixture = OwnerFixture(
            dataSpace = DataSpace.DATASPACE_SRGB,
            readbackClock = { FIXED_CLOCK_SAMPLE_NANOS },
        )
        val encoder = preparedEncoder(fixture.plan.rgbaLayout)
        val input = encoder.tryBorrow()
        val carrier = input.buffer
        repeat(carrier.capacity()) { index -> carrier.put(index, CARRIER_SENTINEL) }
        val bytesBefore = carrierBytes(carrier)
        val returns = mutableListOf<CaptureReadResult>()

        try {
            fixture.owner.adoptProjection(fixture.projection)
            assertSame(SessionCaptureOwner.PostResult.Accepted, fixture.owner.postOpen(fixture.plan))
            fixture.enterPostedCommands()
            val opened = assertIs<CaptureOpenResult.Opened>(fixture.factPort.openResult.get())

            fixture.deliverSourceFrame()
            // Close admission inside the Read post and queue Retire before the accepted Read.
            fixture.nextPost = { handler, task ->
                fixture.owner.requestRetirement()
                handler.post(task)
            }
            assertSame(
                SessionCaptureOwner.PostResult.Accepted,
                fixture.owner.postRead(fixture.plan, opened.sourceIdentity, carrier) { returned ->
                    returns += returned
                    fixture.assertQuitNotRequested()
                    if (returned === CaptureReadResult.CutoffInert) {
                        input.discard()
                    }
                },
            )

            assertTrue(returns.isEmpty())
            assertTrue(encoder.discarded.isEmpty())
            fixture.enterPostedCommands()

            assertSame(CaptureReadResult.CutoffInert, returns.single())
            assertSame(input, encoder.discarded.single())
            assertEquals(0, fixture.sourceAcquisitionCount)
            assertEquals(0, fixture.readPixelsCount)
            assertContentEquals(bytesBefore, carrierBytes(carrier))
            assertEquals(0, carrier.position())
            assertEquals(carrier.capacity(), carrier.limit())
            fixture.assertQuitRequestedOnce()

            fixture.nextPost = { _, _ -> fail("Closed Capture attempted to post Read") }
            val rejection = assertIs<SessionCaptureOwner.PostResult.Rejected>(
                fixture.owner.postRead(fixture.plan, opened.sourceIdentity, carrier) { fail("Unexpected Read return") },
            )
            assertNull(rejection.cause)
            rejection.acknowledgeSettlement()
            assertNull(fixture.factPort.captureFailure.get())
        } finally {
            fixture.owner.requestRetirement()
            fixture.enterPostedCommands()
        }

        assertEquals(1, returns.size)
        assertSame(input, encoder.discarded.single())
    }

    // Verification: CAP-05
    @Test
    fun readPostRejectionBeforeEntryHoldsQuitUntilLoanSettlement() {
        for (postFailure in listOf(null, IllegalStateException("Read post threw after enqueue"))) {
            val fixture = OwnerFixture()
            val encoder = preparedEncoder(fixture.plan.rgbaLayout)
            val input = encoder.tryBorrow()
            val carrier = input.buffer
            repeat(carrier.capacity()) { index -> carrier.put(index, CARRIER_SENTINEL) }
            val bytesBefore = carrierBytes(carrier)

            try {
                val opened = fixture.open()
                fixture.deliverSourceFrame()

                // The paused queue leaves the enqueued arm unentered when the post throws.
                fixture.nextPost = { handler, task ->
                    if (postFailure == null) {
                        false
                    } else {
                        check(handler.post(task))
                        throw postFailure
                    }
                }
                val rejection = assertIs<SessionCaptureOwner.PostResult.Rejected>(
                    fixture.owner.postRead(fixture.plan, opened.sourceIdentity, carrier) { fail("Rejected Read returned") },
                )
                assertSame(postFailure, rejection.cause)
                fixture.enterPostedCommands()

                assertEquals(0, fixture.sourceAcquisitionCount)
                assertEquals(0, fixture.readPixelsCount)
                assertContentEquals(bytesBefore, carrierBytes(carrier))
                assertEquals(0, carrier.position())
                assertEquals(carrier.capacity(), carrier.limit())
                fixture.retire()
                fixture.assertProjectionRetiredOnce()
                fixture.assertTargetRetiredAfterListenerFence()
                fixture.assertEglRetired()

                assertTrue(encoder.discarded.isEmpty())
                fixture.assertQuitNotRequested()
                input.discard()
                assertSame(input, encoder.discarded.single())
                fixture.assertQuitNotRequested()
                rejection.acknowledgeSettlement()
                fixture.assertQuitRequestedOnce()
                assertNull(fixture.factPort.captureFailure.get())
            } finally {
                fixture.retire()
            }
        }
    }

    // Verification: CAP-05
    @Test
    fun readPostExceptionAfterReturnPreservesAcceptanceAndTheExactLoanReturn() {
        val fixture = OwnerFixture(
            dataSpace = DataSpace.DATASPACE_SRGB,
            readbackClock = { FIXED_CLOCK_SAMPLE_NANOS },
        )
        val encoder = preparedEncoder(fixture.plan.rgbaLayout)
        val input = encoder.tryBorrow()
        val carrier = input.buffer
        val returns = mutableListOf<CaptureReadResult>()
        val postFailure = IllegalStateException("Read post threw after running the command")

        try {
            fixture.owner.adoptProjection(fixture.projection)
            assertSame(SessionCaptureOwner.PostResult.Accepted, fixture.owner.postOpen(fixture.plan))
            fixture.enterPostedCommands()
            val opened = assertIs<CaptureOpenResult.Opened>(fixture.factPort.openResult.get())
            fixture.deliverSourceFrame()

            // Complete the exact posted Read while submission is still on the stack.
            fixture.nextPost = { handler, task ->
                check(handler.post(task))
                fixture.enterPostedCommands()
                throw postFailure
            }
            assertSame(
                SessionCaptureOwner.PostResult.Accepted,
                fixture.owner.postRead(fixture.plan, opened.sourceIdentity, carrier) { returned ->
                    returns += returned
                    input.discard()
                },
            )
            assertIs<CaptureReadResult.Filled>(returns.single())
            assertSame(input, encoder.discarded.single())
            assertEquals(1, fixture.sourceAcquisitionCount)
            assertEquals(1, fixture.readPixelsCount)
            assertContentEquals(ByteArray(carrier.capacity()) { it.toByte() }, carrierBytes(carrier))
            assertNull(fixture.factPort.captureFailure.get())
        } finally {
            fixture.owner.requestRetirement()
            fixture.enterPostedCommands()
        }
        assertEquals(1, returns.size)
        assertSame(input, encoder.discarded.single())
    }

    // Verification: CAP-01
    @Test
    fun displayReleaseFailureStillPermitsStopOnBothSidesOfTheApi34Boundary() = runTest {
        val displayEvents = listOf("display-detach", "display-release")
        val projectionEvents = listOf("projection-stop", "projection-callback-unregister")
        val observedEvents = (displayEvents + projectionEvents).toSet()

        for (sdk in listOf(Build.VERSION_CODES.TIRAMISU, Build.VERSION_CODES.UPSIDE_DOWN_CAKE)) {
            val fixture = OwnerFixture(
                platformSdkInt = sdk,
                displayReleaseFailure = IllegalStateException("display release failed"),
            )
            try {
                fixture.open()
            } finally {
                fixture.retire()
            }

            val expected = if (sdk == Build.VERSION_CODES.TIRAMISU) {
                displayEvents + projectionEvents
            } else {
                projectionEvents + displayEvents
            }
            assertEquals(expected, fixture.retirementEvents.filter { it in observedEvents }, "modeled device API $sdk")
            fixture.projectionStopCompletion.await()
        }
    }

    // Verification: CAP-01
    @Test
    fun retireRejectionDuringOpenKeepsTheFirstStopResultAndAllowsQuit() = runTest {
        val fixture = OwnerFixture()
        val postFailure = IllegalStateException("Retire post rejected during Open setup")
        fixture.onTargetListenerInstalled = {
            fixture.nextPost = { _, _ -> throw postFailure }
            fixture.owner.requestRetirement()
        }
        fixture.factPort.onOpenResult = { fixture.assertQuitNotRequested() }

        fixture.owner.adoptProjection(fixture.projection)
        try {
            // Reaching cutoff also proves requestRetirement returned normally to setup.
            assertSame(CaptureOpenResult.CutoffInert, fixture.postAndEnterOpen())
            fixture.assertProjectionRetiredOnce()
            assertRejectedStop(fixture, postFailure)
            fixture.assertQuitRequestedOnce()
        } finally {
            fixture.retire()
        }
    }

    // Verification: CAP-01
    @Test
    fun retirementDuringOpenSetupCutsOffBeforeDisplayCreation() = runTest {
        val fixture = OwnerFixture()
        fixture.onTargetListenerInstalled = {
            fixture.assertProjectionCallbackRegistered()
            fixture.owner.requestRetirement()
        }
        fixture.factPort.onOpenResult = { fixture.assertQuitNotRequested() }

        fixture.owner.adoptProjection(fixture.projection)
        try {
            assertSame(CaptureOpenResult.CutoffInert, fixture.postAndEnterOpen())
            fixture.assertDisplayCreationNotAttempted()
            fixture.assertNoDisplaySurfaceOrRelease()
            fixture.assertTargetRetiredAfterListenerFence()
            fixture.assertProjectionRetiredOnce()
            fixture.projectionStopCompletion.await()
            fixture.assertQuitRequestedOnce()
        } finally {
            fixture.retire()
        }
    }

    // Verification: CAP-01
    @Test
    fun openWithoutDisplayHandleClassifiesFailureAndRetiresKnownUnattachedTarget() = runTest {
        val cases = listOf(
            null to ScreenCaptureProblem.CaptureUnavailable,
            SecurityException("Display creation denied") to ScreenCaptureProblem.CaptureUnavailable,
            IllegalStateException("Display creation failed") to ScreenCaptureProblem.InternalFailure,
        )
        for ((creationFailure, problem) in cases) {
            val fixture = OwnerFixture()
            fixture.createDisplay = {
                if (creationFailure != null) throw creationFailure
                null
            }
            fixture.factPort.onOpenResult = { fixture.assertQuitNotRequested() }

            fixture.owner.adoptProjection(fixture.projection)
            try {
                val result = assertIs<CaptureOpenResult.Failed>(fixture.postAndEnterOpen())
                assertSame(problem, result.problem)
                if (creationFailure != null) assertSame(creationFailure, result.cause)
                assertNull(result.retirementFailure)
                fixture.assertDisplayCreationAttemptedOnce()
                fixture.assertNoDisplaySurfaceOrRelease()
                fixture.assertTargetRetiredAfterListenerFence()
                fixture.assertProjectionRetiredOnce()
                fixture.projectionStopCompletion.await()
                fixture.assertQuitNotRequested()
            } finally {
                fixture.retire()
            }
            fixture.assertQuitRequestedOnce()
        }
    }

    // Verification: CAP-01
    // Verification: CAP-05
    @Test
    fun retirementRequestedDuringOrAfterInlineRetiredOpenQuitsAfterResultDelivery() = runTest {
        for (requestDuringResult in listOf(true, false)) {
            val fixture = OwnerFixture()
            val denial = SecurityException("Display creation denied")
            fixture.createDisplay = { throw denial }
            fixture.factPort.onOpenResult = {
                fixture.assertProjectionRetiredOnce()
                fixture.assertTargetRetiredAfterListenerFence()
                assertTrue(fixture.projectionStopCompletion.isCompleted)
                if (requestDuringResult) fixture.owner.requestRetirement()
                fixture.assertQuitNotRequested()
            }

            fixture.owner.adoptProjection(fixture.projection)
            try {
                val result = assertIs<CaptureOpenResult.Failed>(fixture.postAndEnterOpen())
                assertSame(ScreenCaptureProblem.CaptureUnavailable, result.problem)
                assertSame(denial, result.cause)
                assertNull(result.retirementFailure)
                fixture.projectionStopCompletion.await()
                if (!requestDuringResult) {
                    fixture.assertQuitNotRequested()
                    fixture.retire()
                }
                fixture.assertTargetRetiredAfterListenerFence()
                fixture.assertProjectionRetiredOnce()
                fixture.assertQuitRequestedOnce()
            } finally {
                fixture.retire()
            }
        }
    }

    // Verification: CAP-01
    @Test
    fun definiteRetireRejectionFailsTheStopResultAndKeepsAnyLateRunnableInert() = runTest {
        for (postFailure in listOf(null, IllegalStateException("Retire post threw after enqueue"))) {
            // The fake owns disposable resources because a definitely rejected Retire cannot run cleanup.
            val fixture = OwnerFixture()
            fixture.open()
            fixture.nextPost = { handler, task ->
                if (postFailure == null) {
                    false
                } else {
                    check(handler.post(task))
                    throw postFailure
                }
            }
            fixture.owner.requestRetirement()
            assertRejectedStop(fixture, postFailure)
            fixture.enterPostedCommands()

            fixture.nextPost = { _, _ -> fail("Repeated retirement posted again") }
            fixture.retire()
            assertTrue(fixture.retirementEvents.isEmpty())
        }
    }

    // Verification: CAP-01
    @Test
    fun retirePostExceptionAfterEntryPreservesTheLocalStopResult() = runTest {
        val fixture = OwnerFixture()
        try {
            fixture.open()
            fixture.nextPost = { handler, task ->
                check(handler.post(task))
                fixture.enterPostedCommands()
                throw IllegalStateException("Retire post threw after entry")
            }
            fixture.retire()

            fixture.projectionStopCompletion.await()
            fixture.assertProjectionRetiredOnce()
            fixture.assertTargetRetiredAfterListenerFence()
            fixture.assertQuitRequestedOnce()
        } finally {
            fixture.retire()
        }
    }

    // Verification: CAP-01
    // Verification: CAP-05
    @Test
    fun revokedOpenStaysInertAndHoldsQuitUntilRejectionIsAcknowledged() = runTest {
        val fixture = OwnerFixture()
        val postFailure = IllegalStateException("Open post threw after enqueue")
        fixture.owner.adoptProjection(fixture.projection)
        fixture.nextPost = { handler, task ->
            check(handler.post(task))
            throw postFailure
        }

        try {
            val rejected = assertIs<SessionCaptureOwner.PostResult.Rejected>(fixture.owner.postOpen(fixture.plan))
            assertSame(postFailure, rejected.cause)
            fixture.enterPostedCommands()
            assertNull(fixture.factPort.openResult.get())
            fixture.assertProjectionCallbackNotRegistered()
            fixture.assertDisplayCreationNotAttempted()

            fixture.retire()
            assertEquals(listOf("projection-stop"), fixture.retirementEvents)
            fixture.projectionStopCompletion.await()
            fixture.assertQuitNotRequested()
            rejected.acknowledgeSettlement()
            fixture.assertQuitRequestedOnce()
        } finally {
            fixture.retire()
        }
    }

    // Verification: CAP-01
    // Verification: CAP-05
    @Test
    fun closedAdmissionRejectsFirstOpenAndApplyWithoutPosting() {
        val fixture = OwnerFixture()
        fixture.owner.adoptProjection(fixture.projection)
        fixture.owner.requestRetirement()
        fixture.nextPost = { _, _ -> fail("Closed Capture attempted to post ordinary work") }
        try {
            val open = assertIs<SessionCaptureOwner.PostResult.Rejected>(fixture.owner.postOpen(fixture.plan))
            val apply = assertIs<SessionCaptureOwner.PostResult.Rejected>(fixture.owner.postApply(fixture.plan))
            assertNull(open.cause)
            assertNull(apply.cause)
            open.acknowledgeSettlement()
            apply.acknowledgeSettlement()
            assertNull(fixture.factPort.openResult.get())
            assertTrue(fixture.factPort.applyResults.isEmpty())
        } finally {
            fixture.retire()
        }
    }

    // Verification: CAP-05
    @Test
    fun rawPostFailureLeavesEnqueuedReadEligibleForExactLoanReturn() {
        val fixture = OwnerFixture(dataSpace = DataSpace.DATASPACE_SRGB, readbackClock = { FIXED_CLOCK_SAMPLE_NANOS })
        val encoder = preparedEncoder(fixture.plan.rgbaLayout)
        val input = encoder.tryBorrow()
        val carrier = input.buffer
        val returns = mutableListOf<CaptureReadResult>()
        val rawFailure = AssertionError("Read poster escaped after enqueue")
        try {
            val opened = fixture.open()
            fixture.deliverSourceFrame()
            fixture.nextPost = { handler, task ->
                check(handler.post(task))
                throw rawFailure
            }
            val escaped = assertFailsWith<AssertionError> {
                fixture.owner.postRead(fixture.plan, opened.sourceIdentity, carrier) {
                    returns += it
                    input.discard()
                }
            }
            assertSame(rawFailure, escaped)
            assertTrue(returns.isEmpty())
            assertTrue(encoder.discarded.isEmpty())

            fixture.enterPostedCommands()
            assertIs<CaptureReadResult.Filled>(returns.single())
            assertSame(input, encoder.discarded.single())
            assertContentEquals(filledBytes(carrier), carrierBytes(carrier))
        } finally {
            fixture.retire()
        }
        assertEquals(1, returns.size)
        assertSame(input, encoder.discarded.single())
    }

    // Verification: CAP-01
    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun resizeDuringInitialSurfaceOfferCarriesTheAdoptedProjectionIdentity() {
        val fixture = OwnerFixture(platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        fixture.onInitialSurfaceOffered = { fixture.projectionCallback.onCapturedContentResize(320, 240) }
        fixture.factPort.onOpenResult = { result ->
            val opened = assertIs<CaptureOpenResult.Opened>(result)
            assertEquals(Triple(opened.projectionIdentity, 320, 240), fixture.factPort.contentResizes.single())
        }
        try {
            val opened = fixture.open()
            assertSame(opened.projectionIdentity, fixture.factPort.contentResizes.single().first)
        } finally {
            fixture.retire()
        }
    }

    // Verification: CAP-02
    @Test
    fun preAcquisitionMismatchReportsAvailabilityOnlyForTheExactPlanAndSource() {
        val fixture = OwnerFixture(dataSpace = DataSpace.DATASPACE_SRGB, readbackClock = { FIXED_CLOCK_SAMPLE_NANOS })
        val wrongCapacity = sentinelCarrier(fixture.plan.rgbaCarrierByteCount + 4)
        val carrier = sentinelCarrier(fixture.plan.rgbaCarrierByteCount)
        val equivalentPlan = capturePlan()

        try {
            val opened = fixture.open()
            fixture.deliverSourceFrame()

            val wrongRange = fixture.read(opened.sourceIdentity, wrongCapacity)
            assertReadFailure(wrongRange, CaptureFailureScope.OperationLocal, consumed = false, available = true)
            val wrongPlan = fixture.read(opened.sourceIdentity, carrier, equivalentPlan)
            assertReadFailure(wrongPlan, CaptureFailureScope.OperationLocal, consumed = false, available = false)
            assertUnusedCarrier(wrongCapacity)
            assertUnusedCarrier(carrier)
            assertEquals(0, fixture.sourceAcquisitionCount)
            assertEquals(0, fixture.readPixelsCount)

            assertIs<CaptureReadResult.Filled>(fixture.read(opened.sourceIdentity, carrier))
            assertContentEquals(filledBytes(carrier), carrierBytes(carrier))
            assertEquals(1, fixture.sourceAcquisitionCount)
        } finally {
            fixture.retire()
        }
    }

    // Verification: CAP-04
    @Test
    fun carrierRangeChangedAfterTransferConsumesOnlyTheCurrentOpportunity() {
        val fixture = OwnerFixture(dataSpace = DataSpace.DATASPACE_SRGB, readbackClock = { FIXED_CLOCK_SAMPLE_NANOS })
        val carrier = sentinelCarrier(fixture.plan.rgbaCarrierByteCount)

        try {
            val opened = fixture.open()
            fixture.deliverSourceFrame()
            fixture.onPixelsWritten = { carrier.limit(carrier.capacity() - 1) }
            val changedRange = fixture.read(opened.sourceIdentity, carrier)
            assertReadFailure(changedRange, CaptureFailureScope.OperationLocal, consumed = true, available = false)
            assertContentEquals(filledBytes(carrier), carrierBytes(carrier))

            fixture.onPixelsWritten = null
            carrier.clear()
            val nextCarrier = sentinelCarrier(fixture.plan.rgbaCarrierByteCount)
            val noNewFrame = fixture.read(opened.sourceIdentity, nextCarrier)
            assertReadFailure(noNewFrame, CaptureFailureScope.OperationLocal, consumed = false, available = false)
            assertUnusedCarrier(nextCarrier)
            assertEquals(1, fixture.sourceAcquisitionCount)
            assertEquals(1, fixture.readPixelsCount)

            fixture.deliverSourceFrame()
            assertIs<CaptureReadResult.Filled>(fixture.read(opened.sourceIdentity, nextCarrier))
            assertContentEquals(filledBytes(nextCarrier), carrierBytes(nextCarrier))
        } finally {
            fixture.retire()
        }
    }

    // Verification: CAP-02
    // Verification: CAP-04
    @Test
    fun bindingExceptionsCarryTheConsumptionEvidenceOfTheirRead() {
        for (postTransfer in listOf(false, true)) {
            val fixture = OwnerFixture(dataSpace = DataSpace.DATASPACE_SRGB, readbackClock = { FIXED_CLOCK_SAMPLE_NANOS })
            val carrier = sentinelCarrier(fixture.plan.rgbaCarrierByteCount)
            val bindingFailure = IllegalStateException(if (postTransfer) "Post-transfer probe failed" else "Pre-latch binding check failed")

            try {
                val opened = fixture.open()
                fixture.deliverSourceFrame()
                if (postTransfer) {
                    fixture.postTransferBindingFailure = bindingFailure
                } else {
                    fixture.beforeLatchBindingFailure = bindingFailure
                }
                val result = fixture.read(opened.sourceIdentity, carrier)
                val failed = assertReadFailure(result, CaptureFailureScope.OwnerInvalidated, consumed = postTransfer, available = false)
                assertSame(bindingFailure, failed.cause)
                val expectedTransfers = if (postTransfer) 1 else 0
                if (postTransfer) {
                    assertContentEquals(filledBytes(carrier), carrierBytes(carrier))
                } else {
                    assertFalse("projection-stop" in fixture.retirementEvents)
                    assertUnusedCarrier(carrier)
                }
                assertEquals(0, carrier.position())
                assertEquals(carrier.capacity(), carrier.limit())
                assertEquals(expectedTransfers, fixture.sourceAcquisitionCount)
                assertEquals(expectedTransfers, fixture.readPixelsCount)

                fixture.deliverSourceFrame()
                val nextCarrier = sentinelCarrier(fixture.plan.rgbaCarrierByteCount)
                val next = fixture.read(opened.sourceIdentity, nextCarrier)
                assertReadFailure(next, CaptureFailureScope.OwnerInvalidated, consumed = false, available = false)
                assertUnusedCarrier(nextCarrier)
                assertEquals(expectedTransfers, fixture.sourceAcquisitionCount)
                assertEquals(expectedTransfers, fixture.readPixelsCount)
            } finally {
                fixture.retire()
            }
        }
    }

    // Verification: CAP-02
    @Test
    fun reservationSettlementFailurePreservesTheSelectedReadFailureOrRejectsTheFill() {
        mockkConstructor(SourceAvailability::class) {
            for (readFailed in listOf(true, false)) {
                val readCause = IllegalStateException("Read failed before settlement")
                val settlementCause = IllegalStateException("Reservation settlement failed")
                val fixture = OwnerFixture(
                    dataSpace = DataSpace.DATASPACE_SRGB,
                    readbackClock = { FIXED_CLOCK_SAMPLE_NANOS },
                )
                val carrier = sentinelCarrier(fixture.plan.rgbaCarrierByteCount)

                try {
                    val opened = fixture.open()
                    if (readFailed) {
                        // Fail after the Read reserves the opportunity, before it can latch the source.
                        fixture.beforeLatchBindingFailure = CaptureBoundaryFailure(ScreenCaptureProblem.ResourceExhausted, readCause)
                    }
                    var settlementAttempted = false
                    every { anyConstructed<SourceAvailability>().settleReservation(any()) } answers {
                        if (settlementAttempted) fail("Capture retried the failed reservation settlement")
                        settlementAttempted = true
                        throw settlementCause
                    }
                    fixture.deliverSourceFrame()
                    val failure = assertIs<CaptureReadResult.Failed>(fixture.read(opened.sourceIdentity, carrier))
                    assertTrue(settlementAttempted, "The Read did not reach the injected settlement failure")
                    val expectedProblem = if (readFailed) ScreenCaptureProblem.ResourceExhausted else ScreenCaptureProblem.InternalFailure
                    assertSame(expectedProblem, failure.problem)
                    assertSame(if (readFailed) readCause else settlementCause, failure.cause)
                    assertSame(CaptureFailureScope.OwnerInvalidated, failure.scope)
                    assertEquals(!readFailed, failure.sourceMayHaveBeenConsumed)
                    assertFalse(failure.sourceOpportunityAvailable)
                    if (readFailed) {
                        assertUnusedCarrier(carrier)
                    } else {
                        assertContentEquals(filledBytes(carrier), carrierBytes(carrier))
                    }
                    fixture.assertProjectionRetiredOnce()

                    val bytesAfterFailure = carrierBytes(carrier)
                    val laterRead = fixture.read(opened.sourceIdentity, carrier)
                    assertReadFailure(laterRead, CaptureFailureScope.OwnerInvalidated, consumed = false, available = false)
                    assertContentEquals(bytesAfterFailure, carrierBytes(carrier))
                    val expectedTransfers = if (readFailed) 0 else 1
                    assertEquals(expectedTransfers, fixture.sourceAcquisitionCount)
                    assertEquals(expectedTransfers, fixture.readPixelsCount)
                } finally {
                    fixture.retire()
                }
            }
        }
    }

    // Verification: CAP-01
    @Test
    fun admittedStopStillForwardsAfterFailedOpenRetiresTheProjection() = runTest {
        val fixture = OwnerFixture(spyOwner = true)
        val enteredForwarding = CountDownLatch(1)
        val allowForwarding = CountDownLatch(1)
        val callbackExecutor = Executors.newSingleThreadExecutor()

        // Pause after the registered callback passes its fence, before forwarding through the live owner.
        every { fixture.owner.onProjectionStopped(any()) } answers {
            enteredForwarding.countDown()
            assertTrue(allowForwarding.await(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS), "Stop forwarding was not released")
            callOriginal()
        }
        fixture.createDisplay = { null }
        var callback: Future<*>? = null
        fixture.onTargetListenerInstalled = {
            callback = callbackExecutor.submit { fixture.projectionCallback.onStop() }
            assertTrue(enteredForwarding.await(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS), "Stop did not reach forwarding")
        }

        try {
            val identity = fixture.owner.adoptProjection(fixture.projection)
            val failure = assertIs<CaptureOpenResult.Failed>(fixture.postAndEnterOpen())
            assertSame(ScreenCaptureProblem.CaptureUnavailable, failure.problem)
            assertNull(failure.retirementFailure)
            assertTrue(fixture.factPort.projectionStops.isEmpty())
            fixture.assertProjectionRetiredOnce()
            fixture.projectionStopCompletion.await()

            allowForwarding.countDown()
            checkNotNull(callback).get(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            fixture.enterPostedCommands()
            assertSame(identity, fixture.factPort.projectionStops.single())
            fixture.assertProjectionRetiredOnce()
            fixture.assertTargetRetiredAfterListenerFence()
            fixture.assertEglRetired()
            fixture.assertQuitRequestedOnce()
        } finally {
            allowForwarding.countDown()
            try {
                callback?.get(CALLBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } finally {
                callbackExecutor.shutdownNow()
                fixture.retire()
            }
        }
    }

    private class OwnerFixture(
        var dataSpace: Int = DataSpace.DATASPACE_DISPLAY_P3,
        readbackClock: ElapsedRealtimeClock =
            ElapsedRealtimeClock { throw AssertionError("Display P3 read sampled the readback clock") },
        private val readPixelsFailure: Exception? = null,
        private val displayReleaseFailure: Exception? = null,
        platformSdkInt: Int = Build.VERSION_CODES.TIRAMISU,
        spyOwner: Boolean = false,
    ) {
        val plan = capturePlan()
        val projection: MediaProjection = mockk()
        val factPort = RecordingFactPort()
        val retirementEvents = mutableListOf<String>()
        val projectionStopCompletion = ProjectionStopCompletion()
        var nextPost: ((Handler, Runnable) -> Boolean)? = null
        var sourceAcquisitionCount = 0
            private set
        var readPixelsCount = 0
            private set
        var readbackBindingError = EGL14.EGL_SUCCESS
        var beforeLatchBindingFailure: Exception? = null
        var postTransferBindingFailure: Exception? = null
        var onPixelsWritten: (() -> Unit)? = null
        var onTargetListenerInstalled: (() -> Unit)? = null
        var onInitialSurfaceOffered: (() -> Unit)? = null
        lateinit var projectionCallback: MediaProjection.Callback
            private set
        var glNameDeletionCount = 0
            private set
        private val mainHandler = Handler(Looper.getMainLooper())
        private val captureThread: HandlerThread = mockk()
        private val projectionPlatform: ProjectionPlatform = mockk(relaxed = true)
        private val eglPlatform: EglPlatform = mockk()
        private val glesPlatform: GlesPlatform = mockk(relaxed = true)
        private val targetPlatform: TargetPlatform = mockk(relaxed = true)
        private val virtualDisplay: VirtualDisplay = mockk()
        var createDisplay: () -> VirtualDisplay? = { virtualDisplay }
        private val eglDisplay: EGLDisplay = mockk()
        private val eglConfig: EGLConfig = mockk()
        private val eglContext: EGLContext = mockk()
        private val eglSurface: EGLSurface = mockk()
        private val surfaceTexture: SurfaceTexture = mockk()
        private val surface: Surface = mockk()
        private var frameListener: SurfaceTexture.OnFrameAvailableListener? = null
        private var nextGlName = 1
        private var currentDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var currentContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var currentSurface: EGLSurface = EGL14.EGL_NO_SURFACE

        val owner: SessionCaptureOwner

        init {
            configureProjection()
            configureEgl()
            configureGles()
            configureTarget()
            every { captureThread.quitSafely() } answers {
                retirementEvents += "capture-quit"
                true
            }
            val poster = object : HandlerTaskPoster {
                override fun post(handler: Handler, task: Runnable): Boolean {
                    val submit = nextPost
                    nextPost = null
                    return submit?.invoke(handler, task) ?: handler.post(task)
                }

                override fun postDelayed(handler: Handler, task: Runnable, delayMillis: Long): Boolean =
                    handler.postDelayed(task, delayMillis)

                override fun removeCallbacks(handler: Handler, task: Runnable) = handler.removeCallbacks(task)
            }
            val captureOwner = SessionCaptureOwner(
                captureThread = captureThread,
                captureHandler = mainHandler,
                projectionCallbackHandler = mainHandler,
                handlerTaskPoster = poster,
                factPort = factPort,
                readbackClock = readbackClock,
                platformSdkInt = platformSdkInt,
                projectionPlatform = projectionPlatform,
                eglPlatform = eglPlatform,
                glesPlatform = glesPlatform,
                targetPlatform = targetPlatform,
                projectionStopCompletion = projectionStopCompletion,
            )
            owner = if (spyOwner) spyk(captureOwner) else captureOwner
        }

        fun open(): CaptureOpenResult.Opened {
            owner.adoptProjection(projection)
            return assertIs<CaptureOpenResult.Opened>(postAndEnterOpen())
        }

        fun postAndEnterOpen(): CaptureOpenResult {
            assertSame(SessionCaptureOwner.PostResult.Accepted, owner.postOpen(plan))
            enterPostedCommands()
            return checkNotNull(factPort.openResult.get())
        }

        fun read(source: CaptureSourceIdentity, carrier: ByteBuffer, plan: CapturePlan = this.plan): CaptureReadResult {
            val results = mutableListOf<CaptureReadResult>()
            assertSame(SessionCaptureOwner.PostResult.Accepted, owner.postRead(plan, source, carrier) { results += it })
            enterPostedCommands()
            return results.single()
        }

        fun retire() {
            owner.requestRetirement()
            enterPostedCommands()
        }

        fun enterPostedCommands() {
            shadowOf(Looper.getMainLooper()).idle()
        }

        fun deliverSourceFrame() {
            check(mainHandler.post(::signalCurrentFrame))
            enterPostedCommands()
        }

        fun signalCurrentFrame() = checkNotNull(frameListener).onFrameAvailable(surfaceTexture)

        fun assertQuitNotRequested() = assertFalse("capture-quit" in retirementEvents)

        fun assertQuitRequestedOnce() = assertEquals(1, retirementEvents.count { it == "capture-quit" })

        fun assertProjectionRetiredOnce() = assertEquals(
            listOf("projection-stop", "projection-callback-unregister"),
            retirementEvents.filter { it == "projection-stop" || it == "projection-callback-unregister" },
        )

        fun assertTargetRetiredAfterListenerFence() = assertEquals(
            listOf("listener-fence", "surface-release", "surface-texture-release"),
            retirementEvents.filter { it in setOf("listener-fence", "surface-release", "surface-texture-release") },
        )

        fun assertEglRetired() {
            val eglActions = setOf(
                "egl-unbind", "egl-context-destroy", "egl-surface-destroy", "egl-initialization-release", "egl-thread-release",
            )
            val events = retirementEvents.filter { it in eglActions }
            assertEquals(eglActions, events.toSet())
            assertEquals(eglActions.size, events.size)

            assertRetirementOrder("egl-unbind", "egl-context-destroy")
            assertRetirementOrder("egl-unbind", "egl-surface-destroy")
            assertRetirementOrder("egl-context-destroy", "egl-initialization-release")
            assertRetirementOrder("egl-surface-destroy", "egl-initialization-release")
            assertRetirementOrder("surface-texture-release", "egl-initialization-release")
            assertRetirementOrder("egl-initialization-release", "egl-thread-release")
        }

        private fun assertRetirementOrder(first: String, second: String) {
            val firstIndex = retirementEvents.indexOf(first)
            val secondIndex = retirementEvents.indexOf(second)
            assertTrue(firstIndex >= 0 && firstIndex < secondIndex, "Expected $first before $second in $retirementEvents")
        }

        fun assertDisplayCreationNotAttempted() {
            verify(exactly = 0) { projectionPlatform.createVirtualDisplay(any(), any(), any(), any()) }
        }

        fun assertDisplayCreationAttemptedOnce() {
            verify(exactly = 1) { projectionPlatform.createVirtualDisplay(projection, any(), any(), any()) }
        }

        fun assertProjectionCallbackRegistered() {
            verify(exactly = 1) { projectionPlatform.registerCallback(projection, any(), any()) }
        }

        fun assertProjectionCallbackNotRegistered() {
            verify(exactly = 0) { projectionPlatform.registerCallback(any(), any(), any()) }
        }

        fun assertNoDisplaySurfaceOrRelease() {
            verify(exactly = 0) { projectionPlatform.setSurface(any(), any()) }
            verify(exactly = 0) { projectionPlatform.release(any()) }
        }

        fun assertDisplayConfigurationUnchanged() {
            verify(exactly = 1) { projectionPlatform.setSurface(virtualDisplay, surface) }
            verify(exactly = 1) { projectionPlatform.setSurface(any(), any()) }
            verify(exactly = 0) { projectionPlatform.resize(any(), any(), any(), any()) }
        }

        private fun configureProjection() {
            every { projectionPlatform.registerCallback(projection, any(), any()) } answers {
                projectionCallback = secondArg()
            }
            every { projectionPlatform.createVirtualDisplay(projection, any(), any(), any()) } answers { createDisplay() }
            every { projectionPlatform.setSurface(virtualDisplay, surface) } answers { onInitialSurfaceOffered?.invoke() }
            every { projectionPlatform.setSurface(virtualDisplay, null) } answers {
                retirementEvents += "display-detach"
            }
            every { projectionPlatform.release(virtualDisplay) } answers {
                retirementEvents += "display-release"
                displayReleaseFailure?.let { throw it }
            }
            every { projectionPlatform.unregisterCallback(projection, any()) } answers {
                retirementEvents += "projection-callback-unregister"
            }
            every { projectionPlatform.stop(projection) } answers {
                retirementEvents += "projection-stop"
            }
        }

        private fun configureEgl() {
            every { eglPlatform.currentDisplay } answers {
                beforeLatchBindingFailure?.let { failure ->
                    beforeLatchBindingFailure = null
                    throw failure
                }
                currentDisplay
            }
            every { eglPlatform.currentContext } answers { currentContext }
            every { eglPlatform.currentReadSurface } answers { currentSurface }
            every { eglPlatform.currentDrawSurface } answers { currentSurface }
            every { eglPlatform.getDefaultDisplay() } returns eglDisplay
            every { eglPlatform.initialize(eglDisplay) } returns true
            every { eglPlatform.chooseConfig(eglDisplay, any(), any(), any()) } answers {
                arg<Array<EGLConfig?>>(2)[0] = eglConfig
                arg<IntArray>(3)[0] = 1
                true
            }
            every { eglPlatform.createContext(eglDisplay, eglConfig, any()) } returns eglContext
            every { eglPlatform.createPbufferSurface(eglDisplay, eglConfig, any()) } returns eglSurface
            every { eglPlatform.makeCurrent(eglDisplay, any(), any()) } answers {
                val returnedContext = thirdArg<EGLContext>()
                if (returnedContext === EGL14.EGL_NO_CONTEXT) {
                    retirementEvents += "egl-unbind"
                    currentDisplay = EGL14.EGL_NO_DISPLAY
                    currentContext = EGL14.EGL_NO_CONTEXT
                    currentSurface = EGL14.EGL_NO_SURFACE
                } else {
                    if (currentContext === eglContext) {
                        postTransferBindingFailure?.let { failure ->
                            postTransferBindingFailure = null
                            throw failure
                        }
                        if (readbackBindingError != EGL14.EGL_SUCCESS) return@answers false
                    }
                    currentDisplay = eglDisplay
                    currentContext = eglContext
                    currentSurface = eglSurface
                }
                true
            }
            every { eglPlatform.destroyContext(eglDisplay, eglContext) } answers {
                retirementEvents += "egl-context-destroy"
                true
            }
            every { eglPlatform.destroySurface(eglDisplay, eglSurface) } answers {
                retirementEvents += "egl-surface-destroy"
                true
            }
            every { eglPlatform.releaseDisplayInitialization(eglDisplay) } answers {
                retirementEvents += "egl-initialization-release"
                true
            }
            every { eglPlatform.releaseThread() } answers {
                retirementEvents += "egl-thread-release"
                true
            }
            every { eglPlatform.getError() } answers { readbackBindingError }
        }

        private fun configureGles() {
            every { glesPlatform.getError() } returns GLES20.GL_NO_ERROR
            every { glesPlatform.getExtensions() } returns "GL_OES_EGL_image_external"
            every { glesPlatform.getInteger(any(), any()) } answers {
                when (firstArg<Int>()) {
                    GLES20.GL_MAX_TEXTURE_SIZE -> secondArg<IntArray>()[0] = 4_096
                    GLES20.GL_MAX_VIEWPORT_DIMS -> {
                        secondArg<IntArray>()[0] = 4_096
                        secondArg<IntArray>()[1] = 4_096
                    }

                    GLES20.GL_RED_BITS, GLES20.GL_GREEN_BITS, GLES20.GL_BLUE_BITS -> secondArg<IntArray>()[0] = 8
                }
            }
            every { glesPlatform.getFragmentHighFloatPrecisionFormat(any(), any()) } answers {
                firstArg<IntArray>().fill(0)
                secondArg<IntArray>().fill(0)
            }
            every { glesPlatform.genTextures(any()) } answers { firstArg<IntArray>()[0] = nextGlName++ }
            every { glesPlatform.genFramebuffers(any()) } answers { firstArg<IntArray>()[0] = nextGlName++ }
            every { glesPlatform.createShader(any()) } answers { nextGlName++ }
            every { glesPlatform.getShaderCompileStatus(any(), any()) } answers { secondArg<IntArray>()[0] = GLES20.GL_TRUE }
            every { glesPlatform.createProgram() } answers { nextGlName++ }
            every { glesPlatform.getProgramLinkStatus(any(), any()) } answers { secondArg<IntArray>()[0] = GLES20.GL_TRUE }
            every { glesPlatform.getUniformLocation(any(), any()) } returns 1
            every { glesPlatform.checkFramebufferStatus() } returns GLES20.GL_FRAMEBUFFER_COMPLETE
            every { glesPlatform.readPixels(any(), any(), any()) } answers {
                readPixelsCount += 1
                readPixelsFailure?.let { throw it }
                val destination = thirdArg<ByteBuffer>()
                repeat(destination.capacity()) { index -> destination.put(index, index.toByte()) }
                onPixelsWritten?.invoke()
            }
            every { glesPlatform.deleteTextures(any()) } answers {
                glNameDeletionCount += 1
            }
            every { glesPlatform.deleteFramebuffers(any()) } answers {
                glNameDeletionCount += 1
            }
            every { glesPlatform.deleteProgram(any()) } answers {
                glNameDeletionCount += 1
            }
            every { glesPlatform.deleteShader(any()) } answers {
                glNameDeletionCount += 1
            }
        }

        private fun configureTarget() {
            every { targetPlatform.createSurfaceTexture(any()) } returns surfaceTexture
            every { targetPlatform.createSurface(surfaceTexture) } returns surface
            every { targetPlatform.setFrameListener(surfaceTexture, any(), any()) } answers {
                frameListener = secondArg()
                onTargetListenerInstalled?.invoke()
            }
            every { targetPlatform.clearFrameListener(surfaceTexture) } answers {
                frameListener = null
                retirementEvents += "listener-fence"
            }
            every { targetPlatform.updateTexImage(surfaceTexture) } answers {
                sourceAcquisitionCount += 1
            }
            every { targetPlatform.getTransformMatrix(surfaceTexture, any()) } answers {
                val matrix = secondArg<FloatArray>()
                matrix.fill(0f)
                matrix[0] = 1f
                matrix[5] = 1f
                matrix[10] = 1f
                matrix[15] = 1f
            }
            every { targetPlatform.dataSpace(surfaceTexture) } answers { dataSpace }
            every { targetPlatform.releaseSurface(surface) } answers {
                retirementEvents += "surface-release"
            }
            every { targetPlatform.releaseSurfaceTexture(surfaceTexture) } answers {
                retirementEvents += "surface-texture-release"
            }
        }
    }

    private class RecordingFactPort : SessionCaptureFactPort {
        val openResult = AtomicReference<CaptureOpenResult?>()
        var onOpenResult: ((CaptureOpenResult) -> Unit)? = null
        val applyResults = mutableListOf<CaptureApplyResult>()
        val sourceIdentityEvents = mutableListOf<CaptureSourceIdentity>()
        val projectionStops = mutableListOf<CaptureProjectionIdentity>()
        val contentResizes = mutableListOf<Triple<CaptureProjectionIdentity, Int, Int>>()
        val captureFailure = AtomicReference<Exception?>()

        override fun onOpenReturned(result: CaptureOpenResult) {
            check(openResult.compareAndSet(null, result))
            onOpenResult?.invoke(result)
        }

        override fun onApplyReturned(result: CaptureApplyResult) {
            applyResults += result
        }

        override fun onSourceAvailable(sourceIdentity: CaptureSourceIdentity) {
            sourceIdentityEvents += sourceIdentity
        }

        override fun onProjectionStopped(projectionIdentity: CaptureProjectionIdentity) {
            projectionStops += projectionIdentity
        }

        override fun onCapturedContentResize(projectionIdentity: CaptureProjectionIdentity, widthPx: Int, heightPx: Int) {
            contentResizes += Triple(projectionIdentity, widthPx, heightPx)
        }

        override fun onCapturedContentVisibilityChanged(projectionIdentity: CaptureProjectionIdentity, isVisible: Boolean) =
            error("Unexpected visibility change")

        override fun onCaptureNotificationException(failure: Exception) {
            captureFailure.compareAndSet(null, failure)
        }
    }

    private companion object {
        private const val CARRIER_SENTINEL: Byte = 0x5A
        private const val FIXED_CLOCK_SAMPLE_NANOS: Long = 17L
        private const val CALLBACK_TIMEOUT_SECONDS = 10L

        private suspend fun assertRejectedStop(fixture: OwnerFixture, cause: Exception?) {
            val failure = assertFailsWith<ScreenCaptureException> { fixture.projectionStopCompletion.await() }
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            if (cause != null) assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it === cause })
        }

        private fun assertReadFailure(
            result: CaptureReadResult,
            scope: CaptureFailureScope,
            consumed: Boolean,
            available: Boolean,
        ): CaptureReadResult.Failed {
            val failure = assertIs<CaptureReadResult.Failed>(result)
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertSame(scope, failure.scope)
            assertEquals(consumed, failure.sourceMayHaveBeenConsumed)
            assertEquals(available, failure.sourceOpportunityAvailable)
            return failure
        }

        private fun assertUnusedCarrier(carrier: ByteBuffer) {
            assertContentEquals(ByteArray(carrier.capacity()) { CARRIER_SENTINEL }, carrierBytes(carrier))
            assertEquals(0, carrier.position())
            assertEquals(carrier.capacity(), carrier.limit())
        }

        private fun preparedEncoder(layout: Rgba8888Layout): RecordingRgbaEncoderSession =
            RecordingRgbaEncoderSession().apply {
                prepare(
                    layout,
                    object : EncoderInputEvents {
                        override fun prepared(failure: EncoderInputFailure?) = Unit
                        override fun inputAvailable() = Unit
                        override fun failed(cause: Exception) = error("Unexpected encoder failure")
                    },
                )
            }

        private fun carrierBytes(carrier: ByteBuffer): ByteArray {
            val wholeCarrier = carrier.duplicate().also { it.clear() }
            return ByteArray(wholeCarrier.remaining()).also { wholeCarrier.get(it) }
        }

        private fun sentinelCarrier(size: Int): ByteBuffer = ByteBuffer.allocateDirect(size).apply {
            repeat(capacity()) { index -> put(index, CARRIER_SENTINEL) }
        }

        private fun filledBytes(carrier: ByteBuffer): ByteArray = ByteArray(carrier.capacity()) { it.toByte() }

        private fun capturePlan(densityDpi: Int = 1): CapturePlan = CapturePlan(
            appliedSourceRect = ImageRect.create(0, 0, 2, 1),
            rotation = Rotation.Degrees0,
            mirror = Mirror.None,
            colorMode = ColorMode.Color,
            sourceWidthPx = 2,
            sourceHeightPx = 1,
            densityDpi = densityDpi,
            targetMode = CaptureTargetMode.Full,
            minimumTargetWidthPx = 2,
            minimumTargetHeightPx = 1,
            rgbaLayout = Rgba8888Layout.create(2, 1),
        )
    }
}
