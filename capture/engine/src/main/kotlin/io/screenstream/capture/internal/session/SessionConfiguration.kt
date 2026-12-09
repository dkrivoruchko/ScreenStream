package io.screenstream.capture.internal.session

import android.os.Build.VERSION_CODES
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.internal.capture.CapturePlan
import io.screenstream.capture.internal.capture.CaptureTargetMode
import io.screenstream.capture.internal.metrics.MetricsSnapshot

/**
 * Tracks configuration under the session gate. A revised request immediately fences undecided older submissions. Control
 * adopts the latest accepted request and compares it with the previous adoption, even if neither became Active.
 * The latest accepted request and the last reserved Active output survive into the terminal outcome.
 *
 * Candidates that cross an unlock carry the evidence needed to revalidate them. Capture may keep an
 * equivalent physical plan. Settlement still identifies the exact operation, including an obsolete success.
 * Each sink preparation has its own identity, even when it reuses the same revision and layout.
 *
 * Metrics always supplies availability and density. From API 34, metrics dimensions are provisional until
 * Control adopts a captured-content resize following a successful Open. Visibility is independent of geometry.
 */
internal class SessionConfiguration {
    internal enum class Admission { Rejected, Unchanged, Revised, }

    internal class ParameterAdoption(
        internal val imageContinuityLost: Boolean,
        internal val frameRateChanged: Boolean,
        internal val pausedPublication: PausedPublication?,
    )

    internal sealed interface MetricsDecision {
        data object Duplicate : MetricsDecision
        data object BlockedByPendingParameterUpdate : MetricsDecision

        class Failed(internal val cause: Throwable) : MetricsDecision

        class Update(
            internal val snapshot: MetricsSnapshot,
            internal val requiresRevision: Boolean,
            internal val losesActiveMetricsReadiness: Boolean,
            internal val hasActiveOutputPlan: Boolean,
            internal val historicalOutputInfo: CaptureOutputInfo?,
        ) : MetricsDecision
    }

    internal sealed interface PendingResizeDecision {
        data object None : PendingResizeDecision
        data object BlockedByPendingParameterUpdate : PendingResizeDecision
        data object ReadyToCommit : PendingResizeDecision
    }

    internal sealed interface PlanDecision {
        data object Suspended : PlanDecision
        data object WaitingForParameterUpdate : PlanDecision
        data object WaitingForMetrics : PlanDecision
        data object Current : PlanDecision

        class Resolved(
            private val owner: SessionConfiguration,
            private val generation: Long,
            internal val revision: Long,
            internal val plan: SessionPlanResolution.Resolved,
        ) : PlanDecision {
            internal fun isCurrent(expectedOwner: SessionConfiguration): Boolean =
                (owner === expectedOwner) && (generation == expectedOwner.generation)
        }

        class Rejected(
            private val owner: SessionConfiguration,
            private val generation: Long,
            internal val revision: Long,
            internal val problem: ScreenCaptureProblem,
            internal val cause: Throwable?,
        ) : PlanDecision {
            internal fun isCurrent(expectedOwner: SessionConfiguration): Boolean =
                (owner === expectedOwner) && (generation == expectedOwner.generation)
        }
    }

    internal sealed interface ConvergenceStep {
        data object Waiting : ConvergenceStep
        data object Ready : ConvergenceStep

        class Open(
            private val owner: SessionConfiguration,
            private val generation: Long,
            internal val revision: Long,
            internal val plan: CapturePlan,
        ) : ConvergenceStep {
            internal fun isCurrent(expectedOwner: SessionConfiguration): Boolean =
                (owner === expectedOwner) && (generation == expectedOwner.generation)
        }

        class Apply(
            private val owner: SessionConfiguration,
            private val generation: Long,
            internal val revision: Long,
            internal val plan: CapturePlan,
        ) : ConvergenceStep {
            internal fun isCurrent(expectedOwner: SessionConfiguration): Boolean =
                (owner === expectedOwner) && (generation == expectedOwner.generation)
        }

        class PrepareSink(
            private val owner: SessionConfiguration,
            private val generation: Long,
            internal val preparationId: PreparationId,
        ) : ConvergenceStep {
            internal fun isCurrent(expectedOwner: SessionConfiguration): Boolean =
                (owner === expectedOwner) && (generation == expectedOwner.generation)
        }
    }

