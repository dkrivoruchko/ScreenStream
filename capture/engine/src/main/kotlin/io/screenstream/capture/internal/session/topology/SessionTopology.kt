package io.screenstream.capture.internal.session.topology

import android.os.Build.VERSION_CODES
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.internal.capture.CapturePlan
import io.screenstream.capture.internal.capture.CaptureProjectionIdentity
import io.screenstream.capture.internal.capture.CaptureTargetMode
import io.screenstream.capture.internal.metrics.MetricsSnapshot

/**
 * Tracks the newest accepted parameters, Control's desired revision, and the effective output plan. Terminal
 * preparation snapshots the newest accepted request and historical output information. An equal request schedules
 * a revision only when retrying a settled suspension with no newer pending request. Control compares consecutive
 * adopted requests for image-setting and frame-rate changes.
 *
 * The Coordinator prepares and commits candidates under the Session gate and revalidates the evidence each
 * operation requires. Equivalent physical configuration permits Capture to reuse its
 * installed plan. Result correlation still requires the exact plan or layout.
 *
 * Metrics supplies density and availability throughout the run. Before API 34 it also supplies authoritative
 * dimensions. On API 34+ the projection's accepted resize supplies them once bound, including a resize staged
 * before binding. Until then, a provisional plan can open a full-source target while Active and production
 * readiness wait. Visibility is independent of geometry.
 */
internal class SessionTopology {
    internal class ParameterUpdate(
        internal val parameters: ScreenCaptureParameters,
    )

    internal class DesiredTransition(
        internal val previousParameters: ScreenCaptureParameters,
        internal val parameters: ScreenCaptureParameters,
        internal val revision: Long,
        internal val historicalOutputInfo: CaptureOutputInfo?,
        internal val problem: ScreenCaptureProblem?,
    )

    internal sealed interface MetricsDecision {
        data object Duplicate : MetricsDecision
        data object BlockedByPendingParameterUpdate : MetricsDecision

        class Failed(internal val cause: Throwable) : MetricsDecision

        class Update(
            internal val snapshot: MetricsSnapshot,
            internal val requiresTopologyRevision: Boolean,
            internal val closesActiveAdmission: Boolean,
            internal val hasPublicEffectivePlan: Boolean,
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

        class Install(
            private val owner: SessionTopology,
            private val generation: Long,
            internal val revision: Long,
            internal val plan: SessionPlanResolution.Resolved,
            internal val closesActiveAdmission: Boolean,
        ) : PlanDecision {
            internal fun isCurrent(expectedOwner: SessionTopology): Boolean =
                (owner === expectedOwner) && (generation == expectedOwner.generation)

        }

        class Rejected(
            private val owner: SessionTopology,
            private val generation: Long,
            internal val revision: Long,
            internal val problem: ScreenCaptureProblem,
            internal val cause: Throwable?,
        ) : PlanDecision {
            internal fun isCurrent(expectedOwner: SessionTopology): Boolean =
                (owner === expectedOwner) && (generation == expectedOwner.generation)

        }
    }

    internal sealed interface ConvergenceStep {
        data object Waiting : ConvergenceStep
        data object Ready : ConvergenceStep

        class Open(
            private val owner: SessionTopology,
            private val generation: Long,
            internal val revision: Long,
            internal val plan: CapturePlan,
        ) : ConvergenceStep {
            internal fun isCurrent(expectedOwner: SessionTopology): Boolean =
                (owner === expectedOwner) && (generation == expectedOwner.generation)

        }

        class Apply(
            private val owner: SessionTopology,
            private val generation: Long,
            internal val revision: Long,
            internal val plan: CapturePlan,
        ) : ConvergenceStep {
            internal fun isCurrent(expectedOwner: SessionTopology): Boolean =
                (owner === expectedOwner) && (generation == expectedOwner.generation)

        }

        class ReconcileEncoding(
            private val owner: SessionTopology,
            private val generation: Long,
            internal val revision: Long,
            internal val rgbaLayout: Rgba8888Layout,
        ) : ConvergenceStep {
            internal fun isCurrent(expectedOwner: SessionTopology): Boolean =
                (owner === expectedOwner) && (generation == expectedOwner.generation)

        }
    }

    internal class CaptureOpenResultCandidate(
        private val owner: SessionTopology,
        private val dispatch: ConvergenceStep.Open,
    ) {
        internal fun isPending(expectedOwner: SessionTopology): Boolean = (owner === expectedOwner) &&
                (expectedOwner.captureOpenPending === dispatch)

        internal fun referencesPlan(expectedPlan: CapturePlan): Boolean = dispatch.plan === expectedPlan

    }

    internal class CaptureApplyResultCandidate(
        private val owner: SessionTopology,
        private val dispatch: ConvergenceStep.Apply,
    ) {
        internal fun isPending(expectedOwner: SessionTopology): Boolean = (owner === expectedOwner) &&
                (expectedOwner.captureApplyPending === dispatch)

        internal fun isCurrent(expectedOwner: SessionTopology): Boolean = isPending(expectedOwner) &&
                (expectedOwner.pendingRevision == dispatch.revision) &&
                (expectedOwner.desiredRevision == dispatch.revision) &&
                (expectedOwner.currentPlan()?.capturePlan === dispatch.plan)

        internal fun referencesPlan(expectedPlan: CapturePlan): Boolean = dispatch.plan === expectedPlan

    }

