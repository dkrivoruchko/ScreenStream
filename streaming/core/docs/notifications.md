# Provide streaming notifications

The app supplies one [StreamingModuleNotifications](../src/main/kotlin/io/screenstream/core/module/StreamingModuleNotifications.kt) provider for the process. Its methods can run on any thread. The Service owns the foreground notification. The manager and controller can each present an error.

## Reserve channels and IDs

Create each channel before use on API 26+, using the ID and initial importance from `Channel`. Use `Streaming` for foreground content and `Error` for problems.

1. Reserve a stable positive foreground notification ID for each [Service component](module-contract-and-manager.md#register-a-mode).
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

The Service handles [promotion, type checks and failures](module-contract-and-manager.md#manage-capture-foreground). Content changes alone leave the foreground types unchanged. Building content can fail or lose admission before posting. A call to the provider gives no assurance of visibility.

## Notification actions

The Service supplies immutable Exit and Stop actions from [StreamingModuleActionReceiver](../src/main/kotlin/io/screenstream/core/manager/StreamingModuleActionReceiver.kt). Attach the supplied `pendingIntent` unchanged. The receiver routes each action to the manager.

1. **[Exit](../README.md#exit-the-app)** uses `exitAction(context)` and applies to the whole app at delivery, even after replacement. The receiver ignores Exit with data. The host owns UI and task changes.
2. **Stop** uses `stopAction(context, attempt)`. The manager forwards it with `fromNotification = true` when eligible.
3. **Recovery** uses `recoveryAction(context, instanceId, errorToken)`. Supply a token for the current error episode. The controller validates it when handling [stream commands](module-contract-and-manager.md#route-stream-commands).

Only Stop and recovery use canonical target URIs. Different targets keep distinct actions. The receiver ignores missing or malformed targets for those actions, mismatched or noncanonical URIs and unknown actions.

## Clear errors at process startup

The host owns this step during [process setup](../README.md#configure-the-process).

At each new ScreenStream process startup, clear error notifications 1000 (Core), 310 (RTSP) and 210 (WebRTC) before controllers publish. These notifications describe instances of the previous process. Any recovery action belongs to that process. Activity recreation alone must leave current errors intact.

Use `updateError(notificationId, null)` for each cancellation. Always attempt cancellation, including when posting is disabled.

## Error presentation

The manager requests `ErrorContent.ModuleProblem` for the current instance. If the message resource is null, supply generic module problem text.

1. For one instance, an operation error in `Running` and a stale heartbeat in `Unresponsive` share one warning episode. Changing details, moving between those conditions or enabling delivery again does not trigger a second attempt.
2. Terminal failure gets a separate attempt, even with the same generic text. The manager can supply a message resource after a [status has been applied](module-contract-and-manager.md#report-progress-and-failure).
3. Returning to responsive control without an error, replacing the mode or exiting requests cancellation. The manager attempts the first target it observes and each subsequent change once, including cancellation. A provider exception leaves the attempt recorded.

The controller can independently request `ErrorContent.Text` with an optional recovery action. Choose text safe to show on the lock screen and during screen sharing. The controller clears its own error when the episode ends or the instance shuts down. Both notifications can be visible together.

## Delivery and permissions

Implement `areNotificationsEnabled(channel)` using the app permission, app-wide enablement and channel importance where applicable. [Runtime notification access](runtime-permissions.md#permission-meanings) checks only the first two. Return a resolvable `channelSettingsIntent` for channel settings on API 26+ or app details on earlier versions, or null when no destination is available.

From API 33, a notification permission change can prompt a best-effort repost of the latest foreground content if the Service is still admitted and the Streaming channel can deliver. A channel setting change alone does not trigger that refresh. A failed refresh leaves a later refresh possible.

[Android notification permission](https://developer.android.com/develop/ui/compose/notifications/notification-permission) affects visibility separately from foreground-service eligibility. Keep in-app controls usable when notifications are hidden.