    internal class OpenMatch(
        private val owner: SessionConfiguration,
        private val dispatch: ConvergenceStep.Open,
    ) {
        internal fun isPending(expectedOwner: SessionConfiguration): Boolean = (owner === expectedOwner) &&
                (expectedOwner.pendingCaptureOpen === dispatch)

        internal fun referencesPlan(expectedPlan: CapturePlan): Boolean = dispatch.plan === expectedPlan
    }

    internal class ApplyMatch(
        private val owner: SessionConfiguration,
        private val dispatch: ConvergenceStep.Apply,
    ) {
        internal fun isPending(expectedOwner: SessionConfiguration): Boolean = (owner === expectedOwner) &&
                (expectedOwner.pendingCaptureApply === dispatch)

        internal fun isCurrent(expectedOwner: SessionConfiguration): Boolean = isPending(expectedOwner) &&
                expectedOwner.matchesAcceptedAndAdoptedRevision(dispatch.revision) &&
                (expectedOwner.definitivePlanForAdoptedRevision()?.capturePlan === dispatch.plan)

        internal fun referencesPlan(expectedPlan: CapturePlan): Boolean = dispatch.plan === expectedPlan
    }

    internal class PreparationMatch(
        private val owner: SessionConfiguration,
        internal val preparationId: PreparationId,
    ) {
        internal fun isPending(expectedOwner: SessionConfiguration): Boolean =
            (owner === expectedOwner) && (expectedOwner.pendingPreparationId === preparationId)

        internal fun isCurrent(expectedOwner: SessionConfiguration): Boolean = isPending(expectedOwner) &&
                expectedOwner.matchesAcceptedAndAdoptedRevision(preparationId.configRevision) &&
                (expectedOwner.definitivePlanForAdoptedRevision()?.rgbaLayout === preparationId.layout)
    }

    /**
     * Current definitive plan and sink preparation for one settled revision. Session still checks Active
     * settlement, cadence, and the exact resource or loan before granting work.
     */
    internal class ProductionReadiness(
        private val owner: SessionConfiguration,
        private val generation: Long,
        internal val parameters: ScreenCaptureParameters,
        internal val plan: SessionPlanResolution.Definitive,
        internal val preparationId: PreparationId,
    ) {
        internal val revision: Long get() = preparationId.configRevision

        internal fun isCurrent(expectedOwner: SessionConfiguration): Boolean =
            (owner === expectedOwner) && (generation == expectedOwner.generation) &&
                    (expectedOwner.readyPreparationId === preparationId) && (expectedOwner.sinkReadyPlan(revision) === plan)
    }

    internal sealed interface ActiveAssessment {
        data object NotReady : ActiveAssessment

        /** The existing Active publication still permits production for this configuration. */
        data object AlreadyPublished : ActiveAssessment

        class Candidate(
            private val owner: SessionConfiguration,
            private val generation: Long,
            internal val revision: Long,
            internal val plan: SessionPlanResolution.Definitive,
            private val metricsSnapshot: MetricsSnapshot,
            internal val isCapturedContentVisible: Boolean?,
        ) : ActiveAssessment {
            internal fun isCurrent(expectedOwner: SessionConfiguration): Boolean =
                (owner === expectedOwner) && (generation == expectedOwner.generation) &&
                        expectedOwner.areCaptureAndSinkReady(plan, revision) &&
                        (expectedOwner.isCapturedContentVisible == isCapturedContentVisible) &&
                        (expectedOwner.adoptedMetricsSnapshot === metricsSnapshot) &&
                        metricsSnapshot.isReady()

            internal fun acceptsReservationSnapshot(expectedOwner: SessionConfiguration, snapshot: MetricsSnapshot): Boolean =
                isCurrent(expectedOwner) && (metricsSnapshot === snapshot)

            internal fun matchesReservationInputs(expectedOwner: SessionConfiguration): Boolean =
                (owner === expectedOwner) && (expectedOwner.adoptedRevision == revision) &&
                        (expectedOwner.planForAdoptedRevision() === plan) && (expectedOwner.adoptedMetricsSnapshot === metricsSnapshot)

            internal fun acceptsSettlementSnapshot(expectedOwner: SessionConfiguration, snapshot: MetricsSnapshot): Boolean =
                matchesReservationInputs(expectedOwner) && (expectedOwner.isCapturedContentVisible == isCapturedContentVisible) &&
                        (metricsSnapshot === snapshot) && snapshot.isReady() &&
                        expectedOwner.areCaptureAndSinkReady(plan, revision)
        }
    }

