package io.screenstream.capture.internal.session.topology

import android.os.Build
import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.ImageRect
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.internal.metrics.MetricsAttachmentLifecycle
import io.screenstream.capture.internal.metrics.MetricsSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

internal class SessionTopologyReconciliationTest {
    // Verification: API-04
    // Verification: UPD-01
    @Test
    fun pendingRequestsConflateAndAdoptionPublishesTheNewestWithTheLastAppliedOutput() {
        val (topology, appliedOutput) = activeTopology(Build.VERSION_CODES.R)
        val initial = appliedOutput.parameters
        val intermediate = initial.copy(frameRate = FrameRate.MaxFps(30))
        val newest = initial.copy(frameRate = FrameRate.MaxFps(70))

        topology.admitRequest(intermediate)
        topology.admitRequest(newest)

        val terminalBeforeAdoption = topology.prepareTerminalEvidence()
        assertSame(newest, terminalBeforeAdoption.requestedParameters)
        assertEquals(appliedOutput, terminalBeforeAdoption.lastOutputInfo)

        val paused = topology.adoptRequest()
        assertSame(newest, paused.requestedParameters)
        assertEquals(appliedOutput, paused.historicalOutputInfo)
        assertNull(paused.problem)

        assertNull(topology.prepareParameterUpdate(newest.copy()))
        assertSame(newest, topology.prepareTerminalEvidence().requestedParameters)
    }

    // Verification: SES-03
    @Test
    fun metricsRevisionWaitsForPendingParameterUpdate() {
        val platformSdkInt = Build.VERSION_CODES.R
        val topology = SessionTopology()
        val initial = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        topology.initialize(initial)
        topology.offerMetrics(readyMetrics(), platformSdkInt)
        topology.installPlanIfReady(platformSdkInt)

        val requested = initial.copy(outputSize = OutputSize.ScaleFactor(0.5))
        topology.admitRequest(requested)
        val changedMetrics = readyMetrics(widthPx = 120)

        topology.offerMetrics(changedMetrics, platformSdkInt)
        topology.installPlanIfReady(platformSdkInt)
        assertSame(SessionTopology.ConvergenceStep.Waiting, topology.nextConvergence(productionMaterialized = false))

        topology.commitDesiredTransition(checkNotNull(topology.prepareDesiredTransition()))
        val beforeMetrics = assertIs<SessionPlanResolution.Definitive>(topology.installPlanIfReady(platformSdkInt))
        assertSame(requested, beforeMetrics.outputInfo.parameters)
        assertEquals(CaptureGeometry.create(100, 200, 300), beforeMetrics.outputInfo.captureGeometry)

        topology.offerMetrics(changedMetrics, platformSdkInt)
        val selected = assertIs<SessionPlanResolution.Definitive>(topology.installPlanIfReady(platformSdkInt))
        val open = assertIs<SessionTopology.ConvergenceStep.Open>(topology.nextConvergence(productionMaterialized = false))

        assertSame(requested, selected.outputInfo.parameters)
        assertEquals(CaptureGeometry.create(120, 200, 300), selected.outputInfo.captureGeometry)
        assertEquals(60, open.plan.outputWidthPx)
        assertEquals(100, open.plan.outputHeightPx)
    }

    // Verification: API-04
    @Test
    fun pendingNewRequestTakesPrecedenceOverTheSettledDeniedRequest() {
        val (topology, deniedParameters) = suspendedAfterDeniedApply(Build.VERSION_CODES.S_V2)
        val newerRequest = deniedParameters.copy(outputSize = OutputSize.ScaleFactor(0.75))

        topology.admitRequest(newerRequest)
        assertNull(topology.prepareParameterUpdate(newerRequest.copy()))

        // The old suspended request is now a different value from the pending request.
        val resubmitted = deniedParameters.copy()
        topology.admitRequest(resubmitted)
        assertSame(resubmitted, topology.adoptRequest().requestedParameters)
    }

    // Verification: SES-03
    // Verification: SES-10
    @Test
    fun deniedApplyWaitsForChangedAuthoritativeSourceGeometry() {
        val platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        val (topology, deniedParameters) = suspendedAfterDeniedApply(platformSdkInt)

        topology.recordCapturedResize(widthPx = METRICS_WIDTH_PX, heightPx = METRICS_HEIGHT_PX)
        if (topology.preparePendingResizeRevision() == SessionTopology.PendingResizeDecision.ReadyToCommit) {
            topology.commitPendingResizeRevision()
        }
        topology.installPlanIfReady(platformSdkInt)
        assertSame(SessionTopology.ConvergenceStep.Waiting, topology.nextConvergence(productionMaterialized = false))

        topology.recordCapturedResize(widthPx = 120, heightPx = METRICS_HEIGHT_PX)
        // Recording a changed size leaves a pending revision. Commit it before resolving the plan and selecting a new Apply.
        topology.commitPendingResizeRevision()
        val selected = assertIs<SessionPlanResolution.Definitive>(topology.installPlanIfReady(platformSdkInt))
        val apply = assertIs<SessionTopology.ConvergenceStep.Apply>(topology.nextConvergence(productionMaterialized = false))

        assertSame(deniedParameters, selected.outputInfo.parameters)
        assertEquals(CaptureGeometry.create(120, 200, 300), selected.outputInfo.captureGeometry)
        assertEquals(60, apply.plan.outputWidthPx)
        assertEquals(100, apply.plan.outputHeightPx)
    }

