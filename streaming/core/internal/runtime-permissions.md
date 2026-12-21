# Runtime permissions

[Maintainer guide](README.md) · [Activity hosts](app-integration.md#mount-the-activity-hosts) · [Packaged checks](testing.md#interactive-checks-in-the-packaged-app)

Use [RuntimePermission](../src/main/kotlin/io/screenstream/core/permission/RuntimePermissions.kt) to check access where protected work begins. Request missing access from the Activity. [Screen sharing consent](screen-capture.md) follows a separate process.

## Host setup

[Mount RuntimePermissionHost](app-integration.md#mount-the-activity-hosts) once at the Activity root with a restoring result registry and the Activity’s lifecycle. Declare the permissions you request in the merged manifest. A fresh host offers notifications if unavailable. Restoring an active request or a dismissed offer preserves the user’s choice.

A missing Activity fails host setup. Inside the host, read [LocalRuntimePermissions.current](../src/main/kotlin/io/screenstream/core/compose/LocalRuntimePermissions.kt) for the [RuntimePermissions](../src/main/kotlin/io/screenstream/core/permission/RuntimePermissions.kt) interface. Reading outside a provider throws. A replacement provider must preserve the same contract.

## Permission meanings

| Entry | Core’s availability check |
| --- | --- |
| `Notifications` | App-wide notifications enabled on every API and `POST_NOTIFICATIONS` granted from API 33. |
| `LocalNetwork` | Requires `ACCESS_LOCAL_NETWORK` only when both device and target SDK are 37 or higher. Otherwise Core returns `true`. |
| `RecordAudio`, `Microphone`, `DeviceAudio` | `RECORD_AUDIO` granted. Select the explanation matching the requested feature. |

Audio entries share the grant, one state flow and any active request within the host. The checks exclude manifest declarations, individual notification channels and other prerequisites. Use the provider’s [channel check](notifications.md#delivery-and-permissions) when delivery matters.

## Check before acting

In a Service or other non-UI code, use the permission’s `isGranted(context)`. In UI, check `permissions.isGranted(permission)` and whether the original action still applies. Recheck both after a request and handle loss of access during the operation.

On Main, call `state(permission)` to obtain a flow of UI hints. The host initializes it on the first `state` call for that Android permission name. It refreshes observed states on resume, on successful `tryRequest` and when a request ends.

1. `Granted` records the last successful check.
2. `Requestable` lets the UI offer a request. The slot may be busy and Android can decline to show a prompt.
3. `SettingsSuggested` points to [settings](#rationale-history-and-settings) based on current availability and history.
4. `Requesting` covers explanation, Android dialog and settings. It takes precedence until the request ends, even if a live check already finds access.

## Request lifetime and outcomes

From a user action on Main, call `tryRequest(permission)`. A true result means the permission is already available or the host accepted the request. Check live access before continuing.

| Condition, in order | Result |
| --- | --- |
| Activity is below `RESUMED` | False |
| Access is available | True, no new UI even if busy |
| A request is active | False, even for the same missing permission |
| Slot is free | True, show an explanation |

Rejected requests are never queued. An accepted request belongs to the Activity root, so it can outlive its screen and survive recreation.

On API 33+, [notification prompt timing](https://developer.android.com/develop/ui/compose/notifications/notification-permission#new-apps) depends on the target SDK. Android controls timing for apps targeting API 32 or lower. Continuing can finish without showing a prompt.

## Restore one request

The [host](../src/main/kotlin/io/screenstream/core/compose/RuntimePermissionHost.kt) saves one active permission and its phase.
It confirms only the current explanation while the Activity is resumed. It rechecks access, then sets the next phase **before** launch so an inline result can settle the correct request.

| Phase | What ends the request |
| --- | --- |
| `Explanation` | Dismissal or access available at confirmation or resume. Otherwise confirmation advances to a system dialog or settings. |
| `SystemDialog` | A permission result or a caught launch failure. Resume alone keeps the request active. |
| `Settings` | Resume after opening settings, even if access is still denied, or a caught launch failure. |

Register the permission launcher unconditionally. A recreated Activity can receive a raw result before composition registers the launcher.
Wait for that result without relaunching. On delivery require `SystemDialog` and use the active permission’s Android name.
Cancellation or an absent entry ends the request without updating rationale history. Refresh from live checks even when the grant and result disagree.

## Rationale history and settings

Pass loaded Android permission names in `initialRationaleHistory`. This seeds saveable history once. Later argument changes leave the local history intact.

The host updates local history before calling the latest `onRationaleHistoryUpdate(permissionName, inHistory)`. Persist membership in the app. Updates can repeat. A synchronous callback exception leaves the local change in place and the request can continue.

1. The host records `true` before launching a system request or on a denial result if the permission is required, still denied and Android recommends a rationale. For a name already recorded, a later denial without a rationale recommendation suggests settings. A false recommendation alone cannot establish permanent denial. [Local network permission resets](https://developer.android.com/privacy-and-security/local-network-permission) can make a further request possible even with this history.
2. Record `false` only after confirming the required grant, even after a positive result. On idle resume, recheck each distinct known name in history. A held notification grant can clear history while app-wide delivery remains disabled.
3. Disabled app-wide notifications also suggest settings when the runtime grant is held or unnecessary. `openSettings(activity)` targets app notification settings for notifications on API 26+, otherwise app details. If launching directly, handle missing or refused destinations and recheck access after failure or return.

## Verify a change

1. Vary device and target SDK independently in the [permission checks](../src/test/kotlin/io/screenstream/core/permission/RuntimePermissionTest.kt). Check the package on a settings intent separately from the grant after return.
2. Test [request admission and refresh](../src/test/kotlin/io/screenstream/core/compose/RuntimePermissionHostTest.kt) independently of those checks.
3. For a [restored settings visit](../src/test/kotlin/io/screenstream/core/compose/RuntimePermissionRestorationTest.kt), inspect the flow before resume. Expect `Requesting` without a second launch. Resume must release the slot.