    internal sealed interface ActiveTargetDiagnostic {
        data object None : ActiveTargetDiagnostic
        class Selected(internal val targetMode: CaptureTargetMode) : ActiveTargetDiagnostic
        class Changed(internal val previous: CaptureTargetMode, internal val current: CaptureTargetMode) : ActiveTargetDiagnostic
    }

    /** Evidence to revalidate after unlocked State assignment, including a fresh exact Metrics snapshot. */
    internal class ActivePublicationCommit(
        private val owner: SessionConfiguration,
        private val generation: Long,
        private val candidate: ActiveAssessment.Candidate,
        internal val diagnostic: ActiveTargetDiagnostic,
    ) {
        internal fun isCurrent(expectedOwner: SessionConfiguration, snapshot: MetricsSnapshot): Boolean =
            (owner === expectedOwner) && (generation == expectedOwner.generation) &&
                    candidate.acceptsSettlementSnapshot(expectedOwner, snapshot)
    }

    internal class ActiveVisibilityPublication(
        private val owner: SessionConfiguration,
        private val generation: Long,
        private val activeOutputPlan: SessionPlanResolution.Definitive,
        internal val outputInfo: CaptureOutputInfo,
        internal val isCapturedContentVisible: Boolean?,
    ) {
        internal fun isCurrent(expectedOwner: SessionConfiguration): Boolean =
            (owner === expectedOwner) && (generation == expectedOwner.generation) && expectedOwner.activePublicationAllowsProduction &&
                    (expectedOwner.activeOutputPlan === activeOutputPlan) &&
                    (expectedOwner.isCapturedContentVisible == isCapturedContentVisible) &&
                    (expectedOwner.lastReservedVisibility != isCapturedContentVisible)
    }

    internal class PausedPublication(
        private val owner: SessionConfiguration,
        private val generation: Long,
        internal val revision: Long,
        internal val requestedParameters: ScreenCaptureParameters,
        internal val historicalOutputInfo: CaptureOutputInfo,
        internal val isCapturedContentVisible: Boolean?,
        internal val problem: ScreenCaptureProblem?,
    ) {
        internal fun isCurrent(expectedOwner: SessionConfiguration): Boolean =
            (owner === expectedOwner) && (generation == expectedOwner.generation) &&
                    (expectedOwner.adoptedRevision == revision) &&
                    (expectedOwner.isCapturedContentVisible == isCapturedContentVisible)
    }

    internal class TerminalEvidence(
        private val owner: SessionConfiguration,
        internal val requestedParameters: ScreenCaptureParameters,
        internal val lastOutputInfo: CaptureOutputInfo?,
    ) {
        internal fun belongsTo(expectedOwner: SessionConfiguration): Boolean = owner === expectedOwner
    }

    private class CapturedContentSize(val widthPx: Int, val heightPx: Int) {
        init {
            require((widthPx > 0) && (heightPx > 0))
        }
    }

    private var generation = 0L
    private var acceptedRevision = 0L
    private var acceptedParameters = ScreenCaptureParameters()
    private var adoptedRevision = 0L
    private var adoptedParameters = acceptedParameters
    private var suspensionProblem: ScreenCaptureProblem? = null

    private var metricsAttachmentClaimed = false
    private var metricsCompletionDiagnosticClaimed = false
    private var adoptedMetricsSnapshot: MetricsSnapshot? = null

    private var resolvedPlan: SessionPlanResolution.Resolved? = null
    private var resolvedPlanRevision = 0L
    private var captureOpenDispatchCommitted = false
    private var pendingCaptureOpen: ConvergenceStep.Open? = null
    private var lastInstalledCapturePlan: CapturePlan? = null
    private var pendingCaptureApply: ConvergenceStep.Apply? = null
    private var pendingPreparationId: PreparationId? = null
    private var readyPreparationId: PreparationId? = null

    // Every change to the revision, plan or preparation invalidates this snapshot through advanceGeneration().
    private var cachedReadiness: ProductionReadiness? = null

    private var activePublicationAllowsProduction = false
    private var activeOutputPlan: SessionPlanResolution.Definitive? = null
    private var isCapturedContentVisible: Boolean? = null
    private var lastReservedVisibility: Boolean? = null
    private var lastReservedPausedRevision = 0L
    private var lastReservedPauseProblem: ScreenCaptureProblem? = null
    private var lastOutputInfo: CaptureOutputInfo? = null
    private var lastReservedTargetMode: CaptureTargetMode? = null
    private var capturedContentSize: CapturedContentSize? = null
    private var resizeNeedsRevision = false

