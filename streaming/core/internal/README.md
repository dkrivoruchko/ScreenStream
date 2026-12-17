# Maintaining Streaming Core

Follow a launch from the process manager to the Service and controller. If an old callback changes a new launch, first identify the owner it should still be able to reach.

Start with [module and stream lifetimes](../README.md#module-and-stream-lifetimes) and [host setup](../docs/usage.md#configure-the-process).

## Find the owner of a change

1. **Opening never finishes?** Follow the [manager](01-manager.md) from [selection](01-manager.md#claim-an-opening) through the [first status check](01-manager.md#apply-status-and-failure). Compare the time of the Main check with the deadline in [LaunchRecord](../src/main/kotlin/io/screenstream/core/manager/StreamingModuleManagerImpl.kt).
2. **Stop remains visible?** Check the [Service’s foreground owner](02-service.md#reserve-and-release-capture-foreground). In [StreamingModuleService](../src/main/kotlin/io/screenstream/core/module/StreamingModuleService.kt), distinguish a rejected update, a provider failure and a refresh of cached content.
3. **An old notification affects a new launch?** Compare [action targets](03-notifications.md) in [StreamingModuleActionReceiver](../src/main/kotlin/io/screenstream/core/manager/StreamingModuleActionReceiver.kt). Repeat delivery across a switch with the same pending actions.
4. **Consent launches twice or stays pending?** Trace the [request key](04-capture.md#submit-once) through [ScreenCaptureConsentHost](../src/main/kotlin/io/screenstream/core/compose/ScreenCaptureConsentHost.kt) and its restored launcher. If the next request is busy, check the [creation guard](04-capture.md#guard-projection-creation).
5. **Permission UI stays open?** Inspect the saved [request phase](05-permissions.md#restore-one-request) in [RuntimePermissionHost](../src/main/kotlin/io/screenstream/core/compose/RuntimePermissionHost.kt). Compare a return from settings with a system result still in flight.
6. **Which check can expose the regression?** [Choose a check](06-testing.md#choose-a-check) by the outcome that would distinguish the two histories. Record [what actually ran](06-testing.md#inspect-results).

## Execution and ownership

### Follow one opening

1. The process owns the manager, settings store and capture coordinator. A fresh entry can [reopen the app in the same process after Exit](01-manager.md#exit-and-fresh-entry). An Activity can disappear while a launch continues.
2. The manager claims an opening and waits for any previous instance within its existing deadline. It allocates a launch identity before asking Android to start the Service. The Service requests [waiting foreground](02-service.md#start-in-waiting-foreground) before creating the controller. The first applied status settles startup.
3. One controller can accept several successive capture attempts. Follow one attempt from [consent](04-capture.md) through foreground preparation, projection creation and handoff. Keep the attempt identity through cleanup. A recovery token identifies a particular error episode within the launch.
4. Replacement closes admission. Follow the old controller’s [cleanup](01-manager.md#wait-for-cleanup) separately from the new launch. The old Service can still host that controller after the manager has stopped waiting.

### Where work can reenter

Main runs transitions, applies reports, publishes state and handles Service delivery. A provider, a collector or a controller can call back synchronously. Install the transition or reserve ownership before calling out. Recheck the exact launch, request or attempt before committing dependent work.

A failure report on a worker can revoke admission and request shutdown immediately. The manager waits for controller cleanup on `Dispatchers.Default`. Projection creation blocks its caller’s worker. The [settings store](../src/main/kotlin/io/screenstream/core/settings/StreamingSettingsStore.kt) uses a separate dispatcher, by default `Dispatchers.IO`. None of these operations depends on the Activity collecting state.

## Check the public API

Read [StreamingKoinModule](../src/main/kotlin/io/screenstream/core/StreamingKoinModule.kt) alongside [the module build](../build.gradle.kts) and the [receiver declaration](../src/main/AndroidManifest.xml). Follow the same process bindings from the app’s public interfaces to the concrete manager used by the Service and the capture coordinator used by the consent host. See [registration](01-manager.md#register-the-modes).

Compile changed public examples in a separate Kotlin consumer. Module tests can reach internal declarations. Check the actual app graph and merged manifest separately, including resolution of the same singleton through each binding. Use the [Core graph test](../src/test/kotlin/io/screenstream/core/StreamingKoinModuleTest.kt) to isolate registration. A fixture supplying its own manager or coordinator cannot verify production bindings.
