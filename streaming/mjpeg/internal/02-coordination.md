# Controller coordination

[Internals](README.md) · [Module integration](01-module-integration.md) · [Capture lifecycle](05-capture-lifecycle.md)

[MjpegStreamingModuleController](../src/main/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleController.kt) coordinates one [open instance](../docs/architecture.md#one-mode-many-captures). It applies settings, selects listeners, decides when capture starts and stops, and publishes the state that the screen and manager see. The [MJPEG guide](../README.md) explains how to use the controls.

## What the controller owns

The event loop coordinates resources whose owners have independent lifetimes.

| Owner | Owns |
| --- | --- |
| Controller event loop | Effective and observed settings, processed discovery and capture state, address selection, permission, automation, statistics and the last reported status |
| Capture session | Capture state, publication generations, the screen wake lock and the cleanup outcome ([Capture lifecycle](05-capture-lifecycle.md)) |
| HTTP delivery | Listeners, credentials, requests, image storage and client accounting ([HTTP delivery](07-http-delivery.md)) |
| Address discovery | The interface inventory and address identity ([Network addresses](04-network-addresses.md)) |
| Settings store | Saved values and edit validation ([Settings](03-settings.md)) |

A fact is **processed** once the loop has handled the event that carried it. A **fresh** read asks the owner directly, at the moment of the decision. Several rules below depend on that difference. The controller's original Service and `ManagerHandle` stay fixed for its whole lifetime ([Module integration](01-module-integration.md#the-original-service-and-controller)).

## Serialized work and independent shutdown

All decisions run on one **event loop**. An unbounded queue carries the inputs to that loop.

- saved settings snapshots emitted by the store
- each discovery state
- HTTP changes to servers, consumer presence or fatal cause (statistics-only changes do not wake the loop)
- capture-session state changes and engine statistics updates
- commands: Start, exact-attempt Stop, server Retry and screen-off broadcasts
- failures of the settings, discovery or HTTP subscriptions.

```mermaid
flowchart TD
    Inputs["Settings, discovery, HTTP,<br/>capture, commands"] -->|enqueue| Queue["Event queue"]
    Queue --> Handle["Handle one event"]
    Timer["Heartbeat or loss deadline"] --> Handle
    Handle --> Read["Read fresh HTTP state"]
    Read --> Publish["Warnings, screen state, status"]
```

Each pass through the loop is a **turn**.

1. If a heartbeat is due, report status and reread the local-network grant.
2. Evaluate the network-loss deadline.
3. Wait for the next event, or for the heartbeat or loss deadline, whichever comes first. The heartbeat is scheduled about once a second on the uptime clock, which does not advance while the device is in deep sleep.
4. Handle the event, if one arrived.
5. Read HTTP's fresh state, update the slow-viewer warning, publish the screen state and report status if it changed.

Every turn rereads HTTP, so statistics refresh about once a second even without events. That cadence is best effort: scheduling delays, a blocked turn or device sleep can stretch it.

JPEG data never enters this queue. It goes straight from the capture session to HTTP. The session also commits its publication decisions to HTTP directly, so queue delay never extends publication authority.

An exception thrown anywhere in a turn is a controller failure. The controller reports terminal failure and starts shutdown. The same happens when HTTP publishes a fatal cause, when discovery reports `Closed` or `Failed` while the mode is open, or when a subscription fails. Whenever the loop exits, for any reason, it requests shutdown. That includes loss of admission.

Shutdown does not go through the queue. `requestModuleShutdown()` closes admission and starts [independent cleanup](05-capture-lifecycle.md#controller-shutdown-and-complete-module-cleanup) directly, so it works before the loop starts and while a turn is blocked. The controller drops new events once admission closes. After the event loop exits, the screen keeps its last published state. Core's manager owns health and transition deadlines ([instance health](../../core/docs/module-contract-and-manager.md#report-progress-and-failure)).

## Capture availability and command admission

The controller must meet all three conditions to be **idle**.

- it has accepted settings
- shutdown has not begun
- either no attempt has existed yet, or the latest attempt's successful cleanup has been processed.

Idle permits setup edits. Start additionally needs a ready listener. From admission until its cleanup is processed, an attempt is **active**. Consent, startup, running, suspension and stopping all count as active. The retained attempt still owns its cleanup after it completes.

Commands are checked when the loop handles them, not when they are sent. A command that fails its check is dropped without an error.

1. **Start** requires idle and [Start readiness](#discovery-plan-and-start-readiness). It registers the screen-off receiver if needed. Then, holding the admission gate it shares with shutdown, it constructs the session, registers its initial generation with HTTP, retains the attempt and launches it ([attempt admission](05-capture-lifecycle.md#attempt-admission-and-ownership)). If HTTP rejects the registration, nothing launches and the screen-off registration is removed.
2. **Stop** carries an attempt ID and applies only to the active attempt with that exact ID, so a delayed Stop cannot end a replacement attempt. App Stop and notification Stop both arrive this way, with cause User. The controller processes a matching Stop immediately within the turn.
   - It records when stopping began.
   - It clears any network-loss episode.
   - It requests the Stop.
   - It removes the screen-off registration.
   - It reconciles at once.

   Stop is handled during consent, startup and cleanup, even while the screen shows Busy.
3. **Retry** passes a server UUID to HTTP. Only the current Failed server incarnation with that UUID can restart its bind attempts. Capture recovery is unrelated and belongs to the session.
4. **Capture changed** names an attempt. The controller reads that session's current snapshot rather than the event's payload.

The controller reconciles a capture change against the latest state of the attempt.

- It refreshes the wake-lock request and the capture notification.
- It clears the previous error on the attempt's first confirmed startup (see [native state projection](#statistics-and-native-state-projection)).
- It records new capture or cleanup failures.
- It stores the snapshot as processed.

Cleanup determines what the controller can do next.

- **Success** makes the controller idle and reapplies the latest observed settings, so deferred setup edits take effect.
- **Failure.** As soon as the controller observes a cleanup failure, it reports terminal failure to the manager and requests shutdown, even if the cleanup outcome is still pending. The platform branch still awaits that outcome before stopping the Service.

The main button reflects the processed state.

| Situation | Button |
| --- | --- |
| Idle | Start, enabled when the current listener-readiness check passes |
| Confirmed capture before Stop, or a suspended capture even before confirmation | Stop for that attempt |
| Before settings arrive, during consent, during other unconfirmed startup or while stopping | Busy |

[Engine startup](../../../capture/engine/docs/usage.md#startup-and-cancellation) can still be pending when a processed snapshot shows Suspended. The app lets the user stop that attempt. The notification and the manager's streaming flag still require confirmation.

Failed cleanup has no button of its own. The turn that processes it requests shutdown, and the loop exits without publishing, so the screen keeps its last published button, as for any [shutdown](#serialized-work-and-independent-shutdown).

## Effective settings and saves

Settings screens write directly to the settings store, and the controller collects the saved snapshots the store emits. The value the controller has applied is its **effective settings**.

**Opening the mode.** Before the first value is observed, the controller runs the once-per-instance **New PIN on open** save that [Settings](03-settings.md#pin-generation-and-edits) describes. A failure there is a settings failure and closes the instance. The save runs in the controller's scope, so once it has begun, module cleanup waits for it.

**While a capture attempt is active**, the edit policy is **live-only**. The controller keeps the previous JPEG backend, HTTP port and access settings, and accepts every other field. **Hide PIN when starting a stream** is the one access setting that still changes. A restricted value saved during the attempt stays deferred as the latest observed value, and is reapplied when successful cleanup is processed. Failed cleanup keeps the live-only policy until the instance closes. [Settings](03-settings.md) owns validation, the live-only projection and the screen's rejection of forbidden edits.

### Applying accepted settings

- **Image** changes update the current attempt's desired settings. The attempt submits capture parameters to the Engine and JPEG quality to the encoder independently. [Image parameters](05-capture-lifecycle.md#image-parameters) defines when each update is sent.
- The **first** accepted value triggers setup in order.
  1. Start discovery.
  2. Apply the current address plan, which is usually still empty (HTTP keeps plans pending until it is activated).
  3. Read the app logo from assets on the IO dispatcher.
  4. Activate HTTP with the access settings, web appearance, inactive-image choice and logo bytes.
- **Network** changes reselect addresses from the processed discovery state in the same turn and send HTTP the new plan.
- A later change to **access** (ignoring PIN visibility), **web appearance** or the **inactive stream image** updates HTTP's configuration.
- **Automation** changes update the session's wake-lock request and the screen-off registration. The network-loss delay and the slow-viewer option take effect at their next evaluation.
- **PIN visibility** changes only the screen.

HTTP rejecting a configuration is a module failure. Saving and applying stay independent: a started save finishes non-cancellably ([Settings](03-settings.md#editors-and-save-transactions)), restricted values wait for cleanup, and credentials change only when HTTP applies them.

## Discovery plan and Start readiness

Discovery publishes an **inventory** of every supported address, with all interface alternatives for each scoped IP. The controller turns it into a **selection** by applying the effective Network filter, which picks at most one matching interface for each scoped IP. Selection happens on the loop whenever an `Observed` inventory, a filter change or a grant change is processed. While discovery is not `Observed`, for example while it is still loading, the last selection stays in place.

The **server plan** sent to HTTP is that selection without the addresses that need the local-network grant when the grant is missing. HTTP owns the plan and each **server incarnation**: the planned listener for one address and port, with its own UUID.

**Start readiness** is a single decision, made when Start is handled. The screen's Start button evaluates the same check every turn. All conditions must hold together.

- shutdown has not begun, and `managerHandle.isAdmitted()` is true
- the effective network settings exist
- a fresh `Observed` inventory is read directly from the monitor, not only the processed one
- a fresh HTTP snapshot contains a server Listening on the effective port whose address ID appears in both the fresh selection and the controller's retained selection. The address must be eligible in both selections under the last grant the controller read.

The fresh row's classification counts. If the newest interface type for an address needs the grant, that address fails without the grant, even if an older row did not need it. Stale or non-matching rows fail the check.

Discovery IDs and server UUIDs are independent. Losing and regaining the grant, for example, removes a server and later creates a new incarnation with a new UUID for the same discovery row. [Network addresses](04-network-addresses.md) owns discovery evidence and identity. [HTTP delivery](07-http-delivery.md) owns incarnations and binding.

## Network-loss deadline

**Stop stream after address loss** stops capture when the Network filter selects nothing for the configured delay. A **loss episode** belongs to the active attempt and the effective filter. It starts, on the elapsed-realtime clock, the first time the loop sees an empty selection from a processed `Observed` inventory while no Stop has been accepted. Attempts in consent, startup, running, reconfiguring and suspension all take part.

1. A nonempty selection, a discovery state that is not `Observed`, or an accepted Stop clears the episode.
2. Changing the delay keeps the episode's start. Changing the filter starts a new episode if the new selection is also empty.
3. The episode uses the raw selection. A selected address keeps the episode clear even when it lacks the local-network grant or its listener failed to bind.
4. At expiry, the controller rereads the monitor's current state and reapplies the filter. If that read shows a nonempty selection or no `Observed` inventory, the episode clears and the attempt continues, even when the recovery event is still queued.

Otherwise the controller sends an exact-attempt System Stop, and cleanup proceeds on its own. A later capture needs a new Start and gets its own episode. The running loop evaluates the deadline, so scheduling can delay it.

<a id="lan-permission-ui-and-grant-checks"></a>

## Local-network permission

Core's [Runtime Permissions](../../core/docs/runtime-permissions.md) defines `RuntimePermission.LocalNetwork`, including the conditions under which it is available. MJPEG applies the permission requirement per address.

- **Need it:** non-loopback addresses on Wi-Fi, Ethernet and Other interfaces.
- **Don't need it:** Mobile, VPN and loopback addresses.

These categories define MJPEG's admission only, not routing or reachability.

The controller reads the grant through the original Service when it is constructed and on each heartbeat. Its last grant read governs listener admission and Start readiness. Losing the grant keeps the saved filter and the discovered rows, and removes only the listeners for addresses that need the grant. The address-loss deadline counts the selection before grant filtering, so a selected address still keeps the capture running. Regaining the grant can open those listeners again, and an idle controller still needs Start. The permission host's UI state and `tryRequest()` only describe what the screen offers.

An address row shows the permission button only when the controller excluded that row for a missing grant. Such a row has no server UUID. The button follows the current grant and request state.

- It hides itself when a fresh grant check during composition succeeds.
- It uses the host's permission UI state only for its label and to disable itself while a request is in progress.

A row whose listener was admitted but whose bind Android denied keeps its server UUID, and offers Retry instead. Requests always start from that explicit button. Core's Activity-level permission host manages explanations and local rationale history. It keeps an [admitted request](../../core/docs/runtime-permissions.md#request-lifetime-and-outcomes) after the originating screen leaves. The app persists the history.

## Screen-off and keep-awake ownership

### Stop when screen turns off

With the option on, the controller subscribes to screen-off broadcasts for exactly one attempt, through consent, startup, running and suspension. The [screen-off observer](../src/main/kotlin/io/screenstream/mjpeg/screenoff/AndroidScreenOffObserver.kt) checks `PowerManager.isInteractive` before and after registration. If the device is already non-interactive at either check, it returns `ScreenOff`. The display can go blank briefly while the device remains interactive. Each broadcast is queued as an event carrying the attempt ID and the registration ID. It acts only if both still match and the option is still on.

| Situation | Result |
| --- | --- |
| Screen already off when Start is handled | Start is rejected |
| Registration throws during Start | Start is rejected and a generic error is reported |
| Screen turns off during an attempt | System Stop for that attempt. Turning the screen back on does not restart capture. |
| Option enabled during an attempt | Registers for that attempt. If the screen is already off, System Stop. If registration fails, Error Stop and a generic error. |
| Stop accepted, option disabled, or cleanup processed | Registration removed |

A failure to unregister the receiver is reported as a generic error. The observer also records it, refuses later registrations and makes its final cleanup result false, which fails module cleanup. Shutdown immediately calls `closeAdmission()` to reject new registrations without waiting for an Android call in progress. The platform cleanup branch calls `close()` under the observer's lock and unregisters any remaining receiver before awaiting capture cleanup. Service destruction can therefore request shutdown without waiting for receiver cleanup on the calling thread.

### Keep screen awake

The controller forwards the preference to the attempt. After startup confirmation, the attempt accepts updates while `isStreaming` is true, including during reconfiguration and suspension. A conflated channel passes the latest request to a worker on `Dispatchers.IO`.

The worker creates one non-reference-counted `SCREEN_DIM_WAKE_LOCK` on demand. Before acquiring it, the worker checks that its job is active and the attempt is still streaming. When the worker receives a request to disable the option, it checks once and releases the lock if held.

In `finally` the worker checks whether the lock is held and releases it if needed. If that check or the release call throws an exception, the worker checks the same lock once more and retries release only if it still reports held. Each failed attempt is logged, so the final block can record up to two release errors.

Accepting Stop closes the channel immediately. An Android call already in progress can finish later, during Engine shutdown. [Capture cleanup](05-capture-lifecycle.md#stop-and-capture-cleanup) waits for the worker to finish. Acquire and release exceptions are logged without changing the capture or cleanup outcome. A successful cleanup therefore gives no guarantee that the physical lock was released.

The [Automation settings](../README.md#automation) describe the best-effort effect for users. Android's [`PowerManager`](https://developer.android.com/reference/android/os/PowerManager) reference governs the lock itself. Whether the captured display stays on, and whether Android continues the projection, remain Android's decisions.

## Slow-viewer warnings

A warning is possible only while **Warn about skipped frames** is applied and the active session is confirmed and Active. The controller samples HTTP's slow-reader flag on its client rows. [JPEG delivery](08-jpeg-delivery.md) defines when a reader counts as slow. Slow clients across the module share one warning episode.

- **Entering eligibility** sets a watermark to the current elapsed-realtime time. Only HTTP samples taken strictly later count, so rows left over from an earlier period cannot trigger a warning.
- **A sample with no slow client** ends the episode.
- **A sample with a slow client** can attempt one Toast if the episode has not warned yet and the sample is at least 30 seconds after the previous warning attempt. An episode that starts during that cooldown can warn once it passes. Several slow clients share one episode, and continuous slowness warns only once.

On Main the controller checks shutdown, streaming status, Active state and the capture generation again. If the check suppresses the Toast, the controller records no attempt and starts no cooldown. A fresh sample after recovery can warn immediately if no earlier attempt is still within its cooldown.

The controller reads elapsed realtime just before calling the Toast API. A normal return or a caught display error consumes the episode and starts the 30-second cooldown from that time. The cooldown belongs to the module instance. Losing eligibility or changing generation resets the episode. The Toast works independently of notification permission.

## Statistics and native state projection

[Reading the statistics](../README.md#reading-the-statistics) explains the figures to users. The capture attempt combines Engine and JPEG statistics, and the controller computes HTTP rates and history.

- **Frame rate.** The attempt computes current FPS from the change in JPEG publications divided by the elapsed-realtime interval between JPEG samples in the same attempt. Its first sample, a decreasing count or a nonpositive interval yields no rate. The attempt samples immediately and then about once a second. A sample with no new publications gives zero FPS. Capture-only updates preserve the rate and its receipt baseline. The controller shows FPS only while the session is Active. A sampling failure or cleanup clears current FPS. Cleanup tries to refresh the capture and JPEG totals, keeping the last published values if the read fails. [JPEG statistics](../../../capture/encoder-jpeg/docs/usage.md#read-jpeg-statistics)
- **Production and delivery.** The production rows sum the Engine's input drop reasons and JPEG's stale-frame and encoding failure counts, with saturation. A stale input followed by a failed discard can contribute two reasons. The delivery error row shows `callbackFailureCount`. Skipped deliveries cannot be inferred by subtracting callback counts from publication counts.
- **Outgoing and per-client rates.** The controller computes these from completed JPEG payload bytes, repeats included, between successive HTTP samples with distinct positive timestamps. A nonpositive timestamp or one matching the previous sample leaves the rates and baseline as they were. A first sample or a client with no previous sample yields no rate. A decreasing byte count or a nonpositive interval also yields no rate. Stop and Start keep HTTP's totals and the previous sample.
- **History.**
  - Each one-second bucket holds at most one point, which is replaced when its FPS or outgoing rate changes.
  - Points that are 60 seconds old or older drop out, and there are at most 60.
  - Buckets that no turn visited are missing rather than interpolated.
  - Stop and Start keep the history. A new module instance starts empty.

Each turn publishes the [screen state](../src/main/kotlin/io/screenstream/mjpeg/ui/MjpegUiController.kt) from the facts the loop has processed.

A **ready link** requires all of the following conditions.

- its listener is Listening
- the row is permitted under the grant
- settings have been applied
- the address can be written portably in a URL. Deprecated IPv6 site-local addresses (`fec0::/10`) can't. IPv6 link-local addresses never reach a row.

With protection on, the ready link carries the `token` that HTTP has applied, read separately from HTTP's server list. Copy, share and QR use the ready link when available and fall back to the plain address. Open always uses the plain address. A browser that hasn't signed in to a protected address asks for the PIN. Copied links are marked as sensitive for the clipboard. [Links the app shares](06-http-protocol.md#links-the-app-shares) owns the link formats.

The controller uses `Status.error` for both retained failures and delayed stops.

- **Retained failure.** If the last failure carries `ScreenCaptureProblem.InvalidRequest` from startup, the controller reports “Check image settings and start the stream again.” only while idle with an available listener. In every other state, and for other retained failures, it reports an error without a custom message. The technical causes and stages are in the logs.
- **Slow Stop.** When no failure is retained, a pending Stop produces an error with the localized stop-delayed message after three seconds. A retained failure takes precedence, including one left from an earlier attempt. The check reads the session's current state, so a cleanup that has just succeeded suppresses the message.
- **Clearing.** The first confirmed startup of a later attempt clears the error, but only if it is still the error that existed when that attempt was admitted. A newer failure from the same turn survives.

## Check coordination

Read the controller's published state alongside the current discovery and HTTP snapshots. A queued event may describe an older selection. See [Testing MJPEG](10-testing.md#control-clocks-and-callbacks) for controlling time and asynchronous work.
