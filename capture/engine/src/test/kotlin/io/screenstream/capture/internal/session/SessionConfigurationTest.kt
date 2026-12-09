package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.FrameRate
import io.screenstream.capture.ImageRect
import io.screenstream.capture.ImageSize
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.internal.metrics.MetricsAttachmentLifecycle
import io.screenstream.capture.internal.metrics.MetricsSnapshot
import io.screenstream.capture.internal.session.SessionConfiguration.Admission
import io.screenstream.capture.internal.session.SessionConfiguration.ConvergenceStep
import io.screenstream.capture.internal.session.SessionConfiguration.MetricsDecision
import io.screenstream.capture.internal.session.SessionConfiguration.PendingResizeDecision
import io.screenstream.capture.internal.session.SessionConfiguration.PlanDecision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class SessionConfigurationTest {
    @Test
    fun consecutiveRateUpdatesAdoptOnlyTheLatestRate() {
        assertRateOnlyAdoption(fullSizeParameters.copy(frameRate = FrameRate.MaxFps(30)))
    }

    @Test
    fun supersededMirrorChangeDoesNotBreakContinuityOrMaskAnAdoptedRateChange() {
        // Comparing with the superseded request would invert both pause flags.
        assertRateOnlyAdoption(fullSizeParameters.copy(mirror = Mirror.Horizontal, frameRate = FrameRate.MaxFps(70)))
    }

    private fun assertRateOnlyAdoption(intermediate: ScreenCaptureParameters) {
        val (config, history) = activeConfiguration()
        val initial = history.parameters
        val newest = initial.copy(frameRate = FrameRate.MaxFps(70))
        val initialReadiness = assertNotNull(config.prepareProductionReadiness())
        assertEquals(Admission.Unchanged, config.admitUpdate(initial.copy(), canUpdate = true))
        assertTrue(initialReadiness.isCurrent(config))
        assertSame(initial, config.prepareTerminalEvidence().requestedParameters)

        config.admitChange(intermediate)
        assertFalse(initialReadiness.isCurrent(config))
        assertNull(config.prepareProductionReadiness())
        config.admitChange(newest)
        assertEquals(Admission.Unchanged, config.admitUpdate(newest.copy(), canUpdate = true))
        val terminal = config.prepareTerminalEvidence()
        assertSame(newest, terminal.requestedParameters)
        assertEquals(history, terminal.lastOutputInfo)

        val adoption = config.adoptAndCommitPause()
        assertFalse(adoption.imageContinuityLost)
        assertTrue(adoption.frameRateChanged)
        val pause = assertNotNull(adoption.pausedPublication)
        assertSame(newest, pause.requestedParameters)
        assertEquals(history, pause.historicalOutputInfo)
        assertNull(pause.problem)
        assertEquals(Admission.Unchanged, config.admitUpdate(newest.copy(), canUpdate = true))
        assertSame(newest, config.prepareTerminalEvidence().requestedParameters)
        config.commitDefinitivePlan()
        // A new rate needs a fresh sink preparation but the same physical image plan.
        val next = assertIs<ConvergenceStep.PrepareSink>(config.nextStep())
        assertEquals(100, next.preparationId.layout.widthPx)
        assertEquals(200, next.preparationId.layout.heightPx)
    }

    @Test
    fun metricsChangeWaitsForParameterAdoptionAndResolvesTheLatestRequest() {
        val (config, history) = activeConfiguration()
        val requested = fullSizeParameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
        // The update arrives after this turn checked for parameters but before it consumes metrics.
        config.admitChange(requested)
        val changed = liveMetrics(120)
        assertIs<MetricsDecision.BlockedByPendingParameterUpdate>(config.prepareMetrics(changed, Build.VERSION_CODES.R))
        assertIs<ConvergenceStep.Waiting>(config.nextStep())

        val pause = assertNotNull(config.adoptAndCommitPause().pausedPublication)
        assertSame(requested, pause.requestedParameters)
        assertEquals(history, pause.historicalOutputInfo)
        assertEquals(CaptureGeometry.create(100, 200, 300), history.captureGeometry)
        config.adoptMetrics(changed)
        val selected = config.commitDefinitivePlan()
        val apply = assertIs<ConvergenceStep.Apply>(config.nextStep())
        assertSame(requested, selected.parameters)
        assertEquals(CaptureGeometry.create(120, 200, 300), selected.captureGeometry)
        assertEquals(60, apply.plan.outputWidthPx)
        assertEquals(100, apply.plan.outputHeightPx)
    }

    @Test
    fun deniedApplyAllowsOneGuardedRetryPerSuspension() {
        val (config, denied) = configurationAfterDeniedApply(Build.VERSION_CODES.S_V2)
        assertEquals(Admission.Rejected, config.admitUpdate(fullSizeParameters, canUpdate = false))
        assertEquals(Admission.Rejected, config.admitRetry(denied, canUpdate = false))
        assertEquals(Admission.Rejected, config.admitRetry(fullSizeParameters, canUpdate = true))
        assertEquals(Admission.Rejected, config.admitRetry(denied.copy(frameRate = FrameRate.MaxFps(30)), canUpdate = true))
        assertEquals(Admission.Unchanged, config.admitUpdate(denied.copy(), canUpdate = true))
        assertIs<ConvergenceStep.Waiting>(config.nextStep())

        assertEquals(Admission.Revised, config.admitRetry(denied.copy(), canUpdate = true))
        assertEquals(Admission.Rejected, config.admitRetry(denied, canUpdate = true))
        val retry = config.adoptAndCommitPause()
        assertFalse(retry.imageContinuityLost)
        assertFalse(retry.frameRateChanged)
        assertSame(denied, assertNotNull(retry.pausedPublication).requestedParameters)
        assertEquals(Admission.Rejected, config.admitRetry(denied, canUpdate = true))
        assertSame(denied, config.commitDefinitivePlan(Build.VERSION_CODES.S_V2).parameters)
        config.denyApply()
        assertEquals(Admission.Revised, config.admitRetry(denied.copy(), canUpdate = true))
        config.admitChange(fullSizeParameters)
        assertSame(fullSizeParameters, assertNotNull(config.adoptAndCommitPause().pausedPublication).requestedParameters)
    }

    @Test
    fun pendingUpdateBlocksBothRetryGuardsButAllowsAnOrdinaryChangeBack() {
        val (config, denied) = configurationAfterDeniedApply(Build.VERSION_CODES.S_V2)
        val newer = denied.copy(outputSize = OutputSize.ScaleFactor(0.75))
        config.admitChange(newer)
        assertEquals(Admission.Unchanged, config.admitUpdate(newer.copy(), canUpdate = true))
        assertEquals(Admission.Rejected, config.admitRetry(newer, canUpdate = true))
        assertEquals(Admission.Rejected, config.admitRetry(denied, canUpdate = true))

        val resubmitted = denied.copy()
        config.admitChange(resubmitted)
        val adopted = config.adoptAndCommitPause()
        assertSame(resubmitted, assertNotNull(adopted.pausedPublication).requestedParameters)
        assertFalse(adopted.imageContinuityLost)
        assertFalse(adopted.frameRateChanged)
    }

    @Test
    fun repeatedSizeKeepsTheApplySuspendedUntilTheSizeChanges() {
        val sdk = Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        val (config, denied) = configurationAfterDeniedApply(sdk)
        config.recordCapturedContentResize(100, 200)
        assertIs<PendingResizeDecision.None>(config.preparePendingResizeRevision())
        assertIs<PlanDecision.Suspended>(config.preparePlanResolution(sdk))
        assertIs<ConvergenceStep.Waiting>(config.nextStep())

        config.recordCapturedContentResize(120, 200)
        assertIs<PendingResizeDecision.ReadyToCommit>(config.preparePendingResizeRevision())
        config.commitPendingResizeRevision()
        assertReopenedApply(config, denied, sdk, 120)
    }

    @Test
    fun restoringTheSameMetricsAfterAnOutageReopensADeniedApply() {
        val sdk = Build.VERSION_CODES.S_V2
        val (config, denied) = configurationAfterDeniedApply(sdk)
        val history = assertNotNull(config.prepareTerminalEvidence().lastOutputInfo)
        assertSame(fullSizeParameters, history.parameters)
        config.adoptMetrics(liveMetrics(), sdk)
        assertIs<PlanDecision.Suspended>(config.preparePlanResolution(sdk))
        assertIs<ConvergenceStep.Waiting>(config.nextStep())

        config.adoptMetrics(unavailableMetrics(), sdk)
        val outage = assertNotNull(config.prepareSuspension(ScreenCaptureProblem.CaptureUnavailable))
        assertEquals(ScreenCaptureProblem.CaptureUnavailable, outage.problem)
        assertSame(denied, outage.requestedParameters)
        assertEquals(history, outage.historicalOutputInfo)
        config.commitPausedPublication(outage)
        assertIs<PlanDecision.Suspended>(config.preparePlanResolution(sdk))
        assertIs<ConvergenceStep.Waiting>(config.nextStep())

        config.adoptMetrics(liveMetrics(), sdk)
        assertReopenedApply(config, denied, sdk, 100)
    }

    @Test
    fun updateDuringUncommittedOutageUsesTheUnavailableReasonAndPreviousHistory() {
        val (config, history) = activeConfiguration()
        config.adoptMetrics(unavailableMetrics())
        val pending = assertNotNull(config.prepareSuspension(ScreenCaptureProblem.CaptureUnavailable))
        val requested = history.parameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
        config.admitChange(requested)
        assertFalse(pending.isCurrent(config))
        val pause = assertNotNull(config.adoptAndCommitPause().pausedPublication)
        assertEquals(ScreenCaptureProblem.CaptureUnavailable, pause.problem)
        assertSame(requested, pause.requestedParameters)
        assertEquals(history, pause.historicalOutputInfo)

        config.adoptMetrics(liveMetrics())
        assertSame(requested, config.commitDefinitivePlan().parameters)
    }

    @Test
    fun resizeWaitsForPendingRequestAndPreservesOutageThroughVisibilityAndRetry() {
        val sdk = Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        val (config, history) = activeConfiguration(sdk)
        config.adoptMetrics(unavailableMetrics(), sdk)
        config.commitPausedPublication(assertNotNull(config.prepareSuspension(ScreenCaptureProblem.CaptureUnavailable)))
        val requested = fullSizeParameters.copy(mirror = Mirror.Vertical)
        config.admitChange(requested)
        config.recordCapturedContentResize(120, 200)
        assertIs<PendingResizeDecision.BlockedByPendingParameterUpdate>(config.preparePendingResizeRevision())
        config.adoptAndCommitPause()
        config.commitPendingResizeRevision()
        config.recordCapturedContentVisibility(false)
        val hidden = assertNotNull(config.preparePausedVisibility())
        assertEquals(false, hidden.isCapturedContentVisible)
        assertEquals(ScreenCaptureProblem.CaptureUnavailable, hidden.problem)
        assertEquals(history, hidden.historicalOutputInfo)
        assertSame(requested, hidden.requestedParameters)
        config.commitPausedPublication(hidden)
        assertEquals(Admission.Revised, config.admitRetry(requested.copy(), canUpdate = true))
        assertEquals(ScreenCaptureProblem.CaptureUnavailable, config.adoptAndCommitPause().pausedPublication?.problem)
        assertIs<ConvergenceStep.Waiting>(config.nextStep())
        config.adoptMetrics(liveMetrics(), sdk)
        val output = config.commitDefinitivePlan(sdk)
        assertSame(requested, output.parameters)
        assertEquals(CaptureGeometry.create(120, 200, 300), output.captureGeometry)
    }

    @Test
    fun acceptingAnUpdateInvalidatesTheUncommittedPlanBeforeAdoption() {
        val (config, history) = activeConfiguration()
        val intermediate = fullSizeParameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
        config.admitChange(intermediate)
        config.adoptAndCommitPause()
        val pending = assertIs<PlanDecision.Resolved>(config.preparePlanResolution(Build.VERSION_CODES.R))
        assertTrue(pending.isCurrent(config))
        assertSame(intermediate, assertIs<SessionPlanResolution.Definitive>(pending.plan).outputInfo.parameters)

        val requested = fullSizeParameters.copy(outputSize = OutputSize.ScaleFactor(0.25))
        config.admitChange(requested)
        assertFalse(pending.isCurrent(config))
        assertIs<PlanDecision.WaitingForParameterUpdate>(config.preparePlanResolution(Build.VERSION_CODES.R))
        assertIs<ConvergenceStep.Waiting>(config.nextStep())

        val pause = assertNotNull(config.adoptAndCommitPause().pausedPublication)
        assertEquals(history, pause.historicalOutputInfo)
        val output = config.commitDefinitivePlan()
        assertSame(requested, output.parameters)
        assertEquals(ImageSize.create(25, 50), output.finalImageSize)
        val apply = assertIs<ConvergenceStep.Apply>(config.nextStep())
        assertEquals(25, apply.plan.outputWidthPx)
        assertEquals(50, apply.plan.outputHeightPx)
    }

    @Test
    fun metricsDimensionsDriveReconfigurationThroughApi33() {
        val sdk = Build.VERSION_CODES.TIRAMISU
        val (config, initial) = activeConfiguration(sdk)
        assertEquals(CaptureGeometry.create(100, 200, 300), initial.captureGeometry)

        config.adoptMetrics(liveMetrics(120, 180), sdk)
        assertEquals(CaptureGeometry.create(120, 180, 300), config.commitDefinitivePlan(sdk).captureGeometry)
        val apply = assertIs<ConvergenceStep.Apply>(config.nextStep())
        assertEquals(120, apply.plan.sourceWidthPx)
        assertEquals(180, apply.plan.sourceHeightPx)
    }

    @Test
    fun equivalentDefinitivePlanPreparesTheSinkDirectlyAfterApi34Resize() {
        val sdk = Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        val metrics = liveMetrics(11, 6)
        val requested = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(1, 1))
        // Coprime source dimensions require a Full target, just like the neutral provisional Open.
        val (config, output) = activeConfiguration(sdk, metrics, requested, expectApplyAfterResize = false)
        assertSame(requested, output.parameters)
        assertEquals(CaptureGeometry.create(11, 6, 300), output.captureGeometry)
        assertEquals(ImageRect.create(0, 0, 11, 6), output.appliedSourceRect)
        assertEquals(ImageSize.create(1, 1), output.finalImageSize)
        val readiness = assertNotNull(config.prepareProductionReadiness())
        assertEquals(output, readiness.plan.outputInfo)
        assertSame(readiness.plan.rgbaLayout, readiness.preparationId.layout)
        assertTrue(readiness.isCurrent(config))
        assertTrue(config.allowsProduction)
    }

    @Test
    fun afterApi34ResizeOnlyDensityChangesThePlanWhenMetricsRemainAvailable() {
        val sdk = Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        val config = openedConfiguration(sdk, liveMetrics(), fullSizeParameters)
        assertIs<ConvergenceStep.Waiting>(config.nextStep())
        config.recordCapturedContentResize(80, 160)
        config.commitPendingResizeRevision()
        assertEquals(CaptureGeometry.create(80, 160, 300), config.commitDefinitivePlan(sdk).captureGeometry)
        config.finishApply(config.dispatchApply(), success = true)

        config.adoptMetrics(liveMetrics(120, 180), sdk)
        assertIs<PlanDecision.Current>(config.preparePlanResolution(sdk))
        assertIs<ConvergenceStep.PrepareSink>(config.nextStep())

        config.adoptMetrics(liveMetrics(120, 180, densityDpi = 480), sdk)
        assertEquals(CaptureGeometry.create(80, 160, 480), config.commitDefinitivePlan(sdk).captureGeometry)
        val apply = assertIs<ConvergenceStep.Apply>(config.nextStep())
        assertEquals(80, apply.plan.sourceWidthPx)
        assertEquals(160, apply.plan.sourceHeightPx)
        assertEquals(480, apply.plan.densityDpi)
    }

    private fun configurationAfterDeniedApply(sdk: Int): Pair<SessionConfiguration, ScreenCaptureParameters> {
        val (config, _) = activeConfiguration(sdk)
        val denied = fullSizeParameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
        config.resolveUpdate(denied, sdk)
        config.denyApply()
        return config to denied
    }

    private fun SessionConfiguration.denyApply() {
        finishApply(dispatchApply(), success = false)
        commitPausedPublication(checkNotNull(prepareSuspension(ScreenCaptureProblem.ResourceExhausted)))
    }

    private fun assertReopenedApply(config: SessionConfiguration, denied: ScreenCaptureParameters, sdk: Int, width: Int) {
        val output = config.commitDefinitivePlan(sdk)
        val apply = assertIs<ConvergenceStep.Apply>(config.nextStep())
        assertSame(denied, output.parameters)
        assertEquals(CaptureGeometry.create(width, 200, 300), output.captureGeometry)
        assertEquals(ImageSize.create(width / 2, 100), output.finalImageSize)
        assertEquals(width / 2, apply.plan.outputWidthPx)
        assertEquals(100, apply.plan.outputHeightPx)
    }

    private fun unavailableMetrics() = MetricsSnapshot(null, MetricsAttachmentLifecycle.Live, true, null)
}
