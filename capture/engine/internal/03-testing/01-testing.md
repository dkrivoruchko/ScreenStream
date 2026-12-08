# Testing and verification

Use this guide to choose and run the smallest check that can observe a changed contract. Read the relevant public [Usage](../../docs/usage.md) and [Architecture](../../docs/architecture.md) sections first, then the internal owner page. [Verification contracts](02-verification-contracts.md) records the Engine obligations and their contributors. [Image test oracles](03-image-test-oracles.md) defines reproducible pixel fixtures, tolerances, and device-evidence limits.

## Choose the evidence

- JVM and Robolectric tests cover deterministic values, state transitions, ownership, injected schedules, and fault mapping at their exercised seams. Real framework and graphics-driver behavior require runtime evidence. See Android's [local-test](https://developer.android.com/training/testing/local-tests) and [Robolectric](https://developer.android.com/training/testing/local-tests/robolectric) guidance.
- Instrumentation covers the Android Metrics and graphics paths that run on the selected device. Source inspection establishes code and configuration properties. AndroidTest assembly establishes compilation and packaging.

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

The Engine Android suite has two classes and six methods.

| Evidence | Class under `io.screenstream.capture` | Methods |
| --- | --- | --- |
| Real Canvas, OES, GLES, and raw readback | `internal.capture.GLRendererRawPixelTest` | Two methods check 29 pixel cases under [IMG-01](02-verification-contracts.md#img-01). |
| Interrupted setup and disposal in the Canvas fixture | `internal.capture.GLRendererRawPixelTest` | Two methods exercise fixture retirement under [TST-02](02-verification-contracts.md#tst-02). |
| Real default Display Metrics | `internal.metrics.BuiltInCaptureMetricsRealDisplayTest` | Two methods check the stable framework tuple and close before initial refresh under [MET-02](02-verification-contracts.md#met-02). |

The [raw image oracle](03-image-test-oracles.md) defines precision qualification, pixel assertions, and remaining physical evidence. Instrumentation evidence covers only the branches reached.

### Inspect results and artifacts

After the relevant command runs, inspect its result rather than inferring success from a file's presence.
Gradle writes local HTML/XML results under `capture/engine/build/reports/tests/` and
`capture/engine/build/test-results/`. Connected instrumentation uses `build/reports/androidTests/connected/`
and `build/outputs/androidTest-results/connected/` within the module. Variant and device subdirectories
depend on the task. Additional collected output can appear in `build/outputs/connected_android_test_additional_output/`.

```shell
rg --files --no-ignore capture/engine/build | rg '/(reports/|test-results/|outputs/)'
```

Record the command, source revision or patch, result path, actual pass/failure/skip outcome and any prerequisite
that prevented execution. For device checks also record the device, Android API, ABI and graphics branch
actually exercised. Keep attempted, assembled, executed, skipped and not-applicable outcomes distinct.
Assembly does not establish graphics runtime behavior or a passing image oracle.

## Arrange deterministic execution

Reuse the existing [test harnesses](../../src/test/kotlin/io/screenstream/capture/testutil/) where they expose the boundary being changed. `ControlledNonInlineDispatcher` separates dispatch acceptance from explicit outer-task entry. Its handle records the outer Runnable's completion and exact failure. Nested entry and Engine slot release require their own observations. `ManualDelayedEntryScheduler` records delayed work and lets the test enter it independently of the clock. `MutableElapsedRealtimeClock` supplies separate set and advance controls.

Use these controls to arrange a chosen history. Derive the verdict from the resulting typed outcome, immutable bytes and metadata, ownership, or settlement evidence. [TST-01](02-verification-contracts.md#tst-01) checks the controls.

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
