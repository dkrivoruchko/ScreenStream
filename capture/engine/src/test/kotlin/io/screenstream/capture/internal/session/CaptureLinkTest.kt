package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.ColorMode
import io.screenstream.capture.ImageRect
import io.screenstream.capture.Mirror
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.internal.capture.CaptureApplyResult
import io.screenstream.capture.internal.capture.CaptureFailureScope
import io.screenstream.capture.internal.capture.CaptureOpenResult
import io.screenstream.capture.internal.capture.CaptureOwner
import io.screenstream.capture.internal.capture.CapturePlan
import io.screenstream.capture.internal.capture.CaptureProjectionIdentity
import io.screenstream.capture.internal.capture.CaptureReadResult
import io.screenstream.capture.internal.capture.CaptureSourceIdentity
import io.screenstream.capture.internal.capture.CaptureTargetMode
import io.screenstream.capture.internal.capture.ProjectionOwner
import io.screenstream.capture.internal.capture.SourceAvailability
import io.screenstream.capture.internal.session.frame.CaptureReadBridge
import io.screenstream.capture.internal.session.frame.FrameProduction
import io.screenstream.capture.sink.Rgba8888Layout
import io.screenstream.capture.sink.TestRgbaLoan
import io.screenstream.capture.sink.activeTestRevision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class CaptureLinkTest {
    @Test
    fun mismatchedOpenCannotReplaceTheRequestedPlanOrProjection() {
        val fixture = CaptureLinkFixture()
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
    }

    @Test
    fun mismatchedApplyLeavesTheCurrentSourceUntilExactReplacement() {
        val fixture = CaptureLinkFixture()
        val link = fixture.link
        val openingSource = fixture.commitOpen()
        val wrongSource = fixture.newSource()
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
        assertNull(link.installReadLocked(newRead()))
        val read = fixture.beginRead(appliedSource)
        fixture.returnRead(read, CaptureReadResult.Filled(1L))
    }

    @Test
    fun retryRequiresAvailabilityAndOpenAdmissionEvenIfTheSourceWasConsumed() {
        val fixture = CaptureLinkFixture()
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
        // The availability bit remains decisive even when an earlier image may have been consumed.
        val retry = newRead()
        assertSame(source, assertNotNull(link.installReadLocked(retry)).sourceIdentity)
        fixture.returnRead(retry, readFailure(available = true, consumed = true))

        val nextRead = newRead()
        val restoredRequest = assertNotNull(link.installReadLocked(nextRead))
        assertSame(source, restoredRequest.sourceIdentity)
        fixture.returnRead(nextRead, CaptureReadResult.Filled(readbackDurationNanos = 1L))
        assertNull(link.installReadLocked(newRead()))
    }

    @Test
    fun dispatchRejectionConsumesTheOpportunityAndBlocksFreezeUntilCleared() {
        val fixture = CaptureLinkFixture()
        val link = fixture.link
        val initialSource = fixture.commitOpen()
        val rejectedRead = newRead()
        assertTrue(link.recordSourceAvailableLocked(initialSource))
        val submitted = assertNotNull(link.installReadLocked(rejectedRead))

        val rejected = assertNotNull(link.recordReadDispatchRejectionLocked(rejectedRead))
        assertSame(submitted, rejected)
        assertFalse(link.canFreezeTerminalLocked(null))
        assertNull(link.recordReadDispatchRejectionLocked(rejectedRead))
        assertTrue(link.clearRejectedReadLocked(rejected))
        assertFalse(link.clearRejectedReadLocked(rejected))
        assertTrue(link.canFreezeTerminalLocked(null))
        assertNull(link.installReadLocked(newRead()))
    }

    @Test
    fun rejectedAndForeignReturnsCannotDisplaceAReplacementRead() {
        val fixture = CaptureLinkFixture()
        val link = fixture.link
        val initialSource = fixture.commitOpen()
        val rejectedRead = fixture.beginRead(initialSource)
        val rejected = assertNotNull(link.recordReadDispatchRejectionLocked(rejectedRead))
        assertTrue(link.clearRejectedReadLocked(rejected))
        val replacementSource = fixture.newSource()
        val replacementPlan = capturePlan(widthPx = 3)
        link.prepareApplyLocked(configRevision = 2L, plan = replacementPlan)
        assertNotNull(link.recordApplyReturnedLocked(CaptureApplyResult.Applied(replacementPlan, replacementSource)))
        assertNotNull(link.takeApplyFactLocked())
        assertFalse(link.recordSourceAvailableLocked(initialSource))
        assertNull(link.installReadLocked(newRead()))

        val replacementRead = fixture.beginRead(replacementSource)
        assertSame(
            CaptureLink.ReadReturnAdmission.MismatchOrDuplicate,
            link.recordReadReturnedLocked(rejectedRead, readFailure(available = true), allowSourceOpportunityRestore = true),
        )
        assertNull(link.takeReturnedReadLocked())
        // A foreign bridge has no prior claim that could itself reject this return.
        val uninstalledRead = newRead()
        assertSame(
            CaptureLink.ReadReturnAdmission.MismatchOrDuplicate,
            link.recordReadReturnedLocked(uninstalledRead, readFailure(available = true), allowSourceOpportunityRestore = true),
        )
        assertNull(link.takeReturnedReadLocked())
        fixture.returnRead(replacementRead, readFailure(available = false))
        assertNull(link.installReadLocked(newRead()))
        val next = fixture.beginRead(replacementSource)
        fixture.returnRead(next, CaptureReadResult.Filled(1L))
    }

    @Test
    fun ownerInvalidationClearsAnOpportunityRecordedDuringTheRead() {
        val fixture = CaptureLinkFixture()
        val source = fixture.commitOpen()
        val read = fixture.beginRead(source)
        assertTrue(fixture.link.recordSourceAvailableLocked(source))

        fixture.returnRead(read, readFailure(available = false, scope = CaptureFailureScope.OwnerInvalidated))

        assertNull(fixture.link.installReadLocked(newRead()))
    }

    @Test
    fun matchingContentFactsWaitForOpenCommitAndOnlyTheLatestAreDelivered() {
        val fixture = CaptureLinkFixture()
        val link = fixture.link
        val plan = capturePlan(widthPx = 2)
        link.prepareOpenLocked(plan)
        fixture.recordContentFacts(widthPx = 8, heightPx = 6, isVisible = false)
        fixture.recordContentFacts(widthPx = 9, heightPx = 7, isVisible = true)
        assertNull(link.recordResizeFactLocked(fixture.projection, widthPx = 0, heightPx = 8))
        assertNull(link.recordResizeFactLocked(fixture.projection, widthPx = 10, heightPx = -1))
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

    @Test
    fun failedAndCutoffOpenBlockContentButKeepTheStopIdentityUntilFreeze() {
        val failure = CaptureOpenResult.Failed(ScreenCaptureProblem.CaptureUnavailable, IllegalStateException("Open failed"))
        for (result in listOf(failure, CaptureOpenResult.CutoffInert)) {
            val fixture = CaptureLinkFixture()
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

            assertTrue(link.canFreezeTerminalLocked(readToDetach = null))
            link.commitTerminalFreezeLocked(readToDetach = null)
            assertFalse(link.matchesProjectionIdentityLocked(fixture.projection))
            assertNull(link.takeResizeFactLocked())
            assertNull(link.takeVisibilityLocked())
        }
    }

    @Test
    fun sameSourceApplyAndRecoverableFailuresPreserveOneOpportunity() {
        val fixture = CaptureLinkFixture()
        val link = fixture.link
        val source = fixture.commitOpen()
        val plan = capturePlan(widthPx = 2)
        val cause = IllegalStateException("Recoverable Apply failure")
        // The successful Apply installs a distinct plan. Both failures must retain that plan.
        val outcomes = listOf(
            CaptureApplyResult.Applied(plan, source),
            CaptureApplyResult.ResourceDenied(cause),
            CaptureApplyResult.Failed(ScreenCaptureProblem.InternalFailure, cause, CaptureFailureScope.OperationLocal),
        )
        for ((index, outcome) in outcomes.withIndex()) {
            assertTrue(link.recordSourceAvailableLocked(source))
            assertTrue(link.recordSourceAvailableLocked(source))
            val proposal = if (outcome is CaptureApplyResult.Applied) plan else capturePlan(widthPx = 2 + index)
            val apply = link.prepareApplyLocked(2L + index, proposal)
            assertNull(link.installReadLocked(newRead()))
            assertNotNull(link.recordApplyReturnedLocked(outcome))
            val fact = assertNotNull(link.takeApplyFactLocked())
            assertSame(apply, fact.request)
            when (outcome) {
                is CaptureApplyResult.Applied -> {
                    val applied = assertIs<CaptureApplyResult.Applied>(fact.result)
                    assertSame(plan, applied.plan)
                    assertSame(source, applied.sourceIdentity)
                }

                is CaptureApplyResult.ResourceDenied ->
                    assertSame(cause, assertIs<CaptureApplyResult.ResourceDenied>(fact.result).cause)

                is CaptureApplyResult.Failed -> {
                    val failed = assertIs<CaptureApplyResult.Failed>(fact.result)
                    assertEquals(outcome.problem, failed.problem)
                    assertEquals(outcome.scope, failed.scope)
                    assertSame(cause, failed.cause)
                }

                CaptureApplyResult.CutoffInert -> error("Unexpected cutoff during same-source Apply")
            }
            val read = newRead()
            val request = assertNotNull(link.installReadLocked(read))
            assertSame(plan, request.plan)
            assertSame(source, request.sourceIdentity)
            fixture.returnRead(read, CaptureReadResult.Filled(5L))
            assertNull(link.installReadLocked(newRead()))
        }
    }

    @Test
    fun operationLocalFailureDoesNotEraseAnIndependentNewOpportunity() {
        val fixture = CaptureLinkFixture()
        val source = fixture.commitOpen()
        val read = fixture.beginRead(source)
        assertTrue(fixture.link.recordSourceAvailableLocked(source))
        fixture.returnRead(read, readFailure(available = false, consumed = true))
        val next = newRead()
        assertSame(source, assertNotNull(fixture.link.installReadLocked(next)).sourceIdentity)
        fixture.returnRead(next, CaptureReadResult.Filled(0L))
        assertNull(fixture.link.installReadLocked(newRead()))
    }

    @Test
    fun freezeAllowsOneLateReturnForTheDetachedRead() {
        checkDetachedRead(reject = false)
    }

    @Test
    fun freezeAllowsOneLateRejectionForTheDetachedRead() {
        checkDetachedRead(reject = true)
    }

    private fun checkDetachedRead(reject: Boolean) {
        val fixture = CaptureLinkFixture()
        val link = fixture.link
        val source = fixture.commitOpen()
        val pending = fixture.beginRead(source)
        val foreign = newRead()
        assertFalse(link.canFreezeTerminalLocked(null))
        assertFalse(link.canFreezeTerminalLocked(foreign))
        assertTrue(link.canFreezeTerminalLocked(pending))
        link.commitTerminalFreezeLocked(pending)
        assertFalse(link.recordSourceAvailableLocked(source))

        fun report(read: CaptureReadBridge) = link.recordReadReturnedLocked(read, CaptureReadResult.CutoffInert, false)
        assertFalse(link.claimDetachedReadRejectionLocked(foreign))
        assertSame(CaptureLink.ReadReturnAdmission.MismatchOrDuplicate, report(foreign))
        assertFalse(pending.claimDetachedSettlementLocked())
        if (reject) {
            assertTrue(link.claimDetachedReadRejectionLocked(pending))
        } else {
            assertSame(CaptureLink.ReadReturnAdmission.Detached, report(pending))
            assertTrue(pending.claimDetachedSettlementLocked())
        }
        assertFalse(link.claimDetachedReadRejectionLocked(pending))
        assertSame(CaptureLink.ReadReturnAdmission.MismatchOrDuplicate, report(pending))
        assertFalse(pending.claimDetachedSettlementLocked())
        assertNull(link.takeReturnedReadLocked())
    }

    @Test
    fun returnedReadBlocksFreezeUntilClaimed() {
        checkReturnedReadFreeze(quarantine = false)
    }

    @Test
    fun quarantineAllowsFreezeWithoutClaimingTheReturnedRead() {
        checkReturnedReadFreeze(quarantine = true)
    }

    private fun checkReturnedReadFreeze(quarantine: Boolean) {
        val fixture = CaptureLinkFixture()
        val link = fixture.link
        val read = fixture.beginRead(fixture.commitOpen())
        val result = CaptureReadResult.Filled(71L)
        assertSame(CaptureLink.ReadReturnAdmission.Recorded, link.recordReadReturnedLocked(read, result, true))
        assertNull(link.recordReadDispatchRejectionLocked(read))
        assertFalse(link.canFreezeTerminalLocked(null))
        assertFalse(link.canFreezeTerminalLocked(read))
        if (quarantine) {
            link.quarantineReturnedReadLocked(read)
            assertNull(link.takeReturnedReadLocked())
            assertFalse(link.canFreezeTerminalLocked(null))
            assertFalse(link.canFreezeTerminalLocked(null, newRead()))
            assertTrue(link.canFreezeTerminalLocked(null, read))
        } else {
            assertSame(read, link.takeReturnedReadLocked())
            assertEquals(71L, assertIs<CaptureReadResult.Filled>(read.requireClaimedResultLocked()).readbackDurationNanos)
            assertTrue(link.canFreezeTerminalLocked(null))
        }
        link.commitTerminalFreezeLocked(null)
        assertNull(link.takeReturnedReadLocked())
        assertFalse(link.claimDetachedReadRejectionLocked(read))
        assertSame(CaptureLink.ReadReturnAdmission.MismatchOrDuplicate, link.recordReadReturnedLocked(read, result, false))
    }

    // Link-only probes serialize calls and play the Coordinator's side of each handoff.
    private class CaptureLinkFixture {
        private val owner = mockk<CaptureOwner>()
        val projection = CaptureProjectionIdentity(owner, ProjectionOwner.Token())
        val foreignProjection = CaptureProjectionIdentity(owner, ProjectionOwner.Token())
        val link = CaptureLink(coordinator = mockk())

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

        fun beginRead(source: CaptureSourceIdentity): CaptureReadBridge {
            check(link.recordSourceAvailableLocked(source))
            return newRead().also { checkNotNull(link.installReadLocked(it)) }
        }

        fun returnRead(read: CaptureReadBridge, result: CaptureReadResult, allowRestore: Boolean = true) {
            assertSame(
                CaptureLink.ReadReturnAdmission.Recorded,
                link.recordReadReturnedLocked(read, result, allowSourceOpportunityRestore = allowRestore),
            )
            assertSame(read, link.takeReturnedReadLocked())
            val returned = read.requireClaimedResultLocked()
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

        private fun newRead(): CaptureReadBridge = CaptureReadBridge(
            record = FrameProduction(0L).allocateRecord(1L, activeTestRevision()),
            loan = TestRgbaLoan(),
        ) { _, _ ->
            error("The test drives the Coordinator's Read return ingress")
        }

        private fun readFailure(
            available: Boolean,
            scope: CaptureFailureScope = CaptureFailureScope.OperationLocal,
            consumed: Boolean = false,
        ): CaptureReadResult.Failed = CaptureReadResult.Failed(
            problem = ScreenCaptureProblem.InternalFailure,
            cause = IllegalStateException("Read failed"),
            sourceMayHaveBeenConsumed = consumed,
            scope = scope,
            sourceOpportunityAvailable = available,
        )
    }
}