    internal class EncodingReconcileResultCandidate(
        private val owner: SessionTopology,
        private val dispatch: ConvergenceStep.ReconcileEncoding,
    ) {
        internal fun isPending(expectedOwner: SessionTopology): Boolean = (owner === expectedOwner) &&
                (expectedOwner.encodingReconcilePending === dispatch)

        internal fun isCurrent(expectedOwner: SessionTopology): Boolean = isPending(expectedOwner) &&
                (expectedOwner.pendingRevision == dispatch.revision) &&
                (expectedOwner.desiredRevision == dispatch.revision) &&
                (expectedOwner.currentPlan()?.rgbaLayout === dispatch.rgbaLayout)

    }

    /**
     * Current definitive plan and prepared encoder layout for one settled revision. Session still checks Active
     * settlement, cadence, and the exact resource or loan before granting work.
     */
    internal class ProductionReadiness(
        private val owner: SessionTopology,
        private val generation: Long,
        internal val revision: Long,
        internal val parameters: ScreenCaptureParameters,
        internal val plan: SessionPlanResolution.Resolved,
    ) {
        internal fun isCurrent(expectedOwner: SessionTopology): Boolean =
            (owner === expectedOwner) && (generation == expectedOwner.generation) &&
                    expectedOwner.isRevisionSettled(revision) && expectedOwner.isProductionLayoutReady(plan)
    }

    internal sealed interface ActiveAssessment {
        data object NotReady : ActiveAssessment

        /** The existing Active publication still permits production at the topology boundary. */
        data object AlreadyPublished : ActiveAssessment

        class Candidate(
            private val owner: SessionTopology,
            private val generation: Long,
            internal val revision: Long,
            internal val plan: SessionPlanResolution.Resolved,
            private val metricsSnapshot: MetricsSnapshot,
            internal val isCapturedContentVisible: Boolean?,
            private val platformSdkInt: Int,
        ) : ActiveAssessment {
            internal fun isCurrent(expectedOwner: SessionTopology): Boolean =
                (owner === expectedOwner) && (generation == expectedOwner.generation) &&
                        expectedOwner.activeReady(plan, revision, platformSdkInt) &&
                        (expectedOwner.isCapturedContentVisible == isCapturedContentVisible) &&
                        (expectedOwner.adoptedMetricsSnapshot === metricsSnapshot) &&
                        metricsSnapshot.isReady()

            internal fun acceptsSnapshot(expectedOwner: SessionTopology, snapshot: MetricsSnapshot): Boolean =
                isCurrent(expectedOwner) && (metricsSnapshot === snapshot)

            internal fun matchesReservationInputs(expectedOwner: SessionTopology): Boolean =
                (owner === expectedOwner) && (expectedOwner.desiredRevision == revision) &&
                        (expectedOwner.currentPlan() === plan) && (expectedOwner.adoptedMetricsSnapshot === metricsSnapshot)

            internal fun acceptsSettlementSnapshot(expectedOwner: SessionTopology, snapshot: MetricsSnapshot): Boolean =
                matchesReservationInputs(expectedOwner) && (expectedOwner.isCapturedContentVisible == isCapturedContentVisible) &&
                        (metricsSnapshot === snapshot) && snapshot.isReady() &&
                        expectedOwner.activeReady(plan, revision, platformSdkInt)

        }
    }

    internal sealed interface ActiveTargetDiagnostic {
        data object None : ActiveTargetDiagnostic
        class Selected(internal val targetMode: CaptureTargetMode) : ActiveTargetDiagnostic
        class Changed(internal val previous: CaptureTargetMode, internal val current: CaptureTargetMode) : ActiveTargetDiagnostic
    }

    /** Evidence to revalidate after unlocked State assignment, including a fresh exact Metrics snapshot. */
    internal class ActivePublicationCommit(
        private val owner: SessionTopology,
        private val generation: Long,
        private val candidate: ActiveAssessment.Candidate,
        internal val diagnostic: ActiveTargetDiagnostic,
    ) {
        internal fun isCurrent(expectedOwner: SessionTopology, snapshot: MetricsSnapshot): Boolean =
            (owner === expectedOwner) && (generation == expectedOwner.generation) &&
                    candidate.acceptsSettlementSnapshot(expectedOwner, snapshot)
    }

