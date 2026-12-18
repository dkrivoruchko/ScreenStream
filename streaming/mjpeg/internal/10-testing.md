# Testing MJPEG

[Maintainer guide](README.md) · [Local tests](#running-local-tests) · [Android](#running-device-tests) · [External client](#lan-peer-runner) · [Results](#inspect-results)

## Choose a check

Choose the smallest environment that can observe the contract. Use the [module build](../build.gradle.kts) for the test runner, resources, Java launcher and dependencies. The Kotlin toolchain, the local test workers and the [Gradle daemon](../../../gradle/gradle-daemon-jvm.properties) have separate settings.

| Question | Where to check |
| --- | --- |
| Does a policy make the right decision for a given input? | Plain JVM with independent expected values |
| How do Android adapters, the settings store or Compose respond? | Robolectric with the relevant SDK and isolated app state |
| Which headers and body does a route produce? | Ktor test host for routing, real CIO for socket and transport behavior |
| Can the device capture, draw and serve an image? | Android instrumentation with system consent and a client reading the network response |
| Can another machine reach the device? | [LAN peer runner](#lan-peer-runner) on a recorded network path |
| Will a browser display the result? | [Viewer tools and browser checks](../tools/web-client/README.md#browser-checks) |

The [library test host](../src/androidTest/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleServiceTest.kt) supplies collaborators for notifications, analytics and permission requests. Check the packaged app separately for its full graph, Android declarations and permission UI. MJPEG owns the boundary between [capture](../../../capture/engine/docs/usage.md#run-a-capture-session), [borrowed JPEGs](../../../capture/encoder-jpeg/docs/usage.md#keep-a-frame) and HTTP. The SDKs own their image and encoder checks.

## Running local tests

From the repository root, run the [local suite](../src/test/kotlin) or select a class with `--tests 'fully.qualified.TestClass'`.

```shell
./gradlew :streaming:mjpeg:testDebugUnitTest
```

A real bind needs a free endpoint. Checks that bind IPv4 and IPv6 separately need both loopback families. The [Ktor test host](https://ktor.io/docs/server-testing.html) processes requests in memory. Its client can combine repeated headers. The pinned client passes the call job to the test engine and awaits the response channel. That handoff alone gives no evidence of a completed transfer over CIO. Use a raw socket for separate header fields and observe completion on the actual transport for shutdown or port reuse. Recheck the [test client](https://github.com/ktorio/ktor/blob/3.6.3/ktor-server/ktor-server-test-host/common/src/io/ktor/server/testing/client/TestHttpClientEngine.kt) when the [pinned Ktor version](../../../gradle/libs.versions.toml) changes.

## Control clocks and callbacks

1. Keep entry, acceptance and completion observable separately. Hold a callback at a known point, run the competing operation, release the callback and wait for the outcome. A `StateFlow` collector can miss intermediate values. Bound waits on real threads and include the missing event in a timeout failure.
2. Advance the clock the code actually reads. The controller heartbeat uses uptime. Address loss, warning cooldowns, bind retry deadlines, PIN records, client history, image repeats and statistics use elapsed realtime. The PIN read and WebSocket send budgets use coroutine timeouts. Discovery scheduling also reads `System.nanoTime()`. [Coroutine virtual time](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-test/) controls work on its own scheduler. Advance simulated Android clocks and drain due work separately. Keep Main available for [Compose synchronization](https://developer.android.com/develop/ui/compose/testing/synchronization).
3. Isolate the Koin context, logger and store. Use a separate preferences path for each store and seed it before construction. Wait for admitted writes before inspecting storage. Compose idleness alone cannot establish disk completion.
4. Establish expected data independently. Compare decoded JPEGs with a changing, known source to show freshness. Check multipart framing through the complete boundary line after the JPEG payload. Check payload writes separately. A server counter alone cannot establish display on a viewer.
5. Release held work even when an assertion fails. Await cleanup, restore any replaced dispatchers and close the test container after its dependents finish. Keep the original failure alongside any cleanup failure.

## Running device tests

> [!WARNING]
> Projection can capture the entire display, including notifications. Diagnostic output may contain JPEGs, screenshots and the window hierarchy. Use a test device with safe content and handle the collected files accordingly.

Select the [instrumented tests](../src/androidTest/kotlin) for the behavior you need. Record the device, build, API level, target SDK, permissions and starting orientation. Keep the device unlocked and verify which display or app the system prompt selects. A test that relies on a particular SystemUI control needs a matching Android build and selector.

From the repository root, select one class or method with the [runner filter](https://developer.android.com/studio/test/command-line#am-instrument-options). Use the fully qualified class name declared in the source. For example, [MjpegStreamingModuleControllerTest.kt](../src/androidTest/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleControllerTest.kt) declares `MjpegStreamingModuleControllerDeviceTest`. Append `#method` to select one method. The LAN check requires the separate runner below.

```shell
./gradlew :streaming:mjpeg:connectedDebugAndroidTest \
  '-Pandroid.testInstrumentationRunnerArguments.class=io.screenstream.mjpeg.MjpegStreamingModuleControllerDeviceTest'
```

The capture host requires a test APK targeting API 37. Vary the device API for this fixture. Checking [permission rules](../../core/docs/runtime-permissions.md) with other target SDKs requires a different host or build. For [consent reuse](../../core/docs/screen-capture.md#reuse-and-invalidation) check the API 33/34 boundary. Record the system build for checks that rely on the projection stop control. A skipped or unrecognized prompt provides no evidence of a successful interaction.

### LAN peer runner

[lan_peer.py](../tools/android-tests/lan_peer.py) selects `io.screenstream.mjpeg.MjpegStreamingModuleControllerLanPermissionTest` on API 37+ and acts as an external HTTP client. It needs Python, `adb`, the installed debug library test APK targeting API 37 and an active Wi-Fi, Ethernet or Other interface with exactly one private IPv4 address. Start with local network permission denied. Revoking it during instrumentation can terminate the process.

The check serves the packaged logo and uses an instrumentation grant. It does not exercise the system permission dialog or screen capture. Console mode requires `eth0` at `10.0.2.15` and a serial matching the console port.

For an already running API 37+ emulator, adjust the serial, console port, installed component and output directory for the selected device.

```shell
./gradlew :streaming:mjpeg:assembleDebugAndroidTest
adb -s emulator-5554 install -r -t streaming/mjpeg/build/outputs/apk/androidTest/debug/mjpeg-debug-androidTest.apk
adb -s emulator-5554 shell pm revoke io.screenstream.mjpeg.test android.permission.ACCESS_LOCAL_NETWORK
python3 -B streaming/mjpeg/tools/android-tests/lan_peer.py \
  --serial emulator-5554 --component io.screenstream.mjpeg.test/androidx.test.runner.AndroidJUnitRunner \
  --topology emulator-console --interface eth0 --console-port 5554 --output /private/tmp/mjpeg-lan-evidence
```

Loopback checks the listener on the device. The emulator console redirects traffic to the guest Ethernet endpoint and needs an authenticated console. Use `--topology direct` with the selected interface and omit `--console-port` for a routed peer. Report the actual route. Even a successful remote request cannot establish kernel enforcement independently of MJPEG's listener selection.

[Local helper checks](../tools/android-tests/test_lan_peer.py) use sockets and mocks without Android. Run `python3 -B -m unittest discover -s streaming/mjpeg/tools/android-tests` from the repository root.

## Restore the device

End projection and close clients. Check that the Service and listeners have retired, then restore rotation, permissions and any other changed state. Once the peer helper recognizes the denied phase, it attempts to restore the denied LAN permission after instrumentation. Inspect `cleanup.json` and verify the final grant. Record any incomplete cleanup even on a failed run.

## Inspect results

- Local XML and HTML are under `streaming/mjpeg/build/test-results/testDebugUnitTest/` and `streaming/mjpeg/build/reports/tests/testDebugUnitTest/`.
- Instrumentation results are under `streaming/mjpeg/build/outputs/androidTest-results/` and `streaming/mjpeg/build/reports/androidTests/`. Check which additional files reached the host. Collect needed diagnostics from the test APK's `cache/mjpeg-device-evidence/` before uninstalling it.
- For an external peer run, look for the instrumentation log, phase records, cleanup and `summary.json` in its output directory. The helper checks that the start and success reports identify the same LAN test method. Both peer phases must occur between those reports, denied first and granted second. The runner must finish successfully. The helper writes the summary only after cleanup succeeds. A failed run can leave partial records.

Record the command, environment, selected checks, result paths and limits with the change. Separate compilation from execution. Distinguish fresh results, skips, filtered methods and work that never ran. `UP-TO-DATE` and `FROM-CACHE` supply no fresh execution evidence.
