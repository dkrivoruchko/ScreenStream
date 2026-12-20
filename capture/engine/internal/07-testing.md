# Test the capture engine

[Internal guide](README.md)

Choose the smallest test that can expose the failure. A crop can have the right dimensions and still include pixels from the wrong side of an edge. Check the rectangle locally, sampling with a known image, and freshness through a real projection.

[Run the tests](#run-the-tests) · [Contract-test rules](#contract-test-rules) · [Device requirements](#device-requirements) · [Inspect results](#inspect-results)

## Choose a check

| Question | Evidence |
| --- | --- |
| Does the session return a loan after terminal publication? | The [late completion test](../src/test/kotlin/io/screenstream/capture/internal/session/SessionLateCompletionTest.kt) checks one discard of the exact loan after the read returns. |
| What if cutoff precedes read entry? | The [capture owner test](../src/test/kotlin/io/screenstream/capture/internal/capture/CaptureOwnerReadDispatchTest.kt) checks that an accepted read returns once with the buffer untouched. The test receiver calls `discard()` itself. |
| Which Android branch runs? | Inject the API level or simulate Android APIs with [Robolectric](https://developer.android.com/training/testing/local-tests/robolectric). |
| Do metrics agree with Android? | The [on-device metrics test](../src/androidTest/kotlin/io/screenstream/capture/CaptureMetricsSourceDeviceTest.kt) compares a stable default display with framework readings. |
| Are the sampled pixels correct? | The [raw RGBA fixture](08-image-oracles.md#raw-rgba-fixture) compares every pixel with an independent reference on the device. |
| Are frames fresh and session updates correct? | Run the [projection tests](08-image-oracles.md#real-projection-rgba) for freshness and visibility or the [system stop tests](#system-stop) for termination. |

Exercise the owner as well as any shared primitive it uses. The late completion test checks that the session neither discards the loan nor requests sink closure while the read is running. After the read returns, the test checks for one discard and one close request, with terminal state and final statistics unchanged.

Run device tests on each configuration of interest. On API 31+, the metrics suite also uses private displays to check density changes, removal and closing during a held callback. Composition, producer allocation and performance require direct measurements.

Inspect source, build settings or a named artifact for structural claims. Only a separate consumer build establishes that external callers can compile against the library.

## Run the tests

From the repository root, use the SDK and build tools selected by the [root build](../../../build.gradle.kts). Gradle must locate or provision the [daemon JDK](../../../gradle/gradle-daemon-jvm.properties), the [module toolchain and separate unit-test launcher](../build.gradle.kts).

### Local checks

Run the session tests for late completion.

```shell
./gradlew :capture:engine:testDebugUnitTest \
  --tests SessionLateCompletionTest
```

To select one method, use the [Gradle filter](https://docs.gradle.org/current/userguide/java_testing.html#test_filtering) `--tests ClassName.methodName`. Use the fully qualified class name if more than one class matches.

Run the full JVM and Robolectric suite.

```shell
./gradlew :capture:engine:testDebugUnitTest
```

Run the broader local checks for the module.

```shell
./gradlew :capture:engine:check
```

### Instrumented tests

Assembly checks compilation and packaging only.

```shell
./gradlew :capture:engine:assembleDebugAndroidTest
```

> [!WARNING]
> The full suite can approve projection consent, rotate the display, change its global size override and lock the screen. Exported screenshots and UI dumps can contain sensitive information. Check the [device requirements](#device-requirements) before running and verify [restoration](#shutdown-and-restoration) afterward.

Connect and authorize the intended device. Replace `SERIAL` with its serial number in either command. Omitting `--serial` can run tests on multiple devices.

Run only the raw renderer tests.

```shell
./gradlew :capture:engine:connectedDebugAndroidTest \
  --serial SERIAL \
  -Pandroid.testInstrumentationRunnerArguments.class=\
io.screenstream.capture.internal.capture.GlesRendererRawPixelTest
```

Keep the class name flush left so it joins the argument above. To select one method, quote the fully qualified class name with the suffix `#methodName` as the [AndroidJUnitRunner filter](https://developer.android.com/reference/kotlin/androidx/test/runner/AndroidJUnitRunner).

Run the full instrumented suite on the selected device.

```shell
./gradlew :capture:engine:connectedDebugAndroidTest \
  --serial SERIAL
```

## Contract-test rules

1. Assert observable values, ownership, settlement and required ordering. Assert identity only for a specific object required by the contract, such as the exact loan. Verify cleanup by observing return or settlement directly.
2. Cover the fewest scenarios that distinguish the outcomes. For competing actions, check the permitted results and what must hold for each. Isolate shared state and release held work even on failure.
3. Arrange schedules with queues, latches, fakes and controlled time. Bound failures with timeouts. Document unusual controls and faults beside the test. Use thread state or lock ownership to arrange waits. Do not sleep, use reflection or match stack frames or private names.
4. Use scheduler steps, harness counts, platform routes, thread or Looper identity, internal state names, snapshot identity and allocation counts only to arrange or diagnose a test. Base the verdict on the behavior under test.

### Control task entry and failure

[ControlledExecutionTest](../src/test/kotlin/io/screenstream/capture/internal/runtime/ControlledExecutionTest.kt) checks the controls themselves. `ControlledNonInlineDispatcher` and `ManualDelayedEntryScheduler` record competing submissions in script order. A rejected or throwing submission leaves no task to enter. A scripted failure escapes unchanged, even when the dispatcher throws an `Error`.

Use `enterNext()` or select a delayed task with `enter(handle)`. Advancing time alone cannot enter a task. If an entered task fails, the handle records failure, `awaitCompletion()` returns the original throwable and `awaitSuccessfulCompletion()` rethrows that instance. Completion covers the outer runnable alone. Observe nested entry and engine slot release separately.

### Set up and retire fixtures

Install [EglSentinelRule](../src/test/kotlin/io/screenstream/capture/internal/capture/EglSentinelRule.kt) in every class using `CapturePlatformFixture`. Construct the fixture lazily or inside the test so the rule supplies and restores the stub EGL handles.

With [ResumeFault](../src/test/kotlin/io/screenstream/capture/internal/session/ResumeFault.kt), check the collector or waiter fault and engine result before cleanup. Replaying a rejected resume after cancellation is an unsupported teardown workaround. Recheck the [dispatcher contract](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/-coroutine-dispatcher/dispatch.html) on upgrades.

[CanvasRendererFixtureRetirementTest](../src/androidTest/kotlin/io/screenstream/capture/internal/capture/CanvasRendererFixtureRetirementTest.kt) interrupts the caller on a device. The fixture must release resources from late setup success and roll back late failure, preserving the original failure as suppressed on the interruption. After a filled read, shutdown must drain accepted disposal despite interruption and report its outcome, including an injected late thread-release failure, before fixture close completes.

## Device requirements

For projection tests, dedicate an awake, unlocked device to UI Automator for the entire run. Start with no recording, screen sharing, casting or external presentation display. A [new projection can stop an existing session](https://developer.android.com/media/grow/media-projection) and Android can [disconnect a remote display](https://android.googlesource.com/platform/frameworks/base/+/master/services/core/java/com/android/server/media/projection/MediaProjectionManagerService.java). The fixture cannot restore either.

Before requesting consent, [ProjectionCaptureFixture](../src/androidTest/kotlin/io/screenstream/capture/ProjectionCaptureFixture.kt) requires a recognized idle `dumpsys media_projection` result. It separately checks `dumpsys media_router` for a single user matching the current user, a complete idle route handler and no remote client selection. It also asks Android for presentation displays.

Occupied, ambiguous or unrecognized states, including missing handlers and dump timeouts, skip the history with a receipt. These checks cannot rule out a concurrent start or every form of casting. Keep the device isolated.

The fixture requires a test APK targeting SDK 37. It obtains fresh consent, waits for foreground service promotion and requires `Ready` from each session start.

### Consent and scene coverage

[ProjectionConsentUi](../src/androidTest/kotlin/io/screenstream/capture/ProjectionConsentUi.kt) identifies the localized SystemUI prompt for the test app. It checks the selected mode and confirmation button in that same window before acting on the button. A display-only prompt through API 34 must have the matching warning and actions. Failure to confirm whole-display consent fails the test.

App-window capture requires API 34+ and single-app selection. The fixture searches Recents page by page. It selects a card as soon as exactly one visible card on the current page matches the scene app label. The test skips if it finds multiple visible matches on a page or cannot establish selection. Other pages can contain the same label.

Before consent, the quarter-scale, quarter-height Stretch and half-scale region/crop tests predict how many [patches](08-image-oracles.md#real-projection-rgba) will remain after filtering out edges. Insufficient coverage skips the test and produces a receipt.

For live settings changes, wait for matching `Active` output before drawing the new checkpoint marker. An obsolete read can otherwise consume the only new image. The [fresh frame and pixel checks](08-image-oracles.md#check-a-projected-frame) still apply after the draw. Scene measurement and drawing exceptions fail the host so the fixture can attempt restoration.

### Rotation and resizing

Rotation tests require a natural-portrait phone whose Activity reports `smallestScreenWidthDp < 600`. A mismatch fails the test. Before rotating, the fixture checks shell `timeout` support for restoring the saved user rotation. After each turn the device display, locked rotation policy and a fresh draw must agree before the fixture checks pixels.

[Source resize](../src/androidTest/kotlin/io/screenstream/capture/ProjectionDisplaySizeControl.kt) changes the global `wm size` override. The fixture checks for shell permission `WRITE_SECURE_SETTINGS` and readable `wm` size and density. A suitable reduction preserves orientation, changes aspect ratio, keeps both sides even and at least 200 px, and retains enough patches in the native screenshot and output.

Before the first write, missing prerequisites or a mismatch between saved settings, display, rotation policy and full-window scene can skip the test with a receipt. The fixture rechecks the layout after consent. Each size change must preserve physical size, density, rotation policy and night mode while the new override, display, window and redraw agree.

## System stop

[ProjectionSystemStopTest](../src/androidTest/kotlin/io/screenstream/capture/ProjectionSystemStopTest.kt) checks how the session responds when Android ends projection. It requires a matching frame and a live session before the action and checks host health independently. Methods outside their API ranges skip.

1. **Cast on API 29–33.** The test identifies its projection in `dumpsys media_projection`, opens Quick Settings and searches page by page. It taps the first enabled, clickable Cast tile that uniquely matches within the current UI hierarchy. It skips if it cannot identify the projection, open the panel or find such a match.
2. **Screen lock.** The test runs on API 35+. Android documents [automatic stop on lock](https://developer.android.com/media/grow/media-projection#status_bar_chip_auto_stop) starting with Android 15 QPR1. A [secure keyguard or locked SIM](https://developer.android.com/reference/android/app/KeyguardManager#isKeyguardSecure()) causes a skip before consent. The test also skips if it cannot put the display to sleep or the keyguard never locks. After the attempt it wakes the device, dismisses the keyguard and verifies the device is awake and unlocked.

Before the owner requests shutdown, the fixture gives each of three checks its own 15-second timeout. It waits for `Stopped(ProjectionStopped)` with the applied request and output, verifies that passive `awaitStopped()` returns the same state and checks recording sink closure separately. These checks establish the public outcome. The projection callback itself remains unobserved.

For an unqualified attempt, inspect the `media_projection` dump and UI hierarchy or its export error. A terminal-state timeout permits a skip only if the dump still identifies the active test projection and no terminal state has appeared. Only Cast accepts a terminal result arriving during diagnostics. Other timeouts fail.

## Shutdown and restoration

The fixture runs cleanup under `NonCancellable` with separate [cooperative 15-second timeouts](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/with-timeout-or-null.html). Blocking calls, interruption or process death can still prevent restoration. Host and cleanup failures override skips.

1. **Check session shutdown.** For every created session the fixture calls `requestStop()` and checks `awaitStopped()` against state, even after a skip or failure. Owner stops require `Requested` and retained output. Verified system stops must repeat the passive result. Either stop reason is possible after an unqualified system action, but a premature `Requested` state before cleanup fails a system-stop test. A `Failed` result always fails the test.
2. **Restore the display.** After any size write attempt, the fixture restores the exact override or resets it if none existed, even if shutdown or sink closure failed. It verifies size, density, policy, night mode and full-window layout. After rotation, it restores the saved policy and verifies original geometry and the unchanged Activity orientation request.
3. **Check the host and sink.** The fixture dismisses any Cast shade and blocks new service starts from consent results. If consent is pending it asks the host to [finish that request](https://developer.android.com/reference/android/app/Activity#finishActivity(int)) and waits for result delivery and host focus. It waits for pending service starts and closes the host. It checks [RecordingProjectionSink](../src/androidTest/kotlin/io/screenstream/capture/sink/RecordingProjectionSink.kt) separately at shutdown and again after teardown. Expect one cutoff followed by one close, all loans submitted or discarded and no calls after close, including input changes.

## Inspect results

Find the [Android test reports](https://developer.android.com/studio/test/command-line) under `capture/engine/build/`.

**Local tests** produce HTML under `reports/tests/` and XML under `test-results/`.

**Connected tests** produce HTML under `reports/androidTests/connected/` and XML under `outputs/androidTest-results/connected/`.

**Projection tests** can also export [diagnostic files](../src/androidTest/kotlin/io/screenstream/capture/ProjectionEvidence.kt) under `outputs/connected_android_test_additional_output/`. Match run IDs across stage results, screenshots, dumps, heap readings and restoration receipts. For image failures, [identify the inspected frame](08-image-oracles.md#diagnose-a-failed-checkpoint) before interpreting an exported image.

Record the source revision or patch, command, result path and each method's outcome. Distinguish assembly, attempts, passes, failures, skips, exclusions and unreached stages. A skip supplies no passing result. Include reasons and any remaining restoration. For device runs record device, API, fingerprint, ABI, test target SDK and graphics branch actually exercised. A receipt alone cannot establish a pass.
