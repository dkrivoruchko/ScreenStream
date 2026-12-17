# Service and foreground ownership

[Maintainer guide](README.md) · [Module and stream lifetimes](../README.md#module-and-stream-lifetimes) · [Foreground contract](../docs/module-contract-and-manager.md#manage-capture-foreground)

[StreamingModuleService](../src/main/kotlin/io/screenstream/core/module/StreamingModuleService.kt) hosts a controller and manages the presentation in its Service component’s slot. Keep three decisions separate. The manager admits a launch. The Service admits foreground changes. A capture attempt can own the foreground presentation while its controller still has media work to finish.

## Start in waiting foreground

Dispatch with startService. Check the launch and component before requesting waiting foreground with Exit. Promote before calling the factory. An unowned Service uses stopSelfResult to preserve newer pending deliveries.

The [manager](../src/main/kotlin/io/screenstream/core/manager/StreamingModuleManagerImpl.kt) sets the startup deadline before dispatch. A null result or thrown dispatch fails the launch without waiting for a report. On delivery, ignore stale, malformed or duplicate starts. An otherwise eligible delivery with the wrong Service class or component fails the launch. If a controller is already attached, leave it in place and fail the incoming launch.

When a start leaves the Service without a controller, a successful `stopSelfResult(startId)` closes foreground admission. If a newer start keeps the Service alive, check where the first start failed. An initial Exit build failure alone leaves admission open. A platform promotion failure or type mismatch closes it permanently. Binding returns null and starts return `START_NOT_STICKY`.

The [controller factory](../docs/module-contract-and-manager.md#start-the-controller) runs only after waiting promotion returns and any required type check succeeds. Through API 33 a normal initial return alone cannot confirm foreground status. The manager [retains the returned controller](01-manager.md#claim-an-opening) for shutdown even if it can no longer start.

## Reserve and release capture foreground

Reserve the attempt before building Exit. Recheck ownership and admission after provider calls. A release that has started clears only its own ownership, even if restoration fails. Closing foreground admission clears the refresh cache and blocks new posts. Destruction clears residual ownership.

### Promotion and content changes

[Consent preparation](04-capture.md#submit-once) enters capture foreground on Main. An absent handle, a foreign launch or closed admission returns false. After those checks, an existing owner rejects even a repeat by that owner. A failure building Exit can leave the reservation in place. Follow the [rollback path](../docs/module-contract-and-manager.md#stop-or-roll-back-an-attempt) even if no grant arrives.

| Operation | Type check after requesting foreground |
| --- | --- |
| Initial waiting | Verify `specialUse` from API 34. Earlier requests are untyped. |
| Capture preparation | From API 29 verify `mediaProjection`. From API 30 include `microphone` when required. |
| Restore waiting | Verify `NONE` on API 29–33 and `specialUse` from API 34. A reported `NONE` alone cannot establish foreground status. |

Check the [requested types](../src/test/kotlin/io/screenstream/core/module/ServiceForegroundTest.kt) separately from the [failure path](../src/test/kotlin/io/screenstream/core/module/ServiceForegroundFailureTest.kt). The Service checks the exact requested mask where verification applies. A failed platform call or mismatched mask closes foreground admission, reports terminal failure and requests shutdown of any attached controller. The manager catches initial waiting promotion failures during controller setup. Capture entry, content update and waiting restoration propagate failures to their callers.

Capture starts with Exit content. Once capture is confirmed, the controller can request [Stop for the attempt](03-notifications.md#route-stop-and-recovery). The Service posts changed content under the same ID without another promotion. It can also restore Exit during cleanup.

1. Before building content, check the owner, requested change and both admission decisions. A preclosed update skips construction. A build already entered can throw even if admission closes during it. A build failure alone allows retry while eligible.
2. Before posting, check again and require a cached notification. Discard the built notification if ownership changed or the requested action is already current when posting. Only a successful post updates the cache and the tracked action. Posting failure closes admission and triggers failure and shutdown.

### Permission refresh

On API 33+ the Service tries to watch the notification permission app-op. A matching package or an unspecified package queues a refresh on Main. A channel change alone does not trigger this path.

Check the cache and admission before asking the [provider](../src/main/kotlin/io/screenstream/core/module/StreamingModuleNotifications.kt) about the Streaming channel. That call can publish a new Stop, close admission or trigger Exit. Recheck the original handle and admission, then repost the latest cached notification without rebuilding it. Watch and refresh failures are best effort. A later callback can retry a [refresh](../src/test/kotlin/io/screenstream/core/module/ServiceNotificationRefreshTest.kt).

### Release on Main

`leaveCaptureForeground` waits for Main even after caller cancellation. If the owner or admission check fails when Main runs, release never starts. Otherwise build Exit and recheck the reservation before restoring waiting foreground. A provider can release A and admit B during the outer build for A. Preserve B even if A’s build then throws.

A release build failure propagates. If the original owner and handle are still admitted, close admission, retire the owner and clear the cache before reporting failure and requesting shutdown. If closure or replacement won, the failed build adds no terminal report. A failed required media cleanup follows the [controller’s skip-release rule](../docs/module-contract-and-manager.md#stop-or-roll-back-an-attempt).

## Handle Service destruction

Clear foreground ownership before invoking the original controller’s optional hook. The finally path reports failure and requests shutdown for the hosted controller even when the hook throws. The manager ignores the report once shutdown has begun. Complete the destruction receipt only after those calls.

This ordering gives the controller a chance to [invalidate reuse](../docs/screen-capture.md#reuse-and-invalidation) before a failure report can synchronously reenter shutdown. During [unexpected destruction](../docs/module-contract-and-manager.md#handle-service-destruction), a live launch can fail. Destruction also removes pending refreshes. Reentrant capture calls cannot recreate the presentation.

`stopAndAwaitDestruction` closes admission synchronously. Unless destruction already completed, it attempts `stopSelf` on Main despite cancellation. The subsequent wait is cancellable and has no timeout. Cancellation is checked even if the receipt is ready. A thrown stop still leaves the caller waiting for destruction.

A positive result requires a normal stop return and destruction that observed the cleanup stop request without a Service timeout. Either timeout callback closes admission and attempts a stop before failure reporting and shutdown, even if the stop throws. The receipt says nothing about why Android destroyed the Service, whether the hook succeeded or whether media cleanup finished. The [manager’s wait](01-manager.md#wait-for-cleanup) can end independently.
