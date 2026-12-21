# Testing MJPEG mode

[Maintainer guide](README.md) · [Controller](controller.md) · [Listeners](listeners.md) · [Settings](settings.md) · [Capture](capture.md) · [HTTP server](http.md) · [JPEG delivery](jpeg-delivery.md) · [Web client](web-client.md) · [Core testing](../../core/internal/testing.md)

[Choose a check](#choose-a-check) · [Local tests](#run-local-tests) · [Device tests](#run-device-tests) · [LAN peer](#lan-peer-runner) · [Packaged app](#check-the-packaged-app-in-a-browser) · [Restore](#restore-the-device) · [Results](#inspect-results)

## Choose a check

Start with the [owner of the change](README.md#find-the-owner-of-a-change). Choose a check
that can expose the failure. A listening socket, a complete JPEG response and a new picture
visible in a browser are three separate observations.

| Change | Check | Expected result |
| --- | --- | --- |
| PIN limits | [Plain JVM](../src/test/kotlin/io/screenstream/mjpeg/http/HttpAccessTest.kt) | With limiting on, the fifth mistake blocks the submitting peer. Another peer can still sign in. |
| Settings persistence | [Robolectric](../src/test/kotlin/io/screenstream/mjpeg/settings/MjpegSettingsTest.kt) | A failed write preserves the previous bytes. A later save can succeed. |
| Address selection | [Robolectric and Compose](../src/test/kotlin/io/screenstream/mjpeg/MjpegControllerNetworkTest.kt) | Reclassifying an address as Wi-Fi without permission can prevent an already queued Start. |
| HTTP routes | [Ktor test host](../src/test/kotlin/io/screenstream/mjpeg/http/web/WebRoutesTest.kt) | Retiring a listener during a PIN read returns `503` without charging an attempt. |
| Listener cleanup | [Real CIO listener](../src/test/kotlin/io/screenstream/mjpeg/http/HttpListenerTest.kt) | After shutdown the parent job can finish and the port can bind again. |
| Capture and delivery | [Device tests](#run-device-tests) | Both a new JPEG and the existing multipart response show the changed target. |
| LAN permission | [External peer](#lan-peer-runner) | The peer receives the logo only after the grant. The original loopback client keeps receiving it. |
| Browser recovery | [Viewer tests](web-client.md#verify-a-change) and [packaged app](#check-the-packaged-app-in-a-browser) | A denial removes the picture. After readmission, verify live changes at the viewer. |

MJPEG tests cover the handoff from [capture](../../../capture/engine/docs/usage.md#run-a-capture-session)
through [borrowed JPEGs](../../../capture/encoder-jpeg/docs/usage.md#keep-a-frame) to HTTP.
The SDKs own their pixel and encoder checks.

## Run local tests

Run commands on this page from the repository root. The [module build](../build.gradle.kts)
uses JDK 17 for the Kotlin toolchain and JDK 21 for resource-enabled unit tests. Check the
[Gradle daemon](../../../gradle/gradle-daemon-jvm.properties) separately. It uses JDK 21.
The [root build](../../../build.gradle.kts) sets the Android SDK versions.

Select a class by its declared name. For example,
[MjpegControllerNetworkTest.kt](../src/test/kotlin/io/screenstream/mjpeg/MjpegControllerNetworkTest.kt)
also declares `MjpegControllerLanTest`. Run that class or the [local suite](../src/test/kotlin).

```shell
./gradlew :streaming:mjpeg:testDebugUnitTest \
  --tests 'io.screenstream.mjpeg.MjpegControllerLanTest'
./gradlew :streaming:mjpeg:testDebugUnitTest
```

For a single method, append a dot and the method name inside the quotes. For multiple
Robolectric SDKs, add a trailing `*` to match names with or without an SDK suffix.
Compare the XML test cases with the applicable `@Config` and check for skipped variants.
For local network access, vary device and target SDK independently across 36 and 37.

Use the [viewer commands](../tools/web-client/README.md#commands) for the authored browser
scripts and generated asset. For the [LAN helper tests](../tools/android-tests/test_lan_peer.py),
use Python 3 with local sockets and mocks. No Android device is required.

```shell
python3 -B -m unittest discover -s streaming/mjpeg/tools/android-tests
```

### Choose the HTTP transport

Use [in-memory requests](https://ktor.io/docs/server-testing.html) for routing. The test client
can combine repeated headers. When changing the [pinned Ktor version](../../../gradle/libs.versions.toml),
recheck how the [test client](https://github.com/ktorio/ktor/blob/3.6.3/ktor-server/ktor-server-test-host/common/src/io/ktor/server/testing/client/TestHttpClientEngine.kt)
passes the call job to the test engine and waits for the response channel. That handoff alone
cannot prove a completed transfer over CIO.

Use a [raw socket](../src/test/kotlin/io/screenstream/mjpeg/http/HttpTestFixture.kt) for
separate header fields. Observe transport completion and port reuse independently. A
[timeout](../src/test/kotlin/io/screenstream/mjpeg/http/HttpTestClientTest.kt) or local close
cannot prove peer closure. Real binds need a free endpoint. The
[dual-stack recovery test](../src/test/kotlin/io/screenstream/mjpeg/http/KtorHttpDeliveryTest.kt)
occupies `::1` while serving `127.0.0.1` on the same port. It requires both loopback families.

### Control clocks and callbacks

1. Hold a callback at a known point, trigger the competing operation, release the callback and
   await the outcome. Observe entry, acceptance and completion separately. A `StateFlow` collector
   can miss intermediate values. Bound real-thread waits and name the missing event on timeout.
2. Advance the clock the decision reads. The [heartbeat](../src/test/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleControllerTest.kt)
   uses uptime. [Listener loss](listeners.md#network-loss-deadline), warning cooldowns, bind
   retries, PIN records, client history, image repeats and statistics use elapsed realtime.
   Simulate deep sleep to advance elapsed time alone.
3. PIN reads and WebSocket sends use coroutine timeouts.
   [Virtual time](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-test/) controls
   work on its own scheduler. Advance Android clocks and drain due work separately. Keep Main
   available for [Compose synchronization](https://developer.android.com/develop/ui/compose/testing/synchronization).
4. Isolate [Koin and logging](../src/test/kotlin/io/screenstream/mjpeg/MjpegKoinTestRule.kt).
   Give each [settings store](../src/test/kotlin/io/screenstream/mjpeg/settings/MjpegSettingsFixture.kt)
   its own path. Seed it before construction and wait for admitted writes before inspecting bytes.
   Compose idleness alone cannot establish disk completion.
5. Set expectations independently. Compare decoded pictures with a known changing source.
   Check [payload writes](jpeg-delivery.md#writing-jpeg-and-mjpeg) separately from multipart
   framing through the complete boundary line after the payload.
6. Release held work even on failure. Await cleanup, restore replaced dispatchers and close Koin
   after its dependents finish. Preserve the original failure alongside any cleanup failures.

## Run device tests

Connect only the intended unlocked test device. The [runner filter](https://developer.android.com/studio/test/command-line#am-instrument-options)
selects a class or method. It does not select a device.

Gradle installs a single [library test APK](https://developer.android.com/studio/projects/android-library)
containing MJPEG and its dependencies. AndroidJUnitRunner targets that same APK
(`io.screenstream.mjpeg.test`), separate from the ScreenStream app. The runner and the code
under test share a process and UID. State can persist between test methods.

> [!WARNING]
> Capture tests can end another app’s [projection](https://developer.android.com/media/grow/media-projection#resource_recovery)
> and share the entire display, including notifications. Use safe test content. Protect diagnostic
> JPEGs, screenshots and window hierarchies. After rotation tests, [verify restoration](#restore-the-device)
> even if a test failed.

Record the model, system build, API, target SDK, starting grants, orientation and rotation policy.
The [test host](../src/androidTest/kotlin/io/screenstream/mjpeg/MjpegDeviceTestHost.kt) launches
a test Activity, stores settings in the test package’s cache and requires exclusive use of Koin.
It uses the production Service, Engine and CIO with test collaborators for notifications,
analytics and permission requests. Check the full graph, manifest and permission UI in the
[packaged app](#check-the-packaged-app-in-a-browser).

The host requires a test APK targeting API 37. Vary the device API. Testing other target SDKs
on Android needs a different host or build. For [consent reuse](../../core/internal/screen-capture.md#reuse-and-invalidation),
compare API 33 and 34. After a successful user Stop and cleanup, API 33 can reuse consent.
API 34 and later require fresh consent on every Start.

Use the declared class name or `Class#method`. For example,
[MjpegStreamingModuleControllerTest.kt](../src/androidTest/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleControllerTest.kt)
declares `MjpegStreamingModuleControllerDeviceTest`. The filter below excludes the
[LAN permission test](#lan-peer-runner). Even in a full run, that test skips without the peer’s
`lanRunId`. If you need files from the device cache, see [Inspect results](#inspect-results)
before running Gradle.

```shell
./gradlew :streaming:mjpeg:connectedDebugAndroidTest \
  '-Pandroid.testInstrumentationRunnerArguments.class=io.screenstream.mjpeg.MjpegStreamingModuleControllerDeviceTest'
```

### Interpret device checks

1. In the controller restart test, require red followed by green on both `/jpeg` and the same
   multipart connection on each Start. Compare [statistics](../src/androidTest/kotlin/io/screenstream/mjpeg/ui/main/MjpegStatisticsUi.kt)
   against each attempt’s own baseline. Stop preserves totals and removes current FPS. Exit must
   end the response, release the Service and allow the port to bind again.
2. For approval after Exit, establish shutdown first, then confirm the old Activity result
   arrived. The old listener must stay closed and the next capture must request consent again.
   If Android dismissed the dialog before approval, the late result was never exercised.
3. In [MjpegCaptureSessionDeviceTest](../src/androidTest/kotlin/io/screenstream/mjpeg/MjpegCaptureSessionTest.kt),
   check the selected display and match SystemUI selectors to the build. The driver selects
   whole-display capture when offered. The system stop chip check requires API 35 or later.
   A skipped test or unidentified prompt leaves that interaction unverified.
4. For rotation, verify that platform dimensions actually swap, the Activity is recreated and
   both responses show a changed target on the same attempt. For invalid crop, confirm suspension
   and recovery to a fresh 320 × 192 image without new consent.
5. To check the [multipart client](../src/androidTest/kotlin/io/screenstream/mjpeg/http/media/JpegResponseTest.kt),
   select `io.screenstream.mjpeg.http.media.MjpegMultipartReaderTest` for framing or
   `io.screenstream.mjpeg.http.media.MjpegMultipartConnectionTest` for socket deadlines and
   response termination. A partial next boundary must never count as a frame.

### LAN peer runner

[lan_peer.py](../tools/android-tests/lan_peer.py) selects
`io.screenstream.mjpeg.MjpegStreamingModuleControllerLanPermissionTest` and acts as an external
HTTP client. Use Python 3, `adb`, a running API 37+ device and the debug library test APK
targeting API 37. The runner needs `run-as` access to that test package. Select an active Wi-Fi,
Ethernet or Other interface with exactly one private, non-loopback, non-link-local IPv4 address.

**Start with local network permission denied.** Revocation during instrumentation can kill the
process. Use only the library test package. For an already running emulator, match the serial
to the console port and verify guest `eth0` has address `10.0.2.15`. Check the APK path, runner
component and output directory for your setup.

```shell
./gradlew :streaming:mjpeg:assembleDebugAndroidTest
adb -s emulator-5554 install -r -t streaming/mjpeg/build/outputs/apk/androidTest/debug/mjpeg-debug-androidTest.apk
adb -s emulator-5554 shell pm revoke io.screenstream.mjpeg.test android.permission.ACCESS_LOCAL_NETWORK
python3 -B streaming/mjpeg/tools/android-tests/lan_peer.py \
  --serial emulator-5554 --component io.screenstream.mjpeg.test/androidx.test.runner.AndroidJUnitRunner \
  --topology emulator-console --interface eth0 --console-port 5554 --output /private/tmp/mjpeg-lan-evidence
```

Console mode uses emulator console redirection to guest Ethernet and needs console access
with authentication when requested. For a routed peer use `--topology direct`, specify the
device interface and omit `--console-port`. Record the actual route. A loopback request or
`adb` forwarding to loopback only checks the local listener. Neither peer topology alone
establishes physical Wi-Fi or kernel enforcement independently of MJPEG’s listener selection.

1. With permission denied, expect the permission action at the selected address, no listener
   there and no response bytes at the peer. A partial HTTP response fails this check.
2. Instrumentation grants access. On the same endpoint, verify the packaged logo on `/jpeg`
   and in the first complete `/mjpeg` part, including the next boundary. The original loopback
   client must continue making progress. Exit must free both endpoints while access is still granted.
3. For coordination failures, compare the run ID, endpoint, interface and logo across phases.
   The device waits 45 seconds per receipt. Console setup and the probe share up to 30 seconds,
   with up to ten seconds for receipt delivery. Check [restoration](#restore-the-device) even
   if a phase fails.

This test uses no projection or system permission dialog. Verify both in the packaged app.

## Check the packaged app in a browser

Use a trusted test network and harmless changing content. The app serves
[unencrypted HTTP](../docs/server.md#links-the-app-shares). Confirm the browser uses the intended
route. Run the checks relevant to the change. For a full run, include
[Core’s interactive checks](../../core/internal/testing.md#interactive-checks-in-the-packaged-app)
in the same app and browser session.

### Browser access

1. Before Start, open the plain address and port shown in the app. With
   [PIN protection](../README.md#control-access) enabled, use a clean browser session. Expect a
   PIN prompt. A protected link or an existing cookie can bypass it. A wrong PIN must leave the
   picture inaccessible. Enter the correct PIN and check the inactive picture. Hide the PIN
   before sharing.
2. For [local network permission](../../core/internal/runtime-permissions.md#permission-meanings),
   use an external viewer and a matching Wi-Fi or Ethernet address on device and target SDK 37+.
   Denial must leave that endpoint unavailable. Grant through the system UI. Confirm the endpoint
   becomes ready, then check live content after Start. If unreachable, inspect the route,
   [network filter](../docs/settings.md#connection) and grants. The default filter excludes
   loopback. Record an unconfirmed route as unverified.
3. On a network change, compare an affected viewer with one on an unrelated endpoint.
   Check existing streams and fresh connections separately. Record a ready row that no longer
   accepts requests. If the last ready address disappears, check the
   [countdown](listeners.md#network-loss-deadline). Recovery before expiry keeps the attempt.
   Once automatic Stop wins, recovery needs another Start.

### Live picture

On **every Start**, distinguish consent when required, app readiness, the first decoded live
marker visible at the viewer and a later change in that marker. Record the last confirmed stage
if startup fails. A connected page, rising counter or retained picture cannot prove freshness.

1. Check continuous MJPEG and individual JPEGs using the [browser methods](../README.md#watch-in-a-browser)
   or [media links](../docs/server.md#images).
2. After rotation or live scaling, check orientation, visible edges, proportions and decoded
   dimensions against the captured region and [image settings](../docs/settings.md#image).
   Account for crop, deliberate stretching and browser zoom. Confirm a new marker.
3. For encoder changes, compare **Auto** and **Standard** across starts. Change the encoder
   only while fully stopped. Require fresh decodable JPEGs with each choice.

Browser output from a Release APK demonstrates integration through HTTP. It cannot establish
exact RGBA pixels, the backend selected by Auto, coverage of other ABIs or resource release.
See the Engine’s [coverage limits](../../../capture/engine/internal/testing.md#choose-a-check)
and [projected frames](../../../capture/engine/internal/image-oracles.md#real-projection-rgba)
or the encoder’s [native evidence](../../../capture/encoder-jpeg/internal/testing.md#native-artifact-evidence)
and [freshness checks](../../../capture/encoder-jpeg/internal/image-oracles.md#establish-freshness).

### Stop, restart and Exit

1. Keep access and the address unchanged. Leave the viewer open. After
   [Stop](../README.md#stop-sharing), allow for buffered pictures. Expect the configured logo
   or last frame and a reachable server. Further source changes must not appear.
2. Start again without reloading. Repeat the live marker check and compare with the initial Start.
3. Exit or switch modes. Verify the MJPEG connection ends and a fresh request to the old
   endpoint no longer reaches that server. The browser can still show a previous image.

### Browser compatibility

Compare browsers only when requested. For broad coverage use desktop Edge, Safari and Firefox,
Safari and Chrome on iPhone, and Chrome on another available Android phone. Keep the source
fixed where possible.

1. In each browser, check both streaming methods, decoded dimensions, available controls and
   return from the background. Record the transition, whether fresh pictures return and whether
   a reload was needed. For picture in picture, verify continued updates inside the window.
2. Exercise shared settings and access transitions once. To isolate a difference, vary either
   the source or the viewer while holding the other fixed. Follow the
   [browser checks](../tools/web-client/README.md#browser-checks) for viewer-specific changes.

## Restore the device

1. End projection and close clients. Verify Service and listener shutdown.
2. For LAN runs, check `cleanup.json`. After recognizing the denied phase, the helper attempts
   to restore denial once instrumentation ends. Verify the actual grant. The helper attempts to
   remove a confirmed console mapping. If the add reply was lost, ownership is uncertain.
   Inspect the reported mapping before taking further action.
3. Restore the original rotation, automatic rotation, permissions, network state and settings.
   Report unresolved cleanup even when a test failed.

## Inspect results

| Check | Where to look |
| --- | --- |
| Local tests | XML in `streaming/mjpeg/build/test-results/testDebugUnitTest/` and HTML in `streaming/mjpeg/build/reports/tests/testDebugUnitTest/` |
| Device tests | `streaming/mjpeg/build/outputs/androidTest-results/` and `streaming/mjpeg/build/reports/androidTests/` |
| Device diagnostics | Check which JPEGs, screenshots and other files reached the host. |
| LAN peer | In the run directory under `--output`, inspect `instrumentation.log`, phase requests and peer receipts, `cleanup.json` and `summary.json`. |

Gradle normally uninstalls the library test APK after the run, removing its cache. If you
need the on-device files, install the debug test APK and [run instrumentation with `adb`](https://developer.android.com/studio/test/command-line#run-tests-with-adb).
Collect `cache/mjpeg-device-evidence/` from `io.screenstream.mjpeg.test` before uninstalling it.

For LAN success, the same test method must start and pass, with the denied and granted phases
in that order between those reports. Both the runner and process must finish successfully.
The helper writes the summary only after cleanup succeeds. Failed runs can leave partial records.

Record commands, environment, selected checks, observed outcomes, result paths and limits.
Report compilation, local tests, device runs and manual checks separately. Distinguish fresh
passes, failures, skips, filtered methods and work never reached. `UP-TO-DATE` and
`FROM-CACHE` provide no fresh execution evidence.