    internal fun claimMetricsAttachment(): Boolean {
        if (metricsAttachmentClaimed) return false
        metricsAttachmentClaimed = true
        advanceGeneration()
        return true
    }

    internal fun claimMetricsCompletionDiagnostic(): Boolean {
        if (metricsCompletionDiagnosticClaimed) return false
        metricsCompletionDiagnosticClaimed = true
        advanceGeneration()
        return true
    }

    internal fun initialize(parameters: ScreenCaptureParameters) {
        check((acceptedRevision == 0L) && (adoptedRevision == 0L))
        acceptedRevision = 1L
        acceptedParameters = parameters
        adoptedRevision = 1L
        adoptedParameters = parameters
        advanceGeneration()
    }

    internal fun admitUpdate(parameters: ScreenCaptureParameters, canUpdate: Boolean): Admission = when {
        !canUpdate -> Admission.Rejected
        parameters == acceptedParameters -> Admission.Unchanged
        else -> acceptRevision(parameters)
    }

    internal fun admitRetry(expectedParameters: ScreenCaptureParameters, canUpdate: Boolean): Admission {
        if (!canUpdate || (suspensionProblem == null) || (acceptedRevision != adoptedRevision) ||
            (expectedParameters != acceptedParameters)
        ) {
            return Admission.Rejected
        }
        // The caller supplies an equality guard. Retry the exact retained request.
        return acceptRevision(acceptedParameters)
    }

    private fun acceptRevision(parameters: ScreenCaptureParameters): Admission {
        acceptedRevision = nextRevision()
        acceptedParameters = parameters
        advanceGeneration()
        return Admission.Revised
    }

    internal fun adoptPendingParameters(): ParameterAdoption? {
        if (acceptedRevision == adoptedRevision) return null
        val previousParameters = adoptedParameters
        suspensionProblem = null
        activePublicationAllowsProduction = false
        adoptedRevision = acceptedRevision
        adoptedParameters = acceptedParameters
        advanceGeneration()
        val publication = lastOutputInfo?.let { historical ->
            val metricsUnavailable = adoptedMetricsSnapshot?.let { it.metrics == null } == true
            pausedPublication(historical, if (metricsUnavailable) ScreenCaptureProblem.CaptureUnavailable else null)
        }
        return ParameterAdoption(
            imageContinuityLost = !previousParameters.hasSameImageSettingsAs(adoptedParameters),
            frameRateChanged = previousParameters.frameRate != adoptedParameters.frameRate,
            pausedPublication = publication,
        )
    }

    internal fun prepareMetrics(snapshot: MetricsSnapshot, platformSdkInt: Int): MetricsDecision {
        if (snapshot === adoptedMetricsSnapshot) return MetricsDecision.Duplicate
        snapshot.failure?.let { return MetricsDecision.Failed(it) }
        val previousSnapshot = adoptedMetricsSnapshot
        val outputPlan = activeOutputPlan
        // Losing metrics also obsoletes a startup plan before there is any public output.
        val requiresRevision = !areMetricsEquivalentForPlan(previousSnapshot?.metrics, snapshot.metrics, platformSdkInt)
        if (requiresRevision && (acceptedRevision != adoptedRevision)) {
            return MetricsDecision.BlockedByPendingParameterUpdate
        }
        return MetricsDecision.Update(
            snapshot = snapshot,
            requiresRevision = requiresRevision,
            losesActiveMetricsReadiness = (outputPlan != null) &&
                    (previousSnapshot?.isReady() == true) &&
                    (!snapshot.isReady()),
            hasActiveOutputPlan = outputPlan != null,
            historicalOutputInfo = lastOutputInfo,
        )
    }

    internal fun commitMetrics(candidate: MetricsDecision.Update): Long? {
        check((adoptedMetricsSnapshot !== candidate.snapshot) && (!candidate.requiresRevision || (acceptedRevision == adoptedRevision)))
        val geometryRevision = if (candidate.requiresRevision) commitGeometryRevision() else null
        if (candidate.losesActiveMetricsReadiness) activePublicationAllowsProduction = false
        adoptedMetricsSnapshot = candidate.snapshot
        advanceGeneration()
        return geometryRevision
    }

