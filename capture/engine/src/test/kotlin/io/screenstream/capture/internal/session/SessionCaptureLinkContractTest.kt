package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.ColorMode
import io.screenstream.capture.ImageRect
import io.screenstream.capture.Mirror
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.internal.capture.CaptureApplyResult
import io.screenstream.capture.internal.capture.CaptureFailureScope
import io.screenstream.capture.internal.capture.CaptureOpenResult
import io.screenstream.capture.internal.capture.CapturePlan
import io.screenstream.capture.internal.capture.CaptureProjectionIdentity
import io.screenstream.capture.internal.capture.CaptureReadResult
import io.screenstream.capture.internal.capture.CaptureSourceIdentity
import io.screenstream.capture.internal.capture.CaptureTargetMode
import io.screenstream.capture.internal.capture.ProjectionOwner
import io.screenstream.capture.internal.capture.SessionCaptureOwner
import io.screenstream.capture.internal.capture.SourceAvailability
import io.screenstream.capture.internal.session.production.SessionReadBridge
import io.screenstream.capture.testutil.TestInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class SessionCaptureLinkContractTest {
    // Verification: CAP-01
    // Verification: CAP-02
    @Test
    fun wrongSuccessfulOpenOrApplyLeavesTheExactReturnAdmissible() {
        val fixture = LinkFixture()
        val link = fixture.link
        val openPlan = capturePlan(widthPx = 2)
        val openRequest = link.prepareOpenLocked(openPlan)
        val openingSource = fixture.newSource()
        val wrongSource = fixture.newSource()

        assertNull(link.recordOpenReturnedLocked(fixture.opened(capturePlan(widthPx = 2), wrongSource)))
        assertNull(link.recordOpenReturnedLocked(CaptureOpenResult.Opened(openPlan, wrongSource, fixture.foreignProjection)))
        assertNull(link.takeOpenFactLocked())
        assertFalse(link.recordSourceAvailableLocked(wrongSource))

        val opened = fixture.opened(openPlan, openingSource)
        assertNotNull(link.recordOpenReturnedLocked(opened))
        val openFact = assertNotNull(link.takeOpenFactLocked())
        assertSame(openRequest, openFact.request)
        val returnedOpen = assertIs<CaptureOpenResult.Opened>(openFact.result)
        assertSame(openPlan, returnedOpen.plan)
        assertSame(openingSource, returnedOpen.sourceIdentity)
        assertSame(fixture.projection, returnedOpen.projectionIdentity)
        link.recordOpenCommittedLocked()
        assertTrue(link.recordSourceAvailableLocked(openingSource))

        val applyPlan = capturePlan(widthPx = 3)
        val applyRequest = link.prepareApplyLocked(configRevision = 2L, plan = applyPlan)
        assertNull(link.recordApplyReturnedLocked(CaptureApplyResult.Applied(capturePlan(widthPx = 3), wrongSource)))
        assertNull(link.takeApplyFactLocked())
        assertFalse(link.recordSourceAvailableLocked(wrongSource))
        assertTrue(link.recordSourceAvailableLocked(openingSource))

        val appliedSource = fixture.newSource()
        val applied = CaptureApplyResult.Applied(applyPlan, appliedSource)
        assertNotNull(link.recordApplyReturnedLocked(applied))
        val applyFact = assertNotNull(link.takeApplyFactLocked())
        assertSame(applyRequest, applyFact.request)
        val returnedApply = assertIs<CaptureApplyResult.Applied>(applyFact.result)
        assertSame(applyPlan, returnedApply.plan)
        assertSame(appliedSource, returnedApply.sourceIdentity)
        assertFalse(link.recordSourceAvailableLocked(openingSource))
        assertTrue(link.recordSourceAvailableLocked(appliedSource))
    }

    // Verification: CAP-02
    @Test
    fun onlyPositiveCurrentEvidenceWithOpenAdmissionRestoresTheReadOpportunity() {
        val fixture = LinkFixture()
        val link = fixture.link
        val source = fixture.commitOpen()
        assertNull(link.installReadLocked(newRead()))

        val failedReservation = fixture.beginRead(source)
        fixture.returnRead(failedReservation, readFailure(available = false))
        assertNull(link.installReadLocked(newRead()))

        val closingRead = fixture.beginRead(source)
        fixture.returnRead(closingRead, readFailure(available = true), allowRestore = false)
        assertNull(link.installReadLocked(newRead()))

        val recoverableRead = fixture.beginRead(source)
        fixture.returnRead(recoverableRead, readFailure(available = true))

        val nextRead = newRead()
        val restoredRequest = assertNotNull(link.installReadLocked(nextRead))
        assertSame(source, restoredRequest.sourceIdentity)
        fixture.returnRead(nextRead, CaptureReadResult.Filled(readbackDurationNanos = 1L))
        assertNull(link.installReadLocked(newRead()))
    }

    // Verification: CAP-02
    // Verification: CAP-05
    @Test
    fun definiteRejectionAndDisplacedSourceCannotRestoreAReadOpportunity() {
        val fixture = LinkFixture()
        val link = fixture.link
        val initialSource = fixture.commitOpen()
        val rejectedRead = newRead()
        assertTrue(link.recordSourceAvailableLocked(initialSource))
        val submitted = assertNotNull(link.installReadLocked(rejectedRead))

        val rejected = assertNotNull(link.recordReadDispatchRejectionLocked(rejectedRead))
        assertSame(submitted, rejected)
        assertTrue(link.settleRejectedReadLocked(rejected))
        assertNull(link.installReadLocked(newRead()))

        val replacementSource = fixture.newSource()
        val replacementPlan = capturePlan(widthPx = 3)
        link.prepareApplyLocked(configRevision = 2L, plan = replacementPlan)
        assertNotNull(link.recordApplyReturnedLocked(CaptureApplyResult.Applied(replacementPlan, replacementSource)))
        assertNotNull(link.takeApplyFactLocked())
        assertFalse(link.recordSourceAvailableLocked(initialSource))
        assertNull(link.installReadLocked(newRead()))

        val replacementRead = fixture.beginRead(replacementSource)
        assertSame(
            SessionCaptureLink.ReadReturnAdmission.MismatchOrDuplicate,
            link.recordReadReturnedLocked(rejectedRead, readFailure(available = true), allowSourceOpportunityRestore = true),
        )
        assertNull(link.takeReturnedReadLocked())
        // Link-only probe: a fresh, uninstalled loan cannot be rejected by a prior bridge settlement.
        val uninstalledRead = newRead()
        assertSame(
            SessionCaptureLink.ReadReturnAdmission.MismatchOrDuplicate,
            link.recordReadReturnedLocked(uninstalledRead, readFailure(available = true), allowSourceOpportunityRestore = true),
        )
        assertNull(link.takeReturnedReadLocked())
        fixture.returnRead(replacementRead, readFailure(available = false))
        assertNull(link.installReadLocked(newRead()))
    }

    // Verification: CAP-02
    @Test
    fun ownerInvalidationClearsAnOpportunityRecordedDuringTheRead() {
        val fixture = LinkFixture()
        val source = fixture.commitOpen()
        val read = fixture.beginRead(source)
        assertTrue(fixture.link.recordSourceAvailableLocked(source))

        fixture.returnRead(read, readFailure(available = false, scope = CaptureFailureScope.OwnerInvalidated))

        assertNull(fixture.link.installReadLocked(newRead()))
    }

    // Verification: CAP-01
    @Test
    fun matchingContentFactsWaitForOpenCommitAndOnlyTheLatestAreDelivered() {
        val fixture = LinkFixture()
        val link = fixture.link
        val plan = capturePlan(widthPx = 2)
        link.prepareOpenLocked(plan)
        fixture.recordContentFacts(widthPx = 8, heightPx = 6, isVisible = false)
        fixture.recordContentFacts(widthPx = 9, heightPx = 7, isVisible = true)
        assertNull(link.recordResizeFactLocked(fixture.foreignProjection, widthPx = 10, heightPx = 8))
        assertFalse(link.recordVisibilityLocked(fixture.foreignProjection, isVisible = false))
        assertNull(link.takeResizeFactLocked())
        assertNull(link.takeVisibilityLocked())

        assertNotNull(link.recordOpenReturnedLocked(fixture.opened(plan, fixture.newSource())))
        assertNotNull(link.takeOpenFactLocked())
        assertNull(link.takeResizeFactLocked())
        assertNull(link.takeVisibilityLocked())

        link.recordOpenCommittedLocked()
        val resize = assertNotNull(link.takeResizeFactLocked())
        assertEquals(9, resize.widthPx)
        assertEquals(7, resize.heightPx)
        assertEquals(true, link.takeVisibilityLocked())
        assertNull(link.takeResizeFactLocked())
        assertNull(link.takeVisibilityLocked())
    }

    // Verification: CAP-01
    @Test
    fun failedOrCutoffOpenLeavesNoContentFactsAndKeepsTheStopIdentityUntilFreeze() {
        val failure = CaptureOpenResult.Failed(ScreenCaptureProblem.CaptureUnavailable, IllegalStateException("Open failed"))
        for (result in listOf(failure, CaptureOpenResult.CutoffInert)) {
            val fixture = LinkFixture()
            val link = fixture.link
            link.prepareOpenLocked(capturePlan(widthPx = 2))
            fixture.recordContentFacts(widthPx = 8, heightPx = 6, isVisible = false)
            assertNull(link.takeResizeFactLocked())
            assertNull(link.takeVisibilityLocked())
            assertTrue(link.matchesProjectionIdentityLocked(fixture.projection))
            assertFalse(link.matchesProjectionIdentityLocked(fixture.foreignProjection))

            assertNotNull(link.recordOpenReturnedLocked(result))
            val returned = assertNotNull(link.takeOpenFactLocked()).result
            if (result is CaptureOpenResult.Failed) {
                val failed = assertIs<CaptureOpenResult.Failed>(returned)
                assertSame(result.problem, failed.problem)
                assertSame(result.cause, failed.cause)
            } else {
                assertSame(CaptureOpenResult.CutoffInert, returned)
            }
            assertNull(link.takeResizeFactLocked())
            assertNull(link.takeVisibilityLocked())
            assertNull(link.recordResizeFactLocked(fixture.projection, widthPx = 9, heightPx = 7))
            assertFalse(link.recordVisibilityLocked(fixture.projection, isVisible = true))
            assertTrue(link.matchesProjectionIdentityLocked(fixture.projection))

            link.freezeTerminalLocked(activeRead = null)
            assertFalse(link.matchesProjectionIdentityLocked(fixture.projection))
            assertNull(link.takeResizeFactLocked())
            assertNull(link.takeVisibilityLocked())
        }
    }

    // Verification: CAP-01
    @Test
    fun failedOrCutoffOpenDiscardsHeldContentFactsBeforeFreeze() {
        val failure = CaptureOpenResult.Failed(ScreenCaptureProblem.CaptureUnavailable, IllegalStateException("Open failed"))
        for (result in listOf(failure, CaptureOpenResult.CutoffInert)) {
            val fixture = LinkFixture()
            val link = fixture.link
            link.prepareOpenLocked(capturePlan(widthPx = 2))
            fixture.recordContentFacts(widthPx = 8, heightPx = 6, isVisible = false)
            assertNotNull(link.recordOpenReturnedLocked(result))
            assertNotNull(link.takeOpenFactLocked())

            // Link-only probe: commit synthetic success to expose stale facts. A real Session does not retry Open.
            fixture.commitOpen()
            assertNull(link.takeResizeFactLocked())
            assertNull(link.takeVisibilityLocked())
        }
    }

    // Link-only probes serialize calls and play the Coordinator's side of each handoff.
    private class LinkFixture {
        private val owner = mockk<SessionCaptureOwner>()
        val projection = CaptureProjectionIdentity(owner, ProjectionOwner.Token())
        val foreignProjection = CaptureProjectionIdentity(owner, ProjectionOwner.Token())
        val link = SessionCaptureLink(coordinator = mockk())

        init {
            val mediaProjection = mockk<MediaProjection>()
            every { owner.adoptProjection(refEq(mediaProjection)) } returns projection
            link.bindOwnerLocked(owner, mediaProjection)
        }

        fun newSource(): CaptureSourceIdentity = CaptureSourceIdentity(owner, SourceAvailability())

        fun opened(plan: CapturePlan, source: CaptureSourceIdentity): CaptureOpenResult.Opened =
            CaptureOpenResult.Opened(plan, source, projection)

        fun commitOpen(): CaptureSourceIdentity {
            val plan = capturePlan(widthPx = 2)
            val source = newSource()
            link.prepareOpenLocked(plan)
            checkNotNull(link.recordOpenReturnedLocked(opened(plan, source)))
            checkNotNull(link.takeOpenFactLocked())
            link.recordOpenCommittedLocked()
            return source
        }

        fun beginRead(source: CaptureSourceIdentity): SessionReadBridge {
            check(link.recordSourceAvailableLocked(source))
            return newRead().also { checkNotNull(link.installReadLocked(it)) }
        }

        fun returnRead(read: SessionReadBridge, result: CaptureReadResult, allowRestore: Boolean = true) {
            assertSame(
                SessionCaptureLink.ReadReturnAdmission.Recorded,
                link.recordReadReturnedLocked(read, result, allowSourceOpportunityRestore = allowRestore),
            )
            assertSame(read, link.takeReturnedReadLocked())
            val returned = read.requireClaimedResult()
            when (result) {
                is CaptureReadResult.Failed -> {
                    val failed = assertIs<CaptureReadResult.Failed>(returned)
                    assertSame(result.problem, failed.problem)
                    assertSame(result.cause, failed.cause)
                    assertSame(result.scope, failed.scope)
                    assertEquals(result.sourceMayHaveBeenConsumed, failed.sourceMayHaveBeenConsumed)
                    assertEquals(result.sourceOpportunityAvailable, failed.sourceOpportunityAvailable)
                }

                is CaptureReadResult.Filled ->
                    assertEquals(result.readbackDurationNanos, assertIs<CaptureReadResult.Filled>(returned).readbackDurationNanos)

                CaptureReadResult.CutoffInert -> assertSame(CaptureReadResult.CutoffInert, returned)
            }
        }

        fun recordContentFacts(widthPx: Int, heightPx: Int, isVisible: Boolean) {
            assertNotNull(link.recordResizeFactLocked(projection, widthPx, heightPx))
            assertTrue(link.recordVisibilityLocked(projection, isVisible))
        }
    }

    private companion object {
        private fun capturePlan(widthPx: Int): CapturePlan = CapturePlan(
            appliedSourceRect = ImageRect.create(leftPx = 0, topPx = 0, rightPx = widthPx, bottomPx = 2),
            rotation = Rotation.Degrees0,
            mirror = Mirror.None,
            colorMode = ColorMode.Color,
            sourceWidthPx = widthPx,
            sourceHeightPx = 2,
            densityDpi = 320,
            targetMode = CaptureTargetMode.Full,
            minimumTargetWidthPx = widthPx,
            minimumTargetHeightPx = 2,
            rgbaLayout = Rgba8888Layout.create(widthPx = 2, heightPx = 2),
        )

        private fun newRead(): SessionReadBridge = SessionReadBridge(record = mockk(), input = TestInput()) { _, _ ->
            error("The test drives the Coordinator's Read return ingress")
        }

        private fun readFailure(
            available: Boolean,
            scope: CaptureFailureScope = CaptureFailureScope.OperationLocal,
        ): CaptureReadResult.Failed = CaptureReadResult.Failed(
            problem = ScreenCaptureProblem.InternalFailure,
            cause = IllegalStateException("Read failed"),
            sourceMayHaveBeenConsumed = false,
            scope = scope,
            sourceOpportunityAvailable = available,
        )
    }
}
