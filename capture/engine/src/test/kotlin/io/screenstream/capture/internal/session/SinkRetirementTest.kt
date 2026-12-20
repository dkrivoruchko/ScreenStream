package io.screenstream.capture.internal.session

import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.Rgba8888Layout
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class SinkRetirementTest {
    private val first = PreparationId(1L, Rgba8888Layout.create(2, 2))
    private val replacement = PreparationId(2L, Rgba8888Layout.create(3, 2))

    @Test
    fun closeWaitsForTheOnlyCutoffCallToReturn() {
        val sink = LayoutTrackingSession()
        val fixture = SinkBindingFixture(sink)
        val pending = fixture.prepare(first)
        val cutoffCall = HeldCall("sink cutoff")
        sink.onCutoff = cutoffCall::hold
        fixture.locked { closeAdmissionLocked() }
        val cutoff = FutureTask { fixture.binding.tryFinishCutoffAttempt() }
        Thread(cutoff).apply { isDaemon = true }.start()
        try {
            cutoffCall.awaitEntered()
            sink.install(pending)
            assertFalse(fixture.binding.tryFinishCutoffAttempt())
            fixture.binding.requestRetirement()
            fixture.drainClose()
            assertTrue(sink.closeAttempts.isEmpty())
        } finally {
            cutoffCall.release()
            check(cutoff.get(5, TimeUnit.SECONDS))
            cutoffCall.checkReleaseObserved()
        }

        fixture.locked { freezeTerminalLocked(null) }
        fixture.binding.requestRetirement()
        fixture.drainClose()
        assertEquals(1, sink.cutoffCount)
        assertSame(first.layout, sink.closeAttempts.single())
        assertNull(sink.ownedLayout)
    }

    @Test
    fun preparationReservedBeforeCutoffCanEnterLateButCannotInstallALender() {
        val sink = LayoutTrackingSession()
        val fixture = SinkBindingFixture(sink)
        val pending = fixture.locked { reservePreparationLocked(first) }
        fixture.locked { closeAdmissionLocked() }
        assertFalse(fixture.admission())
        fixture.binding.invokePrepare(pending)
        fixture.retire()
        fixture.drainClose()
        assertTrue(sink.closeAttempts.isEmpty())

        sink.install(pending)
        assertSame(first.layout, sink.ownedLayout)
        assertNull(fixture.locked { takePreparationFactLocked() })
        assertFailsWith<IllegalStateException> { fixture.locked { lenderLocked(first) } }
        pending.reject(InputFailure(ScreenCaptureProblem.InternalFailure))
        fixture.drainClose()
        assertSame(first.layout, sink.closeAttempts.single())
        assertNull(sink.ownedLayout)
    }

    @Test
    fun throwingCutoffCannotAuthorizeCloseEvenWhenPendingSetupSettlesInsideTheHook() {
        val sink = LayoutTrackingSession()
        val fixture = SinkBindingFixture(sink)
        val pending = fixture.prepare(first)
        sink.onCutoff = {
            sink.install(pending)
            error("cutoff could not fence input")
        }
        fixture.retire()
        assertTrue(fixture.binding.tryFinishCutoffAttempt())
        fixture.binding.requestRetirement()
        fixture.drainClose()

        assertEquals(1, sink.cutoffCount)
        assertTrue(sink.closeAttempts.isEmpty())
        assertSame(first.layout, sink.ownedLayout)
        assertNull(fixture.locked { takePreparationFactLocked() })
    }

    @Test
    fun closeWaitsForRejectedReplacementEvenAfterCutoff() {
        val sink = LayoutTrackingSession()
        val fixture = SinkBindingFixture(sink)
        sink.install(fixture.prepare(first))
        assertNotNull(fixture.locked { takePreparationFactLocked() })
        val pending = fixture.prepare(replacement)
        fixture.locked { closeAdmissionLocked() }
        assertEquals(0, sink.cutoffCount)
        assertFailsWith<IllegalStateException> { fixture.locked { reservePreparationLocked(replacement) } }
        fixture.retire()
        fixture.drainClose()
        assertEquals(1, sink.cutoffCount)
        assertSame(first.layout, sink.ownedLayout)
        assertTrue(sink.closeAttempts.isEmpty())

        // The sink retires the displaced storage and skips successor setup after cutoff.
        sink.ownedLayout = null
        pending.reject(InputFailure(ScreenCaptureProblem.CaptureUnavailable))
        fixture.drainClose()
        assertNull(sink.closeAttempts.single())
        assertNull(fixture.locked { takePreparationFactLocked() })
    }

    @Test
    fun rejectedOrThrowingCloseDispatchCannotBeRetriedEvenAfterPlacement() {
        for (mode in CloseDispatch.entries) {
            val sink = LayoutTrackingSession()
            var firstAttempt = true
            val placed = ArrayDeque<Runnable>()
            val fixture = SinkBindingFixture(sink, NonInlineDispatcher { task ->
                if (firstAttempt) {
                    firstAttempt = false
                    when (mode) {
                        CloseDispatch.Reject -> return@NonInlineDispatcher false
                        CloseDispatch.Throw -> error("before placement")
                        CloseDispatch.PlaceThenThrow -> {
                            placed.addLast(task)
                            error("after placement")
                        }
                    }
                }
                // Any unauthorized retry succeeds, exposing the mistake through actual close.
                placed.addLast(task)
                true
            })
            sink.install(fixture.prepare(first))
            fixture.retire()
            fixture.binding.requestRetirement()
            assertSame(first.layout, sink.ownedLayout)
            while (placed.isNotEmpty()) placed.removeFirst().run()
            if (mode == CloseDispatch.PlaceThenThrow) {
                assertSame(first.layout, sink.closeAttempts.single())
                assertNull(sink.ownedLayout)
            } else {
                assertTrue(sink.closeAttempts.isEmpty())
                assertSame(first.layout, sink.ownedLayout)
            }
        }
    }

    @Test
    fun closeHookExceptionLeavesStorageUnreleasedWithoutAnotherAttempt() {
        val sink = LayoutTrackingSession()
        val fixture = SinkBindingFixture(sink)
        sink.install(fixture.prepare(first))
        sink.onClose = { error("release failed") }
        fixture.retire()
        fixture.drainClose()
        sink.onClose = {}
        fixture.binding.requestRetirement()
        fixture.drainClose()

        assertSame(first.layout, sink.closeAttempts.single())
        assertSame(first.layout, sink.ownedLayout)
    }

    private enum class CloseDispatch { Reject, Throw, PlaceThenThrow }
}
