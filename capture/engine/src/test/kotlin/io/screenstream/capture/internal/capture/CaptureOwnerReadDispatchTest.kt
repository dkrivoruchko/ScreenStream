package io.screenstream.capture.internal.capture

import android.os.Build
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.RecordingRgbaSession
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class CaptureOwnerReadDispatchTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun acceptedUnenteredReadReturnsCutoffOnceAndRetirementRejectsReuse() {
        val fixture = CaptureOwnerFixture()
        val sink = RecordingRgbaSession(borrowedByte = CARRIER_SENTINEL)
        val loan = sink.lend(fixture.initialPlan.rgbaLayout)
        val carrier = loan.buffer
        val returns = mutableListOf<CaptureReadResult>()

        try {
            val opened = fixture.open()

            fixture.deliverSourceFrame()
            // Close admission inside the Read post and queue Retire before the accepted Read.
            fixture.nextPost = { handler, task ->
                fixture.owner.requestRetirement()
                handler.post(task)
            }
            assertSame(
                CapturePostResult.Accepted,
                fixture.owner.postRead(fixture.initialPlan, opened.sourceIdentity, carrier) { returned ->
                    returns += returned
                    fixture.assertQuitNotRequested()
                    if (returned === CaptureReadResult.CutoffInert) {
                        assertUnusedCarrier(carrier)
                        assertSame(Handback.Done, loan.discard())
                    }
                },
            )

            assertTrue(returns.isEmpty())
            assertTrue(sink.discarded.isEmpty())
            fixture.drain()

            assertSame(CaptureReadResult.CutoffInert, returns.single())
            assertSame(loan, sink.discarded.single())
            assertEquals(0, fixture.targetPlatform.latchAttempts.size)
            assertEquals(0, fixture.gles.readbackAttempts)
            fixture.assertQuitRequestedOnce()

            fixture.nextPost = { _, _ -> fail("Closed Capture attempted to post Read") }
            val refused = sentinelCarrier(opened.plan.rgbaLayout.byteCount)
            val rejection = assertIs<CapturePostResult.Rejected>(
                fixture.owner.postRead(opened.plan, opened.sourceIdentity, refused) { fail("Rejected read returned") },
            )
            assertNull(rejection.cause)
            assertUnusedCarrier(refused)
            rejection.acknowledgeSettlement()
            assertTrue(fixture.factPort.captureFailures.isEmpty())
        } finally {
            fixture.retire()
        }

        assertEquals(1, returns.size)
        assertSame(loan, sink.discarded.single())
    }

    @Test
    fun readPostRejectionBeforeEntryHoldsQuitUntilLoanSettlement() {
        for (postFailure in listOf(null, IllegalStateException("Read post threw after enqueue"))) {
            val fixture = CaptureOwnerFixture()
            val sink = RecordingRgbaSession(borrowedByte = CARRIER_SENTINEL)
            val loan = sink.lend(fixture.initialPlan.rgbaLayout)
            val carrier = loan.buffer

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
                val rejection = assertIs<CapturePostResult.Rejected>(
                    fixture.owner.postRead(fixture.initialPlan, opened.sourceIdentity, carrier) { fail("Rejected Read returned") },
                )
                assertSame(postFailure, rejection.cause)
                fixture.drain()

                assertEquals(0, fixture.targetPlatform.latchAttempts.size)
                assertEquals(0, fixture.gles.readbackAttempts)
                assertUnusedCarrier(carrier)
                fixture.retire()
                fixture.assertProjectionRetiredOnce()
                fixture.assertTargetRetiredAfterListenerFence()
                fixture.assertEglRetired()

                assertTrue(sink.discarded.isEmpty())
                fixture.assertQuitNotRequested()
                assertSame(Handback.Done, loan.discard())
                assertSame(loan, sink.discarded.single())
                fixture.assertQuitNotRequested()
                rejection.acknowledgeSettlement()
                fixture.assertQuitRequestedOnce()
                assertTrue(fixture.factPort.captureFailures.isEmpty())
            } finally {
                fixture.retire()
            }
        }
    }

    @Test
    fun readPostExceptionAfterReturnPreservesAcceptanceAndTheExactLoanReturn() {
        val fixture = CaptureOwnerFixture()
        val sink = RecordingRgbaSession(borrowedByte = CARRIER_SENTINEL)
        val loan = sink.lend(fixture.initialPlan.rgbaLayout)
        val carrier = loan.buffer
        val returns = mutableListOf<CaptureReadResult>()
        val postFailure = IllegalStateException("Read post threw after running the command")

        try {
            val opened = fixture.open()
            fixture.deliverSourceFrame()

            // Complete the exact posted Read while submission is still on the stack.
            fixture.nextPost = { handler, task ->
                check(handler.post(task))
                fixture.drain()
                throw postFailure
            }
            assertSame(
                CapturePostResult.Accepted,
                fixture.owner.postRead(fixture.initialPlan, opened.sourceIdentity, carrier) { returned ->
                    returns += returned
                    assertReadback(fixture.initialPlan, carrier)
                    assertSame(Handback.Done, loan.discard())
                },
            )
            assertIs<CaptureReadResult.Filled>(returns.single())
            assertSame(loan, sink.discarded.single())
            assertEquals(1, fixture.targetPlatform.latchAttempts.size)
            assertEquals(1, fixture.gles.readbackAttempts)
            assertTrue(fixture.factPort.captureFailures.isEmpty())
        } finally {
            fixture.retire()
        }
        assertEquals(1, returns.size)
        assertSame(loan, sink.discarded.single())
    }

    @Test
    fun posterErrorAfterEnqueueStillAllowsTheReadToReturnItsLoan() {
        val fixture = CaptureOwnerFixture()
        val sink = RecordingRgbaSession(borrowedByte = CARRIER_SENTINEL)
        val loan = sink.lend(fixture.initialPlan.rgbaLayout)
        val carrier = loan.buffer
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
                fixture.owner.postRead(fixture.initialPlan, opened.sourceIdentity, carrier) {
                    returns += it
                    assertReadback(fixture.initialPlan, carrier)
                    assertSame(Handback.Done, loan.discard())
                }
            }
            assertSame(rawFailure, escaped)
            assertTrue(returns.isEmpty())
            assertTrue(sink.discarded.isEmpty())

            fixture.drain()
            assertIs<CaptureReadResult.Filled>(returns.single())
            assertSame(loan, sink.discarded.single())
        } finally {
            fixture.retire()
        }
        assertEquals(1, returns.size)
        assertSame(loan, sink.discarded.single())
    }

    @Test
    fun pendingReadExcludesCompetingWorkAndReturnCanAcceptTheNextFrame() {
        CaptureOwnerFixture().use { fixture ->
            val source = fixture.open().sourceIdentity
            val owner = fixture.owner
            val plan = fixture.initialPlan
            val first = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)
            val second = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)
            val refused = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)
            val firstReturns = mutableListOf<CaptureReadResult>()
            val secondReturns = mutableListOf<CaptureReadResult>()
            fixture.deliverSourceFrame()
            assertPostAccepted(owner.postRead(plan, source, first) {
                firstReturns += it
                fixture.gles.graphics.pixelSeed = { 37 }
                fixture.targetPlatform.listenerFor(fixture.initialSurfaceTexture).onFrameAvailable(fixture.initialSurfaceTexture)
                assertPostAccepted(owner.postRead(plan, source, second) { result -> secondReturns += result })
            })
            val competing = owner.postRead(plan, source, refused) { fail("Rejected Read produced a result") }
            for (post in listOf(competing, owner.postApply(fixture.replacementPlan))) {
                val rejection = assertIs<CapturePostResult.Rejected>(post)
                assertIs<IllegalStateException>(rejection.cause)
                rejection.acknowledgeSettlement()
            }
            fixture.drain()
            assertIs<CaptureReadResult.Filled>(firstReturns.single())
            assertIs<CaptureReadResult.Filled>(secondReturns.single())
            assertReadback(fixture.initialPlan, first)
            assertReadback(plan, second, seed = 37)
            assertUnusedCarrier(refused)
            assertEquals(listOf(source, source), fixture.factPort.sourceIdentities)
            assertTrue(fixture.factPort.applyResults.isEmpty())
        }
    }

    @Test
    fun retirementDuringPixelTransferWaitsForLoanReturn() {
        checkRetirementDuringPixelTransfer(throwAfterEntry = false)
    }

    @Test
    fun readPostExceptionDuringPixelTransferPreservesAcceptanceAndLoanReturn() {
        checkRetirementDuringPixelTransfer(throwAfterEntry = true)
    }

    private fun checkRetirementDuringPixelTransfer(throwAfterEntry: Boolean) {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        CaptureOwnerFixture(useRealCaptureThread = true).use { fixture ->
            val source = fixture.open().sourceIdentity
            assertTrue(fixture.factPort.sourceIdentities.isEmpty())
            fixture.deliverSourceFrame()
            assertSame(source, fixture.factPort.sourceIdentities.single())

            val sink = RecordingRgbaSession(borrowedByte = CARRIER_SENTINEL)
            val loan = sink.lend(fixture.initialPlan.rgbaLayout)
            val returns = mutableListOf<CaptureReadResult>()
            fixture.gles.graphics.afterFirstPixel = {
                entered.countDown()
                assertTrue(resume.await(5, TimeUnit.SECONDS), "Pixel transfer remained blocked")
            }
            var postThrew = false
            if (throwAfterEntry) {
                // Keep the real Capture thread inside readPixels until the caller sees the post outcome.
                fixture.nextPost = { handler, task ->
                    assertTrue(handler.post(task))
                    assertTrue(entered.await(5, TimeUnit.SECONDS), "Read never entered pixel transfer")
                    postThrew = true
                    throw IllegalStateException("Read post failed during transfer")
                }
            }
            try {
                assertPostAccepted(fixture.owner.postRead(fixture.initialPlan, source, loan.buffer) { result ->
                    returns += result
                    assertEquals(0L, resume.count, "Read returned while pixel transfer was held")
                    assertTrue(fixture.retirementEvents.isEmpty())
                    assertReadback(fixture.initialPlan, loan.buffer)
                    assertSame(Handback.Done, loan.discard())
                })
                assertEquals(throwAfterEntry, postThrew)
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                fixture.owner.requestRetirement()
                assertTrue(returns.isEmpty())
                assertTrue(sink.discarded.isEmpty())
                assertTrue(fixture.retirementEvents.isEmpty())
            } finally {
                resume.countDown()
                fixture.retire()
            }
            assertIs<CaptureReadResult.Filled>(returns.single())
            assertSame(loan, sink.discarded.single())
            fixture.assertProjectionRetiredOnce()
            fixture.assertTargetRetiredAfterListenerFence()
            fixture.assertEglRetired()
        }
    }

    @Test
    fun throwingReadPortReportsOriginalFailureOnceAndCannotStrandRetirement() {
        CaptureOwnerFixture().use { fixture ->
            val source = fixture.open().sourceIdentity
            val delivery = IllegalStateException("read receiver failed")
            fixture.factPort.onFailure = { throw IllegalArgumentException("notification failed too") }
            fixture.deliverSourceFrame()
            val carrier = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)
            val result = fixture.read(fixture.initialPlan, source, carrier) {
                fixture.owner.requestRetirement()
                fixture.assertQuitNotRequested()
                throw delivery
            }
            assertIs<CaptureReadResult.Filled>(result)
            assertReadback(fixture.initialPlan, carrier)
            assertSame(delivery, fixture.factPort.captureFailures.single())
            fixture.assertProjectionRetiredOnce()
            fixture.assertQuitRequestedOnce()
        }
    }
}
