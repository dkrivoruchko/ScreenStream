# Maintaining Streaming Core

When tracing a callback, identify its owner first. A Service, controller or capture attempt can outlive the screen that started it.

Start with [module and stream lifetimes](../README.md#module-and-stream-lifetimes) and [host setup](app-integration.md#configure-the-process).

## Find the owner of a change

1. **Mode missing or in the wrong pane?** Check [registration and bindings](app-integration.md#register-a-mode) and [UI placement](app-integration.md#place-module-content).
2. **Opening never finishes?** Follow the [manager](module-lifecycle.md) from [selection](module-lifecycle.md#open-the-initial-module) through the [first status check](module-lifecycle.md#report-progress-and-failure). Compare the time of the Main check with the deadline in [LaunchRecord](../src/main/kotlin/io/screenstream/core/manager/StreamingModuleManagerImpl.kt).
3. **Stop remains visible?** Check the [Service’s foreground owner](foreground-service.md#reserve-and-release-capture-foreground). In [StreamingModuleService](../src/main/kotlin/io/screenstream/core/module/StreamingModuleService.kt), distinguish a rejected update, a provider failure and a refresh of cached content.
4. **An old notification affects a new launch?** Compare [action targets](notifications.md#notification-actions) in [StreamingModuleActionReceiver](../src/main/kotlin/io/screenstream/core/manager/StreamingModuleActionReceiver.kt). Repeat delivery across a switch with the same pending actions.
5. **Consent launches twice or stays pending?** Trace the [request key](screen-capture.md#submit-once) through [ScreenCaptureConsentHost](../src/main/kotlin/io/screenstream/core/compose/ScreenCaptureConsentHost.kt) and its restored launcher. If the next request is busy, check the [creation guard](screen-capture.md#guard-projection-creation).
6. **Permission UI stays open?** Inspect the saved [request phase](runtime-permissions.md#restore-one-request) in [RuntimePermissionHost](../src/main/kotlin/io/screenstream/core/compose/RuntimePermissionHost.kt). Compare a return from settings with a system result still in flight.
7. **Missing or stale addresses?** Check [filtering, network evidence and scan timing](network-addresses.md) before tracing the mode’s listeners.
8. **Which check can expose the regression?** [Choose a check](testing.md#choose-a-check) that distinguishes the expected behavior from the suspected failure. Record [what actually ran](testing.md#inspect-results).

## Execution and ownership

### Follow one opening

1. The process owns the manager, settings store and capture coordinator. A fresh entry can [reopen the app in the same process after Exit](module-lifecycle.md#return-after-exit). An Activity can disappear while a launch continues.
2. The manager claims an opening and waits for any previous instance within its existing deadline. It allocates a launch identity before asking Android to start the Service. The Service requests [waiting foreground](foreground-service.md#start-in-waiting-foreground) before creating the controller. The first applied status settles startup.
3. One controller can accept several successive capture attempts. Follow one attempt from [consent](screen-capture.md) through foreground preparation, projection creation and handoff. Keep the attempt identity through cleanup. A recovery token identifies a particular error episode within the launch.
4. Replacement closes admission. Follow the old controller’s [cleanup](module-lifecycle.md#close-and-replace-an-instance) separately from the new launch. The old Service can still host that controller after the manager has stopped waiting.

### Where work can reenter

Main runs transitions, applies reports, publishes state and handles Service delivery. A provider, a collector or a controller can call back synchronously. Install the transition or reserve ownership before calling out. Recheck the exact launch, request or attempt before committing dependent work.

A failure report on a worker can revoke admission and request shutdown immediately. The manager waits for controller cleanup on `Dispatchers.Default`. Projection creation blocks its caller’s worker. The [settings store](../src/main/kotlin/io/screenstream/core/settings/StreamingSettingsStore.kt) uses a separate dispatcher, by default `Dispatchers.IO`. None of these operations depends on the Activity collecting state.
