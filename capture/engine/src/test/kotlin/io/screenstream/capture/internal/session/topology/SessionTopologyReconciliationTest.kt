package io.screenstream.capture.internal.session.topology

import android.os.Build
import io.mockk.mockk
import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.FrameRate
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.internal.capture.CaptureProjectionIdentity
import io.screenstream.capture.internal.metrics.MetricsAttachmentLifecycle
import io.screenstream.capture.internal.metrics.MetricsSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class SessionTopologyReconciliationTest {
    // Verification: API-04
    // Verification: SES-03
    @Test
    fun pendingUpdatesConflateToLatestRequestAndEqualValueIsNoOp() {
        val topology = SessionTopology()
        val initial = ScreenCaptureParameters()
        topology.initialize(initial)
        val intermediate = initial.copy(frameRate = FrameRate.MaxFps(30))
        val newest = intermediate.copy(frameRate = FrameRate.MaxFps(70))

        topology.commitParameterUpdate(topology.prepareParameterUpdate(intermediate) ?: error("missing intermediate update"))
        topology.commitParameterUpdate(topology.prepareParameterUpdate(newest) ?: error("missing newest update"))
        val transition = topology.prepareDesiredTransition() ?: error("missing desired transition")

        assertEquals(initial, transition.previousParameters)
        assertEquals(newest, transition.parameters)
        topology.commitDesiredTransition(transition)
        assertNull(topology.prepareDesiredTransition())
        assertNull(topology.prepareParameterUpdate(newest.copy()))
    }

    // Verification: MET-03
    // Verification: SES-03
    @Test
    fun metricsCloseSettlementRequiresAPlanCandidateForTheNewSnapshot() {
        val topology = SessionTopology()
        topology.initialize(ScreenCaptureParameters())
        val metrics = CaptureMetrics(widthPx = 100, heightPx = 200, densityDpi = 300)
        val beforeCloseSettlement = MetricsSnapshot(
            metrics = metrics,
            lifecycle = MetricsAttachmentLifecycle.Completed,
            hasAdoptedHandle = true,
            isCompletionCloseSuccessful = false,
            failure = null,
        )
        val metricsUpdate = topology.prepareMetrics(
            snapshot = beforeCloseSettlement,
            platformSdkInt = Build.VERSION_CODES.R,
        ) as SessionTopology.MetricsDecision.Update
        topology.commitMetrics(metricsUpdate)

        val staleCandidate = topology.preparePlanResolution(platformSdkInt = Build.VERSION_CODES.R) as SessionTopology.PlanDecision.Install
        val afterCloseSettlement = MetricsSnapshot(
            metrics = metrics,
            lifecycle = MetricsAttachmentLifecycle.Completed,
            hasAdoptedHandle = true,
            isCompletionCloseSuccessful = true,
            failure = null,
        )
        val settlementUpdate = topology.prepareMetrics(
            snapshot = afterCloseSettlement,
            platformSdkInt = Build.VERSION_CODES.R,
        ) as SessionTopology.MetricsDecision.Update
        topology.commitMetrics(settlementUpdate)

        assertFalse(staleCandidate.isCurrent(topology))
        val current = commitCurrentPlan(topology, Build.VERSION_CODES.R)
        assertEquals(CaptureGeometry.create(100, 200, 300), current.plan.outputInfo.captureGeometry)
    }

    // Verification: SES-03
    @Test
    fun visibilityChangeInvalidatesPlanCandidateButEqualValueIsNoOp() {
        val topology = SessionTopology()
        topology.initialize(ScreenCaptureParameters())
        val snapshot = MetricsSnapshot(
            metrics = CaptureMetrics(widthPx = 100, heightPx = 200, densityDpi = 300),
            lifecycle = MetricsAttachmentLifecycle.Live,
            hasAdoptedHandle = true,
            isCompletionCloseSuccessful = false,
            failure = null,
        )
        val metricsUpdate = topology.prepareMetrics(
            snapshot = snapshot,
            platformSdkInt = Build.VERSION_CODES.R,
        ) as SessionTopology.MetricsDecision.Update
        topology.commitMetrics(metricsUpdate)
        val staleCandidate = topology.preparePlanResolution(
            platformSdkInt = Build.VERSION_CODES.R,
        ) as SessionTopology.PlanDecision.Install

        topology.recordCapturedContentVisibility(isVisible = true)

        assertFalse(staleCandidate.isCurrent(topology))
        val currentCandidate = topology.preparePlanResolution(
            platformSdkInt = Build.VERSION_CODES.R,
        ) as SessionTopology.PlanDecision.Install
        topology.recordCapturedContentVisibility(isVisible = true)
        assertTrue(currentCandidate.isCurrent(topology))
    }

    // Verification: SES-03
    @Test
    fun changedMetricsWidthInvalidatesResolvedPlanCandidate() {
        val topology = SessionTopology()
        topology.initialize(ScreenCaptureParameters())
        val initialSnapshot = readyMetrics(widthPx = 100, heightPx = 200, densityDpi = 300)
        val initialUpdate = topology.prepareMetrics(
            snapshot = initialSnapshot,
            platformSdkInt = Build.VERSION_CODES.R,
        ) as SessionTopology.MetricsDecision.Update
        topology.commitMetrics(initialUpdate)
        val stalePlan = topology.preparePlanResolution(
            platformSdkInt = Build.VERSION_CODES.R,
        ) as SessionTopology.PlanDecision.Install

        val changedSnapshot = readyMetrics(widthPx = 101, heightPx = 200, densityDpi = 300)
        val changedUpdate = topology.prepareMetrics(
            snapshot = changedSnapshot,
            platformSdkInt = Build.VERSION_CODES.R,
        ) as SessionTopology.MetricsDecision.Update
        topology.commitMetrics(changedUpdate)

        assertFalse(stalePlan.isCurrent(topology))
        val current = commitCurrentPlan(topology, Build.VERSION_CODES.R)
        assertEquals(CaptureGeometry.create(101, 200, 300), current.plan.outputInfo.captureGeometry)
    }

    // Verification: SES-03
    @Test
    fun metricsRevisionWaitsForPendingParameterUpdate() {
        val topology = SessionTopology()
        val initialParameters = ScreenCaptureParameters()
        topology.initialize(initialParameters)
        val initialSnapshot = readyMetrics(widthPx = 100, heightPx = 200, densityDpi = 300)
        val initialUpdate = topology.prepareMetrics(
            snapshot = initialSnapshot,
            platformSdkInt = Build.VERSION_CODES.R,
        ) as SessionTopology.MetricsDecision.Update
        topology.commitMetrics(initialUpdate)

        val requestedParameters = initialParameters.copy(frameRate = FrameRate.MaxFps(30))
        topology.commitParameterUpdate(
            topology.prepareParameterUpdate(requestedParameters) ?: error("missing parameter ingress"),
        )
        val laterSnapshot = readyMetrics(widthPx = 120, heightPx = 200, densityDpi = 300)

        assertSame(
            SessionTopology.MetricsDecision.BlockedByPendingParameterUpdate,
            topology.prepareMetrics(
                snapshot = laterSnapshot,
                platformSdkInt = Build.VERSION_CODES.R,
            ),
        )

        val desiredIngress = topology.prepareDesiredTransition() ?: error("missing desired ingress")
        topology.commitDesiredTransition(desiredIngress)
        val laterUpdate = topology.prepareMetrics(
            snapshot = laterSnapshot,
            platformSdkInt = Build.VERSION_CODES.R,
        ) as SessionTopology.MetricsDecision.Update
        val metricsRevision = topology.commitMetrics(laterUpdate) ?: error("missing Metrics topology revision")

        assertTrue(metricsRevision > desiredIngress.revision)
        assertSame(
            SessionTopology.MetricsDecision.Duplicate,
            topology.prepareMetrics(
                snapshot = laterSnapshot,
                platformSdkInt = Build.VERSION_CODES.R,
            ),
        )
    }

    // Verification: API-04
    // Verification: SES-03
    @Test
    fun pendingNewRequestTakesPrecedenceOverTheSettledDeniedRequest() {
        val latestPendingCase = suspendedAfterDeniedApply(platformSdkInt = Build.VERSION_CODES.S_V2)
        val newerRequest = latestPendingCase.deniedParameters.copy(outputSize = OutputSize.ScaleFactor(0.75))
        latestPendingCase.topology.commitParameterUpdate(
            latestPendingCase.topology.prepareParameterUpdate(newerRequest) ?: error("missing newer request"),
        )
        assertNull(latestPendingCase.topology.prepareParameterUpdate(newerRequest.copy()))
        val updateFromStaleRequest = latestPendingCase.topology.prepareParameterUpdate(
            latestPendingCase.deniedParameters.copy(),
        ) ?: error("stale public state value was not compared against the latest pending request")
        assertEquals(latestPendingCase.deniedParameters, updateFromStaleRequest.parameters)
    }

    // Verification: SES-03
    @Test
    fun deniedApplyWaitsForChangedAuthoritativeSourceGeometry() {
        val geometryCase = suspendedAfterDeniedApply(
            platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            authoritativeResize = true,
        )
        geometryCase.topology.recordCapturedResize(
            projectionIdentity = geometryCase.projectionIdentity,
            widthPx = METRICS_WIDTH_PX,
            heightPx = METRICS_HEIGHT_PX,
        )
        assertSame(
            SessionTopology.PendingResizeDecision.None,
            geometryCase.topology.preparePendingResizeRevision(),
        )
        assertSame(SessionTopology.ConvergenceStep.Waiting, geometryCase.topology.nextConvergence(productionMaterialized = false))
        geometryCase.topology.recordCapturedResize(
            projectionIdentity = geometryCase.projectionIdentity,
            widthPx = METRICS_WIDTH_PX + 20,
            heightPx = METRICS_HEIGHT_PX,
        )
        assertSame(
            SessionTopology.PendingResizeDecision.ReadyToCommit,
            geometryCase.topology.preparePendingResizeRevision(),
        )
        // Accepting the dimensions only stages the change. Commit the revision before resolving the plan and
        // selecting a new Apply.
        val geometryRevision = geometryCase.topology.commitPendingResizeRevision()
        val selected = commitCurrentPlan(geometryCase.topology, geometryCase.platformSdkInt)
        val geometryApply = geometryCase.topology.nextConvergence(false) as SessionTopology.ConvergenceStep.Apply
        assertEquals(geometryRevision, geometryApply.revision)
        assertTrue(geometryApply.revision > geometryCase.deniedRevision)
        assertSame(geometryCase.deniedParameters, selected.plan.outputInfo.parameters)
        assertEquals(CaptureGeometry.create(120, 200, 300), selected.plan.outputInfo.captureGeometry)
        assertEquals(60, geometryApply.plan.outputWidthPx)
        assertEquals(100, geometryApply.plan.outputHeightPx)
    }

    // Verification: SES-03
    @Test
    fun deniedApplyWaitsForMetricsToBecomeAvailableAgain() {
        val availabilityCase = suspendedAfterDeniedApply(platformSdkInt = Build.VERSION_CODES.S_V2)
        val equivalentMetricsSnapshot = readyMetrics(METRICS_WIDTH_PX, METRICS_HEIGHT_PX, METRICS_DENSITY_DPI)
        val equivalentMetricsUpdate = availabilityCase.topology.prepareMetrics(
            snapshot = equivalentMetricsSnapshot,
            platformSdkInt = availabilityCase.platformSdkInt,
        ) as SessionTopology.MetricsDecision.Update
        assertNull(availabilityCase.topology.commitMetrics(equivalentMetricsUpdate))
        assertSame(SessionTopology.ConvergenceStep.Waiting, availabilityCase.topology.nextConvergence(false))
        assertSame(
            SessionTopology.MetricsDecision.Duplicate,
            availabilityCase.topology.prepareMetrics(equivalentMetricsSnapshot, availabilityCase.platformSdkInt),
        )

        val unavailable = unavailableMetricsSnapshot()
        val unavailableUpdate = availabilityCase.topology.prepareMetrics(
            snapshot = unavailable,
            platformSdkInt = availabilityCase.platformSdkInt,
        ) as SessionTopology.MetricsDecision.Update
        availabilityCase.topology.commitMetrics(unavailableUpdate)
        assertSame(SessionTopology.ConvergenceStep.Waiting, availabilityCase.topology.nextConvergence(false))
        assertSame(
            SessionTopology.MetricsDecision.Duplicate,
            availabilityCase.topology.prepareMetrics(unavailable, availabilityCase.platformSdkInt),
        )

        val availableAgain = readyMetrics(METRICS_WIDTH_PX, METRICS_HEIGHT_PX, METRICS_DENSITY_DPI)
        val availableUpdate = availabilityCase.topology.prepareMetrics(
            snapshot = availableAgain,
            platformSdkInt = availabilityCase.platformSdkInt,
        ) as SessionTopology.MetricsDecision.Update
        val availableRevision = availabilityCase.topology.commitMetrics(availableUpdate)
            ?: error("missing available Metrics revision")
        val selected = commitCurrentPlan(availabilityCase.topology, availabilityCase.platformSdkInt)
        val availabilityApply = availabilityCase.topology.nextConvergence(false) as SessionTopology.ConvergenceStep.Apply
        assertEquals(availableRevision, availabilityApply.revision)
        assertTrue(availabilityApply.revision > availabilityCase.deniedRevision)
        assertSame(availabilityCase.deniedParameters, selected.plan.outputInfo.parameters)
        assertEquals(CaptureGeometry.create(100, 200, 300), selected.plan.outputInfo.captureGeometry)
        assertEquals(50, availabilityApply.plan.outputWidthPx)
        assertEquals(100, availabilityApply.plan.outputHeightPx)
    }

    private class SuspendedTopology(
        val topology: SessionTopology,
        val platformSdkInt: Int,
        val projectionIdentity: CaptureProjectionIdentity,
        val deniedParameters: ScreenCaptureParameters,
        val deniedRevision: Long,
    )

    private fun suspendedAfterDeniedApply(
        platformSdkInt: Int,
        authoritativeResize: Boolean = false,
    ): SuspendedTopology {
        val topology = SessionTopology()
        val initialParameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val deniedParameters = initialParameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
        val metrics = readyMetrics(METRICS_WIDTH_PX, METRICS_HEIGHT_PX, METRICS_DENSITY_DPI)
        val projectionIdentity = mockk<CaptureProjectionIdentity>()
        topology.initialize(initialParameters)
        topology.commitMetrics(
            topology.prepareMetrics(metrics, platformSdkInt) as SessionTopology.MetricsDecision.Update,
        )
        val initialPlan = commitCurrentPlan(topology, platformSdkInt)
        val open = topology.nextConvergence(false) as SessionTopology.ConvergenceStep.Open
        topology.commitCaptureOpenDispatch(open)
        if (authoritativeResize) {
            topology.recordCapturedResize(
                projectionIdentity,
                METRICS_WIDTH_PX,
                METRICS_HEIGHT_PX,
            )
        }
        val openResult = topology.prepareCaptureOpenResultCandidate(initialPlan.plan.capturePlan)
            ?: error("missing Capture Open result candidate")
        val acceptedPendingResize = topology.commitCaptureOpenResult(
            candidate = openResult,
            appliedPlan = initialPlan.plan.capturePlan,
            projectionIdentity = projectionIdentity,
        )
        if (authoritativeResize) {
            assertTrue(acceptedPendingResize)
            topology.commitPendingResizeRevision()
            commitCurrentPlan(topology, platformSdkInt)
            val definitiveApply = topology.nextConvergence(false) as SessionTopology.ConvergenceStep.Apply
            topology.commitCaptureApplyDispatch(definitiveApply)
            val definitiveResult = topology.prepareCaptureApplyResultCandidate(
                definitiveApply.revision,
                definitiveApply.plan,
            ) ?: error("missing definitive Capture Apply result candidate")
            topology.commitCaptureApplyResult(definitiveResult, appliedPlan = definitiveApply.plan)
        } else {
            assertFalse(acceptedPendingResize)
        }
        val encoding = topology.nextConvergence(false) as SessionTopology.ConvergenceStep.ReconcileEncoding
        topology.commitEncodingDispatch(encoding)
        val encodingResult = topology.prepareEncodingReconcileResultCandidate(encoding.revision, encoding.rgbaLayout)
            ?: error("missing Encoding reconcile result candidate")
        topology.commitEncodingReconcileResult(encodingResult, ready = true)
        val active = topology.assessActivePublication(platformSdkInt, metrics) as SessionTopology.ActiveAssessment.Candidate
        topology.commitActivePublication(active, isFirstActive = true)
        topology.settleActivePublication(canResumeProduction = true)

        topology.commitParameterUpdate(
            topology.prepareParameterUpdate(deniedParameters) ?: error("missing denied request"),
        )
        topology.commitDesiredTransition(topology.prepareDesiredTransition() ?: error("missing denied desired ingress"))
        commitCurrentPlan(topology, platformSdkInt)
        val deniedApply = topology.nextConvergence(false) as SessionTopology.ConvergenceStep.Apply
        topology.commitCaptureApplyDispatch(deniedApply)
        val deniedResult = topology.prepareCaptureApplyResultCandidate(deniedApply.revision, deniedApply.plan)
            ?: error("missing denied Capture Apply result candidate")
        topology.commitCaptureApplyResult(deniedResult, appliedPlan = null)
        val suspension = topology.prepareSuspension(ScreenCaptureProblem.ResourceExhausted)
            ?: error("missing denied Apply suspension")
        topology.commitPausedPublication(suspension)
        return SuspendedTopology(
            topology = topology,
            platformSdkInt = platformSdkInt,
            projectionIdentity = projectionIdentity,
            deniedParameters = deniedParameters,
            deniedRevision = deniedApply.revision,
        )
    }

    private fun commitCurrentPlan(
        topology: SessionTopology,
        platformSdkInt: Int,
    ): SessionTopology.PlanDecision.Install =
        (topology.preparePlanResolution(platformSdkInt) as SessionTopology.PlanDecision.Install).also(topology::commitResolvedPlan)

    private fun readyMetrics(widthPx: Int, heightPx: Int, densityDpi: Int): MetricsSnapshot = MetricsSnapshot(
        metrics = CaptureMetrics(widthPx, heightPx, densityDpi),
        lifecycle = MetricsAttachmentLifecycle.Live,
        hasAdoptedHandle = true,
        isCompletionCloseSuccessful = false,
        failure = null,
    )

    private fun unavailableMetricsSnapshot(): MetricsSnapshot = MetricsSnapshot(
        metrics = null,
        lifecycle = MetricsAttachmentLifecycle.Live,
        hasAdoptedHandle = true,
        isCompletionCloseSuccessful = false,
        failure = null,
    )

    private companion object {
        const val METRICS_WIDTH_PX = 100
        const val METRICS_HEIGHT_PX = 200
        const val METRICS_DENSITY_DPI = 300
    }

}