    // Verification: SES-03
    @Test
    fun deniedApplyWaitsForMetricsToBecomeAvailableAgain() {
        val platformSdkInt = Build.VERSION_CODES.S_V2
        val (topology, deniedParameters) = suspendedAfterDeniedApply(platformSdkInt)

        topology.offerMetrics(readyMetrics(), platformSdkInt)
        topology.installPlanIfReady(platformSdkInt)
        assertSame(SessionTopology.ConvergenceStep.Waiting, topology.nextConvergence(productionMaterialized = false))

        topology.offerMetrics(unavailableMetricsSnapshot(), platformSdkInt)
        topology.installPlanIfReady(platformSdkInt)
        assertSame(SessionTopology.ConvergenceStep.Waiting, topology.nextConvergence(productionMaterialized = false))

        topology.offerMetrics(readyMetrics(), platformSdkInt)
        val selected = assertIs<SessionPlanResolution.Definitive>(topology.installPlanIfReady(platformSdkInt))
        val apply = assertIs<SessionTopology.ConvergenceStep.Apply>(topology.nextConvergence(productionMaterialized = false))

        assertSame(deniedParameters, selected.outputInfo.parameters)
        assertEquals(CaptureGeometry.create(100, 200, 300), selected.outputInfo.captureGeometry)
        assertEquals(50, apply.plan.outputWidthPx)
        assertEquals(100, apply.plan.outputHeightPx)
    }

    // Verification: SES-03
    // Verification: UPD-01
    @Test
    fun parameterAdoptionUsesUnavailableMetricsBeforeSuspensionIsPublished() {
        val platformSdkInt = Build.VERSION_CODES.R
        val (topology, appliedOutput) = activeTopology(platformSdkInt)

        topology.offerMetrics(unavailableMetricsSnapshot(), platformSdkInt)
        // Leave the prepared Metrics suspension uncommitted while a new request is admitted.
        checkNotNull(topology.prepareSuspension(ScreenCaptureProblem.CaptureUnavailable))
        val requested = appliedOutput.parameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
        topology.admitRequest(requested)

        val paused = topology.adoptRequest()
        assertSame(ScreenCaptureProblem.CaptureUnavailable, paused.problem)
        assertSame(requested, paused.requestedParameters)
        assertEquals(appliedOutput, paused.historicalOutputInfo)

        topology.offerMetrics(readyMetrics(), platformSdkInt)
        val recovered = assertIs<SessionPlanResolution.Definitive>(topology.installPlanIfReady(platformSdkInt))
        assertSame(requested, recovered.outputInfo.parameters)
    }

    // Verification: SES-03
    @Test
    fun physicalConfigurationChangeRequestsCaptureApplyWithTheNewPlan() {
        val platformSdkInt = Build.VERSION_CODES.R
        val metrics = readyMetrics(widthPx = 6, heightPx = 4)
        val initial = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(6, 4, OutputSize.ContentMode.Stretch))
        val (topology, _) = activeTopology(platformSdkInt, metrics, initial)

        val mirrored = initial.copy(mirror = Mirror.Horizontal)
        topology.admitRequest(mirrored)
        topology.adoptRequest()
        topology.installPlanIfReady(platformSdkInt)
        val mirrorApply = assertIs<SessionTopology.ConvergenceStep.Apply>(topology.nextConvergence(productionMaterialized = false))
        assertEquals(Mirror.Horizontal, mirrorApply.plan.mirror)

        topology.completeApply(mirrorApply, succeeds = true)
        topology.settleActive(metrics, isFirstActive = false)

