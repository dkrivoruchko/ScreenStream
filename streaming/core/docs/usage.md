# Integrate Core into the app

[ScreenStream Core](../README.md) uses one [StreamingModuleManager](../src/main/kotlin/io/screenstream/core/StreamingModuleManager.kt) across Activities, Services and notification actions. The app chooses when to enter and how to present the current mode. The manager owns opening and shutdown once it accepts a request.

## Configure the process

1. Load [StreamingKoinModule](../src/main/kotlin/io/screenstream/core/StreamingKoinModule.kt) in Koin’s global context before using Core. Keep that context for the process lifetime and use it for Compose, Services and the receiver. Supply the application `Context`, one [notification provider](notifications.md), one [consent observer](screen-capture.md#consent-observations) and a `Logger` factory accepting one `Any` owner. Give the module supplying the logger a direct dependency on `:shared`.
2. [Register all modes](module-contract-and-manager.md#register-a-mode) before resolving the manager. Give each definition a distinct primary Koin key. Use distinct qualifiers or allow overrides if definitions share the unqualified `StreamingModule` alias. Reserve `streaming_settings.preferences_pb` for Core’s selection and capture education preferences.
3. Declare the [concrete Services and foreground permissions](module-contract-and-manager.md#register-a-mode) and the [runtime permissions](runtime-permissions.md#permission-meanings) the app requests in the merged manifest. [Core’s manifest](../src/main/AndroidManifest.xml) contributes the non-exported notification action receiver.
4. [Clear previous process errors](notifications.md#clear-errors-at-process-startup) before controllers can publish.

For this checkout’s annotation-based setup, apply the [Koin compiler plugin](https://insert-koin.io/docs/setup/compiler-plugin/) and add `io.insert-koin:koin-annotations` directly in each Gradle module that declares annotated definitions or assembles the graph. A bare `@KoinApplication` discovers Core by default. If you specify configuration labels, include `default`. See the [Core dependencies](../build.gradle.kts) and [version catalog](../../../gradle/libs.versions.toml).

## Mount the Activity hosts

Mount both hosts once at each Activity root, outside the mode screens. Use the Activity lifecycle and its result registry with restoration across recreation. Load the [rationale history](runtime-permissions.md#rationale-history-and-settings) before composing the host. Supply a callback that persists history membership by Android permission name.

This root wrapper accepts the app’s loaded history, persistence callback and screen content.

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
        ScreenCaptureConsentHost()
        content()
    }
}
```

The permission host provides `LocalRuntimePermissions` to its content. The [consent host](screen-capture.md#host-and-request-ownership) handles screen sharing separately. Keep both mounted when the initiating screen disappears.

## Open the initial module

Call `openInitialModule()` on Main. Only `NoModule` allows an initial opening. If the process remembers a choice, the manager uses it and returns `false`. Otherwise each eligible caller reads its own settings snapshot and may suspend. A missing or unknown ID selects the highest-priority mode. Only a caller that claims the opening with no ID in its snapshot gets `true`, including after defaults were restored. An unknown ID suppresses the chooser. Observe `state` for startup.

A registered saved ID wins over the fallback. For example, suppose A has the highest priority and there is no remembered choice.

| Snapshot | Mode opened | Offer chooser |
| --- | --- | --- |
| No ID | A | Yes |
| ID of unavailable mode B | A | No |
| ID of registered mode C | C | No |

Only a missing ID triggers a best-effort asynchronous initial save. The write preserves any ID already present when it runs. An ignored call returns `false` too.

Another opening or an accepted Exit supersedes an outstanding read. An ordinary read failure propagates only when still needed and leaves `NoModule` available for retry. Cancellation observed before the opening is claimed abandons that call. Once claimed, opening proceeds independently of the caller. Exit can interrupt it even before the call returns. After `true`, check that the host is still active and `state.value.isClosingOrClosed` is false before offering the chooser.

## Switch or restart a module

Outside a transition, `selectModule(id)` switches only from `Running`, `Unresponsive` or `Failed` to a different registered mode. To reopen the same mode, call `restartModule` with the current instance ID. A failed restart has its own new ID.

Call both operations on Main. Restart requires the same eligible states and no transition. Pass the instance ID captured for that action. A stale restart, unknown selection or selection of the current mode does nothing, even after failure. The process remembers an accepted switch immediately. Saving the change is asynchronous and best effort.

## Read manager state

Observe the manager’s process-wide `state` flow. Collectors can skip intermediate states. Read the current snapshot when deciding what to show. Admission can already have changed when a callback runs.

| State | What the app can do |
| --- | --- |
| `NoModule` | Request initial opening. Another caller may be reading settings. |
| `Opening` | Show progress through previous cleanup or startup. Exit can interrupt either. |
| `Running` | Render the mode and its controls. Check `status` for streaming, consumers and errors. |
| `Unresponsive` | Indicate stalled control. Treat `lastStatus` as history. Stop and recovery can still be forwarded. |
| `Failed` | Show `messageResource` or generic failure text. Offer restart or a switch. |
| `Closing` | Apply the host’s Exit UI while the manager waits. Commands and new openings are ignored. |
| `Closed` | No instance is current. Wait for a fresh app entry. |

`State.instanceId` is non-null only in `Running`, `Unresponsive` and `Failed`. Use `isClosingOrClosed` to recognize either Exit state. The [control heartbeat](module-contract-and-manager.md#report-progress-and-failure) says nothing about capture or network readiness. An operation error can leave a running mode usable. Terminal failure closes admission and persists through cleanup. An opening can go directly to `Failed`, even after a status was applied.

If [Service startup](module-contract-and-manager.md#start-the-controller) fails, call `restartModule` from foreground UI with the failed instance’s ID. This opens a new instance. There is no automatic retry.

## Place module content

Call `InstanceContent(instanceId, fallback, layout)`. Use the supplied [Ui](../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt) only inside the layout composition. A missing controller, stale identity or closed admission selects the fallback when the function runs. Collection is active from `STARTED`. Content can stay visible while collection is paused. Visible controls cannot establish current admission.

1. Place each section once. Use `Overview`, `SettingsSearch` and `Settings` as placement hints and preserve list order within a placement. Section IDs must be unique within the instance and stable across updates and pane changes. Place `CaptureActionButton` separately.
2. Wrap sections in each pane with `StreamingModule.Ui.ModalHost.Provide`. Reading `ModalHost.current` without a provider throws. Moving a section changes its host.
3. For `Modal`, draw the title and choose a dialog or sheet. Keep drafts and scroll state that must survive a switch in the caller. For `ContentDialog`, always use a dialog and let the content draw its surface.
4. Give modal content bounded height. The module owns padding, scrolling, visibility and dismissal handling. Removing content does not trigger a dismissal request.

## Exit the app

Exit targets the whole app at delivery. Even a delayed Exit after a switch or fresh entry cancels a pending opening and requests shutdown of the current instance, if any. Call `exit()` on Main even when no mode is open. The accepting call returns `true` without waiting for cleanup. The host owns UI and task changes. Further calls return `false` until fresh entry and never extend the wait.

The manager publishes `Closed` before returning if there is no current instance, it has received the cleanup result or it has reached the [cleanup deadline](module-contract-and-manager.md#close-and-replace-an-instance). Otherwise it publishes `Closing`, then `Closed` when it observes the result or deadline.

For example, Android may deliver an [Exit action](notifications.md#notification-actions) from mode A after mode B starts. The manager requests shutdown of B. A retained Stop for A cannot stop B. The host handles task removal independently of media cleanup.

## Return after Exit

On a fresh app entry call `enterApp()` on Main. It changes `Closed` to `NoModule` without starting a Service. This lets the process reopen without making any Activity the owner. Recreation and resume alone must leave `Closed` alone. An entry during `Closing` has no effect and may require another launch. Settings reads from before Exit stay superseded after re-entry.

After `enterApp()`, [request the initial module](#open-the-initial-module) if the manager is in `NoModule`. A resumed host can also retry a failed settings read in that state. The manager retains its process choice across Exit, even if Exit interrupted the opening.
