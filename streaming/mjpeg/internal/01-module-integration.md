# Module integration

[Internals](README.md) · [Architecture](../docs/architecture.md) · [Coordination](02-coordination.md) · [Capture lifecycle](05-capture-lifecycle.md)

This guide records MJPEG's side of Core's [Streaming Module Contract and Manager](../../core/docs/module-contract-and-manager.md): the module descriptor, the Service and controller created for each opening of the mode, the Android declarations they rely on, and what the controller reports to the manager and cleans up when the mode closes. It continues [Hosting and coordination](../docs/architecture.md#hosting-and-coordination) in the public architecture guide. Core's guarantees stay with Core.

## The pieces and their lifetimes

Core calls one opening of a mode a **module instance**, and MJPEG's work for one instance belongs to its **controller**. Use the [maintainer guide](README.md#find-the-owner-of-a-change) to find the source for each responsibility. Android starts the Service when the manager opens the mode. The Service's factory resolves the controller through Koin, and the controller creates one capture session for each accepted Start. The host app supplies Core's consent and permission hosts at the Activity root.

```mermaid
flowchart TB
    Controller -->|one per Start| Session["Capture session"]
    Session -->|consent, projection| Access["ScreenCaptureAccess"]
    Session -->|foreground type| Service
    Service -->|creates, passing ManagerHandle| Controller
    Controller -->|reports via ManagerHandle| Manager
    Manager["StreamingModuleManager"] -->|starts| Service["MJPEG Service"]
    Controller --> HTTP["HTTP delivery"]
    Controller --> Discovery["Address discovery"]
```

Arrows show who creates, calls or reports to whom. [Capture lifecycle](05-capture-lifecycle.md) describes how captured JPEGs go directly from the capture session to HTTP delivery.

## Registration

The [descriptor](../src/main/kotlin/io/screenstream/mjpeg/MjpegStreamingModule.kt) supplies the registration details for Core.

- the stable module ID `MJPEG`
- priority 40
- the mode's name, description and details resources
- the Service class
- foreground notification slot 400.

It is a process singleton and creates no controller, listener or capture resource. Core can open MJPEG as the [initial module](../../core/docs/usage.md#open-the-initial-module) or on a [switch or restart](../../core/docs/usage.md#switch-or-restart-a-module). Capture waits for a separate Start.

## The original Service and controller

`MjpegStreamingModuleService` extends Core's `StreamingModuleService`. Core's base class owns the Android lifecycle, the foreground phases and the foreground bookkeeping for each capture attempt. MJPEG adds only the controller factory: `createController(managerHandle)` resolves the controller from Koin with that exact `StreamingModule.Controller.ManagerHandle` and the Service instance itself.

The controller keeps both for its whole lifetime and takes its instance ID from the handle. Every later effect of the instance targets these **original owners**: status and failure reports, foreground changes, capture-notification updates and the final Service stop. A delayed report or cleanup step from an old instance therefore cannot reach a replacement. Use the retained references. Never look up the "current" Service or handle at the time of the effect.

Construction is inert. The controller creates its coroutine scope, screen-off observer and screen state, and reads the initial local-network grant. It does no other work until the manager calls `startModule()`. That call checks `managerHandle.isAdmitted()`. If admission has closed, the controller goes straight to shutdown. Otherwise the event loop starts and subscribes to settings, discovery and HTTP state. The loop also ends, and requests shutdown, when the manager revokes admission.

The [MJPEG Koin module](../src/main/kotlin/io/screenstream/mjpeg/MjpegKoinModule.kt) uses the repository's annotation-based configuration with component scanning.

- **Controller.** A factory whose handle and Service are injected parameters.
- **HTTP delivery and address discovery.** Also factories, so each controller receives its own and never shares listeners or discovery with a previous instance.
- **Settings store.** A singleton.

The host app supplies Core's providers and Activity hosts, as the [Core integration guide](../../core/docs/usage.md#configure-the-process) describes. It also supplies a `StreamingSessionAnalyticsFactory`. When changing DI, keep the exact injected parameters and these per-instance scopes. See the [graph test](../src/test/kotlin/io/screenstream/mjpeg/MjpegKoinModuleTest.kt) for the lifetime checks.

The controller's UI supplies MJPEG's sections and capture button to the host layout. Keep section IDs stable when settings are filtered or panes change. The host moves each section with its composition, while MJPEG owns editor drafts, permission actions and capture commands. Folded settings and QR dialogs use the pane bounds supplied by the host.

## Android declarations

The [MJPEG manifest](../src/main/AndroidManifest.xml) declares the Service as not exported, with foreground service types `specialUse|mediaProjection` and a special-use subtype that explains the local HTTP server. Its permissions support networking, foreground hosting and screen wake control.

- **Networking:** `INTERNET` for the listeners, `ACCESS_NETWORK_STATE` for address discovery and `ACCESS_LOCAL_NETWORK` for Android's local-network permission.
- **Foreground hosting:** `FOREGROUND_SERVICE`, with `FOREGROUND_SERVICE_SPECIAL_USE` for the waiting phase and `FOREGROUND_SERVICE_MEDIA_PROJECTION` for capture.
- **Keep screen awake:** `WAKE_LOCK` for the optional screen wake lock.

MJPEG declares no broadcast receiver. Notification actions travel through Core's `StreamingModuleActionReceiver` ([notification actions](../../core/docs/notifications.md#notification-actions)), and the screen-off receiver is registered at run time. Preserve these declarations when changing integration.

| MJPEG need | How it uses the shared boundary |
| --- | --- |
| Keep the HTTP server available while the mode is open | Core requests waiting foreground for the admitted Service before creating the controller. It uses `specialUse` on API 34+ and untyped foreground on API 24–33. During capture cleanup, MJPEG asks Core to restore waiting foreground after the required media, consumer and Core settlements succeed. Core restores it while instance and foreground admission remain open. |
| Capture the screen | During consent, the attempt asks the original Service to enter capture foreground with `requiresMicrophoneType = false`. The Service applies `mediaProjection` on API 29+ without `microphone`. |
| Decide which listeners may open and whether Start is ready | The controller reads `RuntimePermission.LocalNetwork.isGranted(service)` and each address's permission requirement. See [local-network permission](02-coordination.md#lan-permission-ui-and-grant-checks). |
| Offer a permission request | The address row uses the app-provided `LocalRuntimePermissions`. The Activity host owns the explanation, the launcher and request completion. |
| Keep the screen awake when the user asks | The capture session holds an optional screen wake lock. Its failures are logged and never affect capture or cleanup results. |
| Stop on screen off when the user asks | The controller registers a receiver for `ACTION_SCREEN_OFF` only while an attempt needs it. |

Core owns [foreground admission](../../core/docs/module-contract-and-manager.md#manage-capture-foreground) and [notification content](../../core/docs/notifications.md#foreground-presentation). Its consent and permission hosts live at the Activity root, outside MJPEG's screen, so an admitted request keeps its host after navigation removes the screen that started it. Core manages the permission explanation and local rationale history. The app [persists history updates](../../core/docs/runtime-permissions.md#rationale-history-and-settings). Core's [Screen Capture Access](../../core/docs/screen-capture.md) and [Runtime Permissions](../../core/docs/runtime-permissions.md) define the reusable boundary.

## Capture handoff and readiness

[MjpegSessionAnalytics](../src/main/kotlin/io/screenstream/mjpeg/MjpegSessionAnalytics.kt) observes consent, startup, active consumers and the end of the media stop attempt for each capture. The controller and capture session retain responsibility for admission, media and cleanup.

Each accepted Start creates one **capture attempt**, identified by a `StreamingModule.CaptureAttemptId`. The controller retains the attempt before it can acquire any resource ([attempt admission](05-capture-lifecycle.md#attempt-admission-and-ownership)).

- **Consent.** The attempt passes Core its own Job and a foreground-preparation callback bound to the original Service. Core decides between saved consent and a fresh Android prompt ([consent reuse](../../core/docs/screen-capture.md#reuse-and-invalidation)).
- **Projection.** MJPEG acquires the projection with `retryAfterRecentForegroundPreparation = false`, so it never asks Core for that optional retry.

MJPEG owns the returned `MediaProjection` until Capture Engine session creation succeeds, and it settles Core's projection guard right after the handoff and again during cleanup. [Capture lifecycle](05-capture-lifecycle.md) owns the full sequence and its failure rules.

Core's `Running` state describes control progress only. The MJPEG controller checks three additional conditions before admitting Start.

- accepted settings
- current discovery and permission evidence
- a matching listening server.

[Start readiness](02-coordination.md#discovery-plan-and-start-readiness) defines the check.

## Reports to the manager

The controller uses its original handle for all reports.

- **Heartbeat.** When the event loop runs normally, it calls `reportStatus(status, uptime)` about once a second, including while capture is idle. It also reports at once when the status changes. Only the running loop reports, so a stalled loop shows up as `Unresponsive` in Core's health ([instance health](../../core/docs/module-contract-and-manager.md#report-progress-and-failure)).
- **Capture summary.** Three status fields describe capture and consumer presence. Streaming requires an attempt.
  - `isStreaming` is the processed confirmed-capture state of the attempt whose cleanup is pending.
  - `hasConsumer` is true when HTTP's latest sample contains an Active client row, including any grace period. [Client rows](07-http-delivery.md#client-rows) defines when grace applies.
  - `captureAttempt` names the retained attempt until successful cleanup is processed. Failed cleanup reports terminal failure and begins shutdown before the loop can publish another capture summary.
- **Operation error.** A retained failure produces `Status.Error`. An invalid startup request has a specific message when the controller is idle with an available listener. Other retained failures use the generic error. The technical cause is logged with a stage tag. A retained failure always takes precedence. Only when no failure is retained does a Stop whose cleanup has not finished after three seconds produce an error with the localized "Still stopping the stream…" text. [Native state projection](02-coordination.md#statistics-and-native-state-projection) defines when each error clears.
- **Terminal failure.** Call `reportTerminalFailure()` for these failures. Core can request shutdown synchronously during the call.
  - capture cleanup fails
  - HTTP publishes a fatal cause
  - discovery stops or fails while the mode is open
  - the settings subscription fails
  - the controller itself fails.

  Loss of admission alone ends the instance without a new controller failure report.

Core's manager owns freshness, the canonical manager state and bounded transition waits, and chooses the generic warning or failure from these reports. The host notification provider and the app screen present it ([error presentation](../../core/docs/notifications.md#error-presentation)). Users can correct invalid image settings and start again when the instance stays open. A terminal failure requires **Restart mode**.

On [Service destruction](../../core/docs/module-contract-and-manager.md#handle-service-destruction), Core clears foreground ownership before the optional `onServiceDestroyed()` hook. It then reports terminal failure and requests shutdown of the original controller. Unexpected destruction can fail a live instance. The manager ignores the report once shutdown has begun.

## Cleanup obligations

`awaitCleanup()` returns the combined outcome of the controller’s cleanup obligations.

- exact JPEG consumer completion and the media-stop result of the last capture attempt, with that attempt's Core and foreground settlements
- HTTP delivery shutdown and address-discovery closure, both started independently of capture cleanup
- screen-off receiver cleanup
- every job in the controller's scope, including the capture coroutine and the open-time PIN save described in [Coordination](02-coordination.md#effective-settings-and-saves)
- stopping the original Service and awaiting its destruction.

The outcome stays pending until every obligation settles, even after Core's bounded wait has ended and a replacement instance is running. The engine's physical resource release follows its [stop contract](../../../capture/engine/docs/usage.md#check-shutdown). [Controller shutdown](05-capture-lifecycle.md#controller-shutdown-and-complete-module-cleanup) defines the order.

The cleanup coroutine is created lazily and started by the shutdown request. Awaiting a lazily started coroutine also starts it ([`async`](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/async.html)). A caller that awaited cleanup before requesting shutdown would therefore begin cleanup while admission was still open. Core's manager requests shutdown before it waits, as its [closing sequence](../../core/docs/module-contract-and-manager.md#close-and-replace-an-instance) shows. Keep that order in any new caller.

## Check integration

Review the manifest and the [module registration](#registration) together. A graph supplied by the library test host can establish which collaborators MJPEG resolves. Check the packaged app separately for process startup, permissions and the actual notification host. See [Testing MJPEG](10-testing.md#choose-a-check).
