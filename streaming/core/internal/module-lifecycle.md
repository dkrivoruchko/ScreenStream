# Module lifecycle

[Maintainer guide](README.md) · [App integration](app-integration.md) · [Foreground Service](foreground-service.md) · [Testing](testing.md)

The app uses the process-wide [StreamingModuleManager](../src/main/kotlin/io/screenstream/core/StreamingModuleManager.kt) to open, replace and close modes.
The [controller](../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt) for each opening manages its own work and cleanup.
At most one instance can accept new work. An old controller can still be releasing resources when its replacement opens.

## Identities and lifetimes

| Identity | Scope |
| --- | --- |
| `StreamingModule.Id` | One [registered mode](app-integration.md#register-a-mode) across openings |
| `InstanceId` | One opening, identified by mode ID and launch UUID, including a restart of the same mode |
| `CaptureAttemptId` | One accepted Start, identified by instance ID and a fresh attempt UUID |
| Recovery token | One error episode in the targeted instance |

The manager creates the instance ID before [Service delivery](foreground-service.md#start-in-waiting-foreground).
Use the instance’s original Service and `Controller.ManagerHandle` through cleanup. The handle stays bound to this identity and its validated foreground slot.
An `isAdmitted()` check describes only that instant. Recheck before acquiring resources. Once false, it stays false for that instance.

## Open the initial module

[AppScreen](../../../app/src/main/kotlin/info/dvkr/screenstream/ui/home/AppScreen.kt) calls `openInitialModule()` on Main when resumed. Only `NoModule` allows this request.
The return value controls the chooser. Observe `state` for the startup outcome.

| Choice available to the caller that claims the opening | Mode opened | Offer chooser |
| --- | --- | --- |
| Remembered in this process | Remembered mode, without reading settings | No |
| Saved ID still registered | Saved mode | No |
| Saved ID unavailable in this build | Highest priority, preserving the saved ID | No |
| No saved ID, including after restoring defaults | Highest priority, with a conditional save | Yes |

Only the last case returns `true`. Ignored calls return `false`.
Exit can interrupt opening before the call returns. Check that the Activity is still active and `state.value.isClosingOrClosed` is false before offering the chooser.

### Concurrent reads and cancellation

In the [manager implementation](../src/main/kotlin/io/screenstream/core/manager/StreamingModuleManagerImpl.kt), each caller without a remembered choice can suspend on a separate read.
Capture the entry token and remembered choice before reading. Recheck both, the current instance and the transition before using the result or propagating a read error.

The first eligible caller remembers the target and installs the transition. Another opening or Exit supersedes outstanding reads.
A superseded read returns false even after an ordinary failure. A failure still needed by the caller propagates and leaves `NoModule` available. `AppScreen` retries on the next resume.
Cancellation observed before the claim abandons that call. Once claimed, the process owns the opening independently of the caller.

### Save the choice and education

Koin creates one [StreamingSettingsStore](../src/main/kotlin/io/screenstream/core/settings/StreamingSettingsStore.kt) at startup. It accesses `streaming_settings.preferences_pb` on demand. Reserve this file for Core’s mode selection and capture education.
Missing settings and recoverable I/O or decoding failures can yield defaults, even if repair fails. The chooser and [capture education](screen-capture.md#host-and-request-ownership) can reappear. Later reads can retry.

The manager waits for the preceding write before starting another best-effort save. An initial save checks that the ID is still absent inside the edit.
Each transform uses the latest snapshot and preserves the other field. A failed write leaves the process choice intact.
An admitted edit runs in a non-cancellable context. A normal return confirms durability. After caller cancellation, [inspect settled storage](../src/test/kotlin/io/screenstream/core/settings/StreamingSettingsStoreTest.kt) because the edit can still commit.

## Read manager state

The process-wide state flow publishes snapshots. Collectors can skip intermediate states. A synchronous callback can see a transition before publication.
Only `Running`, `Unresponsive` and `Failed` carry an instance ID. [UI placement](app-integration.md#place-module-content) checks admission separately.

| State | App behavior |
| --- | --- |
| `NoModule` | Request initial opening. A settings read may already be in progress. |
| `Opening` | Show progress during previous cleanup or startup. Exit can interrupt either. |
| `Running` | Show the mode. Check `status` for streaming, consumers and operation errors. Each mode determines capture and network readiness. |
| `Unresponsive` | Use `Description.unresponsiveMessageRes` or generic failure text in the [background activity hint](app-integration.md#background-activity-hint). Pass `allowStart = false` and treat `lastStatus` as history. Stop and recovery can still reach the controller. |
| `Failed` | Prefer `Description.unavailableMessageRes`, then `messageResource`, then generic failure text. Offer restart or a switch. Failure persists through cleanup. |
| `Closing` | Finish the UI while the manager waits. It ignores commands and new openings. |
| `Closed` | No instance is current. Wait for [fresh entry](#return-after-exit). |

## Report progress and failure

1. Call `reportStatus` with the complete `Status` and nondecreasing `SystemClock.uptimeMillis()` after completed control work. Aim for one heartbeat per second even while capture is idle. An independent timer would mask a stalled control loop.
2. Keep each accepted Start’s attempt ID through cleanup, even after streaming stops. Report consumer presence independently. A stale Stop can remain visible while control is stalled.
3. Use `Status.Error` for an operation error that leaves the mode usable. `Hidden` retains the error for [notifications](notifications.md#error-presentation). `Visible` requests a card with a generic heading, optional localized `messageRes` and a restart button when `offersRestart` is true. Set `Status.error` to null when the error clears.
4. **Release locks needed by shutdown before calling `reportTerminalFailure`.** The call can synchronously reenter `requestModuleShutdown` on the reporting thread. The first accepted failure closes admission immediately.

### Deadlines and report ordering

[Elapsed realtime](https://developer.android.com/reference/android/os/SystemClock) advances during deep sleep. Uptime pauses.
A timely first status can already carry a stale heartbeat. Fresh progress can restore `Running` for the same instance.

| Check | Boundary | Implementation |
| --- | --- | --- |
| First status | Main must check it no later than three seconds after the elapsed-realtime sample before Service dispatch. Queueing alone is insufficient. | Hold the launch lock across the check and any admission extension. The startup wait allows one extra millisecond for the inclusive boundary. |
| Heartbeat | Stale only when more than three seconds of uptime behind. | A stale heartbeat yields `Unresponsive` at the next check. A fresh heartbeat schedules another check beyond the boundary. |
| Cleanup | The first accepted failure or shutdown starts one three-second elapsed-realtime wait per instance. | Check completion first, then expiry at or after the deadline. Scheduling can delay detection. |

Before combining reports, reject any report that indicates streaming without an attempt or carries another instance’s attempt. Neither refreshes the heartbeat or displaces valid pending progress.
The greatest pending uptime wins, with the last report winning ties. Ignore timestamps older than the last applied heartbeat.

Main processes pending status first, then the first accepted failure, then cleanup. A status applied before failure can make the failure’s message resource eligible even if observers see `Opening` followed directly by `Failed`.
Without an applied status or with a null resource, the manager uses generic text. Pending status cannot reopen admission. New reports after closure are ignored. Reports displaced by Exit or replacement cannot change the successor’s state.

## Route stream commands

Start comes from the mode’s own controls. The manager forwards Stop and recovery only to the current admitted instance in `Running` or `Unresponsive` outside a transition.

1. Call `requestStreamStop(attempt)` on Main. The manager forwards it synchronously without waiting for processing or release. A [notification Stop](notifications.md#notification-actions) sets `fromNotification = true` and can precede its matching status.
2. Call `requestRecovery(instanceId, errorToken)` from any thread. The manager checks eligibility when the queued request runs on Main. The default controller ignores it. A supporting controller recovers in place.

Controller handlers must accept calls from any thread, return promptly and recheck admission and the current attempt or error token when processing the command.
The manager catches a handler `Exception`. That exception alone leaves admission and subsequent routing intact.

## Switch or restart a module

On Main, outside a transition, the app can replace a `Running`, `Unresponsive` or `Failed` instance.

1. `selectModule(id)` switches to a different registered mode. The process remembers the choice immediately and saves it asynchronously on a best-effort basis. Unknown IDs and the current mode’s ID have no effect, even after failure.
2. `restartModule(instanceId)` reopens the same mode only for the current ID. After [Service startup failure](foreground-service.md#start-in-waiting-foreground), retry from foreground UI with the failed instance’s ID. Each retry gets a new ID. There is no automatic retry.

Install the opening job before asking the old instance to close. If a callback accepts Exit during shutdown, the old job cannot start a replacement or finish the new transition.

## Close and replace an instance

An ordinary stream Stop keeps the instance open and starts no manager deadline. Follow the [attempt cleanup rules](foreground-service.md#stop-or-roll-back-an-attempt).
During shutdown, the controller remains responsible for cleanup even after Service destruction, replacement or expiry of the manager’s wait.

1. Make `requestModuleShutdown` prompt and idempotent. Close foreground admission and start cleanup independently of a stalled control loop. Both manager and Service can request shutdown repeatedly, even before startup.
2. After requesting shutdown, use `awaitCleanup()` to wait. Cancelling a waiter abandons only that wait. Return true only after every required step is confirmed, including [Service destruction](foreground-service.md#handle-service-destruction). Each resource owner defines what confirmation establishes.

### How the manager waits

Record the [deadline](#deadlines-and-report-ordering) once under the launch lock and release the lock before calling the controller. Clearing the UI controller can also reenter shutdown.
Exit and replacement reuse that deadline. Ignore failure reports once shutdown starts. Preserve any earlier accepted failure.

The cleanup coroutine waits for dispatch and factory setup to finish. Without a controller, cleanup can finish before Android delivers a stale start.
Otherwise the coroutine requests shutdown on Main, even if already requested, and waits for `awaitCleanup` on Default.
If the shutdown request throws, the wait remains pending until a cleanup result or the deadline. A false result, a thrown wait or a failed shutdown request leaves cleanup unconfirmed.
The completion report releases the manager’s controller reference and settles the wait even on failure.

Recheck elapsed realtime on wake. Expiry alone cannot confirm release. A replacement delivered to a Service still hosting the previous controller fails. The previous controller keeps its Service.

## Exit the app

Keep `exit()` available on Main even without an open mode. The first accepted call returns true without waiting for cleanup. Further calls return false until fresh entry. They can prompt a deadline check without extending the wait.
An [Exit action](notifications.md#notification-actions) targets the whole app at delivery, even after a switch or fresh entry. It cancels any opening and requests shutdown of the current instance.

Clear the entry token and install the Exit transition before cancellation or shutdown can reenter. Only the job that owns the transition can clear it.
With no instance, a cleanup result already applied or an expired deadline, publish `Closed` directly. Otherwise publish `Closing`, then `Closed` when the manager observes the result or deadline.
`ScreenStreamApp` removes app tasks and `SingleActivity` finishes on either state.

## Return after Exit

On a fresh launch, `SingleActivity` calls `enterApp()` on Main. It changes `Closed` to `NoModule` without starting a Service. Recreation and resume must leave `Closed` unchanged.
An entry during `Closing` has no effect and may require another launch. The process retains its choice even if Exit interrupted opening.

Install a new entry token only when reopening `Closed`. To [test stale reads](../src/test/kotlin/io/screenstream/core/manager/StreamingModuleSelectionTest.kt), pause a caller before it handles a failed initial read.
Exit and reenter. Although the state is again `NoModule`, the old caller must return false without starting a Service. A new [initial opening](#open-the-initial-module) can proceed.
