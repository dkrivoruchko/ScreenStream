# Streaming Module Contract and Manager

[Core](../README.md)

`StreamingModule` describes a streaming module. `StreamingModuleManager`, an application-process singleton, selects registered modules, opens and replaces their instances, routes commands and publishes state.

A **module instance** is one opening of a registered module. The manager admits at most one instance to new work at a time. Capture Start and a normal Stop happen inside an instance; restarting or reopening a module creates a new instance.

## Participants and relationships

- **Manager.** Owns selection, opening, replacement, command routing, health observation and shutdown requests.
- **Module definition.** The `StreamingModule` descriptor that the app registers. It names the module, its priority, the localized resources the app shows when choosing and describing a method, its `StreamingModuleService` subclass and that Service's foreground notification slot. One definition serves every opening. Declare its Service in the same Android process as the manager.
- **Instance Service.** The module's `StreamingModuleService` subclass. It creates the module's Controller and hosts the instance's foreground notification. See [foreground presentation](notifications.md#foreground-presentation) for startup.
- **Controller.** The module's `StreamingModule.Controller` for one instance. It executes commands and owns streaming, module UI, resources and cleanup. The manager installs and starts it, sends commands directly to it and requests its shutdown.
- **ManagerHandle.** The instance's connection to the manager, shared by its Service and Controller. The manager creates it before the Service start is delivered. It carries the instance identity and foreground slot, answers admission checks and accepts status and failure reports.

```mermaid
flowchart LR
    Manager[Manager]
    Service[Instance Service]
    Controller[Instance Controller]
    ManagerHandle[Instance ManagerHandle]
    Manager -->|Direct commands| Controller
    Service -->|Creates and hosts| Controller
    Service -->|Instance checks| ManagerHandle
    Controller -->|Checks / reports| ManagerHandle
    Manager <-->|Admission / reports| ManagerHandle
```

## How they collaborate

