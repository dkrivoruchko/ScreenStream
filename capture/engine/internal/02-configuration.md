# Configuration and recovery

[Internal guide](README.md)

Control decides whether Capture can produce frames for the [requested settings](../docs/architecture.md#reconfiguration-and-recovery). The app can submit changes faster than Capture and the sink can apply them. To diagnose a pause or an unexpected output, compare four facts in [`SessionConfiguration`](../src/main/kotlin/io/screenstream/capture/internal/session/SessionConfiguration.kt).

| Configuration | What it tells you |
| --- | --- |
| Accepted | The newest request the session admitted, including any pending update. |
| Adopted | The settings and geometry Control uses to resolve the current plan. |
| Installed | The physical plan Capture applied and the input the sink prepared. Either can still belong to an earlier revision. |
| Output history | Control records `lastOutputInfo` when it reserves `Active`, before assigning the state. |

Paused and terminal states retain this history even if no frame used the plan. Observers can see `Active` while production is still paused. Only the [checks after assignment](01-session.md#publication-and-readiness) can open production.

## Request adoption

1. [`SessionCoordinator.admitParameters`](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt) accepts a changed request under the session gate. It advances the revision and pauses production before posting a wake. Control cannot reserve new submissions for older work. Already reserved submissions can still enter.
2. Control adopts the newest request. Intermediate updates may disappear. It compares image settings and frame rate with the previous **adoption**, even if neither request reached `Active`. A rate change resets pacing. A rate-only pause does not break image continuity, so a subsequent geometry change must still signal its loss.
3. After the first `Active`, Control assigns the paused state with the adopted settings and last output **before** notifying the sink or changing physical configuration for that request. Normally this is `Reconfiguring`. If adopted metrics are already unavailable, Control assigns `Suspended` with `CaptureUnavailable` directly, even if the update arrived between preparing and committing the earlier suspension.

[StateFlow](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines.flow/-state-flow/) can conflate those assignments. If stop wins during pause publication, Control skips successor input work. If termination wins before adoption, terminal state still includes the latest accepted request and last `Active` output, even though the update triggered no reconfiguration. [SessionCoordinatorUpdateTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionCoordinatorUpdateTest.kt) checks both boundaries.

Configuration revisions never wrap. If the counter runs out, the coordinator offers `InternalFailure`. An update or retry that exhausts the counter also throws `ScreenCaptureException`. The separate generation counter invalidates local candidates.

## Geometry authority

[Metrics](03-metrics.md) supply availability and density throughout the run. On API 24–33 they also determine width and height. On API 34+, the selected app window can differ from the display, so Control establishes dimensions in three steps.

1. Positive, ready metrics allow a provisional Open with a full-source target, neutral transforms and 1 × 1 output. Geometry-dependent validation, requested transforms and sizing, sink preparation and `Active` wait for authoritative dimensions.
2. [`CaptureLink`](../src/main/kotlin/io/screenstream/capture/internal/session/CaptureLink.kt) retains the latest positive [captured-content resize](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback#onCapturedContentResize(int,%20int)) for this projection, even during creation. Control must commit the matching Open success before consuming it. A failed or cut-off Open discards it.
3. Control processes completed operations before committing the resize revision. A [read](04-frames.md) for the previous plan can still qualify for submission until adoption. The callback supplies no pixel timestamp. Committing the revision fences undecided submissions and makes both resize dimensions authoritative. Repeating that size or changing only metrics dimensions now leaves the plan and sink revision intact.

A metrics change or resize that needs a revision waits for pending parameter adoption, preserving the newest request. Visibility alone can update the running state without changing geometry, production or a suspension reason.

[`SessionPlanResolution`](../src/main/kotlin/io/screenstream/capture/internal/session/SessionPlanResolution.kt) records adopted dimensions and density, the nonempty selected and cropped rectangle before rotation and mirroring, and the [final image size](06-image-pipeline.md) in `CaptureOutputInfo`. Selecting half of a source narrower than two pixels, cropping away an axis or computing an unrepresentable dimension yields `InvalidRequest`. If the dimensions fit but the RGBA byte range exceeds addressability, the result is `ResourceExhausted`.

[SessionCoordinatorGeometryTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionCoordinatorGeometryTest.kt) models both platform paths. [SessionReadCurrentnessTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionReadCurrentnessTest.kt) checks when adopting a resize invalidates a read.

On devices, compare measured geometry, published output and fresh pixels in [ProjectionDisplayChangeTest](../src/androidTest/kotlin/io/screenstream/capture/ProjectionDisplayChangeTest.kt) and, from API 34, [ProjectionAppWindowTest](../src/androidTest/kotlin/io/screenstream/capture/ProjectionAppWindowTest.kt). Qualify only [branches exercised](07-testing.md).

## Physical convergence

Control dispatches at most one configuration step per turn. Pending updates and suspension block dispatch. Control must also wait for any tracked frame or outstanding handback to settle. After releasing and reacquiring the gate, recheck the candidate’s owner and generation before committing work.

1. Open Capture once. Wait for its exact result and a definitive plan.
2. Wait for any Apply to settle. Apply only if the installed capture configuration differs. A matching success updates the installed plan even for an obsolete request.
3. Once Capture matches, wait for any outstanding sink preparation. Require the current revision and exact RGBA layout, even at unchanged dimensions. Every attempt gets a distinct `PreparationId`, so late invalidation cannot revoke a replacement on the same revision and layout.
4. Before resuming production, confirm that the assigned `Active` still matches the request, metrics snapshot, installed Capture plan and sink preparation. [Replacing the metrics snapshot](03-metrics.md#completion-and-failure) requires fresh checks even if its values are equal.

Control compares the requested plan with the plan actually installed. A denied Apply leaves the previous plan in place. A successful Apply can require another change to satisfy the newest request. [SessionConfigurationConvergenceTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionConfigurationConvergenceTest.kt) checks how Control uses these results and distinguishes preparations with equal dimensions. A mirror-only change can reuse the target and output storage.

## Suspension and recovery

The first `Active` reservation determines which problems can suspend capture. Until then, startup waits for usable metrics and any required first resize under its original deadline. Control offers terminal failure if the current plan is rejected or Capture denies the current Apply.

Adopting the first positive metrics advances the configuration revision on every API level, even when the dimensions are provisional. Initial or repeated unavailability alone leaves the revision unchanged.

Adopting unavailable metrics after positive metrics advances the revision and supersedes the plan. Control settles outstanding operations and waits for recovery before further convergence. Even identical returning metrics require a new plan and fresh readiness.

If a plan was active at adoption, Control can assign `Reconfiguring` before `Suspended` and send the sink repeated `Paused` notifications with `imageContinuityLost = true`. State collectors can miss the intermediate assignment.

After the first reservation, Control can suspend the current request for these reasons.

| Problem | Evidence for suspension |
| --- | --- |
| `CaptureUnavailable` | Adopted metrics are unavailable. |
| `InvalidRequest` | The request cannot produce a valid image for the authoritative geometry. |
| `ResourceExhausted` | The resolved RGBA range is too large, or Apply returns `ResourceDenied` with a [healthy prior configuration](05-capture.md#when-the-previous-plan-survives). |

A clean rollback can leave the previous plan readable without authorizing production. In `SessionCoordinator.consumeApply`, a current `CaptureApplyResult.Failed` offers terminal failure even with `OperationLocal` scope. Only `ResourceDenied` can suspend the run in response to an Apply.

Obsolete operation-local failures cannot fail startup or suspend a successor. Open failure, Capture owner invalidation, definite Capture dispatch rejection or a layout failure for a still-live preparation can end the run across revisions. A current preparation failure or internal plan failure also offers terminal failure. [SessionStartupMetricsLossTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionStartupMetricsLossTest.kt) checks late results during an outage.

### Reopening a suspended request

Suspension blocks plan resolution and dispatch. There is no retry timer or fallback to the previous output. A changed request, a relevant geometry or availability change, or an [explicit retry](../docs/settings.md#resume-a-suspended-session) can restart reconciliation.

An equal `tryUpdate` does nothing. `tryRetrySuspended` requires open admission, a settled suspension with no pending successor and equal settings including frame rate. It allocates one new revision for the exact retained object. Another retry must wait for a new suspension. [SessionRecoveryTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionRecoveryTest.kt) checks this after an allocation denial.

During an outage, a resize, changed request or retry leaves `CaptureUnavailable` in place. The [metrics source](../docs/settings.md#choose-capture-metrics) must report usable metrics again. Completion during the outage makes recovery impossible in that session.

When metrics return, Control combines the latest request and authoritative size with the returning density. [SessionMetricsRecoveryTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionMetricsRecoveryTest.kt) checks the recovered frame.
