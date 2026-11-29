# Streaming Module Notifications

[Core](../README.md) · [Streaming Module Contract and Manager](module-contract-and-manager.md)

`StreamingModuleNotifications` is the app-supplied **notification provider**. It builds foreground content, delivers or clears error notifications, reports channel availability and supplies channel settings destinations. Each notification's owner decides when it is shown, updated or cleared.

## Participants and relationships

- **Notification provider.** One per process, supplied by the app. Error delivery is best effort.
- **Instance Service.** `StreamingModuleService` owns the instance's foreground notification, in the module's foreground slot.
- **Manager.** Owns the generic problem notification, in the `NOTIFICATION_ID_MODULE_ERROR` slot.
- **Controller.** Owns any detailed operation-error notification it presents, including an optional recovery action.
- **Android.** Controls visibility and the user's notification settings.

```mermaid
flowchart LR
    Manager[Manager]
    Controller[Controller]
    Provider[Provider]
    Service[Service]
    Android[Android]
    Manager -->|Generic problems| Provider
    Controller -->|Detailed errors| Provider
    Provider -->|Built content| Service
    Service -->|Promotes / updates| Android
    Provider -->|Error delivery| Android
```

## Foreground presentation

The host supplies the concrete Service components in the merged app manifest for waiting and capture foreground. See [the Service contract](../src/main/kotlin/io/screenstream/core/module/StreamingModuleService.kt) for the required declarations.

Each module definition declares a [foreground slot](../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt) for its Service component. The manager rejects invalid slots at catalog construction and passes the validated component slot to each instance through its handle. The Service uses that slot in every phase:

