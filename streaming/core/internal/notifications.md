# Streaming notifications and actions

[Maintainer guide](README.md) · [Foreground Service](foreground-service.md) · [Runtime permissions](runtime-permissions.md)

The app supplies one [StreamingModuleNotifications](../src/main/kotlin/io/screenstream/core/module/StreamingModuleNotifications.kt) provider for the process. Its methods can run on any thread. The Service owns the foreground notification. The manager and controller can each present an error.

## Reserve channels and IDs

Create each channel before use on API 26+, using the ID and initial importance from `Channel`. Use `Streaming` for foreground content and `Error` for problems.

1. Reserve a stable positive foreground notification ID for each [Service component](app-integration.md#register-a-mode).
2. Reserve `NOTIFICATION_ID_MODULE_ERROR` (1000) for the manager.
3. Give each controller error a positive ID distinct from foreground IDs, the manager’s ID and any other ID that can be in use at the same time.

## Foreground presentation

Implement `buildForeground(action)` with a small icon, priority `PRIORITY_LOW` or higher and the supplied action’s unchanged `pendingIntent`. Build even when notification delivery is blocked. The Service uses the same notification ID throughout the opening.

| Phase | Action to show |
| --- | --- |
| Waiting or preparing capture | `ForegroundAction.Exit` |
| Confirmed capture | `ForegroundAction.StopStream` for that attempt |
| Attempt cleanup | Exit if the controller restores it while admission is open |
| Return to waiting | Exit |

The Service handles [promotion, type checks and failures](foreground-service.md#promotion-and-type-checks). Content changes alone leave the foreground types unchanged. Building content can fail or lose admission before posting. A call to the provider gives no assurance of visibility.

## Notification actions

The Service supplies immutable Exit and Stop actions from [StreamingModuleActionReceiver](../src/main/kotlin/io/screenstream/core/manager/StreamingModuleActionReceiver.kt). For Stop and recovery, the receiver decodes the target and the manager checks admission. The controller checks the attempt or error again before acting.

1. **[Exit](module-lifecycle.md#exit-the-app)** uses `exitAction(context)` and applies to the whole app at delivery, even after replacement. The receiver ignores Exit with data. The host owns UI and task changes.
2. **Stop** uses `stopAction(context, attempt)`. The manager forwards it with `fromNotification = true` when eligible.
3. **Recovery** uses `recoveryAction(context, instanceId, errorToken)`. Supply a token for the current error episode. The controller validates it when handling [stream commands](module-lifecycle.md#route-stream-commands).

### Validate and test delivery

The [receiver declaration](../src/main/AndroidManifest.xml) is non-exported. The factories create explicit immutable broadcast actions. Stop and recovery use distinct URI authorities. Each target includes the module ID, launch UUID and either an attempt UUID or an error token. Reusing the same live target can yield an equal `PendingIntent`. Changing the target must preserve the earlier action’s identity.

Decoding a Stop or recovery target requires the expected scheme and authority, exactly three path segments, a nonblank mode ID, two valid UUIDs and no query or fragment. Rebuilding the URI and checking equality rejects alternate spellings that would parse to the same values. Ignore missing, malformed and noncanonical targets and unknown actions. [Test both a valid encoded module ID and malformed variants](../src/test/kotlin/io/screenstream/core/manager/StreamingModuleActionReceiverTest.kt).

Compare [synchronous Stop and queued recovery](../src/test/kotlin/io/screenstream/core/manager/StreamingModuleCommandTest.kt) when a transition starts between calls.
Stop can arrive before its matching status. Check launch identity independently of the reported attempt.

Keep all three actions from A. Switch to B. Deliver A’s Stop and recovery first and check that B receives neither. Deliver Exit last and check that B loses admission.
Repeat after [fresh entry](module-lifecycle.md#return-after-exit). An old Exit can close the new entry before any module opens. The receiver calls `exit()` without looking up an instance. Delivery and the end of the [cleanup wait](module-lifecycle.md#close-and-replace-an-instance) are separate events.

## Clear errors at process startup

The [app provider](../../../app/src/main/kotlin/info/dvkr/screenstream/notification/StreamingModuleNotificationsImpl.kt) owns this step during [process setup](app-integration.md#configure-the-process). The manager coordinates slot 1000 only. Its first cancellation cannot clear the two mode-owned cards.

At each new ScreenStream process startup, clear error notifications 1000 (Core), 310 (RTSP) and 210 (WebRTC) before controllers publish. These notifications describe instances of the previous process. Any recovery action belongs to that process. Activity recreation alone must leave current errors intact.

Use `updateError(notificationId, null)` for each cancellation. Always attempt cancellation, including when posting is disabled.

The app provider temporarily duplicates the RTSP and WebRTC error IDs. When either mode switches to Core-managed error notifications, remove that mode’s ID and startup cancellation from the provider.

## Error presentation

The manager requests `ErrorContent.ModuleProblem` for the current instance. If the message resource is null, supply generic module problem text.

1. For one instance, an operation error in `Running` and a stale heartbeat in `Unresponsive` share one warning episode. Both `Status.Error.Hidden` and `Status.Error.Visible` count. Changing the card presentation or details, moving between those conditions or enabling delivery again does not trigger a second attempt.
2. Terminal failure has its own target keyed by instance and message resource. It gets a separate attempt, even with the same generic text. The manager can supply a message resource after a [status has been applied](module-lifecycle.md#report-progress-and-failure).
3. Returning to responsive control without an error, replacing the mode or exiting requests cancellation. The manager attempts the first target it observes and each subsequent change once, including cancellation.

The controller can independently request `ErrorContent.Text` with an optional recovery action. Choose text safe to show on the lock screen and during screen sharing. The controller clears its own error when the episode ends or the instance shuts down. Both notifications can be visible together.

### Reentrant updates

After each publication, the [manager coordinator](../src/main/kotlin/io/screenstream/core/manager/ModuleErrorNotificationCoordinator.kt) reads the latest state from the manager’s flow.
It records the target before calling the provider. A provider exception leaves that attempt recorded.

If a provider calls Exit during a warning and the manager accepts it, the nested reconciliation returns immediately. The outer call reads the latest state after the provider returns and can clear the warning. Intermediate states may be skipped. Check [provider call order](../src/test/kotlin/io/screenstream/core/manager/ModuleErrorNotificationCoordinatorTest.kt) against the latest observed target.

## Delivery and permissions

Implement `areNotificationsEnabled(channel)` using the app permission, app-wide enablement and channel importance where applicable. [Runtime notification access](runtime-permissions.md#permission-meanings) checks only the first two. Return a resolvable `channelSettingsIntent` for channel settings on API 26+ or app details on earlier versions, or null when no destination is available.

From API 33, a notification permission change can trigger a [foreground refresh](foreground-service.md#permission-refresh). A channel setting change alone does not trigger it.

[Android notification permission](https://developer.android.com/develop/ui/compose/notifications/notification-permission) affects visibility separately from foreground-service eligibility. Keep in-app controls usable when notifications are hidden.