    internal class ActiveVisibilityPublication(
        private val owner: SessionTopology,
        private val generation: Long,
        private val publicPlan: SessionPlanResolution.Resolved,
        internal val outputInfo: CaptureOutputInfo,
        internal val isCapturedContentVisible: Boolean?,
    ) {
        internal fun isCurrent(expectedOwner: SessionTopology): Boolean =
            (owner === expectedOwner) && (generation == expectedOwner.generation) && expectedOwner.activePublicationAllowsProduction &&
                    (expectedOwner.publicEffectivePlan === publicPlan) &&
                    (expectedOwner.isCapturedContentVisible == isCapturedContentVisible) &&
                    (expectedOwner.lastPublishedCapturedContentVisibility != isCapturedContentVisible)
    }

    internal class PausedPublication(
        private val owner: SessionTopology,
        private val generation: Long,
        internal val revision: Long,
        internal val requestedParameters: ScreenCaptureParameters,
        internal val historicalOutputInfo: CaptureOutputInfo,
        internal val isCapturedContentVisible: Boolean?,
        internal val problem: ScreenCaptureProblem?,
    ) {
        internal fun isCurrent(expectedOwner: SessionTopology): Boolean =
            (owner === expectedOwner) && (generation == expectedOwner.generation) &&
                    (expectedOwner.desiredRevision == revision) &&
                    (expectedOwner.isCapturedContentVisible == isCapturedContentVisible)

    }

    internal class TerminalEvidence(
        private val owner: SessionTopology,
        internal val requestedParameters: ScreenCaptureParameters,
        internal val lastOutputInfo: CaptureOutputInfo?,
    ) {
        internal fun belongsTo(expectedOwner: SessionTopology): Boolean = owner === expectedOwner
    }

    private class ResizeGeometry(val widthPx: Int, val heightPx: Int) {
        init {
            require((widthPx > 0) && (heightPx > 0))
        }
    }

    private class Suspension(val revision: Long, val problem: ScreenCaptureProblem)

    private class PlanGeometryInputs(
        val widthPx: Int,
        val heightPx: Int,
        val densityDpi: Int,
        val sourceDimensionsAreAuthoritative: Boolean,
    )

    /**
     * Stages the latest resize before Open binds the projection and tracks accepted dimensions afterward. Capture
     * Link correlates resize facts to the exact projection before forwarding them. New dimensions request a
     * topology revision. Its commit establishes the output cutoff.
     */
    private class CapturedContentResizeState {
        sealed interface Arrival {
            data object Ignored : Arrival
            data object StagedBeforeProjectionBinding : Arrival
            data object Unchanged : Arrival
            class Accept(val geometry: ResizeGeometry, val isInitial: Boolean) : Arrival
        }

        private var identity: CaptureProjectionIdentity? = null
        private var projectionBound = false
        private var pendingGeometry: ResizeGeometry? = null
        private var acceptedGeometry: ResizeGeometry? = null
        var needsRevision = false

        val hasAcceptedGeometry: Boolean get() = acceptedGeometry != null
        val acceptedWidthPx: Int get() = acceptedGeometry?.widthPx ?: 0
        val acceptedHeightPx: Int get() = acceptedGeometry?.heightPx ?: 0

        fun bindProjection(projectionIdentity: CaptureProjectionIdentity): Boolean {
            check(!projectionBound)
            val currentIdentity = identity
            check((currentIdentity == null) || (currentIdentity === projectionIdentity))
            val geometry = pendingGeometry
            check((geometry == null) || (acceptedGeometry == null))
            if (currentIdentity == null) identity = projectionIdentity
            projectionBound = true
            if (geometry == null) return false
            pendingGeometry = null
            acceptedGeometry = geometry
            needsRevision = true
            return true
        }

        fun stageOrClassify(projectionIdentity: CaptureProjectionIdentity, widthPx: Int, heightPx: Int): Arrival {
            val geometry = ResizeGeometry(widthPx, heightPx)
            val accepted = acceptedGeometry
            if ((accepted != null) && (accepted.widthPx == widthPx) && (accepted.heightPx == heightPx)) return Arrival.Unchanged
            if (accepted != null) return Arrival.Accept(geometry, isInitial = false)
            val current = identity
            if (current == null) identity = projectionIdentity else if (current !== projectionIdentity) return Arrival.Ignored
            if (!projectionBound) {
                pendingGeometry = geometry
                return Arrival.StagedBeforeProjectionBinding
            }
            return Arrival.Accept(geometry, isInitial = true)
        }

        fun accept(geometry: ResizeGeometry, isInitial: Boolean) {
            check((acceptedGeometry == null) == isInitial)
            acceptedGeometry = geometry
            needsRevision = true
        }
    }

    private var generation = 0L
    private var lastAllocatedRevision = 0L
    private var pendingRevision = 0L
    private var pendingParameters: ScreenCaptureParameters = ScreenCaptureParameters.DEFAULT
    private var desiredRevision = 0L
    private var desiredParameters = pendingParameters
    private var suspension: Suspension? = null

    private var metricsAttachmentClaimed = false
    private var metricsCompletionDiagnosticClaimed = false
    private var adoptedMetricsSnapshot: MetricsSnapshot? = null

