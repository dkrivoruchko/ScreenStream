# Runtime Permissions

[Core](../README.md) · [Streaming Module Contract and Manager](module-contract-and-manager.md)

Core defines the Android runtime permissions that modules use, with their checks, and provides Activity-root request UI through `RuntimePermissionHost`. Screen-sharing consent is separate and belongs to [Screen Capture Access](screen-capture.md).

## Participants and relationships

- **Permission definitions.** Each `RuntimePermission` names an Android permission and when its grant is required. Context-based checks work from UI, Services and process work.
- **Activity permission host.** `RuntimePermissionHost` provides `RuntimePermissions` through `LocalRuntimePermissions` and owns explanations, Android launchers and local request state. Its lifetime follows the Activity root.
- **Modules.** UI requests missing permissions; protected work checks current availability and decides whether an operation can proceed.

## How they collaborate

1. The module checks current availability before protected work.
2. When a permission is missing, a user action in module UI calls `tryRequest`.
3. If the host admits a request for a missing permission, it shows an explanation. On confirmation, the host rechecks availability and settles immediately if the permission is available. Otherwise, it requests the permission from Android or opens the app's settings.
4. When the request ends, the host rechecks permissions the UI has observed and updates their state.
5. The module checks availability again and decides whether the original action still applies.

Admission to request UI, Android's approval and the module's readiness to act are separate outcomes. A `true` result from `tryRequest` isn't authorization.

## Permission meanings

| Entry | Android permission | Runtime grant required |
| --- | --- | --- |
| `Notifications` | `POST_NOTIFICATIONS` | On API 33+. Availability also requires notifications to be enabled app-wide, on every API. |
| `LocalNetwork` | `ACCESS_LOCAL_NETWORK` | When both the device and the app's target SDK are API 37+. |
| `RecordAudio`, `Microphone`, `DeviceAudio` | `RECORD_AUDIO` | Always. |

The three audio entries differ only in their explanation; they share one grant, one `PermissionState` and one request. Checks cover the runtime grant, plus app-wide enablement for notifications. Channel settings, manifest declarations and other prerequisites aren't checked; channel-aware delivery belongs to [Streaming Module Notifications](notifications.md#delivery-and-permissions).

## Current authorization versus UI state

`isGranted` answers whether a permission is available now. Protected work needs this check, but it doesn't cover other prerequisites, and the module remains responsible if authority is lost after the check.

`PermissionState` is the host's last-known UI hint: `Granted`, `Requestable`, `SettingsSuggested` or `Requesting`. The host initializes each hint on first observation and refreshes observed hints on Activity resume, after a successful `tryRequest` and when a request settles. An active request stays `Requesting` until it settles, even if `isGranted` already reports availability. `SettingsSuggested` can reflect disabled app-wide notifications when the runtime grant is held or unnecessary. For a required, denied permission, it can also reflect the disappearance of a previously recommended rationale. Rationale history can suggest permanent denial without establishing it.

Android 17 can reset the request denial count for `ACCESS_LOCAL_NETWORK` after an earlier Nearby devices denial or a later revocation, giving the app further request opportunities. If saved rationale history outlasts such a reset, it can suggest Settings even when Android would allow another request. [Android local network permission guide](https://developer.android.com/privacy-and-security/local-network-permission#permission-reset-counter).

## Request lifetime and outcomes

`tryRequest` and confirmation of an open explanation require a resumed Activity. It returns true without opening UI when the permission is already available, even when the slot is occupied. For a missing permission, it admits an explanation only when the single request slot is free. Rejected requests aren't queued. An admitted request belongs to the Activity root, can outlive the requesting screen and keeps its slot through Android's dialog or a settings visit, across Activity recreation.

The host settles when a permission result arrives, including cancellation. It also settles on return from settings, on explanation dismissal, after a caught launch failure, or when a live check finds the permission available on confirmation or on Activity resume with an open explanation. It then rechecks availability. A fresh host offers notifications when unavailable; restored state preserves the prior choice. Modules request the other permissions.

On Android 13+, **Continue** can trigger the notification permission prompt only if the host app targets API 33 or higher. For hosts targeting API 32 or lower, Android controls when the compatibility prompt appears based on Activity launch and notification channel creation. **Continue** can settle without showing a prompt. Users can enable notifications in the app's notification settings. [Android notification permission guide](https://developer.android.com/develop/ui/compose/notifications/notification-permission#new-apps).

## Host setup

Mount one `RuntimePermissionHost` at the Activity root around content that reads `LocalRuntimePermissions`. Use the Activity's lifecycle and an Activity Result registry that restores in-flight results across Activity recreation. Declare the runtime permissions the app requests in its merged manifest. Supply loaded `initialRationaleHistory`: Android permission names for which a rationale was previously recommended, not grants. This seeds the host's local saveable history.

The host updates that history before invoking `onRationaleObserved(permissionName, observed)`: `true` records a rationale recommendation; `false` removes the name after a runtime grant is confirmed. On Activity resume with no active request, it rechecks known permissions in the history and removes any whose required runtime grant is now held. The app owns persistence. An ordinary synchronous exception from the callback leaves the local update in effect and allows the request flow to continue.

The [host KDoc](../src/main/kotlin/io/screenstream/core/compose/RuntimePermissionHost.kt) defines seed and callback lifetime details. An app can instead provide another `RuntimePermissions` implementation through `LocalRuntimePermissions`; it must keep the interface KDoc contract.