    internal fun preparePendingResizeRevision(): PendingResizeDecision = when {
        !resizeNeedsRevision -> PendingResizeDecision.None
        acceptedRevision != adoptedRevision -> PendingResizeDecision.BlockedByPendingParameterUpdate
        else -> PendingResizeDecision.ReadyToCommit
    }

    /** Makes the accepted resize current for reconciliation and invalidates older revision output. */
    internal fun commitPendingResizeRevision(): Long {
        check(resizeNeedsRevision)
        val keepUnavailableSuspension = (suspensionProblem == ScreenCaptureProblem.CaptureUnavailable) &&
                (adoptedMetricsSnapshot?.let { it.metrics == null } == true)
        val geometryRevision = commitGeometryRevision()
        resizeNeedsRevision = false
        if (keepUnavailableSuspension) suspensionProblem = ScreenCaptureProblem.CaptureUnavailable
        advanceGeneration()
        return geometryRevision
    }

    internal fun preparePlanResolution(platformSdkInt: Int): PlanDecision {
        if (acceptedRevision != adoptedRevision) return PlanDecision.WaitingForParameterUpdate
        if (suspensionProblem != null) return PlanDecision.Suspended
        if (planForAdoptedRevision() != null) return PlanDecision.Current
        val metrics = adoptedMetricsSnapshot?.takeIf { it.isReady() }?.metrics ?: return PlanDecision.WaitingForMetrics
        val contentSize = authoritativeContentSize(platformSdkInt)
        val resolution = SessionPlanResolution.resolve(
            requestedParameters = adoptedParameters,
            sourceWidthPx = contentSize?.widthPx ?: metrics.widthPx,
            sourceHeightPx = contentSize?.heightPx ?: metrics.heightPx,
            densityDpi = metrics.densityDpi,
            platformSdkInt = platformSdkInt,
            sourceDimensionsAreAuthoritative = (platformSdkInt < VERSION_CODES.UPSIDE_DOWN_CAKE) || (contentSize != null),
        )
        return when (resolution) {
            is SessionPlanResolution.Rejected -> PlanDecision.Rejected(this, generation, adoptedRevision, resolution.problem, resolution.cause)
            is SessionPlanResolution.Resolved -> PlanDecision.Resolved(
                owner = this,
                generation = generation,
                revision = adoptedRevision,
                plan = resolution,
            )
        }
    }

    internal fun commitResolvedPlan(candidate: PlanDecision.Resolved) {
        check((candidate.isCurrent(this)) && (candidate.revision == adoptedRevision))
        resolvedPlan = candidate.plan
        resolvedPlanRevision = candidate.revision
        advanceGeneration()
    }

    internal fun commitRejectedPlan(candidate: PlanDecision.Rejected) {
        check((candidate.isCurrent(this)) && (candidate.revision == adoptedRevision))
        resolvedPlanRevision = 0L
        advanceGeneration()
    }

    internal fun nextConvergenceStep(hasOutstandingFrame: Boolean): ConvergenceStep {
        if (acceptedRevision != adoptedRevision) return ConvergenceStep.Waiting
        if (suspensionProblem != null) return ConvergenceStep.Waiting
        val plan = planForAdoptedRevision() ?: return ConvergenceStep.Waiting
        if (hasOutstandingFrame) return ConvergenceStep.Waiting
        if (pendingCaptureOpen != null) return ConvergenceStep.Waiting
        if (!captureOpenDispatchCommitted) {
            return ConvergenceStep.Open(this, generation, adoptedRevision, plan.capturePlan)
        }
        val installedPlan = lastInstalledCapturePlan ?: return ConvergenceStep.Waiting
        if (plan !is SessionPlanResolution.Definitive) return ConvergenceStep.Waiting
        if (pendingCaptureApply != null) return ConvergenceStep.Waiting
        if (!installedPlan.hasSameCaptureConfigurationAs(plan.capturePlan)) {
            return ConvergenceStep.Apply(this, generation, adoptedRevision, plan.capturePlan)
        }
        if (pendingPreparationId != null) return ConvergenceStep.Waiting
        if (!hasReadyPreparation(plan)) {
            return ConvergenceStep.PrepareSink(this, generation, PreparationId(adoptedRevision, plan.rgbaLayout))
        }
        return ConvergenceStep.Ready
    }

