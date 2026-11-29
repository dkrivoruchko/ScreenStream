# Core

Core lets a host app open streaming modules, coordinate screen-capture consent and runtime permissions, and present streaming notifications. The guides below describe how the parts work together; KDoc on each declaration defines its exact contract.

| Guide | Covers | Main types |
| --- | --- | --- |
| [Streaming Module Contract and Manager](docs/module-contract-and-manager.md) | Module definitions, instances, commands, shutdown and health | `StreamingModule`, `StreamingModuleService`, `StreamingModuleManager` |
| [Screen Capture Access](docs/screen-capture.md) | Screen-sharing consent and `MediaProjection` acquisition | `ScreenCaptureAccess`, `ScreenCaptureConsentHost`, `ConsentRequestObserver` |
| [Runtime Permissions](docs/runtime-permissions.md) | Permission checks and Activity-root request UI | `RuntimePermission`, `RuntimePermissions`, `RuntimePermissionHost`, `LocalRuntimePermissions` |
| [Streaming Module Notifications](docs/notifications.md) | Foreground notifications, error notifications and notification actions | `StreamingModuleNotifications`, `StreamingModuleActionReceiver` |

## Host app integration

1. Load [`StreamingKoinModule`](src/main/kotlin/io/screenstream/core/StreamingKoinModule.kt) into the process-wide Koin container with the bindings specified in its KDoc. Run Core's Activity hosts, Services and receiver in that process, and resolve Core's Compose hosts from the same container. Keep the container for the process lifetime and reserve `streaming_settings.preferences_pb` for Core. The host module that supplies `Logger` needs a direct compile dependency on the shared logging API.

   When assembling or validating the host graph with the Koin compiler plugin, apply it in the module that starts Koin and declare `io.insert-koin:koin-annotations` there as a direct `implementation` dependency. This makes Core's `@ComponentScan` metadata visible to graph validation, including with `startKoin { modules(StreamingKoinModule::class) }`. With `@KoinApplication` and `startKoin<T>()`, use the `default` configuration for automatic discovery.

2. Set up the [screen-capture consent host](docs/screen-capture.md#participants-and-relationships) and the [runtime permission host](docs/runtime-permissions.md#host-setup).
3. Render the selected module with [`StreamingModuleManager.InstanceContent` and the pane modal hosts](docs/module-contract-and-manager.md#module-ui-and-notifications). Follow the [Exit contract](docs/module-contract-and-manager.md#exit) for app UI and task changes.
4. Supply the [concrete Services](docs/notifications.md#foreground-presentation) in the merged app manifest. The Core library manifest contributes its [notification action receiver](docs/notifications.md#notification-actions).

## How the components connect

```mermaid
flowchart TD
    subgraph ModuleComponent[Module contract and manager]
        Manager[Manager]
        Module[Active module]
        Manager -->|Manages| Module
    end
    Capture[Screen Capture Access]
    Permissions[Runtime Permissions]
    Notifications[Module notifications]
    Module -->|Consent / projection| Capture
    Module -->|Permission checks| Permissions
    Manager -->|Generic problems| Notifications
    Module -->|Foreground / errors| Notifications
```

See [the module lifecycle](docs/module-contract-and-manager.md#how-they-collaborate) for the session sequence from opening through capture and closure.

Core maintainers can start from [Core internals](internal/README.md), which maps each contract to its source and describes how Core is verified.
