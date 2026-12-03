# Core verification scenarios

[Core internals](../README.md) · [Testing](01-testing.md)

This catalogue lists the Core histories required for local verification. Each scenario links to its contract owner, directly or through its section, and describes the inputs and observable outcomes, including relevant races and failures. [Testing](01-testing.md#required-behavior-versus-evidence) defines what counts as verification evidence.

## Reading a scenario

Every scenario has:

- a permanent **ID** in the form `CORE-<AREA>-<NN>` and the same ID in lowercase as its anchor, for example `#core-mgr-05`. Areas are `MGR`, `CAP`, `SVC`, `ACT`, `PERM`, `SET`, and `UI`
- one or more **contract owners**, named by the scenario or its table preamble
- a **history**: the starting condition and stimuli, including races or failures to inject
- **expected outcomes** that a collaborator outside the component can observe
- where needed, an **evidence boundary**: what a local run can't establish

Table-form scenarios combine history and expected outcomes in one cell. Owners and evidence boundaries may be stated above the table or in the row.

IDs are permanent. Keep every ID and anchor when you reorganize pages or tests, give new behavior the next free number in its area, and never reuse an ID. `CORE-CAP-11` is retired. Related scenarios can share fixtures, but each keeps its own failure, race and boundary assertions. Numeric limits, such as deadline lengths, stay in the owner's KDoc; scenarios refer to them by name.

## Manager test boundary

Run the real `StreamingModuleManagerImpl` on a test-owned dispatcher under Robolectric, with a real `StreamingSettingsStore` backed by a preferences file for that test. A test controls:

- **Catalog.** Test `StreamingModule` definitions with chosen IDs, priorities, Service classes and foreground slots.
- **Service.** A test `StreamingModuleService` subclass, started through Robolectric with the Intent the manager asked Android to start. Its Controller factory can return a Controller, throw, or return a Controller with another identity.
- **Controller.** A fake Controller that records `startModule`, commands and `requestModuleShutdown`, reports through its `ManagerHandle`, and holds `awaitCleanup` behind a test gate that can return true, return false or throw.
- **Notification provider.** A fake `StreamingModuleNotifications` records error updates. [CORE-MGR-14](#core-mgr-14) supplies reentry during an update, and [CORE-MGR-15](#core-mgr-15) supplies update and cancellation failures.
- **Clocks.** Robolectric's `SystemClock`, advanced together or with simulated deep sleep, and the scheduler of the manager's dispatcher.

A fake Controller is a supplied input; see [evidence rules](01-testing.md#evidence-rules).

## Manager: catalog and selection

<a id="core-mgr-01"></a>

### CORE-MGR-01: Catalog validation and order

**Owner.** [StreamingModuleManager.modules](../../src/main/kotlin/io/screenstream/core/StreamingModuleManager.kt) and [StreamingModule.foregroundSlot](../../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt).

**History.** Construct the manager with a valid, mutable catalog of mixed priorities, then clear the source list. Separately, construct it with each invalid catalog: an empty catalog, empty or whitespace-only module IDs, duplicate module IDs, a foreground slot ID that isn't positive, a slot equal to the module error slot, one Service class with two different slots, and two Service classes sharing a slot. Also construct it with two definitions that share one Service class and one slot.

**Expected.**

- **Catalog.** `modules` retains the original definitions in descending priority after the source list is cleared. The returned list rejects mutation. Equal priorities may appear in either order.
- **Rejection.** Each invalid catalog fails construction.
- **Shared Service.** Definitions that share a Service class and its slot are accepted.

<a id="core-mgr-02"></a>

### CORE-MGR-02: First selection and the remembered choice

**Owner.** [Selection and restart](../../docs/module-contract-and-manager.md#selection-and-restart) and [StreamingModuleManager.selectModule](../../src/main/kotlin/io/screenstream/core/StreamingModuleManager.kt).

**History.** In separate runs, make the first request `selectModule(null)` with no saved choice, with a saved registered ID and with a saved ID that isn't in the catalog. Also select an explicit ID that differs from the saved one, and explicitly select the highest-priority module with no ID stored. In each run, deliver the Service start and report a fresh first status. Finally, hold settings work and advance it only until a first `selectModule(null)` claims its opening. With the settings writes kept queued, complete that opening with a fresh status, then complete an explicit replacement with a different module. Exit, let cleanup settle and reopen with `selectModule(null)`. Release the queued writes after that reopening.

**Expected.**

- **Resolution.** A saved registered ID opens that module. No saved choice, or an unavailable one, opens the first catalog entry. An explicit ID opens that module.
- **Result.** The automatic selection with no stored ID returns `true`. All other selections in this history return `false` even when they claim an opening.
- **Transition.** State is `Opening` after the selection claims the opening and until the first status arrives, then `Running` with an instance of the resolved module when that status is fresh.
- **Service.** The manager asks Android to start the resolved module's Service class.
- **Persistence.** After its asynchronous write settles, the store holds the first selection when there was no stored ID or the explicit choice when it differs from the automatic choice.
- **Later null requests.** While the explicit choice's write is still queued, the null reopening uses the in-memory choice and opens the explicitly selected module. After the queued writes are released, the store holds the explicit ID.

<a id="core-mgr-03"></a>

### CORE-MGR-03: Selection admission and cancellation

**Owner.** [Selection and restart](../../docs/module-contract-and-manager.md#selection-and-restart).

**History.** Request selection with an unknown ID. Hold settings reads and request two different modules. Release the reads and hold the winning opening's first status until both calls return. Then report a fresh first status, Exit, let cleanup finish and select with null. In a separate run, cancel a waiting selection before releasing its read, retry selection and cancel the caller after it has claimed the opening and before the Service start is requested. In another run, supply an unrecovered first read exception and retry after removing the fault. Request selection while an opening awaits its first status and during a replacement. With a module running, select it again by ID and with null. Fail that instance, then select the same module again. After the transition ends, select another module.

In a separate run with no stored module ID, request the highest-priority module by ID and supply an unrecovered settings-read exception. Hold that caller's resumption. Remove the fault, explicitly select a lower-priority module, and wait for it to reach `Running` and become the saved choice. Resume the earlier caller without an intervening Exit. Hold the running instance's cleanup until replacement begins, then release cleanup and deliver the replacement's first status.

**Expected.**

- **Settings wait.** The requests suspend under `NoModule`. One completed read allows its request to claim the opening. The other returns `false` while the transition is active. Only the winning module's Service is requested. After Exit, the null request reopens the winner and the rejected choice stays out of memory.
- **Cancellation.** Cancelling the waiting request leaves `NoModule` and requests no Service. The retry reads independently. Cancelling its caller after the claim leaves the opening in progress. The manager still requests the Service, and a fresh first status publishes `Running`.
- **Read failure.** An eligible selection that still needs settings receives the read exception. It leaves `NoModule` and requests no Service. The retry opens normally after the fault is removed.
- **Newer choice after a read failure.** The earlier explicit request returns `false` and begins replacing the running instance. That instance loses admission and receives a shutdown request. Once its cleanup settles, the manager requests one Service start for the earlier request's module. The module reaches `Running` under a new identity and becomes the saved choice.
- **Ignored requests.** Unknown IDs and requests during an active transition return `false` and leave state, the current instance and Service dispatch unchanged.
- **Same module.** Selecting the current module keeps its instance, including a `Failed` instance, which stays `Failed`.
- **After the transition.** A later selection of another module opens it.

<a id="core-mgr-04"></a>

### CORE-MGR-04: Restart identity

**Owner.** [Selection and restart](../../docs/module-contract-and-manager.md#selection-and-restart), [Identities and lifetimes](../../docs/module-contract-and-manager.md#identities-and-lifetimes) and [StreamingModuleManager.restartModule](../../src/main/kotlin/io/screenstream/core/StreamingModuleManager.kt).

**History.** Restart a `Running` instance with an equal copy of its identity. Separately, restart an `Unresponsive` instance and a `Failed` instance. Then issue restarts with a stale identity from an earlier instance, during startup before the first status, during a transition and before any selection.

**Expected.**

- **Replacement.** Restarting a live or failed current instance closes it and opens a new instance of the same module. The new identity differs from the old one by equality, and the old `ManagerHandle` keeps reporting its original identity.
- **Ignored restarts.** Stale identities, startup, active transitions and an unselected manager leave state and the current instance unchanged.

## Manager: startup and deadlines

<a id="core-mgr-05"></a>

### CORE-MGR-05: Admitted startup

**Owner.** [How they collaborate](../../docs/module-contract-and-manager.md#how-they-collaborate), [StreamingModuleService.createController](../../src/main/kotlin/io/screenstream/core/module/StreamingModuleService.kt) and [StreamingModule.Controller](../../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt).

**History.** Select a module, record which Android start API the manager calls, and deliver the started Intent to the test Service. In the factory, record the handle and the test Service's foreground notification ID and attachment. Report a first status from the Controller. Then deliver the same Intent again, an Intent recorded from an earlier instance, and malformed start Intents.

**Expected.**

- **Ordinary dispatch.** The manager calls `Context.startService`, without falling back to `startForegroundService`.
- **Waiting-foreground request.** After validating admission, the Service calls `startForeground` with Exit content in the definition's foreground slot before invoking the factory. The API 28 fixture records the attached foreground notification at factory entry. [CORE-SVC-03](#core-svc-03) covers the API 34+ type check.
- **Handle.** The handle carries the new instance identity and the definition's foreground slot, and `isCurrent()` is true.
- **Install then start.** `startModule` runs once, after the factory returns.
- **First status.** State becomes `Running` with that instance identity and the reported status.
- **Redelivery.** A repeated, stale or malformed start delivery doesn't invoke the factory and leaves the instance unchanged.

**Evidence boundary.** The recorded call and Robolectric attachment establish fixture behavior. Device admission and actual promotion under the [waiting foreground contract](../../docs/notifications.md#foreground-presentation) require platform verification.

<a id="core-mgr-06"></a>

### CORE-MGR-06: Startup and factory failures

**Owner.** [StreamingModuleService.createController](../../src/main/kotlin/io/screenstream/core/module/StreamingModuleService.kt), [ManagerHandle.reportFailed](../../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt) and the `onServiceStart` KDoc in [StreamingModuleManagerImpl](../../src/main/kotlin/io/screenstream/core/manager/StreamingModuleManagerImpl.kt).

**History.** In separate runs:

- the factory throws
- the factory returns a Controller whose identity differs from the handle's
- the started Intent reaches a Service of a different class (defensive)
- the Controller reports failure with a message resource after `startModule` and before its first status
- `startModule` throws
- a `Context` wrapper throws or returns `null` from the ordinary `startService` request
- waiting-foreground notification construction or promotion throws before the Controller factory runs

After a supplied Android startup rejection, permit the next request and restart the exact failed instance.

**Expected.**

- **Generic failure.** Each of these failures ends in `Failed` for that instance with no message resource.
- **No start.** When dispatch, waiting-foreground setup or the factory throws or signals failure, the factory returns the wrong identity, or the Service class doesn't match, `startModule` is never called.
- **Promotion failure.** If waiting promotion throws or the API 34+ type check fails, startup ends before the Controller factory and there is no retry through `startForegroundService`.
- **Adopted results are cleaned up.** A Controller that the factory returned, including one with the wrong identity, receives `requestModuleShutdown`.
- **Admission.** `isCurrent()` is false once the failure is reported.
- **Transition ends.** Supplied startup failures settle without waiting for the first-status deadline. Returning to foreground UI and restarting that exact failed instance can open a new instance when Android permits it. There is no automatic retry; a further failure requires the new failed identity.
- **Permitted startup.** If Android permits startup and promotion after a background transition, the admitted instance follows [CORE-MGR-05](#core-mgr-05); the transition alone does not force failure.

**Evidence boundary.** A wrapper or shadow supplies a rejection; it does not prove a real background-start or promotion restriction. UI origin does not guarantee later authority, and a background transition does not require rejection.

<a id="core-mgr-07"></a>

### CORE-MGR-07: First-status deadline

**Owner.** Class KDoc of [StreamingModuleManagerImpl](../../src/main/kotlin/io/screenstream/core/manager/StreamingModuleManagerImpl.kt) and [ManagerHandle.reportRunning](../../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt).

**History.** Open a module and in separate runs:

- send no status, advance elapsed realtime and the scheduler to the first-status deadline, and drain the scheduler. Advance elapsed realtime past the deadline, check admission, then advance and drain the scheduler again
- report the first status and let the manager apply it by the deadline
- simulate deep sleep past the deadline, so only elapsed realtime advances
- advance the clock past the deadline, then report a status before the scheduler observes the deadline
- report a status before the deadline, then let the deadline pass before the manager applies it
- advance past the deadline before the Service start is delivered
- deliver the Service start in time, advance elapsed realtime past the deadline while building the waiting-foreground notification, then explicitly restart the failed instance

**Expected.**

- **Missed deadline.** `isCurrent()` is still true at the deadline and false as soon as elapsed realtime passes it, before the manager observes the deadline. Without an applied status, the instance becomes `Failed` with generic presentation, `isCurrent()` is false, and a Controller that exists receives `requestModuleShutdown`.
- **In time.** A first status that the manager applies by the deadline produces `Running`, or `Unresponsive` if its heartbeat is already stale.
- **Deep sleep counts.** The startup deadline uses elapsed realtime, so deep sleep alone can expire it.
- **Late status.** A status reported after the deadline, or reported before it but applied after it, doesn't produce `Running`.
- **Late delivery.** A fresh start delivered after the deadline neither promotes to foreground nor invokes the factory. The unowned Service stops if it has no newer pending start; the instance stays failed.
- **Expiry during setup.** If the deadline expires during waiting-foreground notification construction, the Service skips foreground promotion and Controller creation and stops if no newer start is pending. The manager reports `Failed`. Restarting that exact failed instance can open a new instance.

**Evidence boundary.** Robolectric's clock stands in for real deep sleep and scheduling delay. Real ordinary dispatch followed by delayed delivery and Service teardown needs platform qualification; local absence of promotion does not prove process survival on Android.

## Manager: health and commands

<a id="core-mgr-08"></a>

### CORE-MGR-08: Heartbeat health

**Owner.** [Observable process and instance health](../../docs/module-contract-and-manager.md#observable-process-and-instance-health) and [ManagerHandle.reportRunning](../../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt).

**History.** From `Running`, stop reporting and advance uptime past the heartbeat limit. Then report fresh progress. Separately, report a heartbeat older than the last applied one, queue a newer heartbeat followed by an older one before letting the dispatcher run, and repeat with equal timestamps and different statuses. Also report a heartbeat that is already stale when it arrives, and simulate deep sleep without advancing uptime.

**Expected.**

- **Stale.** State becomes `Unresponsive` with the same instance identity and the last accepted status.
- **Restored.** Fresh progress returns the same instance to `Running`.
- **Ordering.** The manager discards a heartbeat older than the last applied one. Among pending reports it keeps the one with the greatest uptime timestamp. At equal timestamps it keeps the last one queued.
- **Stale on arrival.** A report whose heartbeat is already stale is applied as `Unresponsive`.
- **Deep sleep.** Simulated deep sleep alone doesn't make control unresponsive, because heartbeat age uses uptime.

<a id="core-mgr-09"></a>

### CORE-MGR-09: Command routing

**Owner.** [Capture Start, Stop, and recovery](../../docs/module-contract-and-manager.md#capture-start-stop-and-recovery) and [StreamingModuleManager](../../src/main/kotlin/io/screenstream/core/StreamingModuleManager.kt).

**History.** Send Start, Stop and recovery to a `Running` instance, to an `Unresponsive` instance, and to a Controller whose command methods throw. Then send each command with a stale identity, before the first status, during a replacement, after failure and both while Exit awaits cleanup and after it settles.

**Expected.**

- **Delivered.** The Controller receives Start and recovery after the manager's dispatcher runs, with the original error token. It receives Stop before `requestStreamStop` returns, with the original attempt and `fromNotification` value.
- **Unresponsive is eligible.** Commands reach an `Unresponsive` instance.
- **Dropped.** Stale identities, startup without a status, `Opening`, `Failed`, `Closing` and `Closed` deliver nothing to any Controller.
- **Isolated failure.** A throwing Controller command leaves manager state unchanged, and later commands still route.
- **Controller decides.** The manager doesn't validate the attempt or error token beyond the instance; the Controller does.

## Manager: failure, replacement and Exit

<a id="core-mgr-10"></a>

### CORE-MGR-10: Terminal failure report

**Owner.** [ManagerHandle.reportFailed](../../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt) and [Observable process and instance health](../../docs/module-contract-and-manager.md#observable-process-and-instance-health).

**History.** From a worker thread, report the first status, let the manager finish opening, then report failure with a message resource while holding cleanup. Then report another failure, report a status and send commands. Release cleanup. Select the same module, then restart it. Separately, report the first status and terminal failure with a message resource before letting the manager's dispatcher process either report.

**Expected.**

- **Failure.** `isCurrent()` is false when `reportFailed` returns. After the opening has produced `Running`, applying the failure produces `Failed` with that instance and message resource.
- **Queued together.** The manager applies a timely first status before the terminal failure. It publishes `Failed` directly from `Opening` with the supplied message resource.
- **Shutdown.** The Controller receives `requestModuleShutdown`.
- **First failure wins.** Later failures and status reports don't change state, and commands are dropped.
- **Retained.** `Failed` stays visible after cleanup settles and after selecting the same module; restart replaces it.

<a id="core-mgr-11"></a>

### CORE-MGR-11: Replacement while old cleanup continues

**Owner.** [Closing a module instance](../../docs/module-contract-and-manager.md#closing-a-module-instance) and the class KDoc of [StreamingModuleManagerImpl](../../src/main/kotlin/io/screenstream/core/manager/StreamingModuleManagerImpl.kt).

**History.** From a `Running` instance A whose cleanup is held, select another module or restart A. In separate runs:

- release A's cleanup before the shutdown deadline, then report status and failure through A's handle after B opens
- keep A's cleanup held and advance elapsed realtime and the coroutine scheduler past the shutdown deadline, open B through a different Service component, then let A's cleanup finish
- queue a status with an operation error from A and accept the replacement request before draining the manager's dispatcher
- restart the same module while A's Service still hosts A's Controller, and deliver B's start to that same Service object

**Expected.**

- **Closed at once.** When the request returns, A's `isCurrent()` is false, A's Controller has received `requestModuleShutdown`, and state is `Opening`.
- **Waits for cleanup or deadline.** B's Service start is requested after A's cleanup settles, or after the shutdown deadline if cleanup is still held, whichever comes first. Restarting a failed A keeps the deadline set at its failure.
- **Old reports are scoped.** Draining A's status queued before replacement leaves state `Opening` while cleanup is held and does not post a problem notification for A. A's late reports and cleanup completion don't change B's state.
- **Existing Controller keeps its Service.** A start for B delivered to a Service that still hosts A's Controller fails B with generic presentation. The Service doesn't stop itself, and A's Controller keeps it and its cleanup.

**Evidence boundary.** Android delivers starts for a component to its existing Service object. Robolectric shows the manager's response when a test delivers there; device timing of Service destruction needs platform qualification.

<a id="core-mgr-12"></a>

### CORE-MGR-12: Exit

**Owner.** [Exit](../../docs/module-contract-and-manager.md#exit) and [StreamingModuleManager.exit](../../src/main/kotlin/io/screenstream/core/StreamingModuleManager.kt).

**History.** In separate runs, Exit with no identity:

- from `Running`, with cleanup held
- from `Failed` before its shutdown deadline, after the manager has applied the cleanup result
- from `Failed` before its shutdown deadline, with cleanup held and part of the original wait already elapsed, then advance elapsed realtime and the coroutine scheduler to and past that deadline
- from `Failed` with cleanup held, after advancing elapsed realtime alone past its original shutdown deadline
- from `Running` with cleanup held, after a worker-reported failure that the manager has not yet applied and whose shutdown deadline has already passed
- while an initial selection waits for a successful or failing settings read
- during a replacement, before the new instance starts
- after ordinary Service dispatch but before fresh Service delivery, then deliver that start

During startup, queue a first status with an operation error, accept Exit with the exact identity before draining the manager's dispatcher, then send another status after admission closes. In separate runs, request Exit with a stale identity or that of a `Failed` instance. During a held Exit wait, repeat Exit, select a module and send Start, Stop and recovery. Then let the wait end. In `Closed`, repeat Exit and select a module by ID, then select without an ID and let the old cleanup settle.

**Expected.**

- **Acceptance.** Each accepted Exit returns `true`. A repeated Exit during `Closing` or `Closed`, and an exact Exit with a stale or `Failed` identity, return `false` without starting another Exit. A rejected exact Exit leaves state unchanged.
- **Closed at once.** When an accepted request returns, `isCurrent()` is false and any installed Controller has received `requestModuleShutdown`. State is `Closing` while the manager waits for cleanup, and `Closed` directly when no instance is current, as while the selection waits for settings, or when the current instance's cleanup is already reported or its shutdown deadline has already passed.
- **Settings wait superseded.** After its read succeeds or throws an ordinary exception, the waiting selection returns `false` and makes no Service request, even after a later selection has reopened a module. That automatic reopening still resolves from the original saved choice or the default, and returns `true` when it claims the first opening with no stored ID.
- **Opening cancelled.** Exit before dispatch requests no new Service start. A start already handed to Android can still arrive; a fresh delivery after closure neither promotes nor invokes the factory, and conditionally stops the unowned Service.
- **Instance-scoped Exit.** The exact identity applies during startup. Draining the queued first status leaves state `Closing` while cleanup is held and does not post a problem notification for that instance. A status sent after admission closes is ignored.
- **Shared wait.** A repeated Exit doesn't extend the wait. Selection and commands during the wait are dropped, as in [CORE-MGR-09](#core-mgr-09).
- **Afterward.** `Closing` lasts until cleanup settles or the original shutdown deadline passes. `Closed` is then published even with cleanup still held. In `Closed`, a selection by ID returns `false` and requests no Service. A selection without an ID publishes `Opening` before it returns and opens a new instance. Old cleanup that settles later doesn't change that opening.

<a id="core-mgr-13"></a>

### CORE-MGR-13: Cleanup outcomes and shutdown before startup

**Owner.** [Closing a module instance](../../docs/module-contract-and-manager.md#closing-a-module-instance) and [Controller.requestModuleShutdown and awaitCleanup](../../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt).

**History.** Replace or exit an instance whose cleanup returns true, returns false, throws, or whose `requestModuleShutdown` throws. Separately, Exit after the ordinary Service start is requested but before it is delivered, then deliver it. Repeat a rejected fresh delivery with a newer start pending for the same unowned Service. Separately, supply a foreground promotion failure while a later start keeps the Service alive. Restart the failed instance and deliver its new start to that same Service. Finally, call Exit from inside the factory, before it returns its Controller.

**Expected.**

- **Any outcome settles.** Once `awaitCleanup` returns true or false, or throws, the manager's wait ends without waiting for the deadline, and the next opening or the end of Exit follows.
- **Throwing shutdown request.** A throwing `requestModuleShutdown` doesn't end the wait early; the manager still waits for `awaitCleanup` or the deadline.
- **No start after closure.** A fresh start delivered after Exit neither promotes nor invokes the factory. The unowned Service is stopped only if that delivery is the final outstanding start.
- **Newer start retained.** When the conditional stop returns false, the Service stays up with foreground admission unchanged, and a newer admitted delivery promotes and creates its Controller. A Service whose foreground admission an earlier failure closed can't promote again.
- **Shutdown wins the race.** A Controller created after admission closed receives `requestModuleShutdown` and never `startModule`.

**Evidence boundary.** Fake cleanup completion shows the manager's wait semantics. Physical cleanup, restart and ownership controls need a Controller that stops and awaits its original Service, or a real module run.

## Manager: reentrancy and problem notifications

<a id="core-mgr-14"></a>

### CORE-MGR-14: Reentrant reports and publications

**Owner.** [ManagerHandle](../../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt), [Error presentation](../../docs/notifications.md#error-presentation) and [StreamingModuleManager](../../src/main/kotlin/io/screenstream/core/StreamingModuleManager.kt).

**History.** In separate runs, a fake reenters the manager synchronously:

- the Controller reports a status from inside `startModule`
- the Controller reports failure from inside `startModule`
- the Controller reports status and failure from inside `requestModuleShutdown`
- the notification provider calls `exit()` from inside an error update

**Expected.**

- **Reports inside start apply.** A status reported inside `startModule` produces `Running`. A failure produces `Failed` with generic presentation, and the Controller receives `requestModuleShutdown`, possibly while still inside `startModule`.
- **Reports after closure are ignored.** Reports made inside `requestModuleShutdown` change nothing.
- **Provider reentrancy settles.** The provider's `exit()` returns `true`, and the warning call returns before the provider receives the clearing call. State is `Closing` until cleanup settles, then `Closed`, and the provider's last call clears the problem presentation.
- **Completion.** Every call returns without deadlock.

<a id="core-mgr-15"></a>

### CORE-MGR-15: Generic problem notifications

**Owner.** [Error presentation](../../docs/notifications.md#error-presentation) and [ModuleErrorNotificationCoordinator](../../src/main/kotlin/io/screenstream/core/manager/ModuleErrorNotificationCoordinator.kt).

**History.** Start with delivery disabled and report an operation error. Re-enable delivery and change the error. Let control become unresponsive, report a fresh status with an error, then clear it and report a new error. In separate runs, fail a warning episode with a message resource and without one. Make the provider throw on a warning and on cancellation. Replace the problem instance and Exit.

**Expected.**

- **One attempt per episode.** The first error requests one warning in the module error slot. Re-enabled delivery, changed error details and transitions between an error and unresponsive health do not trigger another request.
- **Clearing.** Responsive control without an error clears the presentation, and a new error starts a new episode.
- **Terminal failure.** `Failed` makes a separate update attempt with its message resource or generic content, even when that content matches the warning.
- **Provider failure.** Provider exceptions leave manager state unchanged. A failed warning or cancellation is not retried while the target is unchanged. Later target changes still trigger an attempt.
- **Transitions.** Replacement and Exit clear the presentation.

**Evidence boundary.** The fake provider shows the manager's requests. Android delivery and visibility belong to the provider and platform.

<a id="core-mgr-16"></a>

### CORE-MGR-16: Same state object

**Owner.** [StreamingModuleManager.state](../../src/main/kotlin/io/screenstream/core/StreamingModuleManager.kt).

**History.** Observe the public `state` before and after an opening.

**Expected.**

- **Same object.** The flow observed after the opening is the same object as before it.

## Consent test boundary

Run the real `ScreenCaptureAccessImpl` under Robolectric. A test controls:

- **Hosts.** Host tokens and the calls that `ScreenCaptureConsentHost` makes: resumed, inactive, submit, education cancel, education-read failure, abandonment, result delivery and launch failure.
- **Attempt.** A capture attempt identity and its `Job`, with `requestConsent` normally called in a child of that job. [CORE-CAP-02](#core-cap-02) and [CORE-CAP-14](#core-cap-14) also supply callers with independent jobs as defensive input.
- **Foreground callback.** A callback that returns true or false, throws or cancels the attempt.
- **Activity results.** The result code and data delivered for a request key.
- **Platform acquisition.** A test-defined Robolectric shadow of `MediaProjectionManager` supplies the consent Intent and can return a projection, return null or throw.
- **SDK level.** Select the Robolectric SDKs for version-dependent histories using the [environment guide](01-testing.md#choosing-an-environment).

The observer is inert except for a reentrant consent request during saved-consent admission in [CORE-CAP-09](#core-cap-09) and supplied faults and reentrant cancellation in [CORE-CAP-13](#core-cap-13).

Driving coordinator host calls directly doesn't verify Compose wiring; the separate UI scenarios below exercise that boundary. Android's consent dialog and real projections still need platform qualification.

## Consent: host and admission

<a id="core-cap-01"></a>

### CORE-CAP-01: Host availability and selection

**Owner.** [Host and request ownership](../../docs/screen-capture.md#host-and-request-ownership) and [ScreenCaptureAccess.requestConsent](../../src/main/kotlin/io/screenstream/core/capture/ScreenCaptureAccess.kt).

**History.** Request consent with no resumed host and no saved consent. Resume hosts H1 and then H2, separate token objects that compare equal, and request again. Before submission, make H2 inactive while H1 stays resumed, then request again. Separately, resume H2 again while the next request belongs to H1, then resume H1 again while a request belongs to H2. Finally, make H2 inactive while a request belongs to H1, and submit it from H1.

**Expected.**

- **No host.** The request returns `NotGranted(HostUnavailable)` at once, and nothing stays pending.
- **Latest host selected.** With both resumed, only H2 can submit. Hosts are distinguished by reference, not equality.
- **Selection change ends the request.** A change of the selected host before submission ends the request with `HostUnavailable`.
- **Fallback.** The next request is presented to the remaining resumed host, H1.
- **Unselected host leaves.** A resumed host that isn't selected can leave without ending the request; the selected host can still submit it.

<a id="core-cap-02"></a>

### CORE-CAP-02: Busy admission and an inactive attempt

**Owner.** [ScreenCaptureAccess.requestConsent](../../src/main/kotlin/io/screenstream/core/capture/ScreenCaptureAccess.kt) and [Projection creation and handoff](../../docs/screen-capture.md#projection-creation-and-handoff).

**History.** Request consent for another attempt while one request is pending, while preparing foreground for fresh or saved consent, and while a projection-creation guard is held. Request consent with an attempt job that is already cancelled.

**Expected.**

- **Busy.** Each overlapping request returns `NotGranted(Busy)` at once, and the pending request, foreground preparation or guard is unaffected.
- **Inactive attempt.** The call ends with cancellation, and nothing becomes pending.

<a id="core-cap-03"></a>

### CORE-CAP-03: Education declined

**Owner.** [Host and request ownership](../../docs/screen-capture.md#host-and-request-ownership) and [NoGrantReason.EducationDeclined](../../src/main/kotlin/io/screenstream/core/capture/ScreenCaptureAccess.kt).

**History.** Before submission, cancel education from the selected host. Separately, cancel from a host that isn't selected, cancel with another request's key, and cancel after submission.

**Expected.**

- **Declined.** Cancellation by the selected host before submission returns `NotGranted(EducationDeclined)`.
- **Ignored.** The other cancellations leave the request pending.

## Consent: submission and results

<a id="core-cap-04"></a>

### CORE-CAP-04: Single submission and result correlation

**Owner.** [Host and request ownership](../../docs/screen-capture.md#host-and-request-ownership) and [ScreenCaptureConsentHost](../../src/main/kotlin/io/screenstream/core/compose/ScreenCaptureConsentHost.kt).

**History.** Submit from the selected host. Submit again, and submit from a new host token after recreation. After submission, make the host inactive, then resume a different host and make it inactive too. Deliver a result with another key, then with the matching key, then deliver the matching key again.

**Expected.**

- **One launch.** The first submission returns the Android Intent; later submissions return nothing.
- **Host changes after submission.** The request stays pending across host pause, change and recreation.
- **Correlation.** A result with another key changes nothing. The matching result settles the request even with no resumed host. A repeated result is ignored and can't settle a later request.

<a id="core-cap-05"></a>

### CORE-CAP-05: Result outcomes

**Owner.** [ScreenCaptureAccess.requestConsent](../../src/main/kotlin/io/screenstream/core/capture/ScreenCaptureAccess.kt) and [How they collaborate](../../docs/screen-capture.md#how-they-collaborate).

**History.** First make consent-Intent construction throw, then request again. After submission, deliver in separate runs:

- a successful result with data, while the foreground callback returns true, returns false or throws
- a non-success result without data
- a successful result without data
- a launch failure for the request, with an ordinary cause and with a cancellation cause, and a launch failure with another key

Separately, deliver a result for a request that hasn't been submitted.

**Expected.**

- **Granted.** The callback runs once on the main thread after the result. True returns `Granted`, false returns `NotGranted(ForegroundRejected)`, and an exception reaches the caller.
- **Declined.** A non-success result returns `NotGranted(Declined)` without calling the callback.
- **Technical failures.** Intent construction, missing data and a result before submission end the request with an exception, without calling the callback. Failed construction leaves admission free for a later request.
- **Launch failure.** An ordinary cause reaches the caller as `ConsentLaunchException` with that cause. A cancellation cause ends the request with cancellation. A launch failure with another key isn't claimed, and the request stays pending.

<a id="core-cap-06"></a>

### CORE-CAP-06: Cancellation

**Owner.** [Host and request ownership](../../docs/screen-capture.md#host-and-request-ownership) and [ScreenCaptureAccess.requestConsent](../../src/main/kotlin/io/screenstream/core/capture/ScreenCaptureAccess.kt).

**History.** Cancel the attempt while the request awaits submission, then try to submit. Cancel after submission, then deliver a successful result. Separately, cancel the attempt from inside the foreground callback and return true. After each, request consent for a new attempt.

**Expected.**

- **Request removed.** Cancellation ends the caller with cancellation and removes the request: a late submission returns nothing, and a late result doesn't call the callback.
- **Cancellation after promotion.** The callback ran and returned true, but the caller ends with cancellation instead of `Granted`. Foreground rollback stays with the attempt.
- **Next request admitted.** A new attempt isn't `Busy`.

**Evidence boundary.** Android's consent dialog can remain visible after cancellation; a local run can't observe it.

## Consent: projection acquisition

<a id="core-cap-07"></a>

### CORE-CAP-07: Single-use grant and creation guard

**Owner.** [Projection creation and handoff](../../docs/screen-capture.md#projection-creation-and-handoff) and [ScreenCaptureAccess.createProjection and finishProjectionCreation](../../src/main/kotlin/io/screenstream/core/capture/ScreenCaptureAccess.kt).

**History.** With a `Granted` result, acquire a projection on a worker thread. Acquire again with the same grant, with a grant from another coordinator and with a grant whose attempt job was cancelled. Try an outstanding valid grant while fresh consent is pending and while preparing foreground for fresh or saved consent. In each case, settle the request and acquire with the same grant. While the guard is held, request consent and acquire with another grant. Finish creation for another attempt, then for the matching attempt, then again. Separately, hold the platform call, cancel the attempt and finish creation for it, then let the call return a projection. Separately, let the platform call return null.

**Expected.**

- **Single use.** A grant admits one acquisition. Reuse and a grant from another coordinator throw.
- **Inactive attempt.** A cancelled attempt job ends acquisition with cancellation before the platform call. Cancellation during the platform call doesn't discard the projection it returns.
- **Guard.** Pending consent and foreground preparation reject acquisition without consuming that grant. While the creation guard is held, consent requests return `Busy` and another acquisition throws, including after the platform call fails.
- **Null result.** A null platform result throws `IllegalStateException`, consumes the grant, and keeps the guard until matching finish.
- **Finish.** Finishing another attempt keeps the guard. Finishing the matching attempt releases it once `createProjection` has returned or thrown; a finish during the platform call or a repeated finish changes nothing.

**Evidence boundary.** The test shadow supplies the acquisition results, so a run shows how Core responds to them. Real projection creation needs platform qualification.

<a id="core-cap-08"></a>

### CORE-CAP-08: Acquisition retry after a recent foreground start

**Owner.** [ScreenCaptureAccess.createProjection](../../src/main/kotlin/io/screenstream/core/capture/ScreenCaptureAccess.kt), which also defines the retry delay and window.

**History.** Make the platform acquisition throw `SecurityException`. Vary the retry flag, the SDK level before and from SDK 34, and the time since foreground preparation inside and outside the retry window. Separately, make the retry fail too, and cancel the attempt during the first failure.

**Expected.**

- **One retry.** With the flag on, before SDK 34 and inside the window, acquisition retries once after the delay and uses the same grant and guard.
- **No retry.** Otherwise the first `SecurityException` reaches the caller, after a single platform call.
- **Retry failure.** A failed retry throws its own `SecurityException` after two platform calls, and the guard stays held.
- **Cancellation.** An attempt cancelled during the first failure ends with cancellation, without a retry.

**Evidence boundary.** The test shadow supplies the `SecurityException`. Whether Android raises it shortly after a foreground start needs platform qualification.

## Consent: legacy reuse

<a id="core-cap-09"></a>

### CORE-CAP-09: Legacy consent reuse on SDK 24–33

**Owner.** [Legacy reuse and cleanup](../../docs/screen-capture.md#legacy-reuse-and-cleanup) and [ScreenCaptureAccess.saveConsentForReuse](../../src/main/kotlin/io/screenstream/core/capture/ScreenCaptureAccess.kt).

**History.** On SDK 24–33, obtain a fresh grant, acquire with it, finish creation and save the grant for reuse. With no resumed host, request consent for a new attempt and complete it. Request again without saving. Separately:

- let the foreground callback reject on the saved path
- request consent from the saved-consent observer
- save a grant that was never used for acquisition
- save an older attempt's grant after a newer attempt was admitted
- supply an Intent creation failure for a newer fresh request, then save the previous attempt's consumed grant
- save after the attempt job was cancelled, then save the same grant again
- create a new coordinator after saving

**Expected.**

- **Reuse.** The next request needs no host. The foreground callback runs, and the result is `Granted`. That grant needs its own acquisition.
- **Consumed when admitted.** The following request needs fresh consent, including after a rejected foreground callback.
- **Observer reentry.** A consent request from the saved-consent observer returns `NotGranted(Busy)`.
- **Eligibility.** An unused grant leaves no saved consent. A consumed grant cannot be saved after a newer attempt is admitted. An Intent creation failure before admission leaves the previous consumed grant eligible for saving. A cancelled attempt job doesn't prevent saving, and a grant is saved at most once.
- **Process-local.** A new coordinator starts without saved consent.

<a id="core-cap-10"></a>

### CORE-CAP-10: Fresh consent from SDK 34

**Owner.** [Legacy reuse and cleanup](../../docs/screen-capture.md#legacy-reuse-and-cleanup) and [ScreenCaptureAccess.saveConsentForReuse](../../src/main/kotlin/io/screenstream/core/capture/ScreenCaptureAccess.kt).

**History.** On SDK 34 or later, repeat the successful history of [CORE-CAP-09](#core-cap-09): save a used grant, then request consent with no host and with a resumed host.

**Expected.**

- **No reuse.** Without a host, the request returns `HostUnavailable`. With a host, it waits for a fresh submission.

## Consent: host loss after submission

<a id="core-cap-12"></a>

### CORE-CAP-12: Submitted request abandoned by a finishing Activity

**Owner.** [Host and request ownership](../../docs/screen-capture.md#host-and-request-ownership) and [NoGrantReason.HostUnavailable](../../src/main/kotlin/io/screenstream/core/capture/ScreenCaptureAccess.kt).

**History.** Submit a request, make its host inactive and resume another host. Report abandonment for the submitted key twice, then deliver a successful result for it. Separately:

- report abandonment for an unknown key and for a request that hasn't been submitted
- abandon a request, submit a newer one, then deliver abandonment, a successful result and a launch failure with the old key
- deliver a successful result, then report abandonment for the same key
- cancel the attempt just before and just after abandonment

After each, request consent for a new attempt.

**Expected.**

- **Settled.** Abandonment returns `NotGranted(HostUnavailable)` without calling the foreground callback, and the attempt job stays active. The repeat and the late result change nothing.
- **Ignored.** An unknown or unsubmitted key leaves the request pending and submittable.
- **Newer request unaffected.** Calls with the old key settle nothing; the newer request later completes normally.
- **Result first.** A result delivered before abandonment keeps its grant and foreground preparation.
- **Cancellation.** An attempt cancelled before its caller resumes ends with cancellation in either order, and nothing stays pending.
- **Next request admitted.** A new attempt can request fresh consent.

**Evidence boundary.** Coordinator tests call abandonment directly; the separate UI scenarios exercise the finishing hook under Robolectric. Real Activity finishing, task loss and system-result timing need platform qualification.

## Consent: protective observer faults

<a id="core-cap-13"></a>

### CORE-CAP-13: Observer failure and reentrant cancellation

**Owner.** [Consent observations](../../docs/screen-capture.md#consent-observations) and [ConsentRequestObserver](../../src/main/kotlin/io/screenstream/core/capture/ConsentRequestObserver.kt).

**History.** Supply an observer that throws an ordinary or a cancellation exception during submission and during legacy saved-consent admission. Separately, cancel the original attempt from those callbacks. After each, request consent for a new attempt.

**Expected.**

- **Fault isolation.** Consent still completes normally.
- **Reentrant cancellation.** No foreground preparation or launch follows, no request leaks, and an already taken saved consent stays consumed.
- **Next request.** A later request remains usable.

## Consent: education read failure

<a id="core-cap-14"></a>

### CORE-CAP-14: Ineligible education-read failure reports

**Owner.** [Host and request ownership](../../docs/screen-capture.md#host-and-request-ownership).

**History.** On SDK 34, resume two distinct host tokens that compare equal. Cancel request A through its parent attempt `Job`, then admit request B. Supply an ordinary education-read failure for A's key from the selected host and for B's key from the unselected host. Submit B from the selected host, supply the failure for B's key from that host, then deliver B's successful result. Request consent for a fresh attempt.

Separately, as a defensive input, admit a request whose attempt `Job` is independent of the waiting caller. Cancel only the attempt `Job`, then supply the ordinary education-read failure for the pending key from the selected host. Cancel the caller, then admit a normal request and deliver its successful result.

**Expected.**

- **Successor remains pending.** After each failure report, B keeps its key and submission state and performs no foreground preparation. Its own result grants consent with one preparation and clears the pending request. A fresh eligible request can wait for submission.
- **Inactive independent attempt.** The failure leaves the live caller pending with the same unsubmitted request and no foreground preparation. Cancelling the caller clears the request. A normal successor completes successfully.

**Evidence boundary.** These tests supply reports directly to the coordinator. [CORE-UI-14](#core-ui-14) exercises a matching failure and the read effect in the Compose host.

## Base Service

**Owner.** [Foreground presentation](../../docs/notifications.md#foreground-presentation) and [StreamingModuleService](../../src/main/kotlin/io/screenstream/core/module/StreamingModuleService.kt). Test shadows supply foreground, stop, posting and permission-watch outcomes; they don't show Android enforcement.

| ID | Controlled history and observable result |
| --- | --- |
| <a id="core-svc-01"></a>`CORE-SVC-01` | Waiting (Exit), capture and confirmed capture (Stop) share the definition's slot; releasing capture returns to waiting without leaving foreground. Waiting uses `specialUse` from SDK 34. Capture uses untyped foreground below SDK 29 and `mediaProjection` from SDK 29, with `microphone` added when requested on SDK 30+. Content is built even with delivery disabled. Content updates keep slot and types without promoting; repeating the current presentation does nothing. Binding returns null without creating a Controller or promoting. An admitted start and a later null command return `START_NOT_STICKY`. |
| <a id="core-svc-02"></a>`CORE-SVC-02` | While one attempt owns capture, another's promotion throws and its release or update is ignored. Another instance's attempt, a stale instance or closed admission gets false without calling Android; changed content for the owning attempt is built but not posted. If construction reenters and changes the owner, stale entry returns false without promoting. A stale content update skips the post and preserves the cached notification and Stop state. Rollback for an attempt that never acquired capture-foreground ownership does nothing. Release runs on Main for the exact owner even if the caller was already cancelled or cancelled while queued. If admission closes while release is queued, the owner still builds Exit and releases without promoting. After an admitted owner releases, another attempt of the instance can promote, and its Stop action targets that attempt. If the provider reenters during Exit construction and a new attempt takes ownership, the earlier release leaves the new owner and presentation in place, including when the earlier construction throws. |
| <a id="core-svc-03"></a>`CORE-SVC-03` | On SDK 34+, if the initial waiting promotion returns without confirming `specialUse`, the instance fails with generic presentation before Controller creation. The unowned Service stops if it has no newer start pending. A platform failure promoting capture or restoring waiting, or posting a content update, rethrows its cause, closes admission, fails the instance and requests Controller shutdown. A type mismatch after capture promotion or waiting restoration on SDK 29+ follows the same failure path. A failed restoration still clears capture ownership. If Exit construction fails during release with the same owner and admission open, it rethrows the original cause, closes admission, clears the refresh cache and retires the owner before any shutdown callback can reenter. It posts nothing and the original Controller can stop its Service through the normal cleanup path. If closing has already won, the construction failure still propagates without a new terminal report. A failure building a content-update notification propagates, even when posting would be skipped, but doesn't itself close admission, so an eligible update can be retried. A failure building Exit during capture entry propagates without promoting, posting or closing admission. A contender is rejected before rollback without another notification build. The same contender can promote after the caller releases the original attempt. |
| <a id="core-svc-04"></a>`CORE-SVC-04` | From API 33 the Service watches notification permission until destruction. For a change for this package or with no package, the Service checks whether the Streaming channel can deliver if it has a current instance, open admission and a cached notification. If delivery is enabled, it rechecks that the same instance is current and admission is open, then reposts the latest cached notification without rebuilding. Destruction drops a queued refresh. A supplied runtime exception during watch registration doesn't block startup or admission. A supplied `Exception` from the provider's delivery check skips that refresh. A runtime exception from the refresh post leaves admission open. A later successful refresh can repost the latest cached notification after either failure. During the channel check, close foreground admission, Exit the instance or publish Stop content. The first two histories make no refresh post. The last reposts the newly published content. |
| <a id="core-svc-05"></a>`CORE-SVC-05` | `stopAndAwaitDestruction` closes admission synchronously and requests the stop on Main. An already-cancelled caller or cancellation while Main is pending still produces one eligible stop request. Cancellation ends the wait after that attempt, even when the receipt is already available. Independently queued destruction delivered first returns false without a stop request. If `stopSelf` returns normally on Main before that destruction runs, the active caller receives true after the original Controller callback exits. A thrown stop call waits for destruction, then returns false. Destruction during capture preparation or after Stop is shown ends capture ownership before the original Controller is notified. Promotion then returns false, and updates in both directions and repeated releases build, post and promote nothing, including inside the callback. The receipt stays pending inside the callback and completes after it exits, even if it throws. An `Exception` from the original Controller's synchronous destruction callback triggers fallback failure reporting through the original handle and shutdown of that Controller. The receipt still follows the original stop and timeout conditions. Controller cleanup has its own completion. |
| <a id="core-svc-06"></a>`CORE-SVC-06` | A supplied timeout callback (SDK 34 and 35 forms) requests the Service's stop before Controller shutdown, even if the stop throws; admission closes, the instance fails and a later receipt is false. This doesn't show that Android raises timeouts for Core's foreground types. |

## Notification actions

**Owner.** [Notification actions](../../docs/notifications.md#notification-actions) and [StreamingModuleActionReceiver](../../src/main/kotlin/io/screenstream/core/manager/StreamingModuleActionReceiver.kt).

| ID | Controlled history and observable result |
| --- | --- |
| <a id="core-act-01"></a>`CORE-ACT-01` | Sent PendingIntents from the public factories reach the receiver declared in Core's manifest, which routes them: Exit for that instance, Stop for that attempt with `fromNotification = true`, and recovery for that instance and error token. When the manager rejects a delivered Exit, it still receives the original instance ID. The receiver leaves the task in place, starts no Activity or Service, and stops no Service. |
| <a id="core-act-02"></a>`CORE-ACT-02` | Actions are immutable PendingIntents addressed to the receiver, which Core's manifest declares non-exported; the app's merged manifest isn't checked. The same target yields an equal PendingIntent, another instance, attempt or token a distinct one, and earlier actions keep their original target. After a real manager replacement, send the retained Exit, Stop and recovery actions through the receiver. The replacement stays current and receives no commands. Its own Stop and recovery reach its Controller, and its own Exit closes admission. |
| <a id="core-act-03"></a>`CORE-ACT-03` | A null Intent, unknown action, missing data, another action's data, or a malformed or non-canonical target URI produces no manager call. These inputs are passed to `onReceive` directly. |

## Runtime permission predicates

**Owner.** [RuntimePermission](../../src/main/kotlin/io/screenstream/core/permission/RuntimePermissions.kt). Tests check Core's decisions for supplied grant and rationale state, not Android's permission UI.

| ID | Controlled history and observable result |
| --- | --- |
| <a id="core-perm-01"></a>`CORE-PERM-01` | Notifications need a grant from API 33 plus app-wide enablement; local network needs one only when device and target SDK are both 37+; the audio entries share the `RECORD_AUDIO` grant. |
| <a id="core-perm-02"></a>`CORE-PERM-02` | Supply an Android rationale recommendation and verify that Core reports it only for a required, denied permission with the matching Android permission name. Supply matching rationale history and a false current recommendation. The history suggests settings only when the grant is required and denied. For denied audio, empty or unrelated history gives no suggestion, and a current positive recommendation suppresses the suggestion from matching history. Disable notifications app-wide and supply empty history. Expect a settings suggestion when the runtime grant is held or unnecessary, and no suggestion when the required grant is denied. |
| <a id="core-perm-03"></a>`CORE-PERM-03` | At API 25, call `openSettings` for notifications and microphone. Verify that both Intents passed to `startActivity` carry `ACTION_APPLICATION_DETAILS_SETTINGS` and the app's `package:` URI. At API 26, verify that the notification Intent carries `ACTION_APP_NOTIFICATION_SETTINGS` and the app's package name in `EXTRA_APP_PACKAGE`. The microphone Intent still carries the app-details action and URI. |

## Runtime permission host

**Owner.** [RuntimePermissionHost](../../src/main/kotlin/io/screenstream/core/compose/RuntimePermissionHost.kt). Supplied permission grants and results, through a recording registry or the Activity's own registry, exercise local request UI; they do not qualify Android permission dialogs or the app's durable persistence adapter.

| ID | Controlled history and observable result |
| --- | --- |
| <a id="core-perm-04"></a>`CORE-PERM-04` | A missing permission is admitted only while resumed and with the request slot free. While resumed, an available permission returns true without explanation, launch or slot use, even while another request holds the slot; while not resumed, every request returns false. Audio aliases share that slot and UI state; rejected requests are not queued. A fresh root offers unavailable notifications. |
| <a id="core-perm-05"></a>`CORE-PERM-05` | Dismissing the initial notification offer remains dismissed after Activity recreation. An admitted audio request survives removal of its originating UI and recreation without another system launch; the recreated Activity's own registry delivers a supplied successful result, which updates all audio aliases from the current Android grant. Separately, dispatch a supplied successful raw permission result to the recreated Activity's own registry using the original request code after registry restoration and before the host registers its launcher. Registration parses and delivers the pending result. The host reports one rationale update with `false` for `RECORD_AUDIO`, shows `DeviceAudio` as `Granted` from the supplied live grant and makes no second permission launch. |
| <a id="core-perm-06"></a>`CORE-PERM-06` | Loaded rationale history seeds a saveable snapshot and is not replaced by changed initial arguments. Observations update local history without waiting for persistence and call the latest callback after recomposition; a disappeared observed rationale offers settings. Return from the host's audio settings visit with the runtime grant held and verify the history removal callback. Separately, supply grants while the Activity is paused with no active request. On resume, verify one removal per Android permission name with an existing entry and a live, required runtime grant, including the defensive case of a held notification grant with app-wide notifications disabled. After either audio removal, a later denial with no current rationale recommendation offers **Continue**. |
| <a id="core-perm-07"></a>`CORE-PERM-07` | Explanation dismissal, a supplied launcher or settings-start failure, return from settings with or without a grant, a cancelled dialog result, confirmation after the permission became available and resuming after a grant during the explanation settle the slot. Admit a missing permission and verify that its observed flow publishes `Requesting` and another observed flow refreshes. A successful `tryRequest` for an already available permission also refreshes its previously observed flow. Settlement and Activity resume refresh observed permissions. With an explanation open, pause the Activity and verify that confirmation is disabled. After resume, confirmation can launch the request. A submitted system request stays `Requesting` through resume until its result arrives, even if the actual grant has changed. An ordinary synchronous rationale observer exception leaves the local history update in effect and allows the system request to launch or settle. On SDK 34, supply a denied notification grant, matching rationale history and no current rationale. Confirm **Open settings** and verify one `ACTION_APP_NOTIFICATION_SETTINGS` Intent with the app package in `EXTRA_APP_PACKAGE` and no system permission launch. The state stays `Requesting` until resume. With denial unchanged, resume publishes `SettingsSuggested`, makes no new launch and frees the slot. Separately, recreate the Activity after opening audio settings, once with the grant still denied and once with it newly held. In both cases the restored host publishes `Requesting` while the Activity is `STARTED`, with no removal report yet. Resume publishes `SettingsSuggested` for the denied grant, or `Granted` with one removal report for the held grant, and frees the slot. Verify no relaunch before or after resume. |
| <a id="core-perm-08"></a>`CORE-PERM-08` | Reading [`LocalRuntimePermissions`](../../src/main/kotlin/io/screenstream/core/compose/LocalRuntimePermissions.kt) outside a provider throws `IllegalStateException`. |

## Settings ownership and durability

**Owner.** [StreamingSettingsStore](../../src/main/kotlin/io/screenstream/core/settings/StreamingSettingsStore.kt).

| ID | Controlled history and observable result |
| --- | --- |
| <a id="core-set-01"></a>`CORE-SET-01` | Hold two reads and cancel one caller. The other reads the seeded values. Separately, an unrecovered read exception reaches its caller and a later read succeeds after the fault is removed. A recoverable corrupt preferences file is repaired on read and accepts a later edit. |
| <a id="core-set-02"></a>`CORE-SET-02` | Module choice and education acceptance edited separately both persist; a store opened on a copy of the file loads both, and clearing the choice keeps acceptance. |
| <a id="core-set-03"></a>`CORE-SET-03` | With two edits admitted and both callers cancelled, each transform sees the previous edit's value and both changes persist. |
| <a id="core-set-04"></a>`CORE-SET-04` | A throwing transform or supplied file-write fault reaches the caller. File bytes stay unchanged, a later read returns the stored value, and an edit succeeds once the fault is removed. |

## Compose wiring

**Owners.** [ScreenCaptureConsentHost](../../src/main/kotlin/io/screenstream/core/compose/ScreenCaptureConsentHost.kt) for `CORE-UI-01`–`CORE-UI-10` and `CORE-UI-14`, [StreamingModuleManager.InstanceContent](../../src/main/kotlin/io/screenstream/core/StreamingModuleManager.kt) for `CORE-UI-11`–`CORE-UI-12`, and [StreamingModule.Ui.ModalHost](../../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt) for `CORE-UI-13`. Consent tests mount the real host in an ActivityScenario. Instance-content tests admit Controllers through the manager's internal Service-start callback. Modal host tests check missing-provider failure and use inline hosts to verify destination-host lookup after a move.

| ID | Controlled history and observable result |
| --- | --- |
| <a id="core-ui-01"></a>`CORE-UI-01` | Cancelling or Back-dismissing education returns `EducationDeclined`, with no Android launch, foreground preparation or saved acceptance. |
| <a id="core-ui-02"></a>`CORE-UI-02` | Continue admits one launch and saves acceptance even when the supplied system result declines. Once the save is durable, the next request skips education and launches once. An admitted save continues after host disposal. |
| <a id="core-ui-03"></a>`CORE-UI-03` | With acceptance already saved, the request launches without education. A successful result prepares foreground once; a duplicate result does nothing. |
| <a id="core-ui-04"></a>`CORE-UI-04` | With a supplied fault on saving acceptance, the save runs and fails, consent still launches, the stored file stays unchanged, and a later request reads acceptance again and shows education. |
| <a id="core-ui-05"></a>`CORE-UI-05` | With the settings read held, removing the host ends the request with `HostUnavailable`. Releasing the read cannot launch consent. |
| <a id="core-ui-06"></a>`CORE-UI-06` | Pausing the Activity or removing the host ends an unsubmitted request with `HostUnavailable`, and new requests get `HostUnavailable` until the host resumes or is mounted again. |
| <a id="core-ui-07"></a>`CORE-UI-07` | After recreation, a submitted request stays pending without a second launch or an education read. The new Activity's registry delivers the original result. Success prepares foreground once, and denial settles without preparation. A stale result can't settle a newer request. Separately, deliver success to the restored registry before the launcher registers. The request stays pending until registration, then grants once with one foreground preparation and no relaunch. |
| <a id="core-ui-08"></a>`CORE-UI-08` | When the submitting Activity, original or recreated, finishes and is destroyed while owning the result registry, the request ends with `HostUnavailable` without foreground preparation. Recreation alone doesn't end it. |
| <a id="core-ui-09"></a>`CORE-UI-09` | With a supplied result registry other than the Activity's own, finishing and destroying the Activity leaves the submitted request pending. Cancelling the attempt clears it. After launcher disposal, the supplied registry recognizes a late raw success for the original request code and no foreground preparation follows. [CORE-CAP-06](#core-cap-06) covers a stale result delivered to Core. |
| <a id="core-ui-10"></a>`CORE-UI-10` | Supply a non-cancellation launcher failure. The request ends with `ConsentLaunchException` carrying that cause, with zero foreground preparations. A later request launches and succeeds. Separately, cancel the attempt or deliver success synchronously before the launcher throws an ordinary exception. The first outcome remains cancellation or `Granted`, respectively. |
| <a id="core-ui-11"></a>`CORE-UI-11` | Before any instance opens, for an unknown ID and for an instance whose factory failed, `InstanceContent` renders the fallback. For the current admitted instance, the app's layout receives the Controller's exact UI and runs within its composition. |
| <a id="core-ui-12"></a>`CORE-UI-12` | With lifecycle collection active, failure, restart or Exit replaces the mounted layout with the fallback at the same composition site and requested identity, without a test-forced recomposition. A forced recomposition for a stale identity also renders the fallback. With the content's lifecycle collection paused, changing the fallback input at the same composition site after failure renders the fallback despite the cached Controller. Switching the requested identity directly to a replacement at that site renders the replacement while collection is paused. |
| <a id="core-ui-13"></a>`CORE-UI-13` | Reading `ModalHost.current` without a provider fails. Moving a section's movable content to another provider renders its `ContentDialog` through the destination host. Test hosts render inline; the app's modal windows are out of scope. |
| <a id="core-ui-14"></a>`CORE-UI-14` | With an unrecovered read failure for the current unsubmitted request, the capture attempt receives the read exception and consent neither launches nor prepares foreground. A later request reads again and can launch. Separately, cancel a request with a failing read held, admit a successor, then release the failure. The successor still launches once and handles its own result. |

Finishing histories call `finish()`, check `isFinishing` and drive the ActivityScenario to `DESTROYED`. This exercises the production disposal hook under simulated lifecycle, not Android task destruction. These local results don't qualify Android's consent dialog, task loss or real Services. Faults enter through a supplied result registry, an isolated settings file, a supplied settings-directory failure or the factory passed to the manager's Service-start callback; the tests use no reflection.

