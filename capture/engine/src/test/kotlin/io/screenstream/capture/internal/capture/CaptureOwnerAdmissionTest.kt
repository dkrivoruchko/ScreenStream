package io.screenstream.capture.internal.capture

import android.os.Build
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class CaptureOwnerAdmissionTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun closedAdmissionRejectsFirstOpenAndApplyWithoutPosting() {
        CaptureOwnerFixture().use { fixture ->
            fixture.owner.adoptProjection(fixture.projection)
            fixture.owner.requestRetirement()
            fixture.nextPost = { _, _ -> fail("Closed Capture attempted to post ordinary work") }
            val open = assertIs<CapturePostResult.Rejected>(fixture.owner.postOpen(fixture.initialPlan))
            val apply = assertIs<CapturePostResult.Rejected>(fixture.owner.postApply(fixture.initialPlan))
            assertNull(open.cause)
            assertNull(apply.cause)
            open.acknowledgeSettlement()
            apply.acknowledgeSettlement()
            assertTrue(fixture.factPort.openResults.isEmpty())
            assertTrue(fixture.factPort.applyResults.isEmpty())
        }
    }

    @Test
    fun revokedOpenStaysInertAndHoldsQuitUntilRejectionIsAcknowledged() = runTest {
        CaptureOwnerFixture().use { fixture ->
            val postFailure = IllegalStateException("Open post threw after enqueue")
            fixture.owner.adoptProjection(fixture.projection)
            fixture.nextPost = { handler, task ->
                check(handler.post(task))
                throw postFailure
            }

            val rejected = assertIs<CapturePostResult.Rejected>(fixture.owner.postOpen(fixture.initialPlan))
            assertSame(postFailure, rejected.cause)
            fixture.drain()
            assertTrue(fixture.factPort.openResults.isEmpty())
            assertTrue(fixture.projectionPlatform.registeredCallbacks.isEmpty())
            assertTrue(fixture.projectionPlatform.creationRequests.isEmpty())

            fixture.retire()
            assertEquals(listOf(RetirementEvent.ProjectionStopped), fixture.retirementEvents)
            fixture.projectionStopCompletion.await()
            fixture.assertQuitNotRequested()
            rejected.acknowledgeSettlement()
            fixture.assertQuitRequestedOnce()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun revokedApplyHoldsAdmissionUntilAcknowledgedAndCannotStealTheNextResult() {
        CaptureOwnerFixture().use { fixture ->
            val source = fixture.open().sourceIdentity
            val failure = IllegalStateException("post threw after enqueue")
            fixture.nextPost = { handler, task ->
                check(handler.post(task))
                throw failure
            }
            val rejected = assertIs<CapturePostResult.Rejected>(fixture.owner.postApply(fixture.replacementPlan))
            assertSame(failure, rejected.cause)
            val retry = capturePlan(4, 4, densityDpi = 420)
            val busy = assertIs<CapturePostResult.Rejected>(fixture.owner.postApply(retry))
            assertIs<IllegalStateException>(busy.cause)
            busy.acknowledgeSettlement()
            rejected.acknowledgeSettlement()
            val applied = assertIs<CaptureApplyResult.Applied>(fixture.applyPlan(retry))
            assertSame(source, applied.sourceIdentity)
            assertSame(retry, applied.plan)
            assertEquals(listOf(fixture.initialSurface), fixture.projectionPlatform.offeredSurfaces)
            assertEquals(DisplayConfiguration(4, 4, 420), fixture.projectionPlatform.configuredDisplay)
            assertSame(applied, fixture.factPort.applyResults.single())
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun retirementCutsOffAnAcceptedReplacementWithoutChangingTheSurface() {
        CaptureOwnerFixture().use { fixture ->
            val source = fixture.open().sourceIdentity
            val previous = capturePlan(4, 4, densityDpi = 420)
            val applied = assertIs<CaptureApplyResult.Applied>(fixture.applyPlan(previous))
            assertSame(source, applied.sourceIdentity)
            assertPostAccepted(fixture.owner.postApply(fixture.replacementPlan))
            fixture.retire()
            assertEquals(listOf(applied, CaptureApplyResult.CutoffInert), fixture.factPort.applyResults)
            assertEquals(listOf(fixture.initialSurface), fixture.projectionPlatform.offeredSurfaces)
            fixture.assertQuitRequestedOnce()
        }
    }
}
