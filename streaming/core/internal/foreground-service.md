# Service and foreground ownership

[Maintainer guide](README.md) · [Module and stream lifetimes](../README.md#module-and-stream-lifetimes) · [Controller lifecycle](module-lifecycle.md)

[StreamingModuleService](../src/main/kotlin/io/screenstream/core/module/StreamingModuleService.kt) hosts a controller and manages the presentation in its Service component’s slot. Keep three decisions separate. The manager admits a launch. The Service admits foreground changes. A capture attempt can own the foreground presentation while its controller still has media work to finish.

## Start in waiting foreground

The manager calls `Context.startService`. The app can lose launch eligibility between a UI action and delivery.
Check the launch and component before requesting waiting foreground with Exit. Promote before calling the controller factory.

The [manager](../src/main/kotlin/io/screenstream/core/manager/StreamingModuleManagerImpl.kt) sets the [startup deadline](module-lifecycle.md#deadlines-and-report-ordering) before dispatch. A null result or thrown dispatch fails the launch without waiting for a report. On delivery, ignore stale, malformed or duplicate starts. An otherwise eligible delivery with the wrong Service class or component fails the launch. If a controller is already attached, leave it in place and fail the incoming launch.

When a start leaves the Service without a controller, a successful `stopSelfResult(startId)` closes foreground admission. If a newer start keeps the Service alive, check where the first start failed. An initial Exit build failure alone leaves admission open. A platform promotion failure or type mismatch closes it permanently. Binding returns null and starts return `START_NOT_STICKY`.

### Start the controller

The Service calls `createController` on Main only after waiting promotion returns and any required type check succeeds. Through API 33 a normal initial return alone cannot confirm foreground status.

1. Return an inert controller with the handle’s instance ID. Preserve reference equality by leaving `equals` unchanged. Start work only in `startModule` on Main. Return promptly and recheck admission before acquiring resources.
2. The manager retains the returned controller before validating its identity so shutdown can reach a mismatched controller or one returned after Exit. Publishing the installed controller to its UI flow can itself trigger shutdown. Recheck admission before calling `startModule`. Shutdown can arrive without startup.
3. Controller creation, identity validation and startup can fail. Check [failure text selection](module-lifecycle.md#deadlines-and-report-ordering) and [retry from foreground UI](module-lifecycle.md#switch-or-restart-a-module).

## Reserve and release capture foreground

The controller serializes foreground operations for each attempt. During [consent preparation](screen-capture.md#handle-the-result), recheck the attempt, instance admission and permissions on Main.
Call `enterCaptureForeground(attempt, requiresMicrophoneType)` before acquiring a projection. A grant alone cannot guarantee promotion. Android also applies [while-in-use restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) to microphone access.

### Promotion and type checks

Entry returns false for a missing handle, foreign instance or closed admission. After those checks, an existing owner makes even a repeated entry throw.
The Service reserves the attempt before building Exit and rechecks ownership and admission before promotion. Losing either prevents promotion.
A failure building Exit can leave the reservation in place. Arrange [rollback](#stop-or-roll-back-an-attempt) even if no grant arrives.

| Operation | Type check after requesting foreground |
| --- | --- |
| Initial waiting | Verify `specialUse` from API 34. Earlier requests are untyped. |
| Capture preparation | Untyped through API 28. From API 29 verify `mediaProjection`. From API 30 include `microphone` when required. |
| Restore waiting | Verify `NONE` on API 29–33 and `specialUse` from API 34. A reported `NONE` alone cannot establish foreground status. |

Check the [requested types](../src/test/kotlin/io/screenstream/core/module/ServiceForegroundTest.kt) separately from the [failure path](../src/test/kotlin/io/screenstream/core/module/ServiceForegroundFailureTest.kt). The Service checks the exact requested mask where verification applies. A failed platform call or mismatched mask closes foreground admission, reports terminal failure and requests shutdown of any attached controller. The manager catches initial waiting promotion failures during controller setup. Capture entry, content update and waiting restoration propagate failures to their callers.

### Update notification content

Capture starts with Exit content. After confirmation call `updateCaptureNotification(attempt, showStopAction = true)` to show [Stop for the attempt](notifications.md#notification-actions).
Pass false to restore Exit during cleanup. The Service posts under the same ID without another promotion. It keeps the capture types until release.

1. Before building content, check the owner, requested change and both admission decisions. If either admission check fails, skip construction. A build already in progress can throw even if admission closes during it. The exception reaches the caller. A build failure alone allows retry while eligible.
2. Before posting, check again and require a cached notification. Discard the built notification if ownership changed or the requested action is already current when posting. Only a successful post updates the cache and the tracked action. Posting failure closes admission and triggers failure and shutdown.

### Permission refresh

On API 33+ the Service tries to watch the notification permission app-op. A matching package or an unspecified package queues a refresh on Main. A channel change alone does not trigger this path.

Check the cache and admission before asking the [provider](../src/main/kotlin/io/screenstream/core/module/StreamingModuleNotifications.kt) about the Streaming channel. That call can publish a new Stop, close admission or trigger Exit. If the channel can deliver, recheck the original handle and admission, then repost the latest cached notification without rebuilding it. Watching and refreshing are best effort. A later callback can retry a [refresh](../src/test/kotlin/io/screenstream/core/module/ServiceNotificationRefreshTest.kt).

## Stop or roll back an attempt

1. To keep the instance open, call `leaveCaptureForeground` only after successful media cleanup or rollback and before another Start. Check [consent reuse](screen-capture.md#reuse-and-invalidation) separately with the media owner.
2. If required cleanup fails, capture termination remains unconfirmed. Block reuse and further attempts, report terminal failure, skip restoration of waiting foreground and continue independent cleanup.
3. During shutdown, call `closeForegroundAdmission`. It clears the refresh cache and permanently blocks new promotions and posts without changing Android’s current foreground state. After capture cleanup settles, call `stopAndAwaitDestruction()` once on the original Service.

### Release on Main

`leaveCaptureForeground` waits for Main even after caller cancellation. If the owner or admission check fails when Main runs, release never starts. Otherwise build Exit and recheck the reservation before restoring waiting foreground. A provider can release A and admit B during the outer build for A. Preserve B even if A’s build then throws.

A release build failure propagates. If the original owner and handle are still admitted, close admission, retire the owner and clear the cache before reporting failure and requesting shutdown. If closure or replacement won, the failed build adds no terminal report. Once release starts, it clears only its own ownership even if waiting restoration fails.

## Handle Service destruction

Clear foreground ownership before invoking the original controller’s optional `onServiceDestroyed` hook. The hook runs on Main and must return promptly. The `finally` path reports failure and requests shutdown for the hosted controller even when the hook throws. The manager ignores the report once shutdown has begun. Complete the destruction receipt only after those calls.

This ordering gives the controller a chance to [invalidate reuse](screen-capture.md#reuse-and-invalidation) before a failure report can synchronously reenter shutdown. Stopping the Service alone can fail a live instance even with a positive receipt. The controller still owns cleanup. Destruction also removes pending refreshes. Reentrant capture calls cannot recreate the presentation.

`stopAndAwaitDestruction` closes admission synchronously. Unless destruction already completed, it attempts `stopSelf` on Main despite cancellation. The subsequent wait is cancellable and has no timeout. Cancellation is checked even if the receipt is ready. If `stopSelf()` throws, the call still waits for destruction and returns false unless cancelled.

A positive result requires a normal stop return and destruction that observed the cleanup stop request without a Service timeout. Either timeout callback closes admission and attempts a stop before failure reporting and shutdown, even if the stop throws. The receipt says nothing about why Android destroyed the Service, whether the hook succeeded or whether media cleanup finished. The [manager’s wait](module-lifecycle.md#close-and-replace-an-instance) can end independently.