1. **Opening.** The app selects a module. The manager resolves the choice, creates the instance identity and handle, and starts the Service with ordinary `Context.startService`.
2. **Waiting foreground.** For an admitted start, the Service follows the [waiting foreground contract](notifications.md#foreground-presentation) before calling the Controller factory. If the instance is still admitted, the manager installs and starts the Controller. A first status applied by the startup deadline lets the opening complete.
3. **Capture.** An accepted Start begins a **capture attempt**. The module checks [runtime permissions](runtime-permissions.md), follows the [capture sequence](screen-capture.md#how-they-collaborate) and [foreground contract](notifications.md#foreground-presentation), then prepares its media work and starts capture.
4. **Stop or closure.** A normal Stop cleans up the attempt and returns the Service to waiting foreground for another Start. Replacement, restart, Exit and terminal failure close the instance to new work and request Controller shutdown.

A start delivered after Exit, or after startup admission expired, creates no Controller; [foreground presentation](notifications.md#foreground-presentation) describes how that unowned Service stops without promotion. Android's [foreground-service launch sequence](https://developer.android.com/develop/background-work/services/fgs/launch) starts with `startForegroundService`. Core uses ordinary `startService` so a rejected delivery can stop without incurring a foreground-promotion obligation. Ordinary background-start restrictions still apply.

## Identities and lifetimes

| Identity | Meaning |
| --- | --- |
| `StreamingModule.Id` | The registered module, stable across openings. Registered IDs are nonblank and unique. |
| `StreamingModule.InstanceId` | One opening of that module. Restart and reopening create a new one. |
| `StreamingModule.CaptureAttemptId` | One accepted Start within an instance. |

The Controller and handle retain their original instance identity through cleanup. The manager ignores new status reports once admission closes. A status already queued can still be applied before a queued terminal failure for that instance, subject to the startup deadline. See [Observable process and instance health](#observable-process-and-instance-health) for how an applied status affects failure text. After Exit or replacement, queued status and failure reports from the earlier instance do not change the published state. Its cleanup outcome can still settle its own wait.

The manager routes Start, but the Controller decides readiness and owns capture admission. The module decides how to serialize attempt work. The [Service foreground contract](notifications.md#foreground-presentation) governs foreground ownership.

### Closing a module instance

Closing stops new work and asks the Controller to clean up. Shutdown can be requested before `startModule` runs or while the control loop is stalled.

The Controller finishes capture cleanup, then calls `stopAndAwaitDestruction` on its original Service. The Service notifies the same Controller on destruction, and the Controller closes admission and keeps cleanup ownership. See [foreground presentation](notifications.md#foreground-presentation) for the stop receipt and Service failures that request Controller shutdown.

```mermaid
sequenceDiagram
    participant M as Manager
    participant C as Instance Controller
    participant S as Instance Service
    M->>C: Close new work and request shutdown
    Note over C: Cleanup has its own lifetime
    M->>C: Wait for cleanup
    Note over M: Bounded transition wait
    C->>S: Stop Service after capture cleanup
    S-->>C: Service destroyed
    C-->>M: Cleanup outcome for the original instance
```

Replacement and Exit wait until the manager observes the previous instance's cleanup outcome or the shutdown deadline. Deep sleep counts toward the deadline. An already scheduled Android Main timeout uses uptime, so after waking the transition can remain pending until that timeout runs or another event wakes the waiter. An unsuccessful cleanup outcome ends the wait. A failed shutdown request on its own leaves the wait active. The manager records one shutdown deadline per instance, and later waits reuse it. Repeated requests therefore don't extend the wait, and restarting an instance that failed earlier may find its deadline already past. Its length is not part of the public contract. When the wait ends, the manager moves on: old cleanup can continue after `Closed` or alongside a replacement, and older resources may still be releasing. Cleanup completion follows the guarantees of the module's resource owners.

A replacement can open through a different Service component while the previous Service is still alive. A replacement delivered to a Service that still hosts the previous Controller fails, and the previous Controller keeps its Service. See [foreground presentation](notifications.md#foreground-presentation) for later starts delivered to an unowned Service.

## Manager commands

Commands are requests. The manager drops unknown, stale and ill-timed requests. Observe `state` for lifecycle outcomes.

### Selection and restart

`selectModule(id)` is a suspending main-thread call. An explicit registered ID selects that module. A first request without an ID uses the saved module if it is still registered, otherwise the highest-priority module. Later requests without an ID use the in-memory choice. The manager attempts to save the choice asynchronously on the first opening when no ID is stored and when an explicit selection changes the automatic choice. If the first opening uses the automatic target, its queued write preserves an ID already stored by the time the write runs. A write failure leaves the in-memory choice and opening unchanged.

A selection without an in-memory choice may suspend for its own settings read. Cancelling the caller abandons that request. Other reads and any claimed opening continue independently. After a read succeeds or throws an ordinary exception, the request checks admission again. An active transition or an intervening accepted Exit supersedes the request and it returns `false`, even when a later selection has reopened a module. An eligible request uses the current in-memory choice as its automatic target when available. An explicit ID remains the requested target. If it still needs settings and the read failed, it throws without publishing `Failed`.

The result only tells the app whether to offer its module chooser. It is `true` only when a request without an ID claims the first opening and there is no stored ID. A saved ID for an unavailable module still counts as a stored ID. Other selections return `false`, including accepted explicit choices, remembered choices, and ignored requests. The result doesn't report acceptance or startup, so observe `state` for those.

Selecting the current module keeps its instance, even a failed one. `restartModule` replaces that exact instance with a new opening of the same module. An active transition, `Opening` or `Closing`, blocks selection and restart. In `Closed`, only a request without an ID can claim an opening. It uses the in-memory choice, including one from an opening Exit cancelled. If Exit came before any choice was made, the manager resolves the saved ID or default as it does for the first opening. Restart is ignored.

Android can reject the ordinary Service start or the later waiting-foreground promotion, for example when the app leaves the foreground during preparation. A request from UI doesn't guarantee permission at either later call, and leaving the foreground doesn't always cause rejection. If `startService` throws or returns `null`, the manager publishes generic `Failed` without waiting for the first status. Startup failures also include a missing first status and delivery to a Service that still hosts the previous Controller. Failures before the first applied status use generic text. The manager doesn't retry. To retry this opening, return to foreground UI and restart that exact failed instance.

### Capture Start, Stop, and recovery

The manager forwards these commands only while the target is the current admitted instance, in `Running` or `Unresponsive`, and no transition is active.

- **Start** is forwarded asynchronously. The Controller decides readiness and owns the attempt that follows.
- **Stop** targets one capture attempt and is forwarded synchronously on the main thread. The Controller, not the manager, matches the attempt, because reported status can lag behind the notification that offered Stop. A normal Stop leaves the instance open.
- **Recovery** is forwarded asynchronously on the main thread and asks the module to handle an operation error in place. The Controller validates the error token; a module without recovery ignores it.

### Exit

Exit closes new work, cancels a pending opening and returns while shutdown proceeds. It can also supersede a selection still waiting for settings. `exit()` applies regardless of the current instance, including before any module has opened. `exit(instanceId)` applies only while that instance is the current admitted instance, including during startup before its first status. Stale, replaced, closing and failed identities are ignored.

`exit` returns `true` only for the request that accepts Exit. Ignored exact requests and any request during `Closing` or `Closed` return `false` without starting another Exit.

When nothing remains to wait for, because no instance is current, its cleanup is already reported or its shutdown deadline has passed, the manager publishes `Closed` before `exit` returns, without `Closing`. Otherwise it publishes `Closing` until the [bounded shutdown wait](#closing-a-module-instance) ends, then `Closed`. Later requests don't extend that deadline. During `Closing`, selection, restart and commands are dropped. `Closed` means only that the bounded wait has ended and no instance is current. Cleanup can continue. `Closed` stays published until `selectModule()` without an ID claims `Opening`.

The host app owns any UI or task changes that follow an accepted Exit. Task removal and media cleanup complete independently.

## Observable process and instance health

`StreamingModuleManager.state` publishes one snapshot of the manager lifecycle and the current instance's control health, in one of seven states.

| State | Meaning |
| --- | --- |
| `NoModule` | No opening is claimed. This initial state differs from `Closed`. A first selection may already be waiting for settings. |
| `Opening` | A selection or restart has claimed an opening. It may be waiting for the previous instance's bounded shutdown or the new instance's first status, and ends in `Running`, `Unresponsive` or `Failed` unless Exit supersedes it. |
| `Running` | The manager found the current Controller's heartbeat fresh at its last health check. |
| `Unresponsive` | Progress is stale; the last accepted status is retained. |
| `Failed` | Terminal failure. Admission is closed and cleanup proceeds. Remains until another module is selected, a restart or Exit. |
| `Closing` | Exit has closed admission and is in the [bounded shutdown wait](#closing-a-module-instance). |
| `Closed` | Exit's bounded wait has ended and no instance is current. Earlier cleanup may continue. Remains until a selection without an ID claims `Opening`. |

`Opening` and `Closing` are the active transitions, and at most one is active. Exit supersedes `Opening`. Nothing supersedes `Closing`, which always ends in `Closed`. Only Exit leads to `Closing` or `Closed`, and only `selectModule()` without an ID leaves `Closed`.

The manager sets its internal transition before synchronous callbacks run, such as a Controller's shutdown request. Reentrant calls therefore follow that transition's admission rules even before the published snapshot changes.

A successful opening publishes `Running` or `Unresponsive` according to the last health check. If the manager applies a terminal failure before the opening completes, it can publish `Failed` directly from `Opening`, even after applying the first status. A reported terminal failure can use its supplied message resource once a status has been applied.

Collectors see only the latest snapshot and can skip intermediate states. An Exit with nothing to wait for publishes `Closed` without `Closing`, and a selection can replace `Closed` with `Opening` before a collector runs.

Health tracks Controller progress, including idle control work. The Controller timestamps completed work with uptime, which pauses during deep sleep. The manager measures startup and shutdown deadlines with elapsed realtime, which includes deep sleep. Capture and network readiness belong to the module. `Running` and `Unresponsive` refer to the same instance, commands reach both, and a fresh report restores `Running`.

Each report carries a `StreamingModule.Status`: whether capture is streaming, whether a consumer is present, the current capture attempt and any operation error. Streaming and consumer presence change independently. An operation error leaves the instance usable; terminal failure is reported separately through `reportFailed`.

## Module UI and notifications

The Controller owns its module UI. `InstanceContent` supplies that UI, its sections and separate capture button, to the app's layout inside the current admitted Controller's composition. A composition pass for an unavailable instance renders the app's fallback. While lifecycle collection is paused, mounted content can remain until the next composition pass or until collection resumes. Rendering changes are independent of the Controller's work and cleanup.

Modules supply `Ui.sections` in display order and give each section a stable ID within its module instance. `Overview` covers connection details, operating mode, errors and statistics. `SettingsSearch` and `Settings` identify the search field and configuration sections.

The host chooses how to place the sections and the separate capture button. Use section roles as placement hints and preserve their relative list order within each placement.

The app must wrap every pane that composes module sections in `Ui.ModalHost.Provide`. Section content reads that host through `Ui.ModalHost.current`, which requires a provider. The app supplies each modal window and its placement. `Modal` shows the title as an app-drawn heading and lets the app choose between a dialog and a sheet. `ContentDialog` always uses a dialog, and its content draws its own surface, such as a QR preview. The module owns the content, visibility and actions, including what to do when the user requests dismissal. Modal content receives bounded height and owns its own padding and scrolling. Removing modal content, including when its section leaves composition, does not invoke the dismissal callback.

Keep drafts and scroll positions that must survive a switch between sheet and dialog in the `Modal` caller.

[Streaming Module Notifications](notifications.md) describes how the Service, the manager and the Controller each present their notifications through the app's provider.