    internal fun commitCaptureOpenDispatch(candidate: ConvergenceStep.Open) {
        check((candidate.isCurrent(this)) && (!captureOpenDispatchCommitted) && (pendingCaptureOpen == null))
        captureOpenDispatchCommitted = true
        pendingCaptureOpen = candidate
        advanceGeneration()
    }

    internal fun settleCaptureOpenDispatchFailure(candidate: ConvergenceStep.Open) {
        check(pendingCaptureOpen === candidate)
        pendingCaptureOpen = null
        advanceGeneration()
    }

    internal fun matchPendingOpen(plan: CapturePlan): OpenMatch? {
        val pending = pendingCaptureOpen ?: return null
        if (pending.plan !== plan) return null
        return OpenMatch(this, pending)
    }

    internal fun commitCaptureOpenSuccess(
        candidate: OpenMatch,
        appliedPlan: CapturePlan,
    ) {
        check(candidate.isPending(this) && candidate.referencesPlan(appliedPlan))
        pendingCaptureOpen = null
        lastInstalledCapturePlan = appliedPlan
        advanceGeneration()
    }

    internal fun commitCaptureOpenFailure(candidate: OpenMatch) {
        check(candidate.isPending(this))
        pendingCaptureOpen = null
        lastInstalledCapturePlan = null
        advanceGeneration()
    }

    internal fun commitCaptureApplyDispatch(candidate: ConvergenceStep.Apply) {
        check(candidate.isCurrent(this) && (lastInstalledCapturePlan != null) && (pendingCaptureApply == null))
        pendingCaptureApply = candidate
        advanceGeneration()
    }

    internal fun rollbackCaptureApplyDispatch(candidate: ConvergenceStep.Apply) {
        check(pendingCaptureApply === candidate)
        pendingCaptureApply = null
        advanceGeneration()
    }

    internal fun matchPendingApply(revision: Long, plan: CapturePlan): ApplyMatch? {
        val pending = pendingCaptureApply ?: return null
        if ((pending.revision != revision) || (pending.plan !== plan)) return null
        return ApplyMatch(this, pending)
    }

    /** Records the physical plan installed by this exact Apply, even when its requested revision is obsolete. */
    internal fun commitCaptureApplyResult(candidate: ApplyMatch, appliedPlan: CapturePlan?) {
        check((candidate.isPending(this)) && ((appliedPlan == null) || (candidate.referencesPlan(appliedPlan))))
        pendingCaptureApply = null
        appliedPlan?.let { lastInstalledCapturePlan = it }
        advanceGeneration()
    }

    internal fun commitPreparationDispatch(candidate: ConvergenceStep.PrepareSink) {
        check(candidate.isCurrent(this) && (pendingPreparationId == null))
        pendingPreparationId = candidate.preparationId
        readyPreparationId = null
        advanceGeneration()
    }

    internal fun matchPendingPreparation(preparationId: PreparationId): PreparationMatch? =
        if (pendingPreparationId === preparationId) PreparationMatch(this, preparationId) else null

    internal fun commitPreparationResult(candidate: PreparationMatch, ready: Boolean) {
        check(candidate.isPending(this))
        pendingPreparationId = null
        readyPreparationId = candidate.preparationId.takeIf { ready }
        advanceGeneration()
    }

    /** An obsolete frame can invalidate its own preparation, never a successor on the same layout. */
    internal fun invalidateSinkReadiness(preparationId: PreparationId): Boolean {
        if (readyPreparationId !== preparationId) return false
        val invalidatesActivePlan = activeOutputPlan?.rgbaLayout === preparationId.layout
        readyPreparationId = null
        if (invalidatesActivePlan) activePublicationAllowsProduction = false
        advanceGeneration()
        return invalidatesActivePlan
    }

    internal val hasProductionReadiness: Boolean
        get() = (cachedReadiness != null) || (sinkReadyPlan() != null)

    internal fun prepareProductionReadiness(): ProductionReadiness? {
        cachedReadiness?.let { return it }
        val plan = sinkReadyPlan() ?: return null
        return ProductionReadiness(this, generation, adoptedParameters, plan, checkNotNull(readyPreparationId)).also {
            cachedReadiness = it
        }
    }

