# How ScreenStream connects the app to Core

[Maintainer guide](README.md) · [Module lifecycle](module-lifecycle.md) · [Verification](testing.md)

The app assembles the modes available in each build, supplies process dependencies and places the selected mode’s UI.
The process manager survives Activity recreation and admits work from at most one instance at a time. The mode owns the contents of its sections and its capture controls.

## Configure the process

[ScreenStreamApp](../../../app/src/main/kotlin/info/dvkr/screenstream/ScreenStreamApp.kt) starts Koin with the application context.
Its default configuration includes [StreamingKoinModule](../src/main/kotlin/io/screenstream/core/StreamingKoinModule.kt), which scans the manager, capture and settings packages.
Keep this global context for the process lifetime. Compose, Services and the notification receiver must resolve the same manager.

1. Supply one [notification provider](../../../app/src/main/kotlin/info/dvkr/screenstream/notification/StreamingModuleNotificationsImpl.kt), one [consent observer](screen-capture.md#consent-observations) and a `Logger` factory taking one `Any` owner. The provider [clears errors from the previous process](notifications.md#clear-errors-at-process-startup) before controllers publish.
2. Register all modes before resolving the manager. Each definition needs a distinct primary Koin key. The app allows shared `StreamingModule` aliases during initial registration, then disables overrides. If overrides are disabled during registration, give shared aliases distinct qualifiers.
3. Keep the Koin compiler plugin and direct annotation dependency in modules declaring annotated definitions or assembling the graph. See the [app build](../../../app/build.gradle.kts) and [Core build](../build.gradle.kts). Both depend directly on `:shared`. If configuration labels change, keep `default` for Core.

## Register a mode

The [manager](../src/main/kotlin/io/screenstream/core/manager/StreamingModuleManagerImpl.kt) validates the catalog at construction.
It exposes an unmodifiable snapshot through `modules`. Later registrations cannot change it. Keep every descriptor property constant.

1. Register at least one [StreamingModule](../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt). Give each mode a unique nonblank `Id`, a distinct priority and a `Description` with its icon and localized chooser and detail resources. The highest priority comes first and determines the [fallback](module-lifecycle.md#open-the-initial-module). Equal priorities fail registration so binding order cannot decide the fallback.
2. Declare the concrete [Service](foreground-service.md) in the merged manifest, in the manager’s process, with `android:exported="false"`. Declare `specialUse` and `mediaProjection`, adding `microphone` when used. Include `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE`, `FOREGROUND_SERVICE` and the [applicable type permissions](https://developer.android.com/develop/background-work/services/fgs/service-types).
3. Assign a stable positive `ForegroundSlot(id)` per Service component. Modes sharing a component share its slot. Different components need distinct slots because their lifetimes can overlap. Reserve 1000 for the manager and [allocate controller error IDs separately](notifications.md#reserve-channels-and-ids).
4. Verify the [runtime permissions](runtime-permissions.md#permission-meanings) requested by the app and modes in the merged manifest. [Core’s manifest](../src/main/AndroidManifest.xml) contributes the non-exported notification action receiver.

## Mount the Activity hosts

[SingleActivity](../../../app/src/main/kotlin/info/dvkr/screenstream/SingleActivity.kt) mounts both hosts once at the Activity root so requests can outlive a mode screen.
Use the Activity’s lifecycle and its own result registry so the recreated host can receive pending results.

1. Load [rationale history](runtime-permissions.md#rationale-history-and-settings) before composing `RuntimePermissionHost` and persist changes by Android permission name. The host supplies `LocalRuntimePermissions` to the app UI.
2. Keep [ScreenCaptureConsentHost](screen-capture.md#host-and-request-ownership) mounted separately for screen sharing. It has its own launcher and request identity.

## Place module content

[AppScreen](../../../app/src/main/kotlin/info/dvkr/screenstream/ui/home/AppScreen.kt) uses [manager state](module-lifecycle.md#read-manager-state) to select the current instance.
Use the [module UI](../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt) supplied by `InstanceContent(instanceId, fallback, layout)` only inside the layout composition.

The manager keys composition by launch ID and collects controller changes from `STARTED`. On each execution a missing controller, stale instance ID or closed admission selects the fallback.
While collection is paused, controls can remain visible after the instance stops accepting commands.

1. The [app panes](../../../app/src/main/kotlin/info/dvkr/screenstream/ui/home/ModulePanes.kt) place each section once, preserving order within each role. Use `Overview`, `SettingsSearch` and `Settings` as placement hints. Keep section IDs unique within the instance and stable across updates and pane changes.
2. Place `CaptureActionButton` separately. Pass `allowStart = false` while unresponsive. The mode disables Start, prevents its dispatch and preserves Stop and busy feedback.
3. Use `StreamingModule.Ui.ModalHost.Provide` in each pane. Reading `ModalHost.current` without it throws. A moved section uses its destination host.
4. For `Modal`, the app draws the heading and chooses a dialog or sheet. For `ContentDialog`, always use a dialog and let the content draw its surface. Bound the content height. The mode owns padding, scrolling, visibility, dismissal and state that must survive a presentation change. Removing content sends no dismissal request.

### Background activity hint

The [app](../../../app/src/main/kotlin/info/dvkr/screenstream/ui/home/BackgroundHint.kt) places at most one background activity card in the primary pane, before any mode sections. It checks `ActivityManager.isBackgroundRestricted()` from API 28 on entry, resume and changes of instance or state kind. A confirmed restriction takes priority, even before capture. The check never blocks Start.

1. For [Failed and Unresponsive](module-lifecycle.md#read-manager-state), show a warning with one restart action even without the controller UI. Prefer the mode’s message, then `Failed.messageResource` when applicable, then generic failure text. Use it as the heading or as detail below a confirmed restriction. A failure alone does not establish the cause.
2. In `Running` with controller UI, keep operation errors separate. Without a confirmed restriction, show an optional tip for supported brands when both `captureAttempt` and `error` are null. Match `Build.BRAND` case-insensitively. The brand selects advice only and does not establish a restriction.
3. Offer Open settings on a tip only when app details are a useful starting point. Only Close saves `vendorTipDismissed` in [AppSettings](../../../app/src/main/kotlin/info/dvkr/screenstream/settings/AppSettings.kt) across all modes. Opening app settings leaves it unchanged. Warnings remain visible regardless of this flag.

## Check the bindings and layout

1. The [Core graph test](../src/test/kotlin/io/screenstream/core/StreamingKoinModuleTest.kt) checks that public and concrete bindings resolve to the same manager and capture coordinator. A fixture supplying either owner itself cannot verify that binding. Check the actual app graph and merged manifest separately. Compile any changed public examples in a separate Kotlin consumer because module tests can reach internal declarations.
2. In [selection tests](../src/test/kotlin/io/screenstream/core/manager/StreamingModuleSelectionTest.kt), isolate failures. Use different priorities for a duplicate ID and different IDs for a priority collision.
3. Keep the [same composition site through revocation](../src/test/kotlin/io/screenstream/core/compose/StreamingModuleInstanceContentTest.kt). When [moving a section](../src/test/kotlin/io/screenstream/core/compose/StreamingModuleModalHostTest.kt), check which host renders a still-open modal in the destination pane.