    private var resolvedPlan: SessionPlanResolution.Resolved? = null
    private var resolvedPlanRevision = 0L
    private var captureOpenDispatchCommitted = false
    private var captureOpenPending: ConvergenceStep.Open? = null
    private var captureOpened = false
    private var lastInstalledCapturePlan: CapturePlan? = null
    private var captureApplyPending: ConvergenceStep.Apply? = null
    private var encodingReconcilePending: ConvergenceStep.ReconcileEncoding? = null
    private var readyEncoderLayout: Rgba8888Layout? = null

    private var activePublicationAllowsProduction = false
    private var publicEffectivePlan: SessionPlanResolution.Resolved? = null
    private var isCapturedContentVisible: Boolean? = null
    private var lastPublishedCapturedContentVisibility: Boolean? = null
    private var lastPublishedPausedRevision = 0L
    private var lastPublishedPauseProblem: ScreenCaptureProblem? = null
    private var lastOutputInfo: CaptureOutputInfo? = null
    private var lastPublishedTargetMode: CaptureTargetMode? = null
    private val capturedContentResize = CapturedContentResizeState()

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
        check((lastAllocatedRevision == 0L) && (pendingRevision == 0L) && (desiredRevision == 0L))
        lastAllocatedRevision = 1L
        pendingRevision = 1L
        pendingParameters = parameters
        desiredRevision = 1L
        desiredParameters = parameters
        advanceGeneration()
    }

    internal fun prepareParameterUpdate(parameters: ScreenCaptureParameters): ParameterUpdate? {
        if (parameters == pendingParameters) {
            val committedSuspension = suspension
            if ((committedSuspension?.revision != desiredRevision) || (pendingRevision != desiredRevision)) return null
            return ParameterUpdate(pendingParameters)
        }
        return ParameterUpdate(parameters)
    }

    internal fun commitParameterUpdate(candidate: ParameterUpdate) {
        val revision = allocateRevision()
        pendingRevision = revision
        pendingParameters = candidate.parameters
        advanceGeneration()
    }

    internal fun prepareDesiredTransition(): DesiredTransition? {
        if (pendingRevision == desiredRevision) return null
        val publishedPlan = publicEffectivePlan
        val historical = publishedPlan?.outputInfo ?: lastOutputInfo
        val unavailable = adoptedMetricsSnapshot?.let { it.metrics == null } == true
        val problem = if (unavailable && (suspension?.problem == ScreenCaptureProblem.CaptureUnavailable)) {
            ScreenCaptureProblem.CaptureUnavailable
        } else {
            null
        }
        return DesiredTransition(
            previousParameters = desiredParameters,
            parameters = pendingParameters,
            revision = pendingRevision,
            historicalOutputInfo = historical,
            problem = problem,
        )
    }

    internal fun commitDesiredTransition(candidate: DesiredTransition): PausedPublication? {
        check((candidate.revision == pendingRevision) && (candidate.parameters === pendingParameters))
        suspension = null
        activePublicationAllowsProduction = false
        desiredRevision = candidate.revision
        desiredParameters = candidate.parameters
        advanceGeneration()
        val historical = candidate.historicalOutputInfo ?: return null
        return PausedPublication(
            owner = this,
            generation = generation,
            revision = desiredRevision,
            requestedParameters = desiredParameters,
            historicalOutputInfo = historical,
            isCapturedContentVisible = isCapturedContentVisible,
            problem = candidate.problem,
        )
    }

    internal fun prepareMetrics(snapshot: MetricsSnapshot, platformSdkInt: Int): MetricsDecision {
        if (snapshot === adoptedMetricsSnapshot) return MetricsDecision.Duplicate
        snapshot.failure?.let { return MetricsDecision.Failed(it) }
        val previousSnapshot = adoptedMetricsSnapshot
        val publishedPlan = publicEffectivePlan
        val requiresTopologyRevision = when {
            (previousSnapshot != null) && sameMetricsForTopology(previousSnapshot.metrics, snapshot.metrics, platformSdkInt) -> false
            snapshot.metrics != null -> true
            else -> lastOutputInfo != null
        }
        if (requiresTopologyRevision && (pendingRevision != desiredRevision)) {
            return MetricsDecision.BlockedByPendingParameterUpdate
        }
        return MetricsDecision.Update(
            snapshot = snapshot,
            requiresTopologyRevision = requiresTopologyRevision,
            closesActiveAdmission = (publishedPlan != null) &&
                    (previousSnapshot?.isReady() == true) &&
                    (!snapshot.isReady()),
            hasPublicEffectivePlan = publishedPlan != null,
            historicalOutputInfo = lastOutputInfo,
        )
    }

    internal fun commitMetrics(candidate: MetricsDecision.Update): Long? {
        check((adoptedMetricsSnapshot !== candidate.snapshot) && (!candidate.requiresTopologyRevision || (pendingRevision == desiredRevision)))
        val topologyRevision = if (candidate.requiresTopologyRevision) allocateRevision() else null
        topologyRevision?.let(::commitAllocatedTopologyRevision)
        if (candidate.closesActiveAdmission) activePublicationAllowsProduction = false
        adoptedMetricsSnapshot = candidate.snapshot
        advanceGeneration()
        return topologyRevision
    }

