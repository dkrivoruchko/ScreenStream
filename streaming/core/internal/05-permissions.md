# Runtime permission requests

[Maintainer guide](README.md) · [Permission contract](../docs/runtime-permissions.md) · [Activity hosts](../docs/usage.md#mount-the-activity-hosts)

[RuntimePermissionHost](../src/main/kotlin/io/screenstream/core/compose/RuntimePermissionHost.kt) keeps one request slot at the Activity root. Its lifetime can exceed that of the screen that requested permission. [Screen capture consent](04-capture.md) has a separate coordinator, launcher and result identity.

## Check live grants

Key permission flows and rationale history by Android permission name. The three audio explanations share one grant. A settings visit ends on resume, while a submitted system request needs its result. Refresh observed hints and recheck live availability before protected work.

[RuntimePermission](../src/main/kotlin/io/screenstream/core/permission/RuntimePermissions.kt) combines the grant requirement with the live check. When a hint appears wrong, isolate the inputs.

1. `Notifications` needs a runtime grant from API 33. App-wide notification enablement matters at every level. [Channel delivery](../docs/notifications.md#delivery-and-permissions) adds a separate check.
2. `LocalNetwork` requires a grant only when both device and target SDK reach 37. Vary each independently.
3. `RecordAudio`, `Microphone` and `DeviceAudio` use `RECORD_AUDIO`. The selected entry chooses the explanation. They share the same flow and active request within the host.

The host creates a flow on the first `state` call for that name and refreshes observed names on resume, accepted requests and settlement. An active request takes precedence when publishing `Requesting`. The live grant can already have changed. Check [request admission and refresh](../src/test/kotlin/io/screenstream/core/compose/RuntimePermissionHostTest.kt) independently of the permission predicates. A missing Activity fails host setup. Reading [LocalRuntimePermissions](../src/main/kotlin/io/screenstream/core/compose/LocalRuntimePermissions.kt) without a provider also fails.

## Restore one request

The host saves the active permission and phase. A fresh host offers notifications if unavailable. Restoring an idle host preserves a dismissal. [Request admission](../docs/runtime-permissions.md#request-lifetime-and-outcomes) requires a resumed Activity. While resumed, an available permission returns true even if another request occupies the slot. A missing permission needs an empty slot. Rejected requests never queue.

| Phase | What settles it |
| --- | --- |
| `Explanation` | Dismissal or access available at confirmation or resume. Confirm only while resumed and still showing this explanation. If access is missing, confirmation advances the phase before launch. |
| `SystemDialog` | A permission result, including cancellation or an absent entry, or a caught launch failure. Resume alone keeps the request active. |
| `Settings` | Resume after opening settings or a caught launch failure. |

Register the permission launcher unconditionally. The restored registry can receive a raw result before composition registers the launcher. When delivery occurs, require the system-dialog phase and use the active permission name. An absent result ends the request without a rationale update. Refresh from live checks after settlement, including when the result and actual grant disagree.

To distinguish a restored settings visit from a new request, inspect the flow before resume. It should remain `Requesting` with no second launch. Resume must release the slot even if the grant is still denied.

## Update rationale history

[History](../docs/runtime-permissions.md#rationale-history-and-settings) records names for which Android recommended a rationale. The initial set seeds a saveable local snapshot. Later arguments cannot overwrite it. The host updates local membership before calling the latest `onRationaleHistoryUpdate`. Reports can repeat. A synchronous callback exception leaves the local change intact. The host app owns persistence.

Before launching a system request and on a denial result, the host records the name if Android recommends a rationale for a required, denied permission. If that recommendation disappears while denial continues, the host can suggest settings. This hint cannot establish permanent denial. Disabled app-wide notifications also suggest settings when the runtime grant is held or unnecessary.

Check the actual required grant before removing a name, including after a positive result. On idle resume, recheck known names in history once per distinct permission. A held notification grant can clear history even while app-wide delivery remains disabled.

The notification settings route uses app notification settings on API 26+ and app details earlier. Other entries use app details. Check the package on the launched intent and the permission state after return separately.
