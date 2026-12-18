# ScreenStream Core

Core coordinates streaming modes in one Android app process. The host app registers modes, places their Compose UI and supplies notifications. Each mode owns its controller, capture resources and network connections. Core decides which instance can accept work and coordinates screen capture consent, runtime permissions and notification actions.

## Contents

1. [Module and stream lifetimes](#module-and-stream-lifetimes)
2. [Integrate Core into the app](#integrate-core-into-the-app)
3. [Implement a streaming mode](#implement-a-streaming-mode)
4. [Learn more](#learn-more)

## Module and stream lifetimes

Each opening of a mode creates a **module instance**. The manager starts its Service, which requests foreground status before creating the controller. The controller can prepare and report progress while it waits for the user to start a stream.

On a successful start from the mode’s controls, the controller obtains consent, prepares the Service for capture and acquires a projection. After Stop and successful media cleanup, the same instance can serve another stream.

```mermaid
flowchart TB
    accTitle: Opening a mode and running a stream
    accDescr: The app opens a mode. Its Service waits in the foreground. The user starts a stream from the mode’s controls. The controller obtains consent, prepares capture foreground and acquires a projection. Successful Stop and cleanup return the same instance to waiting.
    Entry["App opens a mode"] --> Waiting["Service waits in foreground"]
    Waiting -->|Start from the mode’s controls| Consent["Obtain screen capture consent"]
    Consent --> Prepare["Enter capture foreground"]
    Prepare --> Capture["Acquire projection and start capture"]
    Capture -->|Stop| Cleanup["Clean up media"]
    Cleanup -->|Success| Waiting
```

Switching modes, restarting, exiting or reporting a terminal failure closes the instance to new work. The [manager’s bounded wait](docs/module-contract-and-manager.md#close-and-replace-an-instance) can end while cleanup continues.

## Integrate Core into the app

[Process setup](#configure-the-process) · [Activity hosts](#mount-the-activity-hosts) · [Initial module](#open-the-initial-module) · [Manager state](#read-manager-state) · [Module UI](#place-module-content) · [Switch or restart](#switch-or-restart-a-module) · [Exit](#exit-the-app) · [Return after Exit](#return-after-exit)

In this checkout, add `implementation(projects.streaming.core)` to the consuming Android module. Core supports API 24 and later. See the [module build](build.gradle.kts) and [root SDK settings](../../build.gradle.kts).

Share one [StreamingModuleManager](src/main/kotlin/io/screenstream/core/StreamingModuleManager.kt) across Activities, Services and notification actions. The app chooses when to enter and how to present the current mode. The manager owns opening and shutdown once it accepts a request.

### Configure the process

1. Load [StreamingKoinModule](src/main/kotlin/io/screenstream/core/StreamingKoinModule.kt) in Koin’s global context before using Core. Keep that context for the process lifetime and use it for Compose, Services and the receiver.
2. Supply the application `Context`, one [notification provider](docs/notifications.md), one [consent observer](docs/screen-capture.md#consent-observations) and a `Logger` factory accepting one `Any` owner. Give the module supplying the logger a direct dependency on `:shared`.
3. [Register all modes](docs/module-contract-and-manager.md#register-a-mode) before resolving the manager. Give each definition a distinct primary Koin key. Use distinct qualifiers or allow overrides if definitions share the unqualified `StreamingModule` alias. Reserve `streaming_settings.preferences_pb` for Core’s selection and capture education preferences.
4. Declare the [concrete Services and foreground permissions](docs/module-contract-and-manager.md#register-a-mode) and the [runtime permissions](docs/runtime-permissions.md#permission-meanings) the app requests in the merged manifest. [Core’s manifest](src/main/AndroidManifest.xml) contributes the non-exported notification action receiver.
5. [Clear previous process errors](docs/notifications.md#clear-errors-at-process-startup) before controllers can publish.

For this checkout’s annotation-based setup, apply the [Koin compiler plugin](https://insert-koin.io/docs/setup/compiler-plugin/) and add `io.insert-koin:koin-annotations` directly in each Gradle module that declares annotated definitions or assembles the graph. A bare `@KoinApplication` discovers Core by default. If you specify configuration labels, include `default`. See the [Core dependencies](build.gradle.kts) and [version catalog](../../gradle/libs.versions.toml).

### Mount the Activity hosts

Mount both hosts once at each Activity root, outside the mode screens. Use the Activity lifecycle and its result registry with restoration across recreation. Load the [rationale history](docs/runtime-permissions.md#rationale-history-and-settings) before composing the host. Supply a callback that persists history membership by Android permission name.

```kotlin
import androidx.compose.runtime.Composable
import io.screenstream.core.compose.RuntimePermissionHost
import io.screenstream.core.compose.ScreenCaptureConsentHost

@Composable
internal fun StreamingRoot(
    history: Set<String>,
    updateHistory: (String, Boolean) -> Unit,
    content: @Composable () -> Unit,
) {
    RuntimePermissionHost(
        initialRationaleHistory = history,
        onRationaleHistoryUpdate = updateHistory,
    ) {
        content()
    }

    ScreenCaptureConsentHost()
}
```

The permission host provides `LocalRuntimePermissions` to its content. The [consent host](docs/screen-capture.md#host-and-request-ownership) handles screen sharing separately. Keep both mounted when the initiating screen disappears.

### Open the initial module

Call `openInitialModule()` on Main in `NoModule`. Use the return value to decide whether to offer the chooser. Observe `state` for the startup outcome.

If the process remembers a choice, the manager uses it and returns `false`. Otherwise each eligible caller reads its own settings snapshot and may suspend. A registered saved ID wins. A missing or unknown ID selects the highest-priority mode. Only the caller that claims the opening with no ID in its snapshot gets `true`, including after restoring defaults. Ignored calls return `false`.

For example, suppose A has the highest priority and the process has no remembered choice.

| Snapshot | Mode opened | Offer chooser |
| --- | --- | --- |
| No ID | A | Yes |
| ID of unavailable mode B | A | No |
| ID of registered mode C | C | No |

Only a missing ID triggers a best-effort asynchronous initial save. The write preserves any ID already present when it runs.

Another opening or an accepted Exit supersedes an outstanding read. An ordinary read failure propagates only when still needed and leaves `NoModule` available for retry. Cancellation observed before the opening is claimed abandons that call. Once claimed, opening proceeds independently of the caller.

Exit can interrupt opening even before the call returns. After `true`, check that the host is still active and `state.value.isClosingOrClosed` is false before offering the chooser.

### Read manager state

Observe the manager’s process-wide `state` flow. Collectors can skip intermediate states. Read the current snapshot when deciding what to show. The instance may have stopped accepting work by the time a callback runs.

| State | What the app can do |
| --- | --- |
| `NoModule` | Request initial opening. Another caller may be reading settings. |
| `Opening` | Show progress through previous cleanup or startup. Exit can interrupt either. |
| `Running` | Render the mode and its controls. Check `status` for streaming, consumers and errors. |
| `Unresponsive` | Indicate stalled control. Treat `lastStatus` as history. Stop and recovery can still be forwarded. |
| `Failed` | Show `messageResource` or generic failure text. Offer restart or a switch. |
| `Closing` | Apply the host’s Exit UI while the manager waits. Commands and new openings are ignored. |
| `Closed` | No instance is current. Wait for a fresh app entry. |

`State.instanceId` is non-null only in `Running`, `Unresponsive` and `Failed`. Use `isClosingOrClosed` to recognize either Exit state.

The [control heartbeat](docs/module-contract-and-manager.md#report-progress-and-failure) tracks controller progress. Each mode determines capture and network readiness. An operation error can leave a running mode usable. Terminal failure closes admission and persists through cleanup. An opening can go directly to `Failed`, even after a status was applied.

### Place module content

Call `InstanceContent(instanceId, fallback, layout)`. Use the supplied [Ui](src/main/kotlin/io/screenstream/core/module/StreamingModule.kt) only inside the layout composition. A missing controller, stale identity or closed admission selects the fallback when the function runs. Collection is active from `STARTED`. Controls can stay visible while collection is paused, even after the instance stops accepting commands.

1. Place each section once. Use `Overview`, `SettingsSearch` and `Settings` as placement hints and preserve list order within a placement. Section IDs must be unique within the instance and stable across updates and pane changes. Place `CaptureActionButton` separately.
2. Wrap sections in each pane with `StreamingModule.Ui.ModalHost.Provide`. Reading `ModalHost.current` without a provider throws. Moving a section changes its host.
3. For `Modal`, draw the title and choose a dialog or sheet. Keep drafts and scroll state that must survive a switch in the caller. For `ContentDialog`, always use a dialog and let the content draw its surface.
4. Give modal content bounded height. The module owns padding, scrolling, visibility and dismissal handling. Removing content does not trigger a dismissal request.

### Switch or restart a module

Call either operation on Main, outside a transition, from `Running`, `Unresponsive` or `Failed`.

1. To switch to a different registered mode, call `selectModule(id)`. The process remembers an accepted switch immediately. Saving the change is asynchronous and best effort.
2. To reopen the same mode, call `restartModule` with the current instance ID captured for that action. A failed restart has its own new ID.

A stale restart, unknown selection or selection of the current mode does nothing, even after failure.

If [Service startup](docs/module-contract-and-manager.md#start-the-controller) fails, call `restartModule` from foreground UI with the failed instance’s ID. This opens a new instance. There is no automatic retry.

### Exit the app

Keep Exit available independently of the current capture attempt. Call `exit()` on Main even when no mode is open. The accepting call returns `true` without waiting for cleanup. The host owns UI and task changes. Further calls return `false` until fresh entry and never extend the wait.

Exit targets the whole app at delivery. Even a delayed Exit after a switch or fresh entry cancels a pending opening and requests shutdown of the current instance, if any.

The manager publishes `Closed` before returning if there is no current instance, it has received the cleanup result or it has reached the [cleanup deadline](docs/module-contract-and-manager.md#close-and-replace-an-instance). Otherwise it publishes `Closing`, then `Closed` when it observes the result or deadline.

For example, Android may deliver an [Exit action](docs/notifications.md#notification-actions) from mode A after mode B starts. The manager requests shutdown of B. A retained Stop for A cannot stop B. The host handles task removal independently of media cleanup.

### Return after Exit

Call `enterApp()` on Main only for a fresh app entry. It changes `Closed` to `NoModule` without starting a Service. The process retains ownership across Activities. Leave `Closed` unchanged on Activity recreation or resume. An entry during `Closing` has no effect and may require another launch. Settings reads from before Exit stay superseded after re-entry.

After `enterApp()`, [request the initial module](#open-the-initial-module) if the manager is in `NoModule`. A resumed host can also retry a failed settings read in that state. The manager retains its process choice across Exit, even if Exit interrupted the opening.

## Implement a streaming mode

1. [Register the mode](docs/module-contract-and-manager.md#register-a-mode) and [start its controller](docs/module-contract-and-manager.md#start-the-controller). Report progress even while waiting for a stream.
2. Start streaming from the mode’s own controls. [Check runtime permissions](docs/runtime-permissions.md) and [obtain consent and a projection](docs/screen-capture.md). The mode decides when it is ready to stream.
3. [Route Stop and recovery](docs/module-contract-and-manager.md#route-stream-commands) to the correct attempt or error. [Handle Stop and rollback](docs/module-contract-and-manager.md#stop-or-roll-back-an-attempt) and keep cleanup independent of controller progress.

## Learn more

1. [Module contract and manager](docs/module-contract-and-manager.md) covers instance identity, progress reporting and cleanup deadlines.
2. [Streaming notifications](docs/notifications.md) covers foreground actions and error delivery.
3. For changes to Core itself, start with the [maintainer guide](internal/README.md).