    internal fun preparePendingResizeRevision(): PendingResizeDecision = when {
        !capturedContentResize.needsRevision -> PendingResizeDecision.None
        pendingRevision != desiredRevision -> PendingResizeDecision.BlockedByPendingParameterUpdate
        else -> PendingResizeDecision.ReadyToCommit
    }

    /** Makes the accepted resize current for reconciliation and invalidates older revision output. */
    internal fun commitPendingResizeRevision(): Long {
        check(capturedContentResize.needsRevision)
        val topologyRevision = allocateRevision()
        capturedContentResize.needsRevision = false
        commitAllocatedTopologyRevision(topologyRevision)
        advanceGeneration()
        return topologyRevision
    }

    internal fun preparePlanResolution(platformSdkInt: Int): PlanDecision {
        if (pendingRevision != desiredRevision) return PlanDecision.WaitingForParameterUpdate
        if (suspension?.revision == desiredRevision) return PlanDecision.Suspended
        if (currentPlan() != null) return PlanDecision.Current
        val geometryInputs = resolvePlanGeometryInputs(platformSdkInt) ?: return PlanDecision.WaitingForMetrics
        return when (val resolution = SessionPlanResolution.resolve(
            requestedParameters = desiredParameters,
            sourceWidthPx = geometryInputs.widthPx,
            sourceHeightPx = geometryInputs.heightPx,
            densityDpi = geometryInputs.densityDpi,
            platformSdkInt = platformSdkInt,
            sourceDimensionsAreAuthoritative = geometryInputs.sourceDimensionsAreAuthoritative,
        )) {
            is SessionPlanResolution.Rejected -> PlanDecision.Rejected(this, generation, desiredRevision, resolution.problem, resolution.cause)
            is SessionPlanResolution.Resolved -> {
                val previous = resolvedPlan
                PlanDecision.Install(
                    owner = this,
                    generation = generation,
                    revision = desiredRevision,
                    plan = resolution,
                    closesActiveAdmission = (activePublicationAllowsProduction) && (previous != null) &&
                            (!previous.capturePlan.hasSameCaptureConfigurationAs(resolution.capturePlan)),
                )
            }
        }
    }

    internal fun commitResolvedPlan(candidate: PlanDecision.Install) {
        check((candidate.isCurrent(this)) && (candidate.revision == desiredRevision))
        resolvedPlan = candidate.plan
        resolvedPlanRevision = candidate.revision
        if (candidate.closesActiveAdmission) activePublicationAllowsProduction = false
        advanceGeneration()
    }

    internal fun commitRejectedPlan(candidate: PlanDecision.Rejected) {
        check((candidate.isCurrent(this)) && (candidate.revision == desiredRevision))
        resolvedPlanRevision = 0L
        advanceGeneration()
    }

    internal fun nextConvergence(productionMaterialized: Boolean): ConvergenceStep {
        if (pendingRevision != desiredRevision) return ConvergenceStep.Waiting
        if (suspension?.revision == desiredRevision) return ConvergenceStep.Waiting
        val plan = currentPlan() ?: return ConvergenceStep.Waiting
        if (productionMaterialized) return ConvergenceStep.Waiting
        if (captureOpenPending != null) return ConvergenceStep.Waiting
        if (!captureOpenDispatchCommitted) {
            return ConvergenceStep.Open(this, generation, desiredRevision, plan.capturePlan)
        }
        if (!captureOpened) return ConvergenceStep.Waiting
        if (plan.isProvisional) return ConvergenceStep.Waiting
        if (captureApplyPending != null) return ConvergenceStep.Waiting
        if (lastInstalledCapturePlan?.hasSameCaptureConfigurationAs(plan.capturePlan) != true) {
            return ConvergenceStep.Apply(this, generation, desiredRevision, plan.capturePlan)
        }
        if (encodingReconcilePending != null) return ConvergenceStep.Waiting
        if (readyEncoderLayout !== plan.rgbaLayout) {
            return ConvergenceStep.ReconcileEncoding(this, generation, desiredRevision, plan.rgbaLayout)
        }
        return ConvergenceStep.Ready
    }

    internal fun commitCaptureOpenDispatch(candidate: ConvergenceStep.Open) {
        check((candidate.isCurrent(this)) && (!captureOpenDispatchCommitted) && (captureOpenPending == null))
        captureOpenDispatchCommitted = true
        captureOpenPending = candidate
        advanceGeneration()
    }

    internal fun settleCaptureOpenDispatchFailure(candidate: ConvergenceStep.Open) {
        check(captureOpenPending === candidate)
        captureOpenPending = null
        advanceGeneration()
    }

    internal fun prepareCaptureOpenResultCandidate(plan: CapturePlan): CaptureOpenResultCandidate? {
        val pending = captureOpenPending ?: return null
        if (pending.plan !== plan) return null
        return CaptureOpenResultCandidate(this, pending)
    }

