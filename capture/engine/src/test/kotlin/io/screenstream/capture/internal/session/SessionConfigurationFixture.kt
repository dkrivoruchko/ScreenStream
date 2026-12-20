package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.internal.metrics.MetricsAttachmentLifecycle
import io.screenstream.capture.internal.metrics.MetricsSnapshot
import io.screenstream.capture.internal.session.SessionConfiguration.ActiveAssessment
import io.screenstream.capture.internal.session.SessionConfiguration.Admission
import io.screenstream.capture.internal.session.SessionConfiguration.ConvergenceStep
import io.screenstream.capture.internal.session.SessionConfiguration.MetricsDecision
import io.screenstream.capture.internal.session.SessionConfiguration.PlanDecision
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

internal val fullSizeParameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))

internal fun liveMetrics(width: Int = 100, height: Int = 200, densityDpi: Int = 300) =
    MetricsSnapshot(CaptureMetrics(width, height, densityDpi), MetricsAttachmentLifecycle.Live, true, null)

internal fun activeConfiguration(
    sdk: Int = Build.VERSION_CODES.R,
    metrics: MetricsSnapshot = liveMetrics(),
    initial: ScreenCaptureParameters = fullSizeParameters,
    expectApplyAfterResize: Boolean = true,
): Pair<SessionConfiguration, CaptureOutputInfo> {
    val config = openedConfiguration(sdk, metrics, initial)
    if (sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        val source = checkNotNull(metrics.metrics)
        config.recordCapturedContentResize(source.widthPx, source.heightPx)
        config.commitPendingResizeRevision()
        config.commitDefinitivePlan(sdk)
        if (expectApplyAfterResize) config.finishApply(config.dispatchApply(), success = true)
    }
    return config to config.prepareAndPublishActive(metrics, first = true)
}

internal fun openedConfiguration(sdk: Int, metrics: MetricsSnapshot, initial: ScreenCaptureParameters): SessionConfiguration {
    val config = SessionConfiguration()
    config.initialize(initial)
    config.adoptMetrics(metrics, sdk)
    config.commitResolvedPlan(assertIs<PlanDecision.Resolved>(config.preparePlanResolution(sdk)))
    val open = assertIs<ConvergenceStep.Open>(config.nextStep())
    config.commitCaptureOpenDispatch(open)
    config.commitCaptureOpenSuccess(checkNotNull(config.matchPendingOpen(open.plan)), open.plan)
    return config
}

internal fun SessionConfiguration.admitChange(request: ScreenCaptureParameters) {
    assertEquals(Admission.Revised, admitUpdate(request, canUpdate = true))
}

internal fun SessionConfiguration.adoptAndCommitPause(): SessionConfiguration.ParameterAdoption =
    checkNotNull(adoptPendingParameters()).also { it.pausedPublication?.let(::commitPausedPublication) }

internal fun SessionConfiguration.resolveUpdate(request: ScreenCaptureParameters, sdk: Int = Build.VERSION_CODES.R) {
    admitChange(request)
    adoptAndCommitPause()
    commitDefinitivePlan(sdk)
}

internal fun SessionConfiguration.adoptMetrics(snapshot: MetricsSnapshot, sdk: Int = Build.VERSION_CODES.R) {
    commitMetrics(assertIs<MetricsDecision.Update>(prepareMetrics(snapshot, sdk)))
}

internal fun SessionConfiguration.commitDefinitivePlan(sdk: Int = Build.VERSION_CODES.R): CaptureOutputInfo {
    val resolved = assertIs<PlanDecision.Resolved>(preparePlanResolution(sdk))
    commitResolvedPlan(resolved)
    return assertIs<SessionPlanResolution.Definitive>(resolved.plan).outputInfo
}

internal fun SessionConfiguration.nextStep() = nextConvergenceStep(hasOutstandingFrame = false)

internal fun SessionConfiguration.dispatchApply(): ConvergenceStep.Apply =
    assertIs<ConvergenceStep.Apply>(nextStep()).also(::commitCaptureApplyDispatch)

internal fun SessionConfiguration.finishApply(dispatch: ConvergenceStep.Apply, success: Boolean) {
    val match = checkNotNull(matchPendingApply(dispatch.revision, dispatch.plan))
    commitCaptureApplyResult(match, if (success) dispatch.plan else null)
}

internal fun SessionConfiguration.dispatchPreparation(): PreparationId {
    val preparation = assertIs<ConvergenceStep.PrepareSink>(nextStep())
    commitPreparationDispatch(preparation)
    return preparation.preparationId
}

internal fun SessionConfiguration.finishPreparation(id: PreparationId) {
    commitPreparationResult(checkNotNull(matchPendingPreparation(id)), ready = true)
}

internal fun SessionConfiguration.prepareAndPublishActive(metrics: MetricsSnapshot, first: Boolean): CaptureOutputInfo {
    finishPreparation(dispatchPreparation())
    return publishActive(metrics, first)
}

internal fun SessionConfiguration.publishActive(metrics: MetricsSnapshot, first: Boolean): CaptureOutputInfo {
    val candidate = assertIs<ActiveAssessment.Candidate>(assessActivePublication(metrics))
    assertTrue(candidate.acceptsReservationSnapshot(this, metrics))
    val commit = commitActivePublication(candidate, isFirstActive = first)
    assertTrue(commit.isCurrent(this, metrics))
    settleActivePublication(canResumeProduction = true)
    return candidate.plan.outputInfo
}
