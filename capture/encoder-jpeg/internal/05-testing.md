# Test the JPEG encoder

[Maintainer guide](README.md) · [Image checks](06-image-oracles.md) · [Inspect results](#inspect-results)

Choose the smallest check that can expose the failure. For example, a valid block
count cannot show that the last part of a JPEG crossed JNI intact. Inspect the
copied bytes on the host and [decode the final row](06-image-oracles.md#native-compression)
on Android.

## Choose a check

1. **No next frame?** Trace the [loan slot](01-input.md#borrow-and-return),
   [worker selection](02-encoding.md#choose-the-next-image) and
   [delivery claim](04-delivery.md#borrowed-frame-lifetime).
   For unexpected counts, check [accounting](04-delivery.md#account-for-work).
2. **Wrong quality or backend?** Test [selection and fallback](02-encoding.md#backend-selection-and-fallback)
   locally. Synthetic compressors can check input and quality without producing a JPEG.
3. **Native loading or transfer failed?** Run the [writer and fake JNI checks](03-native-abi.md#freeze-and-copy-segments)
   under sanitizers. Follow with [artifact checks](#native-artifact-evidence)
   and a [device test](#run-on-android) for actual loading and platform compression.
4. **Wrong or stale image?** Check [bitmap copying](02-encoding.md#copy-into-a-bitmap)
   and [block reuse](04-delivery.md#protect-cached-and-borrowed-bytes).
   Use [tile patterns](06-image-oracles.md#tile-pattern)
   for known input and [real screen content](06-image-oracles.md#real-screen-content)
   for scaling, recovery and quality changes. A successful `Auto` run alone cannot
   identify the backend.

## Run local checks

Run from the repository root. Check the [root SDK and NDK settings](../../../build.gradle.kts),
[daemon JDK](../../../gradle/gradle-daemon-jvm.properties) and
[module build](../build.gradle.kts). The Kotlin toolchain uses JDK 17 and the
unit-test launcher uses JDK 21. Install the configured SDK CMake package with Ninja.

Select one method using a [Gradle filter](https://docs.gradle.org/current/userguide/java_testing.html#test_filtering).

```shell
./gradlew :capture:encoder-jpeg:testDebugUnitTest \
  --tests JpegBackendTest.safeNativeRejectionUsesFrameworkForRetryAndNextFrame
```

Alternatively, run the JVM and Robolectric suite.

```shell
./gradlew :capture:encoder-jpeg:testDebugUnitTest
```

Run the host checks directly after native changes.

```shell
./gradlew :capture:encoder-jpeg:testHostNative
```

The broader module check also runs `testHostNative`.

```shell
./gradlew :capture:encoder-jpeg:check
```

The [host workflow](../src/test/cpp/CMakePresets.json) configures, builds and runs
both executables with CTest. The [host build](../src/test/cpp/CMakeLists.txt)
requires Clang with ASan and UBSan runtimes. If needed, set `CXX=clang++` for
the first configuration. An existing CMake build directory retains its compiler.

## Test concurrent work

Exercise observable results with isolated fixtures. Use the JPEG module’s
[RgbaSessionFixture](../src/test/kotlin/io/screenstream/capture/jpeg/RgbaSessionFixture.kt)
to hold work at a known point, await entry, make the competing change, release
the barrier and inspect the frame, report or counters. Use deadlines to bound
a stalled test. Avoid using elapsed delays to infer ordering.

For a missing retry, establish that the worker had a chance to make the decision.
For example, `resumeAndDrain` uses preparations to bracket work selection.
Release barriers and await cleanup even on assertion failure. Keep the behavior
and the reason for any overlapping checks clear. Link the owning guide to the
test that can detect the regression.

## Run on Android

Assembly checks compilation and packaging only.

```shell
./gradlew :capture:encoder-jpeg:assembleDebugAndroidTest
```

Connect and authorize the intended device. Set `ANDROID_SERIAL` on each command
by replacing `SERIAL` with its serial number. With this build, `--serial` can fail
during device selection before any tests run. Check the device and the methods
that ran in the [results](#inspect-results).

Start with the direct native tests for loading, transfer or native compression.

```shell
pkg=io.screenstream.capture.jpeg
testClass=$pkg.internal.encoding.NativeJpegCompressorTest
ANDROID_SERIAL=SERIAL ./gradlew :capture:encoder-jpeg:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class="$testClass"
```

For one method, append `#methodName` inside the quotes, as supported by
[AndroidJUnitRunner](https://developer.android.com/reference/kotlin/androidx/test/runner/AndroidJUnitRunner).
Check the [API filters](06-image-oracles.md#native-compression) before interpreting the result.

> [!WARNING]
> The full suite and all tests in the `projection` package can approve real
> whole-display capture, including `FrameworkOnlyTest`. Use an authorized test
> device with no sensitive content. Screenshots and UI dumps can outlive the run.

### Projection prerequisites and cleanup

Use an awake, unlocked device with a stable unobstructed display, no competing
projection and writable storage for evidence export. Verify the test APK target
with `aapt2 dump badging`. The projection fixture requires target SDK 37.
Its [`approveConsent` method](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/ProjectionCaptureFixture.kt)
requires a unique active SystemUI projection prompt with the test app’s
localized message or title. On API 34 and later it also requires a recognized
mode selector. Earlier versions can use a confirmation-only prompt. For a chooser,
the fixture checks the dropdown against the selector, then rechecks the
whole-display selection and enabled button in the original prompt. A missing,
ambiguous or changed prompt stops the procedure. Inspect the consent evidence
before qualifying a different SystemUI variant.

Run only the [sizing history](06-image-oracles.md#real-screen-content) on the selected device.

```shell
pkg=io.screenstream.capture.jpeg.projection
testClass=$pkg.ScreenCaptureProjectionSizingTest
method=liveScaleRoundTripPreservesMapping
ANDROID_SERIAL=SERIAL ./gradlew :capture:encoder-jpeg:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class="$testClass#$method"
```

Alternatively, run the full suite. **This can approve whole-display capture
several times.**

```shell
ANDROID_SERIAL=SERIAL ./gradlew :capture:encoder-jpeg:connectedDebugAndroidTest
```

For a created session the fixture requests stop and awaits it, and separately
awaits any JPEG consumer. A normal `awaitStopped()` return confirms logical
shutdown, though a `Failed` outcome still fails the test. If creation throws,
only the fixture’s own successful `projection.stop()` settles ownership.

The fixture registers one projection history at a time. The fixture attempts
service and activity teardown, checks closure of any consent UI still pending,
attempts to remove a channel it created once the service is gone and stops
observers. It leaves unidentified UI untouched. The fixture releases its
registration only when no projection was acquired or its stop was confirmed, any
pending consent UI has cleared, observers have completed, no service start is
pending and no service or activity remains registered. Otherwise it keeps the
registration and rejects further histories in that process. Other cleanup errors
can still fail the test.

Inspect cleanup failures even after a passing image. Confirm the projection,
service and test UI have closed and the device is back in its initial state.
Report anything still open.

## Native artifact evidence

Compare the exact artifact and variant with the
[ABI and build configuration](03-native-abi.md#exports-and-packaging).

1. Check the ABI entries and `libscreenstream_jpeg.so` in each delivered package.
   Inspect the ELF dynamic symbols for the weak `AndroidBitmap_compress` import
   and the intended defined export `JNI_OnLoad`.
2. Inspect consumer rules in the emitted AAR. Exercise registered JNI in a
   minified external consumer of that AAR. Record the actual ABI loaded.
3. For [16 KB page-size support](https://developer.android.com/guide/practices/page-sizes),
   verify ELF load segment alignment, applicable APK ZIP alignment and operation
   on a device confirmed to use 16 KB pages. Record each result separately.

## Check the public API

Compile the [capture example](../docs/usage.md#run-capture-and-subscribe) in a
separate Kotlin consumer without access to module internals. Local tests can
use internal declarations.

## Inspect results

Look under `capture/encoder-jpeg/build/` for the selected run.

1. For JVM tests inspect `test-results/testDebugUnitTest/` and
   `reports/tests/testDebugUnitTest/`. For host tests inspect the CTest log
   under `host-native-test/Testing/Temporary/`.
2. For connected tests inspect `outputs/androidTest-results/connected/` and
   `reports/androidTests/connected/`. Confirm collection of
   [projection evidence](06-image-oracles.md#diagnose-a-checkpoint) separately.
3. Record the patch, command, result path and outcomes by method. Distinguish
   compilation, executed checks, failures, skips, filtered methods and unreached
   stages. For devices include build fingerprint, API, target SDK, ABI, backend
   actually established, run ID when present and any remaining cleanup.
