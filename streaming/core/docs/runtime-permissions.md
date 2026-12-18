# Check and request runtime permissions

Use [RuntimePermission](../src/main/kotlin/io/screenstream/core/permission/RuntimePermissions.kt) to check access where protected work begins. Request missing access from the Activity. [Screen sharing consent](screen-capture.md) follows a separate process.

## Host setup

[Mount RuntimePermissionHost](../README.md#mount-the-activity-hosts) once at the Activity root with a restoring result registry and the Activity’s lifecycle. Declare the permissions you request in the merged manifest. A fresh host offers notifications if unavailable. Restoring an active request or a dismissed offer preserves the user’s choice.

Inside the host, read `LocalRuntimePermissions.current` for the [RuntimePermissions](../src/main/kotlin/io/screenstream/core/permission/RuntimePermissions.kt) interface. Reading outside a provider throws. A replacement provider must preserve the same contract.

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
4. `Requesting` covers explanation, Android dialog and settings. It lasts until settlement, even if a live check already finds access.

## Request lifetime and outcomes

From a user action on Main, call `tryRequest(permission)`. A true result means the permission is already available or the host accepted the request. Check live access before continuing.

| Condition, in order | Result |
| --- | --- |
| Activity is below `RESUMED` | False |
| Access is available | True, no new UI even if busy |
| A request is active | False, even for the same missing permission |
| Slot is free | True, show an explanation |

Rejected requests are never queued. An accepted request belongs to the Activity root, so it can outlive its screen and survive recreation.

Confirmation requires a resumed Activity. The host rechecks availability, then settles immediately if access is available. Otherwise it launches the system request or opens settings. Dismissing the explanation or a caught launch failure releases the slot.

On resume the host settles a settings visit, or an explanation if access became available. A submitted system request waits for its result across recreation without relaunching. A cancelled result or one missing the requested name ends the request without updating rationale history.

On API 33+, [notification prompt timing](https://developer.android.com/develop/ui/compose/notifications/notification-permission#new-apps) depends on the target SDK. Android controls timing for apps targeting API 32 or lower. Continuing can finish without showing a prompt.

## Rationale history and settings

Pass loaded Android permission names in `initialRationaleHistory`. This seeds saveable history once. Later argument changes leave the local history intact.

The [host](../src/main/kotlin/io/screenstream/core/compose/RuntimePermissionHost.kt) updates local history before calling the latest `onRationaleHistoryUpdate(permissionName, inHistory)`. Persist membership in the app. Updates can repeat. A synchronous callback exception leaves the local change in place and the request can continue.

1. The host records `true` before launching a system request or on a denial result if the permission is required, still denied and Android recommends a rationale. For a name already recorded, a later denial without a rationale recommendation suggests settings. A false recommendation alone cannot establish permanent denial. [Local network permission resets](https://developer.android.com/privacy-and-security/local-network-permission) can make a further request possible even with this history.
2. Record `false` for a confirmed runtime grant. With no active request, the host checks recorded known permission names on resume and clears entries for confirmed required grants.
3. Disabled app-wide notifications also suggest settings when the runtime grant is held or unnecessary. `openSettings(activity)` targets app notification settings for notifications on API 26+, otherwise app details. If launching directly, handle missing or refused destinations and recheck access after failure or return.
