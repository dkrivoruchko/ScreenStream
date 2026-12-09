package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.ImageRect
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.internal.metrics.MetricsAttachmentLifecycle
import io.screenstream.capture.internal.metrics.MetricsSnapshot
import io.screenstream.capture.internal.session.SessionConfiguration.ActiveAssessment
import io.screenstream.capture.internal.session.SessionConfiguration.ConvergenceStep
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class SessionConfigurationConvergenceTest {
    @Test
    fun rotationColorMirrorAndCropEachRequireApplyAtFixedOutputSize() {
        val metrics = liveMetrics(6, 4)
        val initial = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(6, 4, OutputSize.ContentMode.Stretch))
        for ((rotation, color) in listOf(Rotation.Degrees180 to ColorMode.Color, Rotation.Degrees0 to ColorMode.Grayscale)) {
            val (config, _) = activeConfiguration(metrics = metrics, initial = initial)
            config.resolveUpdate(initial.copy(rotation = rotation, colorMode = color))
            val plan = assertIs<ConvergenceStep.Apply>(config.nextStep(), "rotation=$rotation, color=$color").plan
            assertEquals(rotation, plan.rotation)
            assertEquals(color, plan.colorMode)
            assertEquals(6, plan.outputWidthPx)
            assertEquals(4, plan.outputHeightPx)
        }

        val (config, _) = activeConfiguration(metrics = metrics, initial = initial)
        val mirrored = initial.copy(mirror = Mirror.Horizontal)
        config.resolveUpdate(mirrored)
        val mirror = config.dispatchApply()
        assertEquals(Mirror.Horizontal, mirror.plan.mirror)
        config.finishApply(mirror, success = true)
        config.prepareAndPublishActive(metrics, first = false)

        config.resolveUpdate(mirrored.copy(crop = CropInsetsPx(1, 0, 0, 0)))
        val crop = assertIs<ConvergenceStep.Apply>(config.nextStep())
        assertEquals(ImageRect.create(1, 0, 6, 4), crop.plan.appliedSourceRect)
        assertEquals(6, crop.plan.outputWidthPx)
        assertEquals(4, crop.plan.outputHeightPx)
    }

    @Test
    fun obsoleteOpenOnlySettlesForItsExactPlanAndCannotPrepareTheNewGeometry() {
        val config = SessionConfiguration()
        config.initialize(fullSizeParameters)
        config.adoptMetrics(liveMetrics())
        config.commitDefinitivePlan()
        val open = assertIs<ConvergenceStep.Open>(config.nextStep())
        config.commitCaptureOpenDispatch(open)
        val equivalent = SessionPlanResolution.resolve(fullSizeParameters, 100, 200, 300, Build.VERSION_CODES.R, true)
        assertNull(config.matchPendingOpen(assertIs<SessionPlanResolution.Definitive>(equivalent).capturePlan))

        val changed = liveMetrics(width = 120)
        config.adoptMetrics(changed)
        config.commitDefinitivePlan()
        assertIs<ConvergenceStep.Waiting>(config.nextStep())
        config.commitCaptureOpenSuccess(assertNotNull(config.matchPendingOpen(open.plan)), open.plan)
        assertNull(config.matchPendingOpen(open.plan))
        assertNull(config.prepareProductionReadiness())
        val apply = config.dispatchApply()
        assertEquals(120, apply.plan.sourceWidthPx)
        assertEquals(200, apply.plan.sourceHeightPx)
        config.finishApply(apply, success = true)
        val current = config.prepareAndPublishActive(changed, first = true)
        assertEquals(CaptureGeometry.create(120, 200, 300), current.captureGeometry)
        assertTrue(config.allowsProduction)
    }

    @Test
    fun obsoleteApplySuccessRequiresRestoringThePreviousMirror() {
        val config = settleObsoleteApply(installed = true)
        val restore = config.dispatchApply()
        assertEquals(Mirror.None, restore.plan.mirror)
        config.finishApply(restore, success = true)
        assertIs<ConvergenceStep.PrepareSink>(config.nextStep())
    }

    @Test
    fun obsoleteApplyDenialLeavesThePreviousMirrorInstalled() {
        val config = settleObsoleteApply(installed = false)
        assertIs<ConvergenceStep.PrepareSink>(config.nextStep())
    }

    private fun settleObsoleteApply(installed: Boolean): SessionConfiguration {
        val (config, _) = activeConfiguration()
        config.resolveUpdate(fullSizeParameters.copy(mirror = Mirror.Horizontal))
        assertIs<ConvergenceStep.Waiting>(config.nextConvergenceStep(hasOutstandingFrame = true))
        val dispatched = config.dispatchApply()
        assertNull(config.matchPendingApply(dispatched.revision + 1, dispatched.plan))
        val equivalent = SessionPlanResolution.resolve(
            fullSizeParameters.copy(mirror = Mirror.Horizontal), 100, 200, 300, Build.VERSION_CODES.R, true,
        )
        assertNull(config.matchPendingApply(dispatched.revision, assertIs<SessionPlanResolution.Definitive>(equivalent).capturePlan))
        config.resolveUpdate(fullSizeParameters)
        assertIs<ConvergenceStep.Waiting>(config.nextStep())
        val match = assertNotNull(config.matchPendingApply(dispatched.revision, dispatched.plan))
        assertFalse(match.isCurrent(config))
        config.commitCaptureApplyResult(match, if (installed) dispatched.plan else null)
        assertNull(config.matchPendingApply(dispatched.revision, dispatched.plan))
        return config
    }

    @Test
    fun obsoletePreparationCannotAuthorizeANewerRequestWithEqualDimensions() {
        val metrics = liveMetrics()
        val (config, _) = activeConfiguration(metrics = metrics)
        config.resolveUpdate(fullSizeParameters.copy(frameRate = FrameRate.MaxFps(10)))
        val old = config.dispatchPreparation()
        val current = fullSizeParameters.copy(frameRate = FrameRate.MaxFps(30))
        config.resolveUpdate(current)
        val obsolete = assertNotNull(config.matchPendingPreparation(old))
        assertFalse(obsolete.isCurrent(config))
        config.commitPreparationResult(obsolete, ready = true)
        assertNull(config.prepareProductionReadiness())
        assertIs<ActiveAssessment.NotReady>(config.assessActivePublication(metrics))

        val replacement = config.dispatchPreparation()
        assertTrue(old.layout.hasSameDimensionsAs(replacement.layout))
        assertNull(config.matchPendingPreparation(PreparationId(replacement.configRevision, replacement.layout)))
        config.finishPreparation(replacement)
        config.publishActive(metrics, first = false)
        val readiness = assertNotNull(config.prepareProductionReadiness())
        assertSame(current, readiness.parameters)
        assertSame(replacement, readiness.preparationId)
        assertTrue(readiness.isCurrent(config))
        assertTrue(config.allowsProduction)
    }

    @Test
    fun invalidatingAnOldPreparationCannotRevokeItsReplacementOnTheSameRevision() {
        val metrics = liveMetrics()
        val (config, _) = activeConfiguration(metrics = metrics)
        val originalReadiness = assertNotNull(config.prepareProductionReadiness())
        val original = originalReadiness.preparationId
        assertTrue(config.invalidateSinkReadiness(original))
        assertFalse(originalReadiness.isCurrent(config))
        assertNull(config.prepareProductionReadiness())
        config.commitPausedPublication(assertNotNull(config.prepareReconfiguration()))

        val successor = config.dispatchPreparation()
        assertSame(original.layout, successor.layout)
        assertEquals(original.configRevision, successor.configRevision)
        assertNull(config.matchPendingPreparation(original))
        config.finishPreparation(successor)
        config.publishActive(metrics, first = false)
        assertFalse(config.invalidateSinkReadiness(original))
        val readiness = assertNotNull(config.prepareProductionReadiness())
        assertSame(successor, readiness.preparationId)
        assertTrue(readiness.isCurrent(config))
        assertTrue(config.allowsProduction)
    }

    @Test
    fun equalMetricsFromALaterObservationRequireNewReservationAndSettlementChecks() {
        val metrics = liveMetrics()
        val config = openedConfiguration(Build.VERSION_CODES.R, metrics, fullSizeParameters)
        config.finishPreparation(config.dispatchPreparation())
        val candidate = assertIs<ActiveAssessment.Candidate>(config.assessActivePublication(metrics))
        val sameValues = MetricsSnapshot(metrics.metrics, MetricsAttachmentLifecycle.Live, true, null)
        assertFalse(candidate.acceptsReservationSnapshot(config, sameValues))
        val completed = MetricsSnapshot(metrics.metrics, MetricsAttachmentLifecycle.Completed, true, null)
        assertFalse(candidate.acceptsReservationSnapshot(config, completed))
        assertTrue(candidate.acceptsReservationSnapshot(config, metrics))
        val commit = config.commitActivePublication(candidate, isFirstActive = true)
        assertTrue(commit.isCurrent(config, metrics))
        assertFalse(commit.isCurrent(config, sameValues))
        assertFalse(commit.isCurrent(config, completed))
        config.settleActivePublication(commit.isCurrent(config, completed))
        assertFalse(config.allowsProduction)

        config.adoptMetrics(completed)
        val output = config.publishActive(completed, first = false)
        assertEquals(fullSizeParameters, output.parameters)
        assertTrue(config.allowsProduction)
    }
}
