# ScreenStream Core

`:streaming:core` coordinates ScreenStream’s streaming modes in one Android process.
The app registers modes, places their Compose UI and supplies notifications.
Core allows at most one module instance to accept new work. Each mode owns its controller, capture resources, network connections and cleanup.

## Module and stream lifetimes

1. **Process.** The app shares one [StreamingModuleManager](src/main/kotlin/io/screenstream/core/StreamingModuleManager.kt) across Activities, Services and notification actions. Both the manager and its current choice survive Activity recreation.
2. **Module instance.** Each opening of a mode gets a new `InstanceId`. The Service requests foreground status before creating the controller. The controller reports progress even while capture is idle.
3. **Capture attempt.** Each Start accepted by the mode gets a new `CaptureAttemptId`. Capture requires consent, foreground preparation and a projection. After Stop and successful cleanup, the same instance can start another stream.

Switching modes, restarting, exiting or reporting a terminal failure closes the instance to new work.
The [manager’s wait for cleanup](internal/module-lifecycle.md#close-and-replace-an-instance) can end while the old controller is still releasing resources.

## Where to start

| Change | Entry points |
| --- | --- |
| App startup or mode UI | [Process setup](internal/app-integration.md#configure-the-process), [Activity hosts](internal/app-integration.md#mount-the-activity-hosts) and [UI placement](internal/app-integration.md#place-module-content) |
| Selection, restart or Exit | [Initial selection](internal/module-lifecycle.md#open-the-initial-module), [manager state](internal/module-lifecycle.md#read-manager-state), [switch or restart](internal/module-lifecycle.md#switch-or-restart-a-module) and [Exit](internal/module-lifecycle.md#exit-the-app) |
| Mode controller or Service | [Controller contract](internal/module-lifecycle.md) and [foreground ownership](internal/foreground-service.md) |
| Notification actions and errors | [Notification provider](internal/notifications.md#reserve-channels-and-ids) and [action routing](internal/notifications.md#notification-actions) |
| Permission prompts or screen sharing | [Runtime permissions](internal/runtime-permissions.md) and [capture consent and projection handoff](internal/screen-capture.md) |
| Local addresses | [Network address discovery, filtering and timing](internal/network-addresses.md). Each mode decides when its listeners are ready. |

Before changing Core, use the [maintainer guide](internal/README.md) to trace ownership and [choose a check](internal/testing.md#choose-a-check).
The [transition tests](src/test/kotlin/io/screenstream/core/manager/StreamingModuleTransitionTest.kt) verify that a delayed Stop leaves a replacement running while a delayed Exit closes it.
Use the [packaged app checks](internal/testing.md#interactive-checks-in-the-packaged-app) for Android prompts, notifications and capture.
