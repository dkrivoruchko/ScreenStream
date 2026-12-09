# Testing and verification

Use this guide to choose and run the smallest check that can observe a changed contract. Read the relevant public [Usage](../../docs/usage.md) and [Architecture](../../docs/architecture.md) sections first, then the internal owner page. [Verification contracts](02-verification-contracts.md) records the Engine obligations and their contributors. [Image test oracles](03-image-test-oracles.md) defines reproducible pixel fixtures, tolerances, and device-evidence limits.

## Choose the evidence

- JVM and Robolectric tests cover deterministic values, state transitions, ownership, injected schedules, and fault mapping at their exercised seams. Real framework and graphics-driver behavior require runtime evidence. See Android's [local-test](https://developer.android.com/training/testing/local-tests) and [Robolectric](https://developer.android.com/training/testing/local-tests/robolectric) guidance.
- Instrumentation covers the Android Metrics, graphics, and real `MediaProjection` capture paths that run on the selected device. Source inspection establishes code and configuration properties. AndroidTest assembly establishes compilation and packaging.

Use the catalogue's [evidence methods](02-verification-contracts.md#read-the-evidence-method) to decide what each result can establish.

## Commands and prerequisites

Run commands from the repository root. Use the configured Android SDK and install the Android platform and build tools required by the module build. Gradle must be able to locate or provision the daemon JDK from `gradle/gradle-daemon-jvm.properties`, the module's JVM toolchain, and the explicit unit-test launcher. The unit-test launcher opens `java.base/jdk.internal.access` for Robolectric's FileDescriptor interceptor.

### Local checks

`testDebugUnitTest` runs JVM and Robolectric tests. `check` includes the module's routine local checks.

```shell
./gradlew :capture:engine:testDebugUnitTest
./gradlew :capture:engine:check
```

Filter a unit test when one contributor observes the change:

```shell
./gradlew :capture:engine:testDebugUnitTest \
  --tests 'io.screenstream.capture.internal.capture.SessionCaptureOwnerReadbackTest.acceptedUnenteredReadReturnsCutoffOnceAndRetirementRejectsReuse'
```

### Instrumentation

Assembly checks compilation and packaging only:

```shell
./gradlew :capture:engine:assembleDebugAndroidTest
```

For runtime evidence, use a connected physical device when available. Ask before launching an emulator unless already authorized. Connect and authorize the intended device. The connected task can run on multiple eligible devices. When more than one is connected, pass `--serial <serial>` on the task, especially when a result must establish a specific device or graphics branch. Select the entire debug suite or a relevant class or method.

```shell
./gradlew :capture:engine:connectedDebugAndroidTest

./gradlew :capture:engine:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=io.screenstream.capture.internal.capture.GLRendererRawPixelTest
```

