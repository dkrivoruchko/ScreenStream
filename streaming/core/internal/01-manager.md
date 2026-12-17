# Module admission and shutdown

[Maintainer guide](README.md) · [Host commands](../docs/usage.md#open-the-initial-module) · [Controller contract](../docs/module-contract-and-manager.md#start-the-controller)

The [manager](../src/main/kotlin/io/screenstream/core/manager/StreamingModuleManagerImpl.kt) decides which instance may accept work. Check the entry token, transition job and launch record when tracing a command. The [public state](../src/main/kotlin/io/screenstream/core/StreamingModuleManager.kt) is a snapshot. A synchronous callback can see a new transition before publication, and a slow collector can miss an intermediate state.

## Register the modes

Validate the sorted snapshot before selecting its first entry. Reject equal priorities so binding order cannot decide the fallback.

[StreamingKoinModule](../src/main/kotlin/io/screenstream/core/StreamingKoinModule.kt) scans the manager, capture and settings packages. The process supplies the application context, mode definitions, notification provider, consent observer and parameterized logger factory. Registration must finish before the manager collects the definitions. Check distinct primary keys and any shared interface aliases when a mode is missing.

The manager copies and sorts the definitions by descending priority and exposes an unmodifiable list. The descriptors themselves must stay constant. Check the [registration rules](../docs/module-contract-and-manager.md#register-a-mode) independently.

1. The catalog needs at least one mode. Each ID is unique and nonblank. When testing a duplicate ID, give the two definitions different priorities. Use different IDs for the priority collision.
2. Each foreground slot must be positive and distinct from the manager’s error slot, 1000. A shared Service component has one slot ID across all its modes. Different components require distinct IDs because their lifetimes can overlap.

## Claim an opening

Capture the entry token and remembered choice before a settings read. Recheck both, the current instance and the transition before using the result or propagating a read error. Only a missing ID schedules the conditional initial save. A stored but unavailable ID survives fallback.

Two calls to `openInitialModule` can reach separate reads while state remains `NoModule`. The first eligible caller to claim the opening remembers its target and installs a transition. An obsolete read returns false even if it failed with an ordinary exception. A failure still needed by the current caller propagates without creating a failed launch. Cancellation observed before the claim abandons the request. Once claimed, the manager’s process scope owns the opening.

[Switch and restart](../docs/usage.md#switch-or-restart-a-module) operate on an existing launch. Switching updates the remembered choice immediately. Restarting checks the exact instance ID. Both install the opening job before asking the old instance to close. If a callback accepts Exit during shutdown, the old job cannot start the replacement or finish the new transition.

After [Service delivery](02-service.md#start-in-waiting-foreground), retain the returned controller before checking its identity. This lets shutdown reach a mismatched controller or one returned after Exit. Publishing a controller to its UI flow can itself trigger shutdown. Check admission again before calling `startModule`.

### Save the choice and education

Koin creates one [StreamingSettingsStore](../src/main/kotlin/io/screenstream/core/settings/StreamingSettingsStore.kt) at startup. It accesses `streaming_settings.preferences_pb` on demand. Missing settings and recoverable I/O or decoding failures can yield defaults, even if repair fails. Defaults can make the chooser eligible again and cause [education](04-capture.md#select-a-host) to reappear. Each later read can try again.

The manager orders its best-effort writes by waiting for the preceding write. The initial save checks that the ID is still absent inside the edit. Each transform uses the latest snapshot and preserves the other field. A failed write leaves the process choice intact.

An admitted edit runs in a non-cancellable context. It can commit after its caller is cancelled. A normal return confirms durability. For a cancelled caller inspect settled storage independently.

## Exit and fresh entry

Clear the entry token before cancelling an opening. Install a new token only when enterApp reopens Closed. The same NoModule state can belong to a later entry, so a state check alone cannot invalidate an old settings read.

Pause the caller before it handles a failed initial read. Accept [Exit](../docs/usage.md#exit-the-app), then [enter again](../docs/usage.md#return-after-exit). When the caller resumes, it gets false and starts no Service. A choice already remembered before Exit survives the new entry. A [delayed Exit action](03-notifications.md#deliver-exit) can close that entry too.

Exit installs its own transition before cancellation or shutdown can reenter. With no instance, a cleanup result already applied or an expired wait, it can publish `Closed` directly. Otherwise it publishes `Closing` and finishes after the [bounded wait](#wait-for-cleanup). Only the job that still owns the transition can clear it. During the wait, a repeated Exit can prompt a deadline check without extending the wait.

## Apply status and failure

Hold the launch lock across the inclusive first-status deadline check and any admission extension. A queued status can still affect failure text without reopening admission. Reject streaming without an attempt and any foreign attempt before comparing timestamps, preserving valid pending work and its original heartbeat.

Trace [reportStatus](../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt) from the worker to Main. Among pending valid reports the greatest uptime wins, with the last report winning ties. Main ignores timestamps older than the last applied one. The drain takes pending status first, then the first accepted failure, then the cleanup outcome. A timely first status followed by failure in one drain can select the supplied failure message even when observers see `Opening` followed directly by `Failed`. Before the first applied status, failure uses generic text.

When a deadline looks wrong, compare the [controller’s reporting obligations](../docs/module-contract-and-manager.md#report-progress-and-failure) with the manager’s wakeup and the clock it samples.

| Check | Why an event on the boundary matters |
| --- | --- |
| First status | The startup wait allows one more millisecond so Main can still accept a status exactly three seconds after the elapsed-realtime sample before dispatch. |
| Heartbeat | At three seconds of uptime the heartbeat is still fresh. A check that finds it fresh schedules another check beyond that boundary. |
| Cleanup | The wait checks the completion signal first. With no signal it can end exactly at the three-second elapsed-realtime deadline. |

Deep sleep advances elapsed realtime while uptime stands still. A timely first report can already carry a stale heartbeat. Fresh progress can restore `Running` for the same instance. The manager retains the last applied status while unresponsive. After Exit or replacement, pending reports from the old instance cannot change the successor’s state.

## Wait for cleanup

Record the cleanup deadline once under the launch lock, at the first accepted failure or shutdown request. Later failures cannot replace the first. Exit and replacement reuse that deadline. Recheck elapsed realtime on wake. An observed cleanup outcome ends the wait even on failure. A throwing shutdown request alone leaves the wait pending.

A terminal failure report can synchronously request shutdown on the reporting thread. Record the decision under the lock and release it before calling the controller. Clearing the UI controller can also reenter shutdown.

The independent cleanup coroutine waits for dispatch and any factory setup to finish. Without a controller it can report completion before Android delivers a stale start. Otherwise it requests shutdown on Main, even if already requested, and waits for `awaitCleanup` on Default. A false result, a thrown wait or a failed shutdown request leaves cleanup unconfirmed. The completion report releases the manager’s controller reference and settles the wait for that launch.

Scheduling can delay expiry detection. After the [bounded wait](../docs/module-contract-and-manager.md#close-and-replace-an-instance), cleanup can continue alongside a replacement. A new delivery to a Service still hosting the old controller fails the incoming launch. The old controller retains its Service.

## Render an instance

[InstanceContent](../src/main/kotlin/io/screenstream/core/manager/StreamingModuleManagerImpl.kt) keys composition by launch ID. Collection runs from `STARTED`. While collection is paused, revoked content can stay visible until `InstanceContent` runs again. Each execution checks the requested identity and admission before rendering the controller’s UI. Use the fallback when the identity no longer matches, the controller is absent or admission has closed.

When [moving a section](../docs/usage.md#place-module-content), read [ModalHost.current](../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt) in the destination pane. Missing providers fail immediately. Removing content sends no dismissal request. Check the host that renders the still-open modal after the move.
