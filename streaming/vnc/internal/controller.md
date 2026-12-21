# VNC controller

[Maintainer guide](README.md) · [Architecture](../docs/architecture.md) · [Listeners](listeners.md) · [Settings](settings.md) · [Capture](capture.md) · [VNC server](rfb.md) · [Testing](testing.md)

[Commands](#admit-a-command) · [Status](#status-and-statistics) · [Shutdown](#close-an-instance) · [Verification](#verify-a-change)

If Start is disabled even though an address is listening, trace the
[controller](../src/main/kotlin/io/screenstream/vnc/VncStreamingModuleController.kt) from
`handleEvent` through `refresh`. Compare the server acknowledgement, the published
[UI state](../src/main/kotlin/io/screenstream/vnc/ui/UiController.kt) and the status sent to Core.

## Open an instance

[Koin](../src/main/kotlin/io/screenstream/vnc/VncKoinModule.kt) shares the
[mode descriptor](../src/main/kotlin/io/screenstream/vnc/VncStreamingModule.kt) and settings store
across openings. Keep the persisted `VNC` ID stable. Follow
[Core registration](../../core/internal/app-integration.md#register-a-mode) for priority and notification slot.
The [Service](../src/main/kotlin/io/screenstream/vnc/VncStreamingModuleService.kt) supplies itself and its
manager handle to a fresh controller. Retain both through shutdown so late cleanup cannot stop a replacement.

1. In `startModule`, shut down immediately if Core has revoked admission. Otherwise report idle before
   dispatching workers. Waiting for storage or Keystore here can miss Core’s startup deadline.
2. Allow server creation, display observation, [settings activation](settings.md#open-the-mode) and
   key loading to finish in any order. Display tracking can fall back to resource metrics.
   The first accepted settings create the [address monitor](../../core/internal/network-addresses.md).
3. Serialize commands, settings, key results and UI publication in `runEventLoop`. Queue each observed
   address state in order so a brief removal can invalidate a socket. Server snapshots need just one
   pending wakeup. Clear `serverRefreshPending` **before** reading the snapshot in `refresh` so a
   concurrent change can schedule another turn.

## Admit a command

Recheck admission after waiting for an event. Evaluate the action against current state when handling it.
Discard a blocked Start. Never replay it when the last blocker clears.

In `isReadyStandby`, require admission, effective settings and a healthy server with the requested
revision applied. No capture attempt or setup edit can be active. Even if every bind fails, the
user can still correct the port once these conditions hold and no key write blocks setup.

| Action | Controller behavior |
| --- | --- |
| Edit setup or renew a certificate | Require ready standby and no identity request that might write a key. Reserve setup exclusively. |
| Edit a live field | Require admission, effective settings and a server. Count outstanding saves. They block Start but leave Stop and setup subject to their own checks. |
| Start | Require ready standby, a [usable listener](listeners.md#check-listener-readiness) and fresh settings after the last live save. X509Plain also requires no pending identity request and a signing proof. |
| Stop | Match the attempt ID from the screen or notification. An old Stop must leave the next attempt alone. |
| Retry a listener | [Revalidate the failed row](listeners.md#manual-retry) and ask the selector to retry that exact failure. A successful bind alone cannot start capture. |

### Effective settings and saves

Keep the latest observed settings separate from those in use. Apply only live changes while an attempt
exists, including during cleanup. A filter edit can remove the last usable address.
Restart observation after the last live save or a setup save, even on failure. A cancelled caller
may already have committed a write. Ignore queued values from older observation generations.

While the server applies a revision, the UI can show new live fields alongside the previous setup.
Clear a completed setup reservation before publishing editability. Resume the editor only after
publishing the [acknowledged state](settings.md#save-and-acknowledge).

### From Start through cleanup

1. For X509Plain, verify the current key on IO. Check that the request and handle still match and
   no renewal has intervened. Require the same effective settings object and observation generation.
   Repeat Start admission. A proof must never reinstall the handle over a concurrent failure.
   VncAuth can start during
   [background provisioning](tls-identity.md#decide-whether-replacement-is-safe).
2. Recheck admission under `admissionGate`, allocate the attempt ID and reserve one encoder run.
   If construction throws, stop the run and register outstanding writes with the server.
   Publish the ID, locked setup and busy action before launching the [attempt](capture.md).
   Saved consent can make capture immediate. The ID also resets a revealed password when hiding
   is enabled. Capture does not wait for Compose to redraw.
3. Keep the attempt through consent, suspension and Stop. The attempt owns
   [screen-off handling and power](capture.md#live-changes-and-power).
   Match its cleanup event by object identity. On successful [release](capture.md#stop-and-release),
   freeze totals, clear the attempt and apply deferred settings. A required release failure ends the mode.

## Status and statistics

Report changed status to [Core](../../core/internal/module-lifecycle.md#report-progress-and-failure)
and send a heartbeat every second of uptime from the event loop. A due heartbeat can share a turn
with a command. Refresh local network permission on that turn. A separate timer could mask a stalled loop.
Check an overdue [network-loss deadline](listeners.md#network-loss-deadline) before taking another command.

A standby viewer counts as a consumer. Streaming requires confirmed startup and no accepted Stop,
regardless of viewer count. A suspended attempt keeps its ID and can offer Stop before confirmation.
Show busy while stopping or waiting for startup without a suspension reason.

[VncContent](../src/main/kotlin/io/screenstream/vnc/ui/VncContent.kt) shows loading until settings arrive.
The host can disable Start while leaving Stop available. Key the button by its displayed action and
compare it with the latest action on click. A press can span a change of attempt.
[Settings search](../src/main/kotlin/io/screenstream/vnc/ui/settings/Search.kt) matches all tokens
within one row’s localized labels and terms. Keep saved values out of the index.

[VncStatistics](../src/main/kotlin/io/screenstream/vnc/VncStatistics.kt) updates membership on refresh
and rates on heartbeat. Keep the latest point in each elapsed second for one minute.
A viewer rate needs two samples with the same connection ID and increasing time. Skip disconnected
viewers and counter resets. A missing rate differs from zero. Keep traffic across attempts and sample
encoder totals even on a static screen. A viewer can request a full update without a new
[capture sample](capture.md#live-changes-and-power).

### Error recovery

- Hide a previous capture error during another attempt. In standby, include the specific message
  only when Start is enabled. Two consecutive generic startup failures offer **Restart mode**.
  Cancelled or declined consent preserves both the error and the count. A confirmed start resets
  the count even if Stop arrives before Core sees streaming. A failure due to invalid image settings
  or a failure after confirmed startup also resets the count.
- If cleanup is still pending at least three elapsed seconds after Stop, offer restart on the next report.
  Keep waiting for cleanup. The [socket write deadline](rfb.md#finish-each-claim-once) is independent.
- For X509Plain, [StreamAccess](../src/main/kotlin/io/screenstream/vnc/ui/main/StreamAccess.kt) hides
  the fingerprint and connection hint while showing a certificate warning. A failed key can block
  new logins while an established viewer still receives updates.

### Viewer disconnect warnings

When **Warn about viewer disconnects** is on (the default), the
[server](../src/main/kotlin/io/screenstream/vnc/server/VncServer.kt) can warn about an admitted viewer
disconnecting with `StalledWrite` or `UnsupportedPixelFormat`. Other reasons and shutdown are silent.
Keep `showViewerWarning` brief on the selector. Recheck admission and the setting on Main.
Limit each reason independently to one message per 30 seconds of elapsed realtime.
A failed Toast must leave delivery to other viewers unaffected.

## Close an instance

1. Close consent reuse before reporting terminal failure. An unexpectedly closed address monitor,
   failed settings observation, fatal server error or failed capture release can end the mode.
   Release locks before reporting because Core can synchronously revoke admission and request
   shutdown. Service destruction also closes consent reuse.
2. Bypass the command queue. Set `closing`, close the event channel and foreground admission, then
   take `admissionGate` to read the attempt. An installation racing shutdown must either become
   visible to cleanup or release its own uninstalled resources. Keep blocking work and waits
   outside the gate.
3. Request attempt and server stop, cancel module work and start one shared cleanup.
   Cancelling a waiter must leave cleanup running.
4. Wait for attempt cleanup before requesting Service destruction. Run discovery close and server
   shutdown independently so a stuck TLS worker cannot hold up that request. Close the encoder and
   join module work. Include failed releases in the result even if jobs finished normally.
   [Core’s wait](../../core/internal/module-lifecycle.md#how-the-manager-waits) can end before physical cleanup.

## Verify a change

Start with [local tests](testing.md#run-local-tests). Use the
[clock for the decision](testing.md#control-clocks-and-callbacks) and wait for the owning component’s
acknowledgement before asserting the result.

| Check | Expected result |
| --- | --- |
| [Open two instances](../src/test/kotlin/io/screenstream/vnc/VncKoinModuleTest.kt) | Both use one settings store. Closing the first stops only its own Service. |
| [Delay settings or discovery cleanup](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerTest.kt) | Idle precedes settings. The Service can stop while cleanup still waits for discovery. |
| [Hold a save or replay an old Stop](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerGatesTest.kt) | Start waits for fresh settings. An old notification cannot stop the next attempt. |
| [Change settings during a signing proof](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerIdentityTest.kt) | The stale proof opens no consent prompt. Another Start needs a new proof. |
| [Change the button during a press](../src/test/kotlin/io/screenstream/vnc/ui/VncContentTest.kt) | A stale click sends no Stop. |
| [Search by localized terms](../src/test/kotlin/io/screenstream/vnc/ui/settings/SearchTest.kt) or [show a TLS warning](../src/test/kotlin/io/screenstream/vnc/ui/main/StreamAccessTest.kt) | All tokens match one row. A warning hides stale trust details. |
| [Disconnect or reset counters](../src/test/kotlin/io/screenstream/vnc/VncStatisticsTest.kt) | No negative rate appears. Standby retains final capture totals until the next attempt. |
| [Decline consent between failed starts](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerCaptureTest.kt) | The second generic startup failure still offers restart. |
| [Fail engine stop and discovery close](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerFailureTest.kt) | The manager receives a terminal failure and `awaitCleanup()` returns false. |

[Connection tests](../src/test/kotlin/io/screenstream/vnc/server/RfbConnectionTest.kt) and
[write tests](../src/test/kotlin/io/screenstream/vnc/server/RfbConnectionWriteTest.kt) cover warning
triggers. Check Toast display and the per-reason cooldown separately. Neither has direct test coverage.

For address changes, run the [listener checks](listeners.md#verify-a-change).
Check the merged [manifest](../src/main/AndroidManifest.xml) and real prompts in the
[packaged app](testing.md#check-the-packaged-app). Preserve `specialUse` for standby and
`mediaProjection` for capture. Verify network reachability from a second device.