    internal fun commitCaptureOpenResult(
        candidate: CaptureOpenResultCandidate,
        appliedPlan: CapturePlan,
        projectionIdentity: CaptureProjectionIdentity,
    ): Boolean {
        check(candidate.isPending(this) && candidate.referencesPlan(appliedPlan))
        val isPendingResizeAccepted = capturedContentResize.bindProjection(projectionIdentity)
        captureOpenPending = null
        captureOpened = true
        lastInstalledCapturePlan = appliedPlan
        advanceGeneration()
        return isPendingResizeAccepted
    }

    internal fun commitCaptureOpenFailure(candidate: CaptureOpenResultCandidate) {
        check(candidate.isPending(this))
        captureOpenPending = null
        captureOpened = false
        lastInstalledCapturePlan = null
        advanceGeneration()
    }

    internal fun commitCaptureApplyDispatch(candidate: ConvergenceStep.Apply) {
        check((candidate.isCurrent(this)) && (captureOpened) && (captureApplyPending == null))
        captureApplyPending = candidate
        advanceGeneration()
    }

    internal fun rollbackCaptureApplyDispatch(candidate: ConvergenceStep.Apply) {
        check(captureApplyPending === candidate)
        captureApplyPending = null
        advanceGeneration()
    }

    internal fun isCurrentCaptureApplyDispatch(candidate: ConvergenceStep.Apply): Boolean =
        (captureApplyPending === candidate) && (pendingRevision == desiredRevision) &&
                (desiredRevision == candidate.revision) && (currentPlan()?.capturePlan === candidate.plan)

    internal fun prepareCaptureApplyResultCandidate(revision: Long, plan: CapturePlan): CaptureApplyResultCandidate? {
        val pending = captureApplyPending ?: return null
        if ((pending.revision != revision) || (pending.plan !== plan)) return null
        return CaptureApplyResultCandidate(this, pending)
    }

    /** Records the physical plan installed by this exact Apply, even when its requested revision is obsolete. */
    internal fun commitCaptureApplyResult(candidate: CaptureApplyResultCandidate, appliedPlan: CapturePlan?) {
        check((candidate.isPending(this)) && ((appliedPlan == null) || (candidate.referencesPlan(appliedPlan))))
        captureApplyPending = null
        appliedPlan?.let { lastInstalledCapturePlan = it }
        advanceGeneration()
    }

    internal fun commitEncodingDispatch(candidate: ConvergenceStep.ReconcileEncoding) {
        check((candidate.isCurrent(this)) && (encodingReconcilePending == null))
        encodingReconcilePending = candidate
        readyEncoderLayout = null
        advanceGeneration()
    }

    internal fun rollbackEncodingDispatch(candidate: ConvergenceStep.ReconcileEncoding) {
        check(encodingReconcilePending === candidate)
        encodingReconcilePending = null
        advanceGeneration()
    }

    internal fun isCurrentEncodingDispatch(candidate: ConvergenceStep.ReconcileEncoding): Boolean =
        (encodingReconcilePending === candidate) && (pendingRevision == desiredRevision) &&
                (desiredRevision == candidate.revision) && (currentPlan()?.rgbaLayout === candidate.rgbaLayout)

    internal fun prepareEncodingReconcileResultCandidate(revision: Long, rgbaLayout: Rgba8888Layout): EncodingReconcileResultCandidate? {
        val pending = encodingReconcilePending ?: return null
        if ((pending.revision != revision) || (pending.rgbaLayout !== rgbaLayout)) return null
        return EncodingReconcileResultCandidate(this, pending)
    }

    internal fun commitEncodingReconcileResult(candidate: EncodingReconcileResultCandidate, ready: Boolean) {
        check(candidate.isPending(this))
        val pending = checkNotNull(encodingReconcilePending)
        encodingReconcilePending = null
        readyEncoderLayout = pending.rgbaLayout.takeIf { ready }
        advanceGeneration()
    }

    internal fun invalidateEncodingReadiness(): Boolean {
        val readyLayout = readyEncoderLayout ?: return false
        val invalidatesActivePlan = publicEffectivePlan?.rgbaLayout === readyLayout
        readyEncoderLayout = null
        if (invalidatesActivePlan) activePublicationAllowsProduction = false
        advanceGeneration()
        return invalidatesActivePlan
    }

    internal fun prepareProductionReadiness(): ProductionReadiness? {
        if (pendingRevision != desiredRevision) return null
        val plan = currentPlan() ?: return null
        if (!isProductionLayoutReady(plan)) return null
        return ProductionReadiness(this, generation, desiredRevision, desiredParameters, plan)
    }

    internal fun assessActivePublication(
        platformSdkInt: Int,
        snapshot: MetricsSnapshot,
    ): ActiveAssessment {
        if (activePublicationAllowsProduction) return ActiveAssessment.AlreadyPublished
        val plan = currentPlan() ?: return ActiveAssessment.NotReady
        if ((adoptedMetricsSnapshot !== snapshot) || (!snapshot.isReady())) {
            return ActiveAssessment.NotReady
        }
        if (!activeReady(plan, desiredRevision, platformSdkInt)) return ActiveAssessment.NotReady
        return ActiveAssessment.Candidate(
            owner = this,
            generation = generation,
            revision = desiredRevision,
            plan = plan,
            metricsSnapshot = snapshot,
            isCapturedContentVisible = isCapturedContentVisible,
            platformSdkInt = platformSdkInt,
        )
    }

