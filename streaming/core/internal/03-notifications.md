# Notification actions and errors

[Maintainer guide](README.md) · [Notification provider](../docs/notifications.md) · [Foreground presentation](02-service.md#reserve-and-release-capture-foreground)

Trace Stop and recovery through three places. [StreamingModuleActionReceiver](../src/main/kotlin/io/screenstream/core/manager/StreamingModuleActionReceiver.kt) decodes its target. The [manager](../src/main/kotlin/io/screenstream/core/manager/StreamingModuleManagerImpl.kt) checks whether the launch can still accept commands. The [controller](../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt) owns the attempt or error episode that can change before processing.

## Route Stop and recovery

Check admission when forwarding Stop inline on Main and when queued recovery runs on Main. Match the launch independently of the reported attempt because Stop can arrive before its status.

The [receiver declaration](../src/main/AndroidManifest.xml) is non-exported. The factories create explicit immutable broadcast actions. Stop and recovery use distinct URI authorities. Each target includes the module ID, launch UUID and either an attempt UUID or an error token. Reusing the same live target can yield an equal PendingIntent. Changing the target must preserve the earlier action’s identity.

Decoding requires the expected scheme and authority, exactly three path segments, a nonblank mode ID, two valid UUIDs and no query or fragment. Rebuilding the URI and checking equality rejects alternate spellings that would parse to the same values. Test both a valid encoded module ID and malformed variants.

For Stop, the receiver passes `fromNotification = true` to the manager. Compare [synchronous Stop and queued recovery](../src/test/kotlin/io/screenstream/core/manager/StreamingModuleCommandTest.kt) when a transition starts between calls. The manager catches a command `Exception` so later commands can still route. Check the [controller’s final validation](../docs/module-contract-and-manager.md#route-stream-commands) separately. Stream Start stays in the module’s local controls.

## Deliver Exit

Accept Exit only without a data URI. Dispatch it without an instance lookup.

To check [action scope](../docs/notifications.md#notification-actions), keep all three actions from A. Switch to B. Deliver A’s Stop and recovery first and check that B receives neither. Deliver Exit last and check that B loses admission.

Repeat after [fresh entry](01-manager.md#exit-and-fresh-entry). An old Exit can also close the new entry before any module opens. The receiver calls `exit()` and leaves task changes to the [host](../docs/usage.md#exit-the-app). A delivered action and the end of the [cleanup wait](01-manager.md#wait-for-cleanup) are separate events.

## Reconcile error notifications

The coordinator reconciles slot 1000 only. Its first cancellation cannot clear the two mode-owned cards. Check process-start cleanup separately from reconciliation and Activity recreation.

Follow the [host’s startup policy](../docs/notifications.md#clear-errors-at-process-startup) for the complete set of IDs. In a live process the [manager coordinator](../src/main/kotlin/io/screenstream/core/manager/ModuleErrorNotificationCoordinator.kt) reads the latest state from the same flow after each publication.

1. A running instance with an operation error and an unresponsive instance share one warning target for that launch. Even an error with a null message counts. Changes in detail or delivery settings alone do not renew it.
2. Terminal failure selects a distinct target keyed by launch and message resource. It gets its own attempt even when its visible text matches the warning.
3. A clear state selects cancellation. The first observed target and each observed change get one attempt. The coordinator records the target before calling the provider. A provider exception leaves that attempt recorded.

If a provider calls Exit during a warning and the manager accepts it, the nested reconciliation returns immediately. The outer call reads the latest state after the provider returns and can clear the warning. Intermediate states may be skipped. Check [provider call order](../src/test/kotlin/io/screenstream/core/manager/ModuleErrorNotificationCoordinatorTest.kt) against the latest observed target. A controller’s [detailed error](../docs/notifications.md#error-presentation) can remain visible independently.
