# Apply capture settings and recover from suspension

[Maintainer guide](README.md) · [Check applied settings](../docs/settings.md#check-which-settings-took-effect)

If an update leaves the output unchanged, compare these facts in
[SessionConfiguration](../src/main/kotlin/io/screenstream/capture/internal/session/SessionConfiguration.kt).

| Configuration | What it establishes | What can still differ |
| --- | --- | --- |
| Accepted | The newest request the session admitted. | Control may still be processing an older request. |
| Adopted | The settings and geometry Control uses to resolve a plan. | Capture and the sink may still need to apply it. |
| Installed | The plan Capture applied and the input the sink prepared. | Either can belong to an earlier revision. |
| Output history | Control records `lastOutputInfo` when it reserves `Active`. | Publication can still be pending. The plan might never produce a frame. |

## Request adoption

1. **Admit the request.** The first `Active` reservation starts the running
   phase and opens updates, even while observers see `Starting`. While
   admission is open, `tryUpdate` returns `true` for equal settings
   without replacing the retained object or retrying.
   For changed settings, [SessionCoordinator](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt)
   advances the revision and pauses production under the gate. This blocks
   new [submission decisions](frames.md#choosing-submit-or-discard) for older
   work. Reserved submissions can still enter. A [rejected wake](session.md#control-turns-and-dispatch)
   can fail the run without undoing admission.
2. **Adopt the latest request.** Control can skip intermediate updates.
   Publish `Reconfiguring` with the adopted settings and last output before
   notifying the sink or changing the physical configuration. If adopted
   metrics are unavailable, publish `Suspended(CaptureUnavailable)` directly,
   even when an update displaced a pending suspension.
3. **Check for stop.** If stop wins during publication, skip successor input
   work. Even before adoption, terminal state retains the newest accepted
   request and last applied output. [StateFlow](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines.flow/-state-flow/)
   can conflate intermediate assignments.

Revisions never wrap. Exhaustion offers `InternalFailure`. An update or retry
that exhausts the counter also throws `ScreenCaptureException`. A separate
generation counter detects changes while the gate is released.

### Sink notifications

After publishing a pause for an adoption, Control sends `CaptureInputChange.Paused`
if admission remains open, even if another update arrived during publication.
A selected notification can enter after closure. Control announces the applied
`CaptureRevision` before submitting frames.

Compare consecutive adoptions, including those that never reached `Active`.

1. A `frameRate` change sets `frameRateChanged` and resets pacing.
2. If `hasSameImageSettingsAs` returns `false`, set `imageContinuityLost`.
   Geometry changes, suspension or lost readiness can set it independently.

Both flags can be false. A later pause cannot restore [lost continuity](../docs/encoder-plugin.md#reuse-across-changes).
In [SessionCoordinatorUpdateTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionCoordinatorUpdateTest.kt),
a geometry change during a rate-only pause must still signal continuity loss.

## Geometry authority

[Metrics](metrics.md#attachment-and-readiness) supply availability and density
throughout capture. On API 24–33 they also supply dimensions. On API 34+ the
captured window can differ from the display.

1. Ready metrics permit a provisional Open on API 34+ with a full-source
   target, neutral transforms and 1 × 1 output. Wait for authoritative
   dimensions before validating the requested geometry, applying transforms,
   preparing the sink or reserving `Active`. While provisional, metrics changes
   alone cannot trigger Apply.
2. [CaptureLink](../src/main/kotlin/io/screenstream/capture/internal/session/CaptureLink.kt)
   retains the latest positive [resize](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback#onCapturedContentResize(int,%20int))
   for this projection, even during display creation. Consume it only after
   committing the matching Open success. Failed or cut-off Open discards it.
3. Control drains operation results before committing the resize revision.
   An [earlier read](../src/test/kotlin/io/screenstream/capture/internal/session/SessionReadCurrentnessTest.kt)
   can still qualify for submission until that commit. The callback supplies
   no pixel timestamp. Both resize dimensions now take precedence over metrics.
   See [capture accounting](frames.md#capture-accounting).

Metrics and resize changes requiring a revision wait for pending parameter
adoption. Visibility alone can change the published state without changing
geometry, production or the suspension reason.

[SessionPlanResolution](../src/main/kotlin/io/screenstream/capture/internal/session/SessionPlanResolution.kt)
records unrotated dimensions, density, the selected and cropped rectangle
before rotation and mirroring, and the [final image size](image-pipeline.md#geometry-and-output-size)
in `CaptureOutputInfo`. Selecting half of a source narrower than two pixels,
cropping away an axis or computing an unrepresentable output dimension yields
`InvalidRequest`. If only the RGBA byte range overflows, expect `ResourceExhausted`.

## Physical convergence

Control dispatches at most one configuration step per turn. Pending updates,
suspension, a tracked frame or an [unsettled handback](frames.md#deferred-completion-and-shutdown)
block dispatch. Recheck admission, owner and generation before committing a step.

1. **Open once.** Match the result to the exact plan and wait for definitive geometry.
2. **Apply differences.** Wait for any pending Apply. Compare the desired plan
   with the installed [capture configuration](../src/main/kotlin/io/screenstream/capture/internal/capture/CapturePlan.kt).
   Apply only if they differ. Changing only the mirror requires Apply but
   can reuse the [target](image-pipeline.md#target-selection-and-reuse) and
   output storage. Apply can proceed during an obsolete sink preparation.
3. **Prepare input.** Once Capture matches, wait for any pending preparation.
   Require the current revision and exact RGBA layout even at unchanged
   dimensions. [SinkBinding](../src/main/kotlin/io/screenstream/capture/internal/session/SinkBinding.kt)
   requires both a normal `prepare` return and a ready report before borrowing.
   Each attempt has a distinct `PreparationId`. [Deferred invalidation](frames.md#which-failures-can-end-the-run)
   can require fresh preparation on the same revision. It cannot revoke a replacement.
4. **Reserve `Active`.** The accepted and adopted revisions must match.
   Require a definitive plan, equivalent installed configuration, matching
   preparation and the same ready metrics snapshot. [Recheck after assignment](session.md#publication-and-readiness)
   before production. An update during publication can leave a superseded
   `Active` visible.

[Replacing the snapshot](metrics.md#completion-and-failure) with equal values
invalidates pending reservation and settlement checks. It need not pause
running production. See [SessionConfigurationConvergenceTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionConfigurationConvergenceTest.kt).

## Suspension and recovery

The first `Active` reservation changes how Control handles problems, even
while `start()` still waits. “Fail” means offering a terminal outcome
subject to [stop priority](session.md#terminal-selection). The two middle
columns describe current work.

| Result | Before first `Active` reservation | Afterward | If obsolete |
| --- | --- | --- | --- |
| Temporary metrics outage | Wait under the original [deadline](session.md#startup-deadline). | Suspend with `CaptureUnavailable`. | Control can skip an intermediate snapshot. |
| Control observes [completion without metrics](metrics.md#completion-and-failure) after handle adoption | Fail with `CaptureUnavailable`. | Suspend with `CaptureUnavailable`. Recovery is impossible. | Completion freezes availability. |
| Plan rejects geometry or RGBA size | Fail with `InvalidRequest` or `ResourceExhausted`. | Suspend with that problem. | Discard the stale decision. |
| `CaptureApplyResult.ResourceDenied` | Fail with `ResourceExhausted`. | Suspend with `ResourceExhausted`. | Keep the prior plan. |
| `CaptureApplyResult.Failed` | Fail. | Fail even after [clean rollback](capture.md#when-the-previous-plan-survives). | Ignore `OperationLocal` failure. Owner invalidation can still end capture. |
| Sink rejects preparation | Fail. | Fail even for `ResourceExhausted`. | Ignore the obsolete rejection. |

A matching Apply success updates the installed plan even for an obsolete
request. A denial preserves the previous plan without authorizing production.
Of the internal Apply results, only `ResourceDenied` can suspend capture.
The public suspension reason is `ScreenCaptureProblem.ResourceExhausted`.
Compare the current and obsolete Apply failures in [SessionRecoveryTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionRecoveryTest.kt).

An internal plan error offers terminal `InternalFailure` for current work.
Open failure, definite Capture dispatch rejection and a layout failure for a
live preparation can end the run across revisions. See
[SessionStartupMetricsLossTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionStartupMetricsLossTest.kt).

### Reopening a suspended request

Suspension blocks plan resolution and dispatch. There is no retry timer or
fallback to the previous output. Reopening allows another attempt, which can
suspend again. **During an outage, only returning metrics can reopen capture.**

| Event | Reopens? | Limit |
| --- | --- | --- |
| Changed settings via `tryUpdate` | Yes | Control adopts the latest request. |
| [Explicit retry](../docs/settings.md#resume-a-suspended-session) | Once per suspension | Requires open admission, a settled suspension, no pending successor and equal settings including frame rate. |
| New captured dimensions | Yes, on API 34+ | Takes effect at resize revision commit. |
| Change to available metrics | Yes | After resize becomes authoritative, only density matters. |
| Usable metrics return | Yes | Even identical values require a new plan and fresh readiness. |
| Equal update, repeated size, visibility change or new frame alone | No | None requests reevaluation. |

An accepted `tryRetrySuspended` allocates a revision for the retained object.
A later suspension with equal settings also qualifies. An update or stop can
supersede the retry. It need not produce a new state emission.

The admission rules imply that a rate-only change can reopen a denied request.
They also imply that once a geometry revision clears suspension,
`tryRetrySuspended` returns `false` until capture suspends again.

**Missing metrics override an earlier denial.** The revision advances when
Control adopts the first positive metrics, loses them or regains them, even
before the first resize. Initial or repeated unavailability alone leaves it
unchanged. From an active plan, Control can publish `Reconfiguring` before
`Suspended` and signal continuity loss twice. Control still handles late results.
Updates, resize and retry leave `CaptureUnavailable` in place during the outage.
Recovery combines the latest request and authoritative size with the returning
density. See [SessionMetricsRecoveryTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionMetricsRecoveryTest.kt).

## Verify a change

Use the [local checks](testing.md#local-checks). In
[SessionRecoveryTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionRecoveryTest.kt),
trace `onlyExplicitRetryReattemptsTheRetainedDownscaleAfterAllocationDenial`.

1. Deny allocation for a half-scale replacement. Expect `ResourceExhausted`,
   the previous output in history and no borrowing while suspended.
2. Inject another denial. An equal update returns `true` without retrying.
   Reject a retry with a different frame rate. Accept one matching retry,
   reject its immediate duplicate and expect suspension with the original request.
3. Retry after the renewed suspension. Expect `Active` with the original
   downscale request. Deliver the next source image and check the 4 × 3 frame.
   Earlier recovery suggests an extra attempt consumed the second denial.

[SessionCoordinatorGeometryTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionCoordinatorGeometryTest.kt)
models both API paths. On devices, compare geometry, published output and fresh
pixels in [ProjectionDisplayChangeTest](../src/androidTest/kotlin/io/screenstream/capture/ProjectionDisplayChangeTest.kt)
and, from API 34, [ProjectionAppWindowTest](../src/androidTest/kotlin/io/screenstream/capture/ProjectionAppWindowTest.kt).
Claim only the [branches exercised](testing.md#rotation-and-resizing).
