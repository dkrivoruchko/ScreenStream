# ScreenStream Core

Core coordinates streaming modes in a single Android app process. The app registers modes, hosts their Compose UI and supplies notifications. Each mode owns its controller, capture resources and network connections. Core manages which instance may accept work and coordinates consent, runtime permission requests and notification actions.

## Module and stream lifetimes

Opening a mode starts its Service. Every mode requests foreground status before creating its controller so it can prepare and report progress while waiting. Starting a stream is a separate user action. After a successful Stop the same instance can serve another stream.

This is the successful path for one mode. A local Start takes the waiting Service through consent and capture foreground before the controller acquires a projection. A normal Stop returns to waiting after media cleanup.

```mermaid
flowchart TB
    accTitle: Opening a mode and running a stream
    accDescr: The app opens a mode. Its Service waits in the foreground. A local Start obtains consent, prepares capture foreground and acquires a projection. Successful Stop and cleanup return the same instance to waiting.
    Entry["App opens a mode"] --> Waiting["Service waits in foreground"]
    Waiting -->|Local Start| Consent["Obtain screen capture consent"]
    Consent --> Prepare["Enter capture foreground"]
    Prepare --> Capture["Acquire projection and start capture"]
    Capture -->|Stop| Cleanup["Clean up media"]
    Cleanup -->|Success| Waiting
```

Switching modes, restarting, exiting or reporting a terminal failure closes the instance to new work. The [manager’s bounded wait](docs/module-contract-and-manager.md#close-and-replace-an-instance) can end while cleanup continues.

## Host app integration

In this checkout, add `implementation(project(":streaming:core"))` to the consuming Android module. Core supports API 24 and later. See the [module build](build.gradle.kts) and [root SDK settings](../../build.gradle.kts).

1. [Configure the process and Activity hosts](docs/usage.md) and [provide notifications](docs/notifications.md).
2. [Open the initial module](docs/usage.md#open-the-initial-module), observe manager state and [place the module’s content](docs/usage.md#place-module-content).
3. Keep [Exit](docs/usage.md#exit-the-app) available independently of the current capture attempt.

## Implement a streaming mode

1. [Register a mode and implement its controller](docs/module-contract-and-manager.md). Report progress even while waiting for a stream.
2. [Check runtime permissions](docs/runtime-permissions.md) and [obtain consent and a projection](docs/screen-capture.md). The mode decides when it is ready to stream.
3. [Handle Stop and rollback](docs/module-contract-and-manager.md#stop-or-roll-back-an-attempt) and keep cleanup independent of controller progress.

For changes to Core itself, start with the [maintainer guide](internal/README.md).