    internal fun commitActivePublication(
        candidate: ActiveAssessment.Candidate,
        isFirstActive: Boolean,
    ): ActivePublicationCommit {
        check(candidate.isCurrent(this))
        lastOutputInfo = candidate.plan.outputInfo
        lastPublishedCapturedContentVisibility = candidate.isCapturedContentVisible
        lastPublishedPausedRevision = 0L
        lastPublishedPauseProblem = null
        suspension = null
        publicEffectivePlan = candidate.plan
        val targetMode = candidate.plan.capturePlan.targetMode
        val previous = lastPublishedTargetMode
        lastPublishedTargetMode = targetMode
        activePublicationAllowsProduction = false
        advanceGeneration()
        val diagnostic = when {
            isFirstActive -> ActiveTargetDiagnostic.Selected(targetMode)
            (previous != null) && (previous != targetMode) -> ActiveTargetDiagnostic.Changed(previous, targetMode)
            else -> ActiveTargetDiagnostic.None
        }
        return ActivePublicationCommit(this, generation, candidate, diagnostic)
    }

    /** Enables production at the topology boundary when the Coordinator's post-assignment revalidation succeeds. */
    internal fun settleActivePublication(canResumeProduction: Boolean) {
        if (!canResumeProduction) return
        activePublicationAllowsProduction = true
        advanceGeneration()
    }

    internal fun prepareActiveVisibility(): ActiveVisibilityPublication? {
        val plan = publicEffectivePlan ?: return null
        if (!activePublicationAllowsProduction || lastPublishedCapturedContentVisibility == isCapturedContentVisible) return null
        return ActiveVisibilityPublication(
            owner = this,
            generation = generation,
            publicPlan = plan,
            outputInfo = plan.outputInfo,
            isCapturedContentVisible = isCapturedContentVisible,
        )
    }

    internal fun commitActiveVisibility(candidate: ActiveVisibilityPublication) {
        check(candidate.isCurrent(this))
        lastPublishedCapturedContentVisibility = candidate.isCapturedContentVisible
    }

    internal fun prepareSuspension(problem: ScreenCaptureProblem): PausedPublication? {
        require(
            (problem == ScreenCaptureProblem.InvalidRequest) ||
                    (problem == ScreenCaptureProblem.CaptureUnavailable) ||
                    (problem == ScreenCaptureProblem.ResourceExhausted),
        )
        val historical = lastOutputInfo ?: return null
        if ((lastPublishedPausedRevision == desiredRevision) && (lastPublishedPauseProblem == problem) &&
            (lastPublishedCapturedContentVisibility == isCapturedContentVisible)
        ) {
            return null
        }
        return PausedPublication(
            owner = this,
            generation = generation,
            revision = desiredRevision,
            requestedParameters = desiredParameters,
            historicalOutputInfo = historical,
            isCapturedContentVisible = isCapturedContentVisible,
            problem = problem,
        )
    }

    internal fun prepareReconfiguration(): PausedPublication? {
        val historical = publicEffectivePlan?.outputInfo ?: return null
        if (suspension?.revision == desiredRevision) return null
        if ((lastPublishedPausedRevision == desiredRevision) && (lastPublishedPauseProblem == null) &&
            (lastPublishedCapturedContentVisibility == isCapturedContentVisible)
        ) {
            return null
        }
        return PausedPublication(
            owner = this,
            generation = generation,
            revision = desiredRevision,
            requestedParameters = desiredParameters,
            historicalOutputInfo = historical,
            isCapturedContentVisible = isCapturedContentVisible,
            problem = null,
        )
    }

    internal fun preparePausedVisibility(): PausedPublication? {
        val historical = lastOutputInfo ?: return null
        if ((activePublicationAllowsProduction) || (lastPublishedCapturedContentVisibility == isCapturedContentVisible)) return null
        val problem = suspension?.takeIf { it.revision == desiredRevision }?.problem
        return PausedPublication(
            owner = this,
            generation = generation,
            revision = desiredRevision,
            requestedParameters = desiredParameters,
            historicalOutputInfo = historical,
            isCapturedContentVisible = isCapturedContentVisible,
            problem = problem,
        )
    }

    internal fun commitPausedPublication(candidate: PausedPublication) {
        check(candidate.isCurrent(this))
        val committedSuspension = candidate.problem?.let { Suspension(candidate.revision, it) }
        activePublicationAllowsProduction = false
        publicEffectivePlan = null
        lastPublishedCapturedContentVisibility = candidate.isCapturedContentVisible
        lastPublishedPausedRevision = candidate.revision
        lastPublishedPauseProblem = candidate.problem
        suspension = committedSuspension
        advanceGeneration()
    }