    internal fun assessActivePublication(snapshot: MetricsSnapshot): ActiveAssessment {
        if (activePublicationAllowsProduction) return ActiveAssessment.AlreadyPublished
        val plan = definitivePlanForAdoptedRevision() ?: return ActiveAssessment.NotReady
        if ((adoptedMetricsSnapshot !== snapshot) || (!snapshot.isReady())) {
            return ActiveAssessment.NotReady
        }
        if (!areCaptureAndSinkReady(plan, adoptedRevision)) return ActiveAssessment.NotReady
        return ActiveAssessment.Candidate(
            owner = this,
            generation = generation,
            revision = adoptedRevision,
            plan = plan,
            metricsSnapshot = snapshot,
            isCapturedContentVisible = isCapturedContentVisible,
        )
    }

    internal fun commitActivePublication(
        candidate: ActiveAssessment.Candidate,
        isFirstActive: Boolean,
    ): ActivePublicationCommit {
        check(candidate.isCurrent(this))
        lastOutputInfo = candidate.plan.outputInfo
        lastReservedVisibility = candidate.isCapturedContentVisible
        lastReservedPausedRevision = 0L
        lastReservedPauseProblem = null
        suspensionProblem = null
        activeOutputPlan = candidate.plan
        val targetMode = candidate.plan.capturePlan.targetMode
        val previousMode = lastReservedTargetMode
        lastReservedTargetMode = targetMode
        activePublicationAllowsProduction = false
        advanceGeneration()
        val diagnostic = when {
            isFirstActive -> ActiveTargetDiagnostic.Selected(targetMode)
            (previousMode != null) && (previousMode != targetMode) -> ActiveTargetDiagnostic.Changed(previousMode, targetMode)
            else -> ActiveTargetDiagnostic.None
        }
        return ActivePublicationCommit(this, generation, candidate, diagnostic)
    }

    /** Enables production for this configuration when the Coordinator's post-assignment revalidation succeeds. */
    internal fun settleActivePublication(canResumeProduction: Boolean) {
        if (!canResumeProduction) return
        activePublicationAllowsProduction = true
        advanceGeneration()
    }

    internal fun prepareActiveVisibility(): ActiveVisibilityPublication? {
        val plan = activeOutputPlan ?: return null
        if (!activePublicationAllowsProduction || lastReservedVisibility == isCapturedContentVisible) return null
        return ActiveVisibilityPublication(
            owner = this,
            generation = generation,
            activeOutputPlan = plan,
            outputInfo = plan.outputInfo,
            isCapturedContentVisible = isCapturedContentVisible,
        )
    }

    internal fun commitActiveVisibility(candidate: ActiveVisibilityPublication) {
        check(candidate.isCurrent(this))
        lastReservedVisibility = candidate.isCapturedContentVisible
    }

    internal fun prepareSuspension(problem: ScreenCaptureProblem): PausedPublication? {
        require(
            (problem == ScreenCaptureProblem.InvalidRequest) ||
                    (problem == ScreenCaptureProblem.CaptureUnavailable) ||
                    (problem == ScreenCaptureProblem.ResourceExhausted),
        )
        val historical = lastOutputInfo ?: return null
        if ((lastReservedPausedRevision == adoptedRevision) && (lastReservedPauseProblem == problem) &&
            (lastReservedVisibility == isCapturedContentVisible)
        ) {
            return null
        }
        return pausedPublication(historical, problem)
    }

    internal fun prepareReconfiguration(): PausedPublication? {
        val historical = activeOutputPlan?.outputInfo ?: return null
        if (suspensionProblem != null) return null
        if ((lastReservedPausedRevision == adoptedRevision) && (lastReservedPauseProblem == null) &&
            (lastReservedVisibility == isCapturedContentVisible)
        ) {
            return null
        }
        return pausedPublication(historical, null)
    }

    internal fun preparePausedVisibility(): PausedPublication? {
        val historical = lastOutputInfo ?: return null
        if ((activePublicationAllowsProduction) || (lastReservedVisibility == isCapturedContentVisible)) return null
        return pausedPublication(historical, suspensionProblem)
    }

    private fun pausedPublication(historical: CaptureOutputInfo, problem: ScreenCaptureProblem?): PausedPublication =
        PausedPublication(
            owner = this,
            generation = generation,
            revision = adoptedRevision,
            requestedParameters = adoptedParameters,
            historicalOutputInfo = historical,
            isCapturedContentVisible = isCapturedContentVisible,
            problem = problem,
        )

