# Session lifecycle and coordination

[Internal guide](README.md)

When investigating a run, distinguish three results. A [readiness check](#publication-and-readiness) determines whether production can start. A [terminal claim](#claim-and-publication) fixes the capture outcome. The [shutdown result](#shutdown-and-retirement) tells callers whether the session completed the required shutdown work.

[SessionCoordinator](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt) uses `sessionGate` to decide which work to admit and reserve. It releases the gate before calling the platform, invoking the sink or assigning a Flow value. Other threads can change the session during those calls, so the coordinator checks what still applies before starting dependent work.

## Admission and ownership

[ScreenCaptureSession.create](../src/main/kotlin/io/screenstream/capture/ScreenCaptureSession.kt) selects the metrics source, [attaches the sink](../docs/encoder-plugin.md#attach-a-sink-session) synchronously and constructs the session before adopting the projection.

**If creation fails, the caller must stop the projection.** Any `isAdmissionOpen` check retained by the sink now returns `false`.

1. If `attach` throws, the sink must clean up its partial work. The factory propagates the original throwable unchanged.
2. If `attach` returned a sink session and construction then fails, the factory closes admission before calling `requestClose()` directly, without calling `requestCutoff()`.

A distinct close `Exception` is suppressed on the construction failure. A close throwable outside `Exception` escapes with the distinct construction failure suppressed. [ScreenCaptureSessionFactoryTest](../src/test/kotlin/io/screenstream/capture/ScreenCaptureSessionFactoryTest.kt) checks both failure paths and exception priority.

**After creation succeeds, only the session may use or stop the projection.** The caller must invoke `requestStop()` even if the session stays idle.

### Start admission

Admission determines whether a call may start new work.

1. `start` checks caller cancellation under the gate, samples elapsed realtime outside it, adds ten seconds with overflow checking and checks cancellation again at admission. A clock exception, negative sample or overflow fails that invocation with `InternalFailure` without consuming admission.
2. [SessionLifecycle](../src/main/kotlin/io/screenstream/capture/internal/session/SessionLifecycle.kt) accepts one start while admission is open. In the same critical section the coordinator installs the initial parameters as revision 1 and reserves `Starting`. A repeated start or one that loses admission to another caller or a stop gets `IllegalStateException` at this check.
3. The caller assigns `Starting` outside the gate. If ordinary work can continue, it arms the deadline check and dispatches Bootstrap. The coordinator checks caller cancellation immediately before and after awaiting the shared startup result.

The coordinator propagates caller cancellation. It requests stop only if the session is still eligible for its first start or this invocation won admission. A losing caller cannot cancel the winner. A `CancellationException` thrown by an unrelated sink or metrics callback follows that callback's failure policy.

## Bootstrap and first Control entry

[SessionBootstrap](../src/main/kotlin/io/screenstream/capture/internal/session/SessionBootstrap.kt) starts Control then Capture on a worker because Looper acquisition can block. [BootstrapOwnership](../src/main/kotlin/io/screenstream/capture/internal/session/BootstrapOwnership.kt) records each constructed thread before claiming its start. Cutoff before the claim prevents start. Once claimed, start must settle before quit. A late return cannot reopen admission, install a late Handler or transfer ownership. Release lane references after the quit attempt and any setup or posting call that can still update them.

An `Exception` constructing or starting either thread, obtaining its Looper or creating either Handler offers `InternalFailure`. So does a missing Looper or an `Exception` constructing the projection callback Handler on the application main Looper. If that offer wins, startup fails and Bootstrap remains responsible for retirement.

The first Control task can enter before its post returns. Track submission, ownership transfer and permission to publish `Active` separately.

1. Reserve the exact runnable and prepared graph before the single post. A successful [Handler post](https://developer.android.com/reference/android/os/Handler) confirms placement only. A `false` return rules out entry. An ordinary post exception that wins before entry revokes the task. Later invocation does nothing. Either failure offers `InternalFailure`, with no retry.
2. On entry, claim the task before sampling the clock. Detach its payload and retain its identity until posting settles. Under the gate, recheck the deadline, bind the projection to Capture and install the prepared owners as a unit. A task that enters after cutoff can help finish termination but cannot transfer. A post exception after entry routes failure to the owner in effect when offered, even if Capture already opened the display.
3. Before the first `Active`, **both** worker dispatch and the first Control post must return `true`. Preparation can run ahead of those returns. Worker rejection or an ordinary dispatch exception also offers `InternalFailure`. With normal shutdown progress, the responsible owner attempts projection stop once.

If a throwable outside `Exception` interrupts the post before entry, it escapes and entry stays blocked until cutoff releases the task. For an accepted task still awaiting entry, entry or a cutoff Control quit returning `false` releases the retained task references. [FirstControlPostTest](../src/test/kotlin/io/screenstream/capture/internal/session/FirstControlPostTest.kt) exercises the different effects of revocation and cutoff.

## Startup deadline

The deadline limits eligibility for the first `Active` reservation. The window starts at the elapsed time sampled before admission. Android [elapsed realtime](https://developer.android.com/reference/android/os/SystemClock.html) includes deep sleep. The relative timer in [AndroidCaptureRuntime](../src/main/kotlin/io/screenstream/capture/internal/runtime/AndroidCaptureRuntime.kt) can run late after sleep. Control therefore checks the deadline independently. Its last eligibility sample precedes acquisition of the gate for the first `Active` reservation.

1. Each scheduling attempt requests the remaining delay at its own clock sample, with a minimum of zero. Each current timer entry hands one check to a worker so a blocked check, cutoff or publication leaves the shared timer available to other sessions.
2. An early worker check schedules one successor for the original deadline. A current worker or Control check that detects expiry at or beyond the deadline offers `CaptureUnavailable`. Clock exceptions and samples before the pre-admission sample offer `InternalFailure`, including during scheduling. Rejection or an ordinary scheduling exception also offers `InternalFailure` while the task is current.
3. If worker handoff is rejected or throws an `Exception`, record the failure only while that exact task is pending. Ignore a handoff failure reported after the worker claimed the task. First Control entry, a startup turn or the check before first reservation can offer that record as `InternalFailure` before classifying a returned sample. A thrown clock exception takes precedence. Without another check or terminal decision, startup can remain pending.

The first `Active` reservation or admission closure detaches queued timer and worker checks. Obsolete entries skip the clock. If a rearm sample returns after the deadline became obsolete, skip scheduling. Ignore late scheduling results for a replaced task even if its successor shares the deadline. In the Android runtime an escaping timer or worker throwable stays in that task's Future and supplies no startup result. See [StartupDeadlineRaceTest](../src/test/kotlin/io/screenstream/capture/internal/session/StartupDeadlineRaceTest.kt).

## Control turns and dispatch

A Control turn processes pending work on the Control thread. Callbacks record results in bounded slots and request a turn. A wake is a posted request to run a turn. Under the gate, the coordinator marks work pending and reserves at most one immediate wake. It defers another post while a wake, turn or ordinary publication is in progress. It posts outside the gate. Only the matching runnable can consume the reservation on entry.

An entered turn can publish a pending stop without a successor. A stop arriving after its final check needs another turn. Turn exit reserves a wake for any remaining work.

`runControlTurn` checks startup and tests for termination between stages.

1. Request metrics attachment, adopt parameters and metrics, then update the sink.
2. Drain returned reads, Open, Apply, preparation and deferred handback in that priority order. Check admission each iteration. If admission closes during selection, one result may still reach its handler’s checks.
3. Consume resize and visibility, adopt a pending resize and [reconcile the configuration](02-configuration.md#physical-convergence). Publish [readiness](#publication-and-readiness) or visibility when eligible.
4. Update the sink again, try [frame production](04-frames.md#when-a-frame-can-start), publish due statistics and synchronize the pacing wake.

An immediate wake post returning `false` or throwing an `Exception` can revoke only the matching pending wake. Late entry is inert. Ignore post failures reported after entry. With admission open, rejection offers `InternalFailure` and can require a distinct terminal wake. With termination pending it can fail shutdown immediately. After claim it changes neither result.

An ordinary turn `Exception` before claim offers `InternalFailure` and requests another turn. An exception from claim itself or after claim escapes without a successor. Other uncontained throwables also release only the turn bookkeeping. Classify failures at the boundary that owns the operation. A throwable's type or message alone cannot establish resource exhaustion or safe recovery.

### Worker slots

[SerialTaskSlot](../src/main/kotlin/io/screenstream/capture/internal/runtime/SerialTaskSlot.kt) protects [metrics](03-metrics.md) work by allowing only one task at a time. An early worker waits for dispatch resolution. Acceptance permits body entry even before `trySubmit` returns `Accepted`. Other submissions get `Occupied` during dispatch, while awaiting entry and throughout the body.

A `false` return or dispatch `Exception` yields `Rejected` with the exception if present. Same-thread reentry violates the dispatch contract and replaces a returned outcome or ordinary exception with `IllegalStateException`. A non-`Exception` escapes unchanged even after reentry. All three failure paths release waiting wrappers, leave the slot reusable and run neither body nor release callback.

Normal body return clears the slot before calling the release hook once, so the hook can submit a successor. A throwing or stuck body keeps the slot occupied and skips the hook. [SerialTaskSlotTest](../src/test/kotlin/io/screenstream/capture/internal/runtime/SerialTaskSlotTest.kt) covers the primitive. Verify owner outcomes, resource returns and missed wakes separately.

## Publication and readiness

An ordinary publication reserves the right to assign one state or statistics value. The coordinator records that reservation under the gate, assigns the value outside it and returns to the gate to settle the same reservation. This defers terminal claim and immediate wakes while allowing inline collectors to reenter. After normal settlement the publishing thread handles any pending termination.

Reserving the first `Active` requires both Bootstrap acceptances, a definitive plan, a [ready metrics snapshot](03-metrics.md#attachment-and-readiness) and matching Capture and sink readiness. Reservation records the applied output, enters the running phase and consumes the deadline. Updates can now be admitted while observers still see `Starting`.

After assignment, Control checks whether the published configuration is still usable.

1. The reservation token must match, admission must be open and Control must have no pending work.
2. The configuration generation, plan and visibility must still match. Capture and the sink must remain ready.
3. A fresh read must return the same ready metrics snapshot by identity.

Only a successful check opens or reopens production and issues any pending `ScreenCaptureStart.Ready`. A visibility change alone uses ordinary state publication.

If the check fails, observers can already see `Active` while production stays paused. Pending startup then waits for another usable assignment or termination. The deadline stays consumed, so the wait can be indefinite. [SessionActiveSettlementTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionActiveSettlementTest.kt) covers loss of metrics at this boundary. Once issued, readiness survives a stop before caller resumption. It requires no frame.

An ordinary assignment `Exception` releases the reservation and skips settlement. Before transfer the coordinator offers `InternalFailure` and drives termination inline. After transfer the turn handles it. A reentrant stop during the first `Active` wins over this failure and preserves the applied output. Other throwables release the reservation and escape without creating an outcome or wake. Before transfer another explicit stop can drive an unclaimed outcome.

[SessionFlowPublisher](../src/main/kotlin/io/screenstream/capture/internal/session/SessionFlowPublisher.kt) uses independent, equality-conflated [`StateFlow` values](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines.flow/-state-flow/). Flows stay open.

The [publication failure tests](../src/test/kotlin/io/screenstream/capture/internal/session/SessionPublicationFailureTest.kt) inject an exception from the collector’s dispatcher during notification. The new value is already visible in these tests. Do not rely on that ordering or on later updates reaching affected collectors. Throwing from [`dispatch`](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/-coroutine-dispatcher/dispatch.html) can leave coroutines in an inconsistent state.

Diagnostics have a bounded buffer with no replay and drop the oldest events on overflow. Reserving positive sequence numbers separately from emission allows gaps and reordering. A retained revision can report after terminal state without changing it.

## Terminal selection

A stop or failure offer proposes a terminal outcome. The first accepted offer pauses production, closes ordinary and sink admission and prevents Bootstrap transfer. `requestStop()` is idempotent and closes admission before returning, without waiting for shutdown. Before transfer, cutoff and publication can run inline. After transfer, Control drives them.

The terminal claim makes the choice permanent. Until then, **a matching projection stop takes priority over a requested stop, which takes priority over the first failure**. A winning projection stop yields `Stopped(ProjectionStopped)`. Even if Android’s callback entered before Open failed, its offer must reach the coordinator before claim. A late or repeated callback cannot change the result. See [SessionTerminalSelectionTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionTerminalSelectionTest.kt).

[System stop tests](07-testing.md#system-stop) require a matching live frame checkpoint and independent host health checks. They verify the public outcome, passive shutdown and [sink closure](07-testing.md#shutdown-and-restoration) separately. They do not observe the callback directly.

### Claim and publication

1. Finish the sole sink `requestCutoff()` attempt outside the gate. A normal return establishes the sink fence. A caught `Exception` permits claim but prevents close dispatch. A stuck call or escaping non-`Exception` leaves cutoff unfinished.
2. During termination, process only [matching read returns](04-frames.md#returning-the-loan). Under the gate revalidate lifecycle, configuration and production together. Preserve quarantined evidence and detach any outstanding read for late loan return. Freeze statistics, pacing, sink readiness and the outcome. Terminal state retains the latest accepted request and last applied output, if any, even during a pause.
3. Attempt final statistics, an optional diagnostic and terminal state in order. Contain each `Exception` and continue. A diagnostic exception is harmless. An escaping throwable can interrupt publication after statistics.
4. Complete pending startup once with `ScreenCaptureStart.Stopped` for either stop or `ScreenCaptureException` for failure, even after an ordinary assignment fault. Signal the publication result.
5. Before transfer, request Bootstrap retirement. After transfer, request Capture retirement, remove pacing callbacks and retire metrics. In both cases request sink retirement and ask any installed Control lane to quit. Continue after an ordinary exception in any retirement step.

## Shutdown and retirement

`awaitStopped()` waits without requesting stop. [TerminalReceipt](../src/main/kotlin/io/screenstream/capture/internal/session/TerminalReceipt.kt) determines which results it still needs.

| First applicable condition | What the waiter observes |
| --- | --- |
| A required Control wake fails during termination before claim | Shutdown fails with a null outcome. |
| Final statistics or terminal state assignment throws an `Exception` | The first assignment failure wins with the claimed outcome. |
| Publication succeeds | Wait for startup notification, then the local projection stop result. |

Both failure paths skip the startup and projection waits. The coordinator records a required wake failure under the gate before notifying waiters. Startup can remain pending. A later Control turn can still settle startup and attempt terminal publication, but neither success nor failure can replace the recorded shutdown result. [SessionShutdownDispatchTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionShutdownDispatchTest.kt) checks this priority.

After successful publication, wait for startup notification even if Control has already decided startup succeeded. A failed capture can also shut down successfully. [TerminalReceiptTest](../src/test/kotlin/io/screenstream/capture/internal/session/TerminalReceiptTest.kt) checks both cases.

Shutdown failures give each waiter a distinct `ScreenCaptureShutdownException` sharing the same `ScreenCaptureException` for `InternalFailure`. Cancellation affects only that wait. Notify outside ownership gates because waiters can resume inline. A waiter notification `Exception` after completion preserves the result and lets independent retirement requests continue.

A Bootstrap path claiming projection stop reports the result before requesting lane quit. If retirement dispatch is rejected or throws an `Exception`, Bootstrap can fail the shared projection result only if it observes an unclaimed stop. A retained Bootstrap path can race that failure. First completion wins. After transfer [Capture](05-capture.md#physical-retirement) owns projection stop and can report the result before terminal publication. A required retirement dispatch failure or stop exception can fail shutdown with the claimed outcome. Shutdown succeeds only after the local projection stop call returns normally. Android’s stop callback alone supplies no such evidence.

Request sink close off Control at most once after normal cutoff, preparation settlement and return of engine-held loans. A rejected dispatch or close exception grants no retry. [Sink work](../docs/encoder-plugin.md), graphics cleanup and callbacks can outlive logical shutdown. [`quitSafely()`](https://developer.android.com/reference/android/os/HandlerThread) requests thread exit without joining it.

Accepted work may never enter. Entered calls may never return. No timeout, replacement lane or fallback publisher settles missing work. After `requestStop()` returns, [an independent session can deliver frames](../src/test/kotlin/io/screenstream/capture/internal/session/SessionLateCompletionTest.kt) while old callbacks or cleanup still hold their own resources.
