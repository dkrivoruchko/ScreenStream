# Coordinate a capture session

[Maintainer guide](README.md) · [Local checks](testing.md#local-checks)

To diagnose a stalled session, find the last confirmed decision.

| Decision | What it establishes | What can still be pending |
| --- | --- | --- |
| [Reserve the first `Active`](#publication-and-readiness) | The session admits updates and consumes the deadline. | State can still show `Starting`. |
| Assign `Active` | State holds the applied output. | Readiness check. |
| Confirm readiness | Production can begin. `ScreenCaptureStart.Ready` is irrevocable. | Startup notification and the first frame. |
| Notify startup waiters | The shared result is available. | Caller resumption, possibly after stop. |
| [Claim the terminal outcome](#claim-and-publication) | The outcome and counts are final. | Publication and retirement. |
| [Record the publication result](#shutdown-and-retirement) | Failure decides shutdown. Success requires two more checks. | Startup notification and local projection stop. |
| Return normally from `awaitStopped()` | Final assignments succeeded, startup settled and local stop returned normally. | Sink work, graphics cleanup and thread exit. |

## Admission and ownership

[SessionCoordinator](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt)
reserves work under `sessionGate`. Follow the [lock rules](README.md#what-the-lock-protects).
Keep platform calls, sink hooks and Flow assignments outside the gate.
Recheck reservations afterward because callbacks can reenter.

[ScreenCaptureSession.create](../src/main/kotlin/io/screenstream/capture/ScreenCaptureSession.kt)
selects the metrics source, [attaches the sink](../docs/encoder-plugin.md#attach-a-sink-session)
synchronously and constructs the session before adopting the projection.

**If creation fails, the caller must stop the projection.** Any retained
`isAdmissionOpen` check now returns `false`.

1. If `attach` throws, the sink must clean up. The factory rethrows the original throwable.
2. If construction fails after attachment, close admission and call
   `requestClose()` without `requestCutoff()`. Suppress a distinct close
   `Exception` on the construction failure. A close throwable outside
   `Exception` escapes with the distinct construction failure suppressed.
   See [ScreenCaptureSessionFactoryTest](../src/test/kotlin/io/screenstream/capture/ScreenCaptureSessionFactoryTest.kt).

**After creation succeeds, only the session may use or stop the projection.**
Call `requestStop()` even if the session stays idle.

### Start admission

1. In `start()`, check cancellation under the gate. Sample elapsed realtime
   outside it and add ten seconds. A clock `Exception`, negative sample or
   overflow gives this caller `InternalFailure` without consuming admission.
   The session keeps the projection.
2. Recheck cancellation under the gate.
   [SessionLifecycle](../src/main/kotlin/io/screenstream/capture/internal/session/SessionLifecycle.kt)
   admits one start. Install the initial parameters as revision 1 and reserve
   `Starting` together. Repeated starts and calls losing to another start or
   stop get `IllegalStateException` here.
3. Assign `Starting` outside the gate on the calling thread. If work can
   continue, arm the deadline and dispatch Bootstrap. Check cancellation
   immediately before and after awaiting the shared result.

Propagate caller cancellation. Request stop only for the winner or while
a first start remains possible. An unrelated callback’s `CancellationException`
follows that callback’s failure policy.

## Bootstrap and first Control entry

[SessionBootstrap](../src/main/kotlin/io/screenstream/capture/internal/session/SessionBootstrap.kt)
starts Control then Capture on a worker because obtaining a Looper can block.
[BootstrapOwnership](../src/main/kotlin/io/screenstream/capture/internal/session/BootstrapOwnership.kt)
records each constructed thread. Cutoff prevents an unclaimed thread start.
A claimed start must settle before quit. After cutoff, late setup cannot
install a Handler or reopen admission. Keep lane references through the quit attempt and any setup or
posting call that can still update them.

A missing Looper or an `Exception` during thread construction, start, Looper
acquisition or Handler creation offers `InternalFailure`. This includes the
projection callback Handler on the app’s main Looper. Bootstrap still owns cleanup.

The first Control task can enter before the [Handler post](https://developer.android.com/reference/android/os/Handler)
returns.

1. **Post once.** Reserve the exact runnable and prepared graph. A `true`
   return confirms placement only. A `false` return rules out entry. A post
   `Exception` that wins before entry revokes the task. Either failure offers
   `InternalFailure` without retry. A revoked task stays inert.
2. **Transfer on entry.** Claim the task before sampling the clock. Detach
   the payload but keep the task identity until posting settles. Under the
   gate, recheck the deadline, bind the projection to Capture and install
   the graph atomically. Entry after cutoff can help terminate but cannot
   transfer. After entry, a post `Exception` offers `InternalFailure` through
   the current owner even if Capture already opened the display.
3. **Check both acceptances.** Preparation can run ahead. The first `Active`
   requires `true` from both worker dispatch and the first Control post.
   Worker rejection or a dispatch `Exception` offers `InternalFailure`.

If a non-`Exception` interrupts posting before entry, it escapes. The task
stays inert even after cutoff releases its references. Retain an accepted task
awaiting entry until it enters or Control’s `quitSafely()` returns `false`
after cutoff. See [FirstControlPostTest](../src/test/kotlin/io/screenstream/capture/internal/session/FirstControlPostTest.kt).

## Startup deadline

The ten-second window starts at the pre-admission sample. Android
[elapsed realtime](https://developer.android.com/reference/android/os/SystemClock.html)
includes deep sleep. The relative timer in
[AndroidCaptureRuntime](../src/main/kotlin/io/screenstream/capture/internal/runtime/AndroidCaptureRuntime.kt)
can run late after sleep. Control independently checks at first entry, at
startup turn entry and before reserving the first `Active`. Take the last
eligibility sample before acquiring the gate.

1. Schedule the remaining delay at each sample, with a minimum of zero.
   Each current timer task hands one check to a worker so blocked work leaves
   the shared timer available. An early worker check rearms once for the
   original deadline.
2. A current worker or Control check at or beyond expiry offers
   `CaptureUnavailable`. A clock `Exception` or sample earlier than the
   pre-admission sample offers `InternalFailure`, including while scheduling.
   Scheduling rejection or an `Exception` does likewise for the current task.
3. Record worker handoff rejection or an `Exception` only for the exact pending
   task, never after worker claim. On Control, a thrown clock exception
   takes priority, then the recorded failure (`InternalFailure`), then the
   returned sample. Without another check or terminal decision, startup can hang.

The Android worker and timer adapters return `true` or throw. An exception
cannot prove non-entry. A throwable escaping a deadline task stays in its
Future and supplies no startup result.

Reserving the first `Active` or closing admission detaches queued checks.
Obsolete tasks skip the clock. Recheck deadline identity after sampling
before rearming. Ignore results for replaced tasks even with the same
deadline. See [StartupDeadlineRaceTest](../src/test/kotlin/io/screenstream/capture/internal/session/StartupDeadlineRaceTest.kt).

## Control turns and dispatch

Callbacks record results in bounded slots and request a Control turn.
Under the gate, mark work pending. Once Control takes over, reserve at most
one immediate wake before terminal claim. Defer it during another wake, turn
or ordinary publication. Post outside the gate. Only the matching runnable
can consume the reservation.

`runControlTurn` checks the startup deadline on entry and tests for
termination between operations.

1. Request metrics attachment, adopt parameters, consume metrics and update the sink.
2. Drain returned reads, Open, Apply, preparation and deferred handback in
   that priority order. Check admission each iteration. If it closes during
   selection, one result can still reach its handler’s checks.
3. Consume resize and visibility, adopt any pending resize revision and
   [reconcile the plan](configuration.md#physical-convergence) if production
   is paused. Try publishing `Active`, then any active or paused visibility change.
4. Update the sink again, try [frame production](frames.md#when-a-frame-can-start),
   publish due statistics and synchronize the pacing wake.

A turn can finish a pending stop. A stop after the last check needs another
turn. Normal exit reserves a wake for remaining work.

**Wake failure.** A `false` return or post `Exception` revokes only the
matching pending wake. Ignore late entry and rejection after entry.
While admission is open, offer `InternalFailure` and post a separate wake
if needed. During termination, rejection can [fail shutdown](#shutdown-and-retirement)
before claim. After claim it changes neither result.

**Turn failure.** An ordinary `Exception` before claim offers `InternalFailure`
and requests another turn. An exception from claim itself or afterward
escapes without a successor. Other uncontained throwables also release only
turn bookkeeping. Type or message alone cannot establish resource exhaustion
or safe recovery.

## Publication and readiness

Reserve one ordinary state or statistics assignment under the gate. Assign
outside it, then settle that exact reservation under the gate. This lets
collectors reenter while deferring terminal claim and immediate wakes.
After normal settlement the publishing thread handles any pending termination.

1. **Reserve `Active`.** Require a definitive plan, a
   [ready metrics snapshot](metrics.md#attachment-and-readiness) and matching
   Capture and sink readiness. API 34+ also requires a valid
   [resize](configuration.md#geometry-authority). It can arrive on the main
   Looper during Open. Control adopts it only after committing Open success.
   The first reservation requires both Bootstrap acceptances, records the
   applied output and enters the running phase.
   [Updates](configuration.md#request-adoption) can now arrive while state still shows `Starting`.
2. **Recheck after assignment.** Match the reservation token, configuration
   generation, plan and visibility. Require open admission, no pending Control
   work, continued Capture and sink readiness and the same ready metrics
   snapshot by identity. Visibility alone uses ordinary state publication.
3. **Resume production only on success.** Issue any pending `Ready` even
   without a frame. A stop before caller resumption cannot revoke it.
   On a failed check production stays paused. With admission open, Control
   requests another turn. The deadline stays consumed. Startup can
   wait indefinitely for a usable assignment or termination.

[SessionActiveSettlementTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionActiveSettlementTest.kt)
shows how pending work alone can prevent readiness. An equal `Active`
assignment can later settle startup without another emission.
[SessionFlowPublisher](../src/main/kotlin/io/screenstream/capture/internal/session/SessionFlowPublisher.kt)
keeps state and statistics in independent, equality-conflated
[StateFlows](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines.flow/-state-flow/).
The flows stay open.

**Assignment failure.** Release the reservation and skip settlement.
For an `Exception` before transfer, offer `InternalFailure` and drive
termination inline. After transfer the Control turn handles it. A reentrant
stop can outrank the failure and preserve the applied output. Other
throwables escape without creating an outcome or wake. Before transfer
another explicit stop can drive an unclaimed outcome.

In the [collector failure tests](../src/test/kotlin/io/screenstream/capture/internal/session/SessionPublicationFailureTest.kt)
the new value is visible when [dispatch](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/-coroutine-dispatcher/dispatch.html)
throws. Do not rely on that ordering. An exception from `dispatch` can leave
coroutines in an inconsistent state. Affected collectors may miss later updates.

Diagnostics have no replay. The 128-event buffer drops the oldest on overflow.
Separate sequence reservation and emission allow gaps and reordering.
A retained revision can report after terminal publication without changing it.

## Terminal selection

The first accepted stop or failure pauses production, closes ordinary and sink
admission and blocks Bootstrap transfer. `requestStop()` is idempotent.
Admission closes before it returns. It never waits for shutdown.

1. Before transfer, cutoff and publication can run inline.
2. After transfer, Control drives both. A requested stop replacing a failure
   can reserve a wake. Repeating a pending requested stop supplies no new wake.

Until claim, **a matching projection stop outranks a requested stop, which
outranks the first failure**. A callback can enter before Open fails yet
reach the coordinator too late to win. A winning projection stop yields
`Stopped(ProjectionStopped)`. Neither stop emits a terminal diagnostic for a
displaced failure. Claim fixes the result. See
[SessionTerminalSelectionTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionTerminalSelectionTest.kt).

### Claim and publication

1. Attempt [`requestCutoff()`](../docs/encoder-plugin.md#cut-off-and-close) once
   outside the gate. Normal return establishes the sink fence. A caught
   `Exception` permits claim but prevents close. Blocked cutoff stalls claim
   and the retirement requests below. An escaping non-`Exception` blocks
   both permanently.
2. Process only [matching read returns](frames.md#choosing-submit-or-discard).
   Under the gate revalidate lifecycle, configuration and production together.
   Preserve quarantined evidence. Otherwise detach any [outstanding read](frames.md#outstanding-work-at-shutdown)
   for late discard. Freeze [counts](frames.md#capture-accounting), pacing,
   sink readiness and the outcome. Retain the latest accepted request and
   last applied output, if any, even during a pause.
3. Attempt final statistics, the optional failure diagnostic and terminal
   state in order. Catch each `Exception` and continue. A diagnostic
   `Exception` leaves shutdown unaffected.
4. Complete pending startup once with `ScreenCaptureStart.Stopped` for either
   stop or `ScreenCaptureException` for failure, even after an assignment
   `Exception`. Report the publication result.
5. If transfer never occurred, request Bootstrap retirement. Otherwise request
   Capture retirement, remove pacing callbacks and retire metrics. In either
   case request sink retirement and ask any installed Control lane to quit.
   Continue after an `Exception` in each independent step.

The code has no recovery path if a non-`Exception` escapes terminal
publication. It can skip startup notification, the receipt and retirement
requests. An earlier shutdown failure still stands.

## Shutdown and retirement

`awaitStopped()` waits without requesting stop. Apply the
[receipt rules](../src/main/kotlin/io/screenstream/capture/internal/session/TerminalReceipt.kt)
in order. A failed capture can shut down successfully.

| First applicable condition | `awaitStopped()` | Pending startup | What can still be pending |
| --- | --- | --- | --- |
| A required Control wake fails during termination before claim | Fails with a null outcome. | Can remain unsettled. | Claim, publication and sink close. The session might never attempt projection stop. |
| Final statistics or terminal state assignment throws an `Exception` | Fails with the claimed outcome and first assignment error. | The claim decides it. | Notification of an earlier readiness decision, projection stop and sink close. |
| Publication succeeds but projection stop fails | Fails with the claimed outcome. | Wait for notification first. | A local stop attempt might never occur. Sink close is independent. |
| Publication succeeds and local stop returns normally | Returns the claimed outcome. | Wait for notification first. | Sink close and physical cleanup. |

The first two failures skip both waits. Record wake failure under the gate
before notifying waiters. Later publication cannot replace it. Never aggregate
assignment failures. After successful publication, await
[startup notification](../src/test/kotlin/io/screenstream/capture/internal/session/TerminalReceiptTest.kt)
even for an earlier readiness decision, then check projection stop.

Waiters get distinct `ScreenCaptureShutdownException` instances sharing
one `ScreenCaptureException` for `InternalFailure`. Cancellation affects only
that wait. Notify outside ownership locks. A notification `Exception` after
completion preserves the result and allows cleanup to continue.
[Inline waiters](../docs/usage.md#check-shutdown) must leave the engine’s
current EGL context and binding untouched.

**Projection stop.** The owner attempts local stop at most once.
[First completion wins](../src/main/kotlin/io/screenstream/capture/internal/capture/ProjectionStopCompletion.kt).
A stop `Exception` can fail shutdown. Android’s callback alone cannot confirm
a normal local return.

1. The Bootstrap path that claims projection stop reports the result before
   it requests lane quit. Another Bootstrap path can request quit while stop
   is still running. [Rejected retirement](../src/test/kotlin/io/screenstream/capture/internal/session/SessionInlineShutdownTest.kt)
   dispatch or a dispatch `Exception` can fail the shared result only if
   Bootstrap observes an unclaimed stop. An existing Bootstrap path can
   still retire independently and race that failure.
2. After transfer [Capture](capture.md#physical-retirement) owns stop and can
   report it before terminal publication. Definite rejection of `Retire`
   before entry can fail the shared result. Ownership never transfers back.

**Sink close.** [SinkBinding](../src/main/kotlin/io/screenstream/capture/internal/session/SinkBinding.kt)
dispatches `requestClose()` off Control at most once after normal cutoff, retirement
request, preparation settlement and loan return. Quarantine or an unresolved
loan blocks close. [Deferred work](frames.md#deferred-completion-and-shutdown)
already belongs to the sink. Rejected dispatch or a close `Exception` permits no retry.

[`quitSafely()`](https://developer.android.com/reference/android/os/HandlerThread)
does not join the thread. Accepted work can fail to enter. Entered calls can
block forever. No timeout, replacement lane or fallback publisher guarantees
progress. [Another session](../src/test/kotlin/io/screenstream/capture/internal/session/SessionLateCompletionTest.kt)
can deliver frames while old callbacks or cleanup retain resources.

## Verify a change

Use the [local test commands](testing.md#local-checks) and
[contract-test rules](testing.md#contract-test-rules).
In [SessionShutdownDispatchTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionShutdownDispatchTest.kt),
trace `requiredWakeFailureOutranksLaterTerminalPublicationFailureDuringStartup`.

1. Hold Open during startup. Make posting the required Control wake throw
   during `requestStop()`. Expect shutdown failure with a null outcome,
   `Starting`, startup still pending and zero projection stops.
2. Release Open with a collector dispatcher fault on terminal state.
   Expect `start()` to return `ScreenCaptureStart.Stopped`, state `Stopped(Requested)` and
   one projection stop.
3. Wait again. Expect a distinct shutdown exception with the same underlying
   cause and null outcome. A new cause or claimed outcome means the later
   publication fault replaced the earlier wake failure.

The harness controls dispatch. For [system stop](testing.md#system-stop),
require a matching live frame and independent host health checks. Verify the
public outcome, passive shutdown and [sink closure](testing.md#shutdown-and-restoration)
separately. These checks cannot prove callback entry or physical release.
