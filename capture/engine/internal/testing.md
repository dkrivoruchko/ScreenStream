# Test the capture engine

[Maintainer guide](README.md) · [Image checks](image-oracles.md) · [Inspect results](#inspect-results)

## Choose a check

Start with the smallest check that can expose the failure. For example, a
crop can have the right dimensions and still include pixels from outside
the rectangle. Check [geometry](image-pipeline.md#geometry-and-output-size)
locally, sampling with a known image and freshness through a real projection.

| Change | First check | What it cannot show |
| --- | --- | --- |
| Stop during readback | [SessionLateCompletionTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionLateCompletionTest.kt) checks how the session [returns the loan after stop](frames.md#outstanding-work-at-shutdown). | Physical resource release. |
| Cutoff before read entry | [CaptureOwnerReadDispatchTest](../src/test/kotlin/io/screenstream/capture/internal/capture/CaptureOwnerReadDispatchTest.kt) checks that an accepted read [returns once with the buffer untouched](frames.md#dispatch-rejection-and-retirement-cutoff). | Session discard. The test receiver calls `discard()` itself. |
| Android version branch | Inject the API level or simulate Android APIs with [Robolectric](https://developer.android.com/training/testing/local-tests/robolectric). | Behavior on a real device. |
| [Display observation](metrics.md#display-observation) | [CaptureMetricsSourceDeviceTest](../src/androidTest/kotlin/io/screenstream/capture/CaptureMetricsSourceDeviceTest.kt) compares a stable default display with framework readings. On API 31+ it checks private display density changes and removal. Close returns during a held callback. Another subscription receives a later update. | Whether the session applied the new geometry. |
| Sampling | The [raw RGBA fixture](image-oracles.md#raw-rgba-fixture) compares every pixel with an independent reference on Android. | System composition or frame freshness. |
| Stale frames or visibility | Check [real projection](image-oracles.md#real-projection-rgba) with fresh markers and [app-window capture](image-oracles.md#app-window). | Exact sampling at every pixel. |
| Android ends projection | Check the [system stop](#system-stop) result and sink closure. | Direct observation of the projection callback. |

Exercise the owner as well as any shared primitive it uses. Repeat device
checks on each configuration of interest. Measure composition, producer
allocation and performance directly. For structural claims, inspect the
source, build settings or named artifact. [Check the public API](#check-the-public-api)
from a separate consumer.

## Run the tests

Run commands from the repository root. Prepare the Android SDK using the
[root settings](../../../build.gradle.kts). The [Gradle daemon](../../../gradle/gradle-daemon-jvm.properties)
is configured for JVM 21. The [module build](../build.gradle.kts) sets the
Kotlin toolchain to JDK 17. It sets the unit-test launcher to JDK 21.
If a test worker starts, `--info` can show which Java executable launched it.

### Local checks

Run the full JVM suite, one class or one method. The last command uses
[`--rerun`](https://docs.gradle.org/current/userguide/java_testing.html)
to rerun just the selected task.

```shell
./gradlew :capture:engine:testDebugUnitTest
./gradlew :capture:engine:testDebugUnitTest --tests SessionLateCompletionTest
./gradlew :capture:engine:testDebugUnitTest --rerun \
  --tests SessionLateCompletionTest.requestedTerminalDetachesEnteredReadAndDiscardsItsExactLoanAfterReturn
```

The [method filter](https://docs.gradle.org/current/userguide/java_testing.html#test_filtering)
selects a stop during readback on simulated API 30. Use the fully qualified
class name if several classes match.

1. Hold `readPixels` open and request stop from another thread. Expect Control
   to publish `Stopped(Requested)` with the last output. Expect no discard,
   submission or close request. An early discard could let the sink reuse
   the buffer while Capture still writes to it.
2. Let readback return. Expect one discard of the exact loan without
   another Control turn.
3. Drain the remaining accepted work. Expect one close request, no
   submission and unchanged terminal state and statistics.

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
> The full suite can approve real projection requests, rotate the display,
> change its global size override and lock the screen. One pass without
> retries can request consent up to 13 times per API 35+ device. Skips can
> reduce the count. Screenshots and UI dumps can contain sensitive data.
> Check [device requirements](#device-requirements) before running and
> [restoration](#shutdown-and-restoration) afterward.

Connect and authorize the intended device. Replace `SERIAL` with its serial
number. Use `ANDROID_SERIAL` alone. Explicit device selectors can override it.
Without a device selector, tests can run on several devices.

Start with [GlesRendererRawPixelTest](../src/androidTest/kotlin/io/screenstream/capture/internal/capture/GlesRendererRawPixelTest.kt)
to check the renderer without projection.

```shell
pkg=io.screenstream.capture
testClass=$pkg.internal.capture.GlesRendererRawPixelTest
ANDROID_SERIAL=SERIAL ./gradlew :capture:engine:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class="$testClass"
```

For one method, append `#methodName` inside the quotes, as supported by
[AndroidJUnitRunner](https://developer.android.com/reference/kotlin/androidx/test/runner/AndroidJUnitRunner).
Check the device and methods in the [results](#inspect-results).

Run the full instrumented suite on the selected device.

```shell
ANDROID_SERIAL=SERIAL ./gradlew :capture:engine:connectedDebugAndroidTest
```

## Contract-test rules

1. Assert observable values, ownership, settlement and required ordering.
   Assert identity only when the contract requires a specific object, such
   as the exact loan. Verify cleanup by observing return or settlement.
2. Use the fewest scenarios that distinguish the outcomes. For competing
   actions, check each permitted result and its invariants. Isolate shared
   state and release held work even on failure.
3. Arrange schedules with queues, latches, fakes and controlled time. Bound
   failures with timeouts. Explain unusual controls and faults beside the
   test. Use thread state or lock ownership to arrange waits. Do not sleep,
   use reflection or match stack frames or private names.
4. Restrict scheduler steps, harness counts, platform routes, thread or
   Looper identity, internal state names, snapshot identity and allocation
   counts to setup and diagnosis. Base the verdict on behavior.

### Control task entry and failure

[ControlledExecutionTest](../src/test/kotlin/io/screenstream/capture/internal/runtime/ControlledExecutionTest.kt)
checks the controls. `ControlledNonInlineDispatcher` and
`ManualDelayedEntryScheduler` record competing submissions in script order.
A rejected or throwing submission leaves no task to enter. A scripted
failure escapes unchanged, even when the dispatcher throws an `Error`.

Use `enterNext()` or select a delayed task with `enter(handle)`. Advancing
time alone cannot enter a task. If the task fails after entry, the handle
records failure. `awaitCompletion()` returns the original throwable and
`awaitSuccessfulCompletion()` rethrows that instance. Completion covers
only the outer runnable. Observe nested entry and engine slot release
separately.

### Set up and retire fixtures

Install [EglSentinelRule](../src/test/kotlin/io/screenstream/capture/internal/capture/EglSentinelRule.kt)
in every class using `CapturePlatformFixture`. Construct the fixture lazily
or inside the test so the rule supplies and restores the stub EGL handles.

With [ResumeFault](../src/test/kotlin/io/screenstream/capture/internal/session/ResumeFault.kt),
check the collector or waiter fault and engine result before cleanup.
Replaying a rejected resume after cancellation is an unsupported workaround
for teardown only. Recheck the [dispatcher contract](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/-coroutine-dispatcher/dispatch.html)
on upgrades.

[CanvasRendererFixtureRetirementTest](../src/androidTest/kotlin/io/screenstream/capture/internal/capture/CanvasRendererFixtureRetirementTest.kt)
interrupts the caller on a device. If setup succeeds late, the fixture
must release the resources. If setup fails late, the fixture must roll
back and preserve the failure as a suppressed exception on the interruption.
After a filled read, shutdown must drain accepted disposal despite
interruption and report its outcome, including an injected late
thread-release failure, before fixture close completes.

## Device requirements

Dedicate an awake, unlocked device to UI Automator for the entire
projection run. Stop recording, sharing and casting first. Disconnect
external presentation displays. A [new projection can stop an existing one](https://developer.android.com/media/grow/media-projection).
For an existing remote display route, [AOSP Android 17 selects the fallback route](https://android.googlesource.com/platform/frameworks/base/+/android-17.0.0_r1/services/core/java/com/android/server/media/projection/MediaProjectionManagerService.java#344).
The fixture cannot restore a displaced session or route.

[ProjectionCaptureFixture](../src/androidTest/kotlin/io/screenstream/capture/ProjectionCaptureFixture.kt)
checks for a recognized idle `dumpsys media_projection` result before consent.
It requires `dumpsys media_router` to show only the current user, a complete
idle route handler and no remote client selection. It also queries Android
for presentation displays. These checks can miss concurrent starts and
some forms of casting. Keep the device isolated.

### Consent and scene coverage

| Requirement | If unmet |
| --- | --- |
| Test APK targeting SDK 37 and an awake, unlocked device at fixture startup | Fail. |
| Idle projection and routes, no presentation displays | Skip with a receipt. This includes occupied, ambiguous or unrecognized states, missing handlers and dump timeouts. |
| Confirmed whole-display consent for a display test | Fail. |
| App-window capture on API 34+ with a qualified single-app selector and picker result | Skip below API 34 or if SystemUI selection cannot be confirmed. |
| Enough interior [patches](image-oracles.md#check-a-projected-frame) for quarter scale, quarter-height Stretch or half-scale region and crop changes | Skip with a receipt if predicted coverage falls short before consent. |
| Foreground service promotion and `ScreenCaptureStart.Ready` after fresh consent for each session | Fail. |

[ProjectionConsentUi](../src/androidTest/kotlin/io/screenstream/capture/ProjectionConsentUi.kt)
checks the localized host prompt, mode and confirmation button in the same
SystemUI window. Through API 34 it also accepts a display-only dialog with
matching warning and actions. Each prompt or mode selection wait allows
10 seconds.

For app-window capture, the picker search has a 10-second budget, including
an initial 2-second wait for labels. The fixture taps a card as soon
as exactly one visible card on the current page matches the scene app label.
Multiple matches on that page cause a skip. Other pages can have the same label.

For live changes, [wait for matching `Active` before redrawing the marker](image-oracles.md#check-a-projected-frame).
An obsolete read could consume the only new image. Scene measurement or
drawing exceptions fail the host even if the test would otherwise skip.

### Rotation and resizing

Before running the [rotation tests](../src/androidTest/kotlin/io/screenstream/capture/ProjectionDisplayChangeTest.kt),
check that the phone is naturally portrait and the Activity reports
`smallestScreenWidthDp < 600`. The fixture checks these conditions only
after consent and the initial checkpoint. A mismatch fails the test.
Before rotating, the fixture checks shell `timeout` support for restoring
the saved user rotation. After each turn, the display, locked rotation
policy and fresh draw must agree before pixel checks.

[Source resize](../src/androidTest/kotlin/io/screenstream/capture/ProjectionDisplaySizeControl.kt)
changes the global `wm size` override. The shell needs `WRITE_SECURE_SETTINGS`
and readable `wm` size and density. The reduction must preserve orientation,
change aspect ratio and keep both sides even and at least 200 px. Check
coverage in both the native screenshot and the output.

Before the first write, missing prerequisites or a mismatch between saved
settings, display, rotation policy and full-window scene can cause a skip
with a receipt. The fixture rechecks the layout after consent. At each
write, an unexpected size, density, policy or night mode fails the test.
The exact override must preserve physical size, and the display, window
and fresh draw must match the expected logical size.

## System stop

[ProjectionSystemStopTest](../src/androidTest/kotlin/io/screenstream/capture/ProjectionSystemStopTest.kt)
requires a matching frame and active output before the action. Check host
health independently. Methods outside their API ranges skip.

| Action | API | Skips when |
| --- | --- | --- |
| Tap Cast in Quick Settings | 29–33 | The projection dump cannot identify the test app’s active projection, the panel fails to open or the search finds no unique enabled, clickable Cast tile on a page. |
| Lock the screen | 35+ | A [secure keyguard or locked SIM](https://developer.android.com/reference/android/app/KeyguardManager#isKeyguardSecure()) prevents the attempt, sleep throws `RemoteException` or the keyguard fails to lock within 5 seconds. |

The Cast search allows 20 seconds in total and up to 2 seconds per page.
It checks both directions as needed and taps the first qualifying tile.
Android documents [automatic stop on lock](https://developer.android.com/media/grow/media-projection#status_bar_chip_auto_stop)
from Android 15 QPR1. After any sleep attempt, the test wakes the device,
dismisses the keyguard if needed and allows 5 seconds to verify the device
is awake and unlocked.

Before the owner requests shutdown, allow **15 seconds for each check**.

1. Wait for `Stopped(ProjectionStopped)` with the applied parameters and output.
2. Require passive `awaitStopped()` to return the same state.
3. Wait for the recording sink to close and verify its calls.

If the first wait expires, inspect `system-stop-timeout` and the UI
hierarchy or its export error. Skip only if the `media_projection` dump
still identifies the active test projection and no terminal state has
appeared by the end of diagnostics. Only Cast accepts a terminal state
that arrives during diagnostics. Other stop timeouts fail.

## Shutdown and restoration

Cleanup runs under `NonCancellable` with a separate
[cooperative 15-second timeout](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/with-timeout-or-null.html)
per attempt. Blocking calls, interruption or process death can still
prevent restoration.

1. **Stop capture.** If session creation throws, the fixture tries to stop
   the projection directly. For every created session, even after a skip
   or failure, it calls `requestStop()` and compares `awaitStopped()` with
   published state. `Failed` always fails the test.
   - Owner shutdown requires `Requested` and retained output. If the session
     was `Active` before shutdown, requested parameters must also match.
   - A verified system stop must repeat the passive result. Either reason
     is possible after an unqualified action, but a premature `Requested`
     before cleanup fails the system-stop test.
2. **Restore the display.** After any size write attempt, even if shutdown
   or sink closure failed, restore the exact override or reset it if none
   existed. Verify size, density, rotation policy, night mode and full-window
   layout. After any rotation attempt, restore saved user rotation and
   automatic rotation policy. Verify original geometry and the unchanged
   Activity orientation request.
3. **Close the host.** Dismiss any Cast shade and block new service starts
   from consent results. [Finish pending consent](https://developer.android.com/reference/android/app/Activity#finishActivity(int))
   and wait for result delivery and host focus. Stop the service, wait for
   pending starts and service exit, then close the scene and host Activities.
   Recheck device policy and host health.
4. **Recheck the sink.** Check [RecordingProjectionSink](../src/androidTest/kotlin/io/screenstream/capture/sink/RecordingProjectionSink.kt)
   at passive stop or session shutdown and again after host teardown.
   Expect one cutoff followed by one close, every loan submitted or
   discarded and no calls after close, including input changes.

Host, cleanup and propagated export failures override skips. This includes
heap and history outcome exports. A stage export failure can be suppressed
on the original exception. If UI hierarchy export fails during stop
diagnostics, the stop receipt can contain that error. Failure to export
the receipt itself propagates.

## Check the public API

Review [ScreenCaptureSession](../src/main/kotlin/io/screenstream/capture/ScreenCaptureSession.kt)
and the [sink declarations](../src/main/kotlin/io/screenstream/capture/sink/)
against the [SDK overview](../README.md), [host guide](../docs/usage.md)
and [sink contract](../docs/encoder-plugin.md). Keep `explicitApi()` in
the [library build](../build.gradle.kts). Host and sink signatures must
expose only public types from `io.screenstream.capture`,
`io.screenstream.capture.sink`, the platform and dependencies.

[Module tests can see internal declarations](https://kotlinlang.org/docs/visibility-modifiers.html#modules).
Compile a separate Kotlin consumer against the library.

1. Check that both `ScreenCaptureSession.create` overloads compile with a
   context or metrics source, a projection and a sink.
2. In separate negative checks, confirm the private constructor and
   internal coordinator factory are inaccessible.

## Inspect results

Record the revision and any uncommitted changes.
Include the command, result paths and outcomes by method. Separate
fresh execution from up-to-date tasks and cached results. Distinguish passed,
failed and skipped tests from methods excluded by filters. For device tests,
confirm the device, API level and methods that ran.

Under `capture/engine/build/`, inspect the following files.

| Run | HTML | XML and logs |
| --- | --- | --- |
| JVM | `reports/tests/testDebugUnitTest/index.html` | `test-results/testDebugUnitTest/TEST-*.xml` |
| Device | `reports/androidTests/connected/debug/index.html` | `outputs/androidTest-results/connected/debug/TEST-*.xml` and per-device `logcat-*.txt` files under that directory |

Below API 31, the private display methods can be absent from the
[Android test reports](https://developer.android.com/studio/test/command-line)
even with zero skips because of `@SdkSuppress`. App-window and system-stop
API checks and the secure keyguard check can skip before the fixture starts.
Look for those skips in the test reports. They leave no projection history.

For projection runs, match [exported files](../src/androidTest/kotlin/io/screenstream/capture/ProjectionEvidence.kt)
by run ID under `outputs/connected_android_test_additional_output/debugAndroidTest/connected/`.

1. Start with `history-outcome`. Compare planned, reached and unreached
   stages. Check `*-not-executed` and `system-stop-timeout` for reasons.
2. Match stage results to screenshots, dumps and heap readings.
   [Identify the inspected frame](image-oracles.md#diagnose-a-failed-checkpoint)
   before interpreting an exported image.
3. Review `rotation-restoration` and `source-resize-restoration` when
   applicable. Record failures and any restoration still needed.

Include the build fingerprint, ABI, test target SDK and graphics branch
actually exercised. Receipts may be missing after process death or export
failure. A projection receipt alone cannot establish a pass or
[shader precision](image-oracles.md#interpret-precision-evidence).