    internal fun prepareTerminalEvidence(): TerminalEvidence = TerminalEvidence(
        owner = this,
        requestedParameters = pendingParameters,
        lastOutputInfo = lastOutputInfo,
    )

    internal fun invalidateActiveTopology() {
        if (!activePublicationAllowsProduction && (publicEffectivePlan == null)) return
        activePublicationAllowsProduction = false
        publicEffectivePlan = null
        advanceGeneration()
    }

    /** Tests parameter ingress and adoption. Physical convergence and Active settlement have separate checks. */
    internal fun isRevisionSettled(expectedRevision: Long): Boolean =
        (pendingRevision == expectedRevision) && (desiredRevision == expectedRevision)

    internal val allowsProduction: Boolean
        get() = activePublicationAllowsProduction

    internal fun allowsProductionFor(expectedRevision: Long): Boolean = (activePublicationAllowsProduction) && (isRevisionSettled(expectedRevision))

    internal fun recordCapturedContentVisibility(isVisible: Boolean) {
        if (isCapturedContentVisible == isVisible) return
        isCapturedContentVisible = isVisible
        advanceGeneration()
    }

    internal fun recordCapturedResize(projectionIdentity: CaptureProjectionIdentity, widthPx: Int, heightPx: Int) {
        when (val arrival = capturedContentResize.stageOrClassify(projectionIdentity, widthPx, heightPx)) {
            CapturedContentResizeState.Arrival.Ignored, CapturedContentResizeState.Arrival.Unchanged -> Unit
            CapturedContentResizeState.Arrival.StagedBeforeProjectionBinding -> advanceGeneration()
            is CapturedContentResizeState.Arrival.Accept -> {
                capturedContentResize.accept(arrival.geometry, arrival.isInitial)
                advanceGeneration()
            }
        }
    }

    private fun currentPlan(): SessionPlanResolution.Resolved? =
        resolvedPlan?.takeIf { resolvedPlanRevision == desiredRevision }

    private fun isProductionLayoutReady(plan: SessionPlanResolution.Resolved): Boolean =
        (!plan.isProvisional) && (currentPlan() === plan) &&
                (readyEncoderLayout === plan.rgbaLayout) && (encodingReconcilePending == null)

    private fun supportsAuthoritativeCapturedContentResize(platformSdkInt: Int): Boolean =
        platformSdkInt >= VERSION_CODES.UPSIDE_DOWN_CAKE

    private fun activeReady(plan: SessionPlanResolution.Resolved, revision: Long, platformSdkInt: Int): Boolean =
        (!plan.isProvisional) && (currentPlan() === plan) && (isRevisionSettled(revision)) && (captureOpened) &&
                (captureApplyPending == null) &&
                (lastInstalledCapturePlan?.hasSameCaptureConfigurationAs(plan.capturePlan) == true) &&
                (readyEncoderLayout === plan.rgbaLayout) && (encodingReconcilePending == null) &&
                (!supportsAuthoritativeCapturedContentResize(platformSdkInt) || capturedContentResize.hasAcceptedGeometry)

    private fun resolvePlanGeometryInputs(platformSdkInt: Int): PlanGeometryInputs? {
        val snapshot = adoptedMetricsSnapshot?.takeIf { it.isReady() } ?: return null
        val metrics = snapshot.metrics ?: return null
        val supportsResizeAuthority = supportsAuthoritativeCapturedContentResize(platformSdkInt)
        val resizeOwnsDimensions = (supportsResizeAuthority) && (capturedContentResize.hasAcceptedGeometry)
        return PlanGeometryInputs(
            widthPx = if (resizeOwnsDimensions) capturedContentResize.acceptedWidthPx else metrics.widthPx,
            heightPx = if (resizeOwnsDimensions) capturedContentResize.acceptedHeightPx else metrics.heightPx,
            densityDpi = metrics.densityDpi,
            sourceDimensionsAreAuthoritative = (!supportsResizeAuthority) || (resizeOwnsDimensions),
        )
    }

    private fun sameMetricsForTopology(previous: CaptureMetrics?, current: CaptureMetrics?, platformSdkInt: Int): Boolean {
        if ((previous == null) || (current == null)) return previous === current
        return if ((supportsAuthoritativeCapturedContentResize(platformSdkInt)) && (capturedContentResize.hasAcceptedGeometry)) {
            previous.densityDpi == current.densityDpi
        } else {
            previous == current
        }
    }

    private fun allocateRevision(): Long {
        val revision = Math.addExact(lastAllocatedRevision, 1L)
        lastAllocatedRevision = revision
        return revision
    }

    private fun commitAllocatedTopologyRevision(revision: Long) {
        check((revision == lastAllocatedRevision) && (revision > desiredRevision) && (pendingRevision == desiredRevision))
        pendingRevision = revision
        desiredRevision = revision
        suspension = null
        activePublicationAllowsProduction = false
    }

    private fun advanceGeneration() {
        generation += 1L
    }


}
