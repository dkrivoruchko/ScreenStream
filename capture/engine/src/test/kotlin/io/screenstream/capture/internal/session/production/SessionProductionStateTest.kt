package io.screenstream.capture.internal.session.production

import io.screenstream.capture.FrameRate
import io.screenstream.capture.internal.capture.CaptureReadResult
import io.screenstream.capture.testutil.TestInput
import io.screenstream.capture.testutil.testRevision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

internal class SessionProductionStateTest {
    // Verification: SES-05
    @Test
    fun onlyInstalledReadsAdvanceSamplingCadence() {
        val production = SessionProduction(creationElapsedRealtimeNanos = 0L)
        val rate = FrameRate.SamplingInterval(1.seconds)

        val firstRead = production.createRead()
        val firstGrant = assertIs<SessionProduction.FreshGrantDecision.Grant>(production.prepareFreshGrant(rate, nowNanos = 0L))
        production.commitFreshRead(firstRead, firstGrant)
        firstRead.onReadReturned(CaptureReadResult.Filled(readbackDurationNanos = 0L))
        check(firstRead.claimReturnedLocked())
        firstRead.input.discard()
        production.clearProduction(firstRead, firstRead.record)

        val nextSampleNanos = 1_000_000_000L
        assertIs<SessionProduction.FreshGrantDecision.Grant>(production.prepareFreshGrant(rate, nextSampleNanos))
        val abandonedRead = production.createRead()
        abandonedRead.input.discard()
        production.clearUninstalledRead(abandonedRead)

        assertIs<SessionProduction.FreshGrantDecision.Grant>(production.prepareFreshGrant(rate, nextSampleNanos))
        val nextRead = production.createRead()
        val nextGrant = assertIs<SessionProduction.FreshGrantDecision.Grant>(production.prepareFreshGrant(rate, nextSampleNanos))
        production.commitFreshRead(nextRead, nextGrant)

        val early = production.prepareFreshGrant(rate, nowNanos = 1_999_999_999L)
        assertEquals(2_000_000_000L, assertIs<SessionProduction.FreshGrantDecision.Deferred>(early).targetNanos)
        assertIs<SessionProduction.FreshGrantDecision.Grant>(production.prepareFreshGrant(rate, nowNanos = 2_000_000_000L))
    }

    private fun SessionProduction.createRead(): SessionReadBridge {
        val record = allocateRecord(configRevision = 1L, captureRevision = testRevision())
        val input = TestInput()
        return createUninstalledRead(record, input, expectedByteCount = input.buffer.capacity()) { bridge, result ->
            bridge.recordReturnLocked(result)
        }
    }
}