1. **Waiting.** An admitted Service requests foreground with Exit content before calling the Controller factory. On API 24–33, it requests untyped foreground and proceeds after a normal return from `startForeground`. Starting at API 28, AOSP can ignore the request without throwing when the general foreground app-op, `OP_START_FOREGROUND`, is in `MODE_IGNORED`. On API 34+, the Service requests `specialUse` and verifies that Android reports exactly that type before caching the notification and calling the factory. A type mismatch fails startup. A start that isn't admitted never promotes. An unowned Service requests a conditional stop after each delivery. If a newer start keeps it alive, it can accept that start while foreground admission remains open. [AOSP API 28 promotion checks](https://android.googlesource.com/platform/frameworks/base/+/android-9.0.0_r1/services/core/java/com/android/server/am/ActiveServices.java#1205).
2. **Capture preparation.** In the [capture sequence](screen-capture.md#how-they-collaborate), `enterCaptureForeground` promotes the same Service to `mediaProjection` foreground (type applied on API 29+), adding `microphone` on API 30+ when required. Android applies its [while-in-use foreground restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start#wiu-restrictions) to microphone use. A granted `RECORD_AUDIO` check can coexist with a rejected promotion. On API 29+, the Service verifies that Android reports the exact requested type mask. The content still offers Exit. Only one attempt at a time can own capture foreground. After building Exit, the Service rechecks the owner. If the attempt lost ownership during construction, entry returns false without promoting.
3. **Confirmed capture.** `updateCaptureNotification(attempt, true)` switches the content to Stop for that attempt. Content updates post under the same ID and keep the foreground types. After building the content, the Service rechecks the owner. If the attempt lost ownership or the requested presentation is already current when construction returns, the Service discards the built content before posting, caching or updating the Stop state.
4. **Stopping capture.** The module can restore Exit content while cleanup continues. After the attempt's cleanup or rollback settles, the Controller calls `leaveCaptureForeground`. Once invoked, the release runs on Main even if the caller is cancelled. It restores waiting foreground for the owning attempt while the instance and foreground admission are still open. The Service checks for `specialUse` on API 34+ and `NONE` on API 29–33. Android can also report `NONE` for a Service outside foreground.
5. **Shutdown.** When shutdown begins, the Controller can call `closeForegroundAdmission` to block later promotions and content posts at once; the current foreground state remains until the Service stops. After capture cleanup, the Controller calls `stopAndAwaitDestruction`. The Service closes foreground admission synchronously and attempts `stopSelf` on Main even if the caller is cancelled, unless destruction has already completed. The subsequent wait is cancellable and has no timeout. Android removes the foreground notification when the Service stops. Destruction ends capture-foreground ownership before the original Controller is notified. This ownership covers only the presentation. Later capture foreground calls do nothing. If the original Controller's synchronous destruction callback throws an `Exception`, the Service catches it and uses the original handle and Controller to report failure and request shutdown. A `true` receipt records a normal `stopSelf` return, destruction that recorded the stop request without a timeout, and exit from the original Controller callback, including by throwing. The Controller still owns media cleanup, which can outlive the Service. Android can end the process without delivering lifecycle callbacks.

The provider builds foreground content even while delivery is blocked. On API 33+, the Service watches the notification permission's app-op. For a matching callback, the Service checks whether the Streaming channel can deliver only if the instance is current, foreground admission is open and a notification is cached. If the channel can deliver, the Service rechecks those conditions for the same instance and reposts its latest cached notification without rebuilding it. Watch and refresh are best effort. If the provider's delivery check throws an `Exception`, the Service skips that refresh. A later callback can still repost the latest cached notification. A channel change alone does not trigger a Core refresh.

If Android throws during promotion, restoration or a capture-content post, or reports an unexpected type mask after a promotion or restoration, the Service closes foreground admission, reports instance failure and requests shutdown of any attached Controller. If building Exit fails during release, the exception propagates. When the same attempt still owns capture foreground, the instance is current and foreground admission remains open, the Service also closes admission, clears its refresh cache and retires the owner before reporting failure and requesting Controller shutdown. A failure building a capture-content update propagates and leaves that update eligible for retry while admission is open. If Android delivers a foreground-service timeout callback, the Service closes admission and requests its own stop before reporting failure and asking its Controller to shut down. [Screen Capture Access](screen-capture.md) describes the consent and projection steps.

## Error presentation

The manager and the Controller each own one error notification, and both can be visible at once.

The manager reconciles its notification against `state`. A `Running` instance with an operation error or any `Unresponsive` instance gets one warning delivery attempt per episode. Changes to the error, transitions between those two warning states and re-enabled delivery leave that episode unchanged. `Failed` gets a separate attempt with its message resource or generic text, even when the warning used the same generic text or there was no warning. For other states, including `Running` without an error, `Opening`, `Closing` and `Closed`, the manager attempts cancellation on first reconciliation or when the problem clears. It logs provider exceptions and makes no retry while the desired presentation stays the same. If a provider call causes the manager to publish a newer state, the manager reconciles the latest state after the call finishes.

The Controller chooses which operation errors to present in detail (`ErrorContent.Text`), can attach a recovery action for its current error episode, and clears its notification when the error resolves or the instance shuts down. Recovery stays within the same instance ([Capture Start, Stop, and recovery](module-contract-and-manager.md#capture-start-stop-and-recovery)).

## Notification actions

`StreamingModuleActionReceiver` creates explicit, immutable PendingIntents addressed to Core's non-exported receiver. The receiver routes valid actions to the manager. Each action's canonical data URI identifies its exact target. For the same app and action, the same target reuses an equal PendingIntent while the token remains valid. Different targets stay distinct. The receiver ignores unknown actions and missing, mismatched, malformed or non-canonical target data.

| Button | Target | Effect |
| --- | --- | --- |
| Exit | The instance whose Service showed it | `exit(instanceId)`, which applies only while that instance is admitted. The receiver ignores its result |
| Stop | One confirmed capture attempt | `requestStreamStop(attempt, fromNotification = true)`; the Controller matches the attempt |
| Recovery | An instance and its error-episode token | `requestRecovery`; the Controller validates the token |

Each button keeps its original target. Stop applies only to its capture attempt, and recovery applies only to its error episode within the original instance. Exit requests the manager's [Exit](module-contract-and-manager.md#exit) for the original instance, including during a later capture attempt in that instance.

## Delivery and permissions

`areNotificationsEnabled(channel)` reports whether a channel can deliver now. Foreground-service eligibility and the visibility of foreground notifications follow separate Android rules. [Runtime Permissions](runtime-permissions.md) owns the notification permission check, which includes app-wide enablement, and the request UI. Module UI can open the provider's `channelSettingsIntent` when it isn't null.
