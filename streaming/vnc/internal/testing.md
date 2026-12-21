# Testing VNC mode

[Maintainer guide](README.md) · [Controller](controller.md) · [Listeners](listeners.md) · [Settings](settings.md) · [Capture](capture.md) · [VNC server](rfb.md) · [TLS identity](tls-identity.md) · [Core testing](../../core/internal/testing.md)

[Choose a check](#choose-a-check) · [Local tests](#run-local-tests) · [Device tests](#run-device-tests) · [Packaged app](#check-the-packaged-app) · [Restore](#restore-the-device) · [Results](#inspect-results)

## Choose a check

Start with the smallest check that can expose the failure. For related cases, follow the
[guide for the component you changed](README.md#find-the-owner-of-a-change).

| Change | Check | Expected result |
| --- | --- | --- |
| Crop, rotation or scale | [Image calculations](../src/test/kotlin/io/screenstream/vnc/VncCaptureImageTest.kt) on the JVM | The right half keeps the odd column before cropping. Aspect fit uses the rotated crop. |
| Save and Start ordering | [Controller gates](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerGatesTest.kt) in Robolectric | Start waits for pending live saves and fresh settings after the editor closes. |
| Capture cancellation | [Stop during projection creation](../src/test/kotlin/io/screenstream/vnc/VncCaptureAttemptTest.kt) | The attempt closes the late projection before releasing its guard. |
| Settings search | [Compose UI](../src/test/kotlin/io/screenstream/vnc/ui/VncContentTest.kt) in Robolectric | Search excludes private values. Clearing the query restores the expanded group. |
| RFB parsing and delivery | [Local socket tests](../src/test/kotlin/io/screenstream/vnc/server/RfbConnectionTest.kt) | Pipelined requests make progress. A malformed message disconnects only its sender. |
| Android storage, listeners or TLS | [Device tests](#run-device-tests) | Settings survive reopening, a released port accepts a retry and certificate replacement ends existing TLS sessions. |
| Consent, LAN access or viewer compatibility | [Packaged app and a separate viewer](#check-the-packaged-app) | The viewer shows a change made after capture starts and returns to standby after Stop. |

## Run local tests

Run from the repository root. The [module build](../build.gradle.kts) uses a JDK 17 Kotlin
toolchain and JDK 21 test workers. It enables Android resources and opens `jdk.internal.access`
for Robolectric. Check the [Gradle daemon JVM](../../../gradle/gradle-daemon-jvm.properties)
and [Android SDK versions](../../../build.gradle.kts) separately. Socket tests need a free
IPv4 loopback port.

Use the declared package and class name to select a test. The first command runs only the
[connection write tests](../src/test/kotlin/io/screenstream/vnc/server/RfbConnectionWriteTest.kt).
The second runs the local suite.

```shell
./gradlew :streaming:vnc:testDebugUnitTest --tests 'io.screenstream.vnc.server.RfbConnectionWriteTest'
./gradlew :streaming:vnc:testDebugUnitTest
```

To check partial writes, append `.partialUpdateCountsAcceptedBytesAndPublishesEncodingOnlyAfterTheTail*`
to the class name inside the quotes. The wildcard matches names with or without an SDK suffix.
The method selects API 34 and 35. In the XML from a fresh run, look for two passing cases
for this method. Robolectric can omit one SDK suffix. Expect the byte count to advance with
each accepted part. The reported encoding changes only after the last part.

### Control clocks and callbacks

1. Choose the clock that drives the decision. The [controller heartbeat](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerTest.kt)
   uses uptime. [Address loss](../src/test/kotlin/io/screenstream/vnc/VncListenerCoordinatorLossTest.kt),
   login blocks, outstanding writes and statistics use elapsed realtime. In Robolectric,
   `ShadowSystemClock.simulateDeepSleep` advances elapsed time alone. Use `ShadowSystemClock.advanceBy`
   to advance uptime too. Advance the coroutine scheduler separately for [scheduled retries](../src/test/kotlin/io/screenstream/vnc/access/VncIdentityRetryPermissionTest.kt).
2. Hold a callback, trigger the competing action and release the callback. Wait for the owner to
   acknowledge the result. [Separate a committed edit from its observation](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerFixture.kt).
   An idle UI cannot establish storage completion. An applied server revision can still have failed listeners.
3. Bound waits on real sockets and worker threads. Wake the owner after advancing a deadline.
   For example, after 12 seconds of simulated sleep, shortening the loss timeout to 20 seconds
   should leave eight seconds.
4. Use module-local fixtures. Give each store a separate directory. Seed it before construction
   or copy the file to a fresh path after the write completes. Keep Koin alive until controllers
   release their resources.
5. Release held work even if an assertion fails. Close clients, stop the server and close its
   encoder as in the [server fixture](../src/test/kotlin/io/screenstream/vnc/server/VncServerFixture.kt).
   Assert the observable outcome, including cleanup failures. Avoid assertions about logging.

## Run device tests

Connect only the intended test device. The [runner filter](https://developer.android.com/studio/test/command-line#am-instrument-options)
selects a class or method. It does not select a device.

Gradle installs a single [library test APK](https://developer.android.com/studio/projects/android-library)
containing VNC and its dependencies. AndroidJUnitRunner targets that same APK
(`io.screenstream.vnc.test`), separate from the ScreenStream app. The runner and the code
under test share a process and UID. State can persist between test methods.

### Keystore safeguards for identity and TLS tests

> [!WARNING]
> Identity and TLS tests create, replace and delete a fixed Android Keystore entry.
> Run them only in the standalone VNC library test APK. Never run the fixture against a user's
> installed app or remove an existing key to make a test pass.

[VncTestIdentity](../src/androidTest/kotlin/io/screenstream/vnc/access/VncTestIdentity.kt)
checks that the instrumentation and target packages are both `io.screenstream.vnc.test`.
Both must use the process UID and no other package may share it. The test APK uses the same
alias as the app, but its [Keystore entries](https://source.android.com/docs/security/features/keystore) belong to the test UID. The alias
`io.screenstream.vnc.server`, its key and its certificate must all be absent on entry.
If any guard fails, stop and inspect the environment. Finish all workers using the key before
leaving the fixture. Cleanup deletes the test entry and verifies absence. If a server was started
and shutdown cannot be confirmed, the fixture fails, skips deletion and blocks reuse in this
process. Stop and investigate before another run.

The loopback listener and settings tests do not use this fixture.

### Run a class or the full suite

From the repository root, choose the TLS server class or the full suite. Both commands run
tests that use the Keystore fixture, including the standby test.

```shell
./gradlew :streaming:vnc:connectedDebugAndroidTest \
  '-Pandroid.testInstrumentationRunnerArguments.class=io.screenstream.vnc.server.VncServerTlsDeviceTest'
./gradlew :streaming:vnc:connectedDebugAndroidTest
```

To run one method, append `#tlsViewerReceivesStandbyFramesAcrossCaptureStops` to the class
name inside the quotes. This checks TLS 1.2 and, when supported, TLS 1.3.

| Check | Expected result |
| --- | --- |
| [Listener retry and removal](../src/androidTest/kotlin/io/screenstream/vnc/VncListenerCoordinatorDeviceTest.kt) | After the port becomes free, Retry succeeds on the same revision. Removing loopback closes the listener and blocks Start. |
| [Settings on disk](../src/androidTest/kotlin/io/screenstream/vnc/settings/VncSettingsDeviceTest.kt) | A new store reading the copy preserves both profiles' passwords and the 1,234 ms interval. |
| [Keystore renewal](../src/androidTest/kotlin/io/screenstream/vnc/access/VncTlsIdentityDeviceTest.kt) | If renewal fails before the write and the original key remains, the app reloads it without reporting renewal. |
| [TLS shutdown](../src/androidTest/kotlin/io/screenstream/vnc/server/TlsTransportDeviceTest.kt) | The TLS 1.2 peer receives the rejection before `close_notify`. Socket EOF alone cannot establish graceful shutdown. |
| [TLS server](../src/androidTest/kotlin/io/screenstream/vnc/server/VncServerTlsDeviceTest.kt) | The same pinned loopback viewer receives Raw standby updates across two encoder runs. Replacing the certificate disconnects existing viewers. |

The standby test never attaches a projection to the encoder. Use the packaged app for real
consent, live pixels, LAN reachability and a third-party viewer's trust decisions.

## Check the packaged app

Use a trusted test network, a separate viewing device and harmless changing content.
Keep notifications, credentials and private windows out of the capture. VncAuth sends
unencrypted images. Record the starting settings, grants and network state for
[restoration](#restore-the-device). Use disposable credentials for password changes and a
disposable identity for deliberate certificate replacement. The UI cannot restore the old private key.

### Sign in and check a live picture

1. Open VNC mode and [connect to a ready address](../README.md#connect-viewers) before Start.
   Check the [sign-in method](../README.md#control-access). For X509Plain, verify the
   [full SHA-256 certificate fingerprint or public key pin](../docs/settings.md#server-certificate)
   before entering credentials. Cancel on a mismatch. Record unsupported profiles or host name
   errors separately.
2. Confirm the ScreenStream logo in standby. Hide the password. Tap **Start stream** and approve
   Android's sharing request if prompted. Check the selected scope, including single-app capture
   where available.
3. Change a visible marker in the shared content. Confirm that exact change at the viewer.
   A connected viewer or rising traffic alone cannot establish freshness. Adjust the frame rate
   or crop while sharing and check the effect on subsequent changes.
4. Rotate the source or resize the shared app. If the framebuffer size changes, a viewer supporting
   [DesktopSize](../docs/server.md#handle-a-size-change) should resize without a new login.
   The resize carries no pixels. Request a full update at the new size. A viewer without
   DesktopSize must reconnect.
5. Tap **Stop stream**. A committed update can still arrive. Request a fresh full update and
   confirm the logo returns. Change the marker and check that the viewer still shows the logo.
   Start again with different content. Confirm the new image on the same connection when
   the viewer supports resizing and the route and credentials stay unchanged.
6. Stop sharing again. In standby, disconnect and sign in again. Then [exit the mode](../README.md#stop-sharing).
   Check that the connection closes and a new login to that server is no longer possible.

### Access, interruptions and system controls

Use the applicable [Core system checks](../../core/internal/testing.md#interactive-checks-in-the-packaged-app)
in the same build. Reopen VNC mode for each independent scenario. On API 24–33, start a fresh
app process before testing consent denial. [Saved consent](../../core/internal/screen-capture.md#reuse-and-invalidation)
can survive a mode change or Exit.

| Check | Expected result |
| --- | --- |
| Decline Android’s sharing request, then tap **Start stream** again | The mode remains usable without sharing. Approving the next request starts capture. |
| Start again after a confirmed session, user Stop and clean release | On API 34+ each new session needs consent. On API 24–33 each eligible Stop can save the consent result again in the same process. A new prompt is also valid. Each attempt needs its own single-use grant. |
| [Change the active password](../README.md#change-audiences) in standby with a viewer connected | The viewer disconnects. The old password fails and the new one works. |
| Disconnect the last viewer, then remove the last usable address during capture | Only address loss starts the [countdown](listeners.md#network-loss-deadline) after discovery settles. Restore the address before expiry to keep sharing. Repeat through expiry and verify that sharing stops. Restoring the address alone must not restart capture. |
| Deny, grant and revoke [LAN access](listeners.md#local-network-permission) on a Wi-Fi route when both device API and target SDK are 37+ | Denial blocks that route. After grant, verify a ready address and connect from the peer. Revocation can end the process. |
| Check notifications, the [Quick Settings tile](../README.md#stop-sharing) and screen lock | With notification delivery enabled, expect Exit in standby, Stop during confirmed capture and Exit again after Stop. On Android 13+, the tile opens the app in standby and stops live capture. Distinguish Android's lock behavior from **Stop when the device sleeps**. |

### Recommended test matrix

Use this matrix for compatibility runs. Record the viewer version and sign-in method.
Repeat rotation and Stop/Start, confirm viewer input leaves the source unchanged and
reconnect manually to check a fresh sign-in.

| Where | What to check |
| --- | --- |
| Each physical Android source | Stream scrolling text and a motion clip over Wi-Fi. Compare the moving image and final frame at two image scales. Check for cropping after rotation. |
| Native viewers with VncAuth | Test TigerVNC and TightVNC Viewer on Windows, TigerVNC and Screen Sharing on macOS, AVNC and bVNC on Android, and minimalVNC and Mocha VNC Lite on iOS. Check manual reconnect after rotation in Mocha. |
| X509Plain | Repeat with TigerVNC on Windows and macOS and minimalVNC on iOS. Check certificate trust on first login and reconnect. |
| noVNC | Use [VncAuth and an external WebSocket-to-TCP bridge](../README.md#choose-a-vnc-viewer). Test local HTTP/WS in Chrome, Firefox, Edge and Safari on macOS, Chrome on Android and Safari on iOS. Repeat in Firefox on macOS over HTTPS/WSS with a trusted certificate. Check foreground viewing, reload, background tab recovery and concurrent viewers. |
| Android devices and emulators | Repeat the applicable system controls, single-app capture, lock and LAN permission checks. |
| Latest Foldable and Freeform emulators | Fold, half-open and unfold. Move, resize and maximize a freeform window. Check capture continuity, retention of non-password drafts and whether editing focus is restored. |
| macOS Screen Sharing | Connect with VncAuth. Keep TigerVNC connected in parallel. Check for a black screen or reconnect loop during rotation and Stop/Start. |

For macOS Screen Sharing, verify [32/32 ZRLE with 3-byte CPIXEL](../../../capture/encoder-vnc/internal/encoding.md#macos-screen-sharing)
only when the [negotiated pixel format and encoding list](../docs/server.md#pixel-formats-and-encodings)
match the compatibility rule. A moving picture alone cannot identify the encoding.

## Restore the device

1. Even after failure, stop any active projection, exit VNC mode and close viewers and any test bridge.
2. Restore the original network, permission grants, tile, device orientation and window state.
   Restore the settings you changed. Record any state you could not restore.
3. For identity and TLS device tests, check that fixture cleanup succeeded. If it failed, stop
   before another run and investigate the [Keystore safeguards](#keystore-safeguards-for-identity-and-tls-tests).

## Inspect results

| Check | Where to look |
| --- | --- |
| Local tests | XML in `streaming/vnc/build/test-results/testDebugUnitTest/` and HTML in `streaming/vnc/build/reports/tests/testDebugUnitTest/` |
| Device tests | Results under `streaming/vnc/build/outputs/androidTest-results/` and reports under `streaming/vnc/build/reports/androidTests/` |
| Packaged app | Record the build and variant, device API, target SDK, viewer version, profile, network path, consent outcome, last confirmed picture and cleanup. Omit passwords and private screen content. |

Match each result to the command, filter, selected methods and device or simulated SDK.
Report compilation separately from fresh passes, failures, skipped or filtered tests and
checks never reached. `UP-TO-DATE` and `FROM-CACHE` give no evidence of a fresh run.
Include the first failed observation and any cleanup or restoration still outstanding.