    internal fun commitPausedPublication(candidate: PausedPublication) {
        check(candidate.isCurrent(this))
        activePublicationAllowsProduction = false
        activeOutputPlan = null
        lastReservedVisibility = candidate.isCapturedContentVisible
        lastReservedPausedRevision = candidate.revision
        lastReservedPauseProblem = candidate.problem
        suspensionProblem = candidate.problem
        advanceGeneration()
    }

    internal fun prepareTerminalEvidence(): TerminalEvidence = TerminalEvidence(
        owner = this,
        requestedParameters = acceptedParameters,
        lastOutputInfo = lastOutputInfo,
    )

    internal fun invalidateActiveConfiguration() {
        if (!activePublicationAllowsProduction && (activeOutputPlan == null)) return
        activePublicationAllowsProduction = false
        activeOutputPlan = null
        advanceGeneration()
    }

    /** Tests parameter ingress and adoption. Physical convergence and Active settlement have separate checks. */
    internal fun matchesAcceptedAndAdoptedRevision(expectedRevision: Long): Boolean =
        (acceptedRevision == expectedRevision) && (adoptedRevision == expectedRevision)

    /** Final revision evidence for detached sink callbacks. No revision exists before start. */
    internal val settledRevision: Long?
        get() = adoptedRevision.takeIf { (it > 0L) && (it == acceptedRevision) }

    internal val allowsProduction: Boolean
        get() = activePublicationAllowsProduction

    internal fun recordCapturedContentVisibility(isVisible: Boolean) {
        if (isCapturedContentVisible == isVisible) return
        isCapturedContentVisible = isVisible
        advanceGeneration()
    }

    /** Repeated reports coalesce. Only committing the resize revision fences older submissions. */
    internal fun recordCapturedContentResize(widthPx: Int, heightPx: Int) {
        check(lastInstalledCapturePlan != null)
        val previous = capturedContentSize
        if ((previous != null) && (previous.widthPx == widthPx) && (previous.heightPx == heightPx)) return
        capturedContentSize = CapturedContentSize(widthPx, heightPx)
        resizeNeedsRevision = true
        advanceGeneration()
    }

    private fun planForAdoptedRevision(): SessionPlanResolution.Resolved? =
        resolvedPlan?.takeIf { resolvedPlanRevision == adoptedRevision }

    private fun definitivePlanForAdoptedRevision(): SessionPlanResolution.Definitive? =
        planForAdoptedRevision() as? SessionPlanResolution.Definitive

    private fun sinkReadyPlan(revision: Long = adoptedRevision): SessionPlanResolution.Definitive? {
        if (!matchesAcceptedAndAdoptedRevision(revision)) return null
        return definitivePlanForAdoptedRevision()?.takeIf { hasReadyPreparation(it) }
    }

    private fun hasReadyPreparation(plan: SessionPlanResolution.Definitive): Boolean {
        val ready = readyPreparationId ?: return false
        return (pendingPreparationId == null) && (ready.configRevision == adoptedRevision) && (ready.layout === plan.rgbaLayout)
    }

    private fun areCaptureAndSinkReady(plan: SessionPlanResolution.Definitive, revision: Long): Boolean =
        (planForAdoptedRevision() === plan) && matchesAcceptedAndAdoptedRevision(revision) &&
                (pendingCaptureApply == null) &&
                (lastInstalledCapturePlan?.hasSameCaptureConfigurationAs(plan.capturePlan) == true) &&
                hasReadyPreparation(plan)

    private fun authoritativeContentSize(platformSdkInt: Int): CapturedContentSize? =
        if (platformSdkInt >= VERSION_CODES.UPSIDE_DOWN_CAKE) capturedContentSize else null

    private fun areMetricsEquivalentForPlan(previous: CaptureMetrics?, current: CaptureMetrics?, platformSdkInt: Int): Boolean {
        if ((previous == null) || (current == null)) return previous === current
        return if (authoritativeContentSize(platformSdkInt) != null) {
            previous.densityDpi == current.densityDpi
        } else {
            previous == current
        }
    }

    private fun nextRevision(): Long = Math.addExact(acceptedRevision, 1L)

    private fun commitGeometryRevision(): Long {
        check(acceptedRevision == adoptedRevision)
        val revision = nextRevision()
        acceptedRevision = revision
        adoptedRevision = revision
        suspensionProblem = null
        activePublicationAllowsProduction = false
        return revision
    }

    private fun advanceGeneration() {
        cachedReadiness = null
        generation += 1L
    }
}