        // The fixed output size makes the rectangle the only physical configuration change.
        topology.admitRequest(mirrored.copy(crop = CropInsetsPx(left = 1, top = 0, right = 0, bottom = 0)))
        topology.adoptRequest()
        topology.installPlanIfReady(platformSdkInt)
        val cropApply = assertIs<SessionTopology.ConvergenceStep.Apply>(topology.nextConvergence(productionMaterialized = false))
        assertEquals(ImageRect.create(1, 0, 6, 4), cropApply.plan.appliedSourceRect)
    }

    private fun activeTopology(
        platformSdkInt: Int,
        metrics: MetricsSnapshot = readyMetrics(),
        initial: ScreenCaptureParameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0)),
    ): Pair<SessionTopology, CaptureOutputInfo> {
        val topology = SessionTopology()
        topology.initialize(initial)
        topology.offerMetrics(metrics, platformSdkInt)
        topology.installPlanIfReady(platformSdkInt)
        val open = topology.nextConvergence(productionMaterialized = false) as SessionTopology.ConvergenceStep.Open
        topology.commitCaptureOpenDispatch(open)
        val openResult = checkNotNull(topology.prepareCaptureOpenResultCandidate(open.plan))
        topology.commitCaptureOpenResult(openResult, appliedPlan = open.plan)
        if (platformSdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val dimensions = checkNotNull(metrics.metrics)
            topology.recordCapturedResize(widthPx = dimensions.widthPx, heightPx = dimensions.heightPx)
            topology.commitPendingResizeRevision()
            topology.installPlanIfReady(platformSdkInt)
            val apply = topology.nextConvergence(productionMaterialized = false) as SessionTopology.ConvergenceStep.Apply
            topology.completeApply(apply, succeeds = true)
        }
        val appliedOutput = topology.settleActive(metrics, isFirstActive = true)
        return topology to appliedOutput
    }

    private fun suspendedAfterDeniedApply(platformSdkInt: Int): Pair<SessionTopology, ScreenCaptureParameters> {
        val (topology, appliedOutput) = activeTopology(platformSdkInt)
        val denied = appliedOutput.parameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
        topology.admitRequest(denied)
        topology.adoptRequest()
        topology.installPlanIfReady(platformSdkInt)
        val apply = topology.nextConvergence(productionMaterialized = false) as SessionTopology.ConvergenceStep.Apply
        topology.completeApply(apply, succeeds = false)
        topology.commitPausedPublication(checkNotNull(topology.prepareSuspension(ScreenCaptureProblem.ResourceExhausted)))
        return topology to denied
    }

    private fun SessionTopology.admitRequest(parameters: ScreenCaptureParameters) {
        commitParameterUpdate(checkNotNull(prepareParameterUpdate(parameters)))
    }

    private fun SessionTopology.adoptRequest(): SessionTopology.PausedPublication {
        val desired = checkNotNull(prepareDesiredTransition())
        val paused = checkNotNull(commitDesiredTransition(desired))
        commitPausedPublication(paused)
        return paused
    }

    private fun SessionTopology.offerMetrics(snapshot: MetricsSnapshot, platformSdkInt: Int) {
        val candidate = prepareMetrics(snapshot, platformSdkInt)
        if (candidate is SessionTopology.MetricsDecision.Update) commitMetrics(candidate)
    }

    private fun SessionTopology.installPlanIfReady(platformSdkInt: Int): SessionPlanResolution.Resolved? {
        val candidate = preparePlanResolution(platformSdkInt)
        if (candidate !is SessionTopology.PlanDecision.Install) return null
        commitResolvedPlan(candidate)
        return candidate.plan
    }

    private fun SessionTopology.completeApply(apply: SessionTopology.ConvergenceStep.Apply, succeeds: Boolean) {
        commitCaptureApplyDispatch(apply)
        val result = checkNotNull(prepareCaptureApplyResultCandidate(apply.revision, apply.plan))
        commitCaptureApplyResult(result, appliedPlan = if (succeeds) apply.plan else null)
    }

    private fun SessionTopology.settleActive(metrics: MetricsSnapshot, isFirstActive: Boolean): CaptureOutputInfo {
        val encoding = nextConvergence(productionMaterialized = false) as SessionTopology.ConvergenceStep.ReconcileEncoding
        commitEncodingDispatch(encoding)
        val encodingResult = checkNotNull(prepareEncodingReconcileResultCandidate(encoding.revision, encoding.rgbaLayout))
        commitEncodingReconcileResult(encodingResult, ready = true)
        val active = assessActivePublication(metrics) as SessionTopology.ActiveAssessment.Candidate
        commitActivePublication(active, isFirstActive)
        settleActivePublication(canResumeProduction = true)
        return active.plan.outputInfo
    }

    private fun readyMetrics(
        widthPx: Int = METRICS_WIDTH_PX,
        heightPx: Int = METRICS_HEIGHT_PX,
        densityDpi: Int = METRICS_DENSITY_DPI,
    ): MetricsSnapshot = MetricsSnapshot(
        metrics = CaptureMetrics(widthPx, heightPx, densityDpi),
        lifecycle = MetricsAttachmentLifecycle.Live,
        hasAdoptedHandle = true,
        failure = null,
    )

    private fun unavailableMetricsSnapshot(): MetricsSnapshot = MetricsSnapshot(
        metrics = null,
        lifecycle = MetricsAttachmentLifecycle.Live,
        hasAdoptedHandle = true,
        failure = null,
    )

    private companion object {
        const val METRICS_WIDTH_PX = 100
        const val METRICS_HEIGHT_PX = 200
        const val METRICS_DENSITY_DPI = 300
    }
}
