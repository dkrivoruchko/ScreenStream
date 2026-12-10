package io.screenstream.capture.vnc.capture

import io.screenstream.capture.Mirror
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.encoder.CaptureInputChange
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.vnc.RfbRectangle
import io.screenstream.capture.vnc.VncEncodingSession
import io.screenstream.capture.vnc.testutil.CaptureFixture
import io.screenstream.capture.vnc.testutil.GatedZrleEncode
import io.screenstream.capture.vnc.testutil.QueuedExecutor
import io.screenstream.capture.vnc.testutil.TestInputEvents
import io.screenstream.capture.vnc.testutil.ZrleReader
import io.screenstream.capture.vnc.testutil.bytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class VncConcurrentFrameAccessTest {
    @Test
    fun independentPeerReadsPreserveOriginalPixelsUntilBothEncodesFinish() {
        CaptureFixture(1, 1, QueuedExecutor()).use { capture ->
            val events = TestInputEvents()
            val revision = capture.prepareAndActivate(events = events)
            val original = capture.submit(revision) { _, _ -> 0x814365 }
            GatedZrleEncode(capture, original).use { first ->
                GatedZrleEncode(capture, original).use { second ->
                    first.awaitEntry()
                    second.awaitEntry()
                    capture.withBusyInput(revision) {
                        first.finishAndAssertSinglePixel(bytes(0x81, 0x43, 0x65))
                        when (val result = capture.session.tryBorrow()) {
                            is EncoderInputResult.Borrowed -> capture.submit(revision, loan = result) { _, _ -> 0xabcdef }
                            EncoderInputResult.Busy -> Unit
                            else -> error("Unexpected borrow result: $result")
                        }
                        second.finishAndAssertSinglePixel(bytes(0x81, 0x43, 0x65))
                        capture.dispatchPending()
                        assertEquals(1, events.availableCount)
                        assertSame(EncodingInputSettlement.Settled, capture.borrow().discard())
                    }
                }
            }
        }
    }

    @Test
    fun continuityLossAllowsCompatiblePreparationWhileOlderEncodesFinish() {
        CaptureFixture(1, 1, QueuedExecutor()).use { capture ->
            val before = capture.prepareAndActivate()
            val replacement = TestInputEvents()
            capture.withBusyInput(before) { latest ->
                before.status = CaptureRevision.Status.Obsolete
                capture.session.onCaptureInputChanged(CaptureInputChange.Paused(imageContinuityLost = false, frameRateChanged = true))
                capture.session.prepare(capture.layout, replacement)
                capture.dispatchPending()

                capture.session.onCaptureInputChanged(CaptureInputChange.Paused(imageContinuityLost = true, frameRateChanged = false))
                capture.dispatchPending()
                assertNull(replacement.awaitPreparation())
                assertNull(capture.captureEncoder.latestFrameInfo.value)

                val after = capture.revision(ScreenCaptureParameters.DEFAULT.copy(mirror = Mirror.Horizontal))
                capture.activate(after)
                val fresh = capture.submit(after) { _, _ -> 0x345678 }
                VncEncodingSession().use { peer ->
                    assertNull(capture.encodeRaw(peer, latest))
                    assertContentEquals(bytes(0, 0x34, 0x56, 0x78), capture.encodeRaw(peer, fresh))
                }
            }
        }
    }

    @Test
    fun sameByteCountShapeChangeWaitsForTheEnteredEncodeBeforeLendingNewGeometry() {
        CaptureFixture(2, 1, QueuedExecutor()).use { capture ->
            val revision = capture.prepareAndActivate()
            val frame = capture.submit(revision) { x, _ -> if (x == 0) 0x123456 else 0x876543 }
            val replacement = TestInputEvents()
            val newLayout = Rgba8888Layout.create(1, 2)
            GatedZrleEncode(capture, frame).use { entered ->
                entered.awaitEntry()
                revision.status = CaptureRevision.Status.Obsolete
                capture.session.onCaptureInputChanged(CaptureInputChange.Paused(imageContinuityLost = true, frameRateChanged = false))
                capture.session.prepare(newLayout, replacement)
                capture.dispatchPending()
                assertTrue(replacement.preparations.isEmpty())

                ZrleReader().use { decoder ->
                    assertContentEquals(bytes(0x12, 0x34, 0x56, 0x87, 0x65, 0x43), decoder.read(entered.finish(), 2, 1, 3))
                }
            }
            capture.dispatchPending()
            assertNull(replacement.awaitPreparation())
            assertNull(capture.captureEncoder.latestFrameInfo.value)

            val nextRevision = capture.revision(layout = newLayout)
            capture.activate(nextRevision)
            val loan = capture.borrow()
            capture.assertCompatibleLoan(loan, layout = newLayout)
            val fresh = capture.submit(nextRevision, loan = loan, layout = newLayout) { _, y -> if (y == 0) 0xabcdef else 0xfedcba }
            assertEquals(1, fresh.outputInfo.finalImageSize.widthPx)
            assertEquals(2, fresh.outputInfo.finalImageSize.heightPx)
            VncEncodingSession().use { peer ->
                assertContentEquals(bytes(0, 0xfe, 0xdc, 0xba), capture.encodeRaw(peer, fresh, RfbRectangle(0, 1, 1, 1)))
            }
        }
    }

    @Test
    fun cutoffRefusesNewAccessButEnteredEncodesFinishWithOriginalPixels() {
        CaptureFixture(65, 1, QueuedExecutor()).use { capture ->
            val revision = capture.prepareAndActivate()
            val frame = capture.submit(revision) { x, _ -> if (x == 64) 0x123456 else 0x734563 }
            val replacement = TestInputEvents()
            GatedZrleEncode(capture, frame).use { first ->
                GatedZrleEncode(capture, frame).use { second ->
                    first.awaitEntry()
                    second.awaitEntry()
                    capture.session.prepare(Rgba8888Layout.create(1, 65), replacement)
                    capture.session.requestCutoff()
                    capture.dispatchPending()
                    assertNull(capture.captureEncoder.latestFrameInfo.value)
                    VncEncodingSession().use { peer -> assertNull(capture.encodeRaw(peer, frame)) }
                    assertIs<EncoderInputFailure>(replacement.awaitPreparation())
                    capture.session.requestClose()

                    val solidPixels = bytes(0x73, 0x45, 0x63)
                    val expected = ByteArray(64 * 3) { solidPixels[it % 3] } + bytes(0x12, 0x34, 0x56)
                    for (entered in listOf(first, second)) {
                        ZrleReader().use { decoder ->
                            assertContentEquals(expected, decoder.read(entered.finish(), 65, 1, 3))
                        }
                    }
                }
            }
            capture.dispatchPending()
            assertEquals(1, replacement.preparations.size)
            assertEquals(0, replacement.availableCount)
        }
    }
}