The module configures `androidx.test.runner.AndroidJUnitRunner`. Instrumentation uses runner arguments. Local tests use `--tests`. Android documents [variant tasks and reports](https://developer.android.com/studio/test/command-line) and [AndroidX Gradle runner filtering](https://androidx.github.io/androidx/testing.html). Use `./gradlew :capture:engine:tasks --all` to inspect tasks for the current checkout.

### Android suite boundaries and selection

These eight classes and 21 methods check Engine contracts on a device.

| Evidence | Class under `io.screenstream.capture` | Methods |
| --- | --- | --- |
| Real Canvas, OES, GLES, and raw readback | `internal.capture.GLRendererRawPixelTest` | Three methods under [IMG-01](02-verification-contracts.md#img-01). Two check 29 opaque-input pixel cases; one case reads into a guarded carrier slice. One posts translucent black and requires exact opaque black output. |
| Same-Target sampling after Apply | `internal.capture.GLRendererRawPixelTest` | One method checks whole-source, restricted, and restored whole-source reads under [IMG-02](02-verification-contracts.md#img-02). |
| Interrupted setup and disposal in the Canvas fixture | `internal.capture.GLRendererRawPixelTest` | Two methods exercise fixture retirement under [TST-02](02-verification-contracts.md#tst-02). |
| Real Display Metrics | `internal.metrics.BuiltInCaptureMetricsRealDisplayTest` | Three methods under [MET-02](02-verification-contracts.md#met-02). One checks the stable default-Display framework tuple. On API 31+, two use an owned private VirtualDisplay to check a density change and removal, and that closing one observation neither waits for its held observer nor stops another. |
| Real projection capture through a public Session | `device.ScreenCaptureProjectionSizingTest` | Four methods under [IMG-03](02-verification-contracts.md#img-03). Two check the default output and an explicit half-size Stretch output across two scenes. One updates `ScaleFactor` live from 1 to 0.5 and back; one steps from 0.5 through 0.25, 0.375, and 0.75 back to 0.5. |
| Real projection capture through a public Session | `device.ScreenCaptureProjectionReconfigurationTest` | Two methods under [IMG-03](02-verification-contracts.md#img-03). One applies `RightHalf` and an asymmetric crop live, each followed by the whole display, at a fixed output size. One applies an invalid crop that suspends the Session, then recovers. |
| Real projection capture through a public Session | `device.ScreenCaptureProjectionDisplayChangeTest` | Two methods under [IMG-03](02-verification-contracts.md#img-03) rotate the default display a quarter turn and back, at scale 1 and at the default scale. |
| Real projection capture through a public Session | `device.ScreenCaptureProjectionSourceResizeTest` | One method under [IMG-03](02-verification-contracts.md#img-03) shrinks the default display's logical size to a different aspect ratio and restores it, at the default scale. |
| Real projection capture through a public Session | `device.ScreenCaptureProjectionSingleAppTest` | One method under [IMG-03](02-verification-contracts.md#img-03), on API 34+, captures a selected app window while another task covers it and after it returns. |
| System projection stop | `device.ScreenCaptureProjectionStopTest` | Two methods under [SES-09](02-verification-contracts.md#ses-09) and [SES-08](02-verification-contracts.md#ses-08). On API 29–33, one stops the projection with the Quick Settings Cast tile. On API 35+, the other locks the screen. |

Under [TST-02](02-verification-contracts.md#tst-02), the serial Canvas fixture posts shutdown behind any accepted listener fence, so the fence can enqueue its disposal turn before the looper quits. The render caller posts shutdown after leaving the render attempt and before reporting its result, so shutdown can proceed even if the test coordinator cannot finish its wait. The lifecycle methods interrupt the caller while the capture lane is paused after the initial EGL bind or inside the listener fence. The disposal case also injects a cleanup failure, which shutdown must report. [TST-02](02-verification-contracts.md#tst-02) states the required outcomes.

The [raw image oracle](03-image-test-oracles.md) defines precision qualification, pixel assertions, and remaining physical evidence. Instrumentation evidence covers only the branches reached.

Each projection method runs one history in [ProjectionCaptureFixture](../../src/androidTest/kotlin/io/screenstream/capture/device/ProjectionCaptureFixture.kt). The history obtains fresh consent, starts a Session with a recording test encoder, and checks its planned checkpoints with the [real-projection RGBA oracle](03-image-test-oracles.md#real-projection-rgba). Unless an assumption skips the history, every planned stage must be reached and pass. Except in the stop tests, cleanup calls `stop()` and requires `Stopped(Requested)` with the last applied output. It then requires one encoder close after the cutoff, with every loan returned. A cleanup failure fails the method.

Projection histories need:

- An awake, unlocked device that nobody operates during the run. The fixture fails if the screen is off or locked, or if the test APK does not target SDK 37.
- SystemUI that UiAutomator can drive. The fixture approves the real consent dialog and selects the entire-screen option when the dialog offers a share-mode selector. On API 34+, the selector is required. For app-window capture, the fixture selects the single-app option, then the scene task's card in the recent-task picker by the test app's label.
- For rotation, a natural-portrait display whose test Activity reports `smallestScreenWidthDp < 600`. The fixture rotates the display through UiAutomation, and cleanup restores the saved rotation policy.
- For the source resize, the shell package `com.android.shell` must hold `WRITE_SECURE_SETTINGS`, so `wm size` can set the default display's global size override. If a size change was attempted, cleanup restores the saved override after the requested-stop and encoder-close checks and before the remaining teardown, or resets the size if no override was saved. It does so even if those checks fail or the history is cancelled. It then verifies the original display size, density, rotation policy, night mode, and full-window layout. A restoration failure fails the method.
- For the screen-lock stop, no secure lock screen. Cleanup wakes the device, dismisses the keyguard, and fails unless the device is then awake and unlocked.

A method that cannot meet some prerequisites ends with a failed assumption, which reports show as skipped. Record it as not executed, with the reason. This applies to a projection method outside its API range, when app-window consent or the picker cannot be qualified, and when a system stop cannot be qualified. The SystemUI stop is not executed when `dumpsys media_projection` does not show the test projection, Quick Settings does not open, no single enabled Cast tile is found, or the tap leaves the projection active. The screen-lock stop is not executed when the display cannot sleep, the keyguard does not lock, or the projection stays active. An attempted but unqualified system stop records the `media_projection` dump and the UI hierarchy, or the hierarchy's export error. Before the first size write, the source resize is not executed when the shell lacks the permission, `wm` output cannot be parsed, no qualifying shrink exists, the predicted shrunk scene would leave too few guarded tiles, or the measured display, rotation policy, or full-window scene disagrees with the saved state; it saves a receipt. Whole-display consent that cannot be qualified fails the method.

Select a projection class like any other instrumentation class:

```shell
./gradlew :capture:engine:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=io.screenstream.capture.device.ScreenCaptureProjectionSourceResizeTest
```

### Inspect results and artifacts

After the relevant command runs, inspect its result rather than inferring success from a file's presence.
Gradle writes local HTML/XML results under `capture/engine/build/reports/tests/` and
`capture/engine/build/test-results/`. Connected instrumentation uses `build/reports/androidTests/connected/`
and `build/outputs/androidTest-results/connected/` within the module. Variant and device subdirectories
depend on the task. Additional collected output can appear in `build/outputs/connected_android_test_additional_output/`.
Projection histories export text receipts there, and native screenshots, failed-frame PNGs, or UI hierarchies when a check fails or is not executed.

```shell
rg --files --no-ignore capture/engine/build | rg '/(reports/|test-results/|outputs/)'
```

Record the command, source revision or patch, result path, actual pass/failure/skip outcome and any prerequisite
that prevented execution. For device checks also record the device, Android API, ABI and graphics branch
actually exercised. Keep attempted, assembled, executed, skipped and not-applicable outcomes distinct.
Assembly does not establish graphics runtime behavior or a passing image oracle.

## Arrange deterministic execution

Reuse the existing [test harnesses](../../src/test/kotlin/io/screenstream/capture/testutil/) where they expose the boundary being changed. `ControlledNonInlineDispatcher` scripts whether each submission is accepted, rejected, or throws, and separates acceptance from explicit outer-task entry. Its handle records the outer Runnable's completion and exact failure. Nested entry and Engine slot release require their own observations. `ManualDelayedEntryScheduler` does the same for delayed work and lets the test enter it independently of the clock.

Use queue state, latches and thread or lock ownership to arrange execution. Derive the verdict from observed outcomes. Use timeouts to bound failed tests. When inspecting a thread to arrange a wait, use its state or lock owner. Never match stack frames or private names. [TST-01](02-verification-contracts.md#tst-01) checks the harness controls.

`ProjectionOwnerLifecycleTest` checks configured width, height, density, and deduplication while preserving callback source dimensions. `SessionCaptureOwnerTargetReplacementTest` checks the attached Surface at resize, retained capacity, replacement ownership, and retirement proofs under the [Target contracts](02-verification-contracts.md#target-replacement-and-reuse). `ScreenCaptureSessionTopologyTest` checks source and output dimensions and resize authority. Injected or Robolectric API branches, including API 32 and 33, establish decisions and outcomes in the host model. Device composition, producer allocation, and performance require direct evidence.

## Traceability markers

Put one Engine verification ID on each marker line above a contributing test.

```kotlin
// Verification: API-03
// Verification: SES-01
@Test
fun concurrentStartLoserIsRejected() {
    // ...
}
```

- Put a marker immediately above the narrowest contributing test method. Use a class-level marker only when every test in that class contributes to the same contract.
- Repeat an ID at every contributing scope and stack separate marker lines when one test contributes to multiple contracts. Do not add suffixes.
- Mark direct oracles, not fixtures, mocks, helpers, production code, registration tables, or other non-test code.

Find contributors with `rg -n -F '// Verification: <ID>' capture/engine/src/test capture/engine/src/androidTest`. Every marker names an executable part of a [verification contract](02-verification-contracts.md) within Capture Engine. Device-only behavior requires device evidence.

## Contract-test rules

- Document non-obvious scheduling controls, injected faults, and forbidden observations close to the affected tests. Assert product values, outcomes, immutable data, ownership, resource settlement, and documented ordering.
- Fakes, mocks, schedulers, and harnesses may arrange input, timing, or failure, but their incidental calls and structure are not the verdict. Prefer an existing faithful seam and do not add production seams solely for observation.
- For competing actions, assert the permitted winner and the invariant preserved by either winner; do not promise every interleaving.
- Use coroutine-test dispatchers and virtual time only to arrange execution; assert product effects rather than dispatcher or `Job` internals. Follow Android's [coroutine-test guide](https://developer.android.com/kotlin/coroutines/test) and the current [`kotlinx-coroutines-test` API](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-test/). Do not use sleeps or scheduler-step counts as proof.
- Task acceptance, timeout, terminal state, diagnostic emission, reference release, or garbage collection does not prove callback return or resource settlement. Do not observe private structure unless it is itself a maintained contract.
- Prefer the smallest representative case set that distinguishes the contract. Avoid exhaustive race or input matrices and implementation-specific assertions that add no independent product evidence.
