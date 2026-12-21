# Test the JPEG encoder

[Maintainer guide](README.md) · [Image checks](image-oracles.md) · [Inspect results](#inspect-results)

## Choose a check

Start with the smallest check that can expose the failure. For example,
a block count cannot tell you whether the end of a JPEG crossed JNI intact.
Compare the copied bytes on the host and check the
[decoded final row](image-oracles.md#native-compression) on Android.

| Change | First check | What it cannot show |
| --- | --- | --- |
| No next frame | [JpegEncoderTest](../src/test/kotlin/io/screenstream/capture/jpeg/JpegEncoderTest.kt) checks the [loan slot](input.md#lend-and-return-a-buffer). [JpegWorkerTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegWorkerTest.kt) checks [work selection](encoding.md#choose-the-next-image) after a pause or quality change. | Why an app subscriber missed a [delivery claim](delivery.md#borrowed-frame-lifetime). |
| Slow callbacks or unexpected counts | [JpegDeliveryTest](../src/test/kotlin/io/screenstream/capture/jpeg/JpegDeliveryTest.kt) checks pinning, replay and cancellation. [JpegEncoderStateTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegEncoderStateTest.kt) checks [accounting](delivery.md#account-for-work) across FPS windows. | Whether the pixels are fresh. |
| Wrong backend or quality | [JpegBackendTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegBackendTest.kt) checks [selection and fallback](encoding.md#backend-selection-and-fallback) with synthetic compressors. | Actual platform compression or decoded colors. |
| Native loading or transfer | [NativeLibraryLoaderTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeLibraryLoaderTest.kt) checks load classification. [NativeJpegResultTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegResultTest.kt) checks returned counts and faults. Run the [writer and fake JNI checks](native-abi.md#freeze-and-copy-segments) too. | Packaging or real JNI calls. Follow with [artifact checks](#native-artifact-evidence) and [device tests](#run-device-tests). |
| Wrong or stale pixels | [JpegBitmapTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegBitmapTest.kt) checks [bitmap copying](encoding.md#copy-into-a-bitmap). [JpegBlocksTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/storage/JpegBlocksTest.kt) checks [block reuse](delivery.md#protect-cached-and-borrowed-bytes). | Decoded colors or freshness. Use [tile patterns](image-oracles.md#tile-pattern) for known input and [real screen content](image-oracles.md#real-screen-content) for scaling, recovery and quality changes. |

## Run local tests

Run commands from the repository root. Prepare the Android SDK using the
[root settings](../../../build.gradle.kts). The [Gradle daemon](../../../gradle/gradle-daemon-jvm.properties)
is configured for JVM 21. The [module build](../build.gradle.kts) sets the
Kotlin toolchain to JDK 17. It sets the unit-test launcher to JDK 21.
Add `--info` to check which Java executable starts the test worker.
For Android builds, install the configured NDK and the SDK CMake 4.4.5
package with Ninja.

Run the full JVM suite, one class or one method. The last command uses
[`--rerun`](https://docs.gradle.org/current/userguide/java_testing.html)
to rerun just the selected task.

```shell
./gradlew :capture:encoder-jpeg:testDebugUnitTest
./gradlew :capture:encoder-jpeg:testDebugUnitTest --tests JpegBackendTest
./gradlew :capture:encoder-jpeg:testDebugUnitTest --rerun \
  --tests JpegBackendTest.safeNativeRejectionUsesFrameworkForRetryAndNextFrame
```

The [method filter](https://docs.gradle.org/current/userguide/java_testing.html#test_filtering)
selects a test of the switch to framework compression.

1. The native mock rejects frame 1. Expect the worker to retry it with
   the framework at quality 80 and publish the result.
2. The test submits frame 2. Expect the framework to encode it directly
   at quality 80. A second native call means the encoder did not switch
   permanently to the framework after the rejection.
3. Check the totals. Expect one probe, one native call, two framework calls
   and two publications. The fixture writes only a pixel marker and a
   quality byte. It cannot establish JPEG correctness.

The bitmap tests mock `Bitmap` under Robolectric SDK 35. They exercise padded
rows without testing actual platform strides. On API 24 or 25, use the
[framework test](image-oracles.md#framework-compression) to exercise the
path that skips sRGB validation before API 26. Read the
[device precautions](#run-device-tests) first.

### Host native tests

The Gradle host task uses the same SDK CMake and Ninja executables.
The [host build](../src/test/cpp/CMakeLists.txt) requires Clang with ASan
and UBSan runtimes. If needed, set `CXX=clang++` for the first configuration.
An existing CMake build directory retains its compiler.

Run the host tests directly after native changes, or run the broader module
check, which includes `testHostNative`.

```shell
./gradlew :capture:encoder-jpeg:testHostNative
./gradlew :capture:encoder-jpeg:check
```

The [host workflow](../src/test/cpp/CMakePresets.json) configures and builds
both executables, then runs them with CTest. Expect
[`native_jpeg_runtime_test`](../src/test/cpp/native_jpeg_runtime_test.cpp)
and [`screen_capture_engine_jni_test`](../src/test/cpp/screen_capture_engine_jni_test.cpp)
to pass with both sanitizers enabled.

## Test concurrent work

Use the module’s [RgbaSessionFixture](../src/test/kotlin/io/screenstream/capture/jpeg/RgbaSessionFixture.kt)
to control ordering. Use deadlines to bound waits. Elapsed delays cannot
establish that the worker reached a decision.

1. Hold the worker at a barrier and wait for entry.
2. Make the competing change, release the barrier and inspect the frame,
   report or counters. For a missing retry, use `resumeAndDrain`. It activates
   capture while a preparation holds the worker, then waits for another
   preparation after any encode selected on resumption.
3. Even on assertion failure, release barriers and wait for cleanup.
   `withSession` closes the fixture, requests cutoff for an attached session
   and joins any observed worker. It checks handbacks, preparation reports
   and unexpected failures.

Link the owning guide to the regression test. Explain what each overlapping
check can detect.

## Run device tests

Assembly checks compilation and packaging only.

```shell
./gradlew :capture:encoder-jpeg:assembleDebugAndroidTest
```

Connect and authorize the intended device. Replace `SERIAL` with its serial
number. Use `ANDROID_SERIAL` alone. Explicit device selectors can override it.
Without a device selector, tests can run on several devices.

Start with [NativeJpegCompressorTest](../src/androidTest/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegCompressorTest.kt)
for direct JNI checks without projection.

```shell
pkg=io.screenstream.capture.jpeg
testClass=$pkg.internal.encoding.NativeJpegCompressorTest
ANDROID_SERIAL=SERIAL ./gradlew :capture:encoder-jpeg:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class="$testClass"
```

For one method, append `#methodName` inside the quotes, as supported by
[AndroidJUnitRunner](https://developer.android.com/reference/kotlin/androidx/test/runner/AndroidJUnitRunner).
Check the [API filters](image-oracles.md#native-compression) against the
methods in the [results](#inspect-results).

1. Through API 29, expect the library to load and the compressor to be
   unavailable. This exercises no framework encode.
2. From API 30, check the tile pattern and
   `nativeCompressorTransfersMultipleSegments`. Expect more than 65,536 bytes,
   the JPEG end marker and the expected noise in the decoded final row.
   A bad final row can expose damaged output even when decoding succeeds.

### Projection prerequisites and cleanup

> [!WARNING]
> Every test in the `projection` package, including `FrameworkOnlyTest`,
> can approve real whole-display capture. Use an authorized test device
> with no sensitive content. Screenshots and UI dumps can outlive the run.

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

Run only the [sizing history](image-oracles.md#real-screen-content) on the selected device.

```shell
pkg=io.screenstream.capture.jpeg.projection
testClass=$pkg.ScreenCaptureProjectionSizingTest
method=liveScaleRoundTripPreservesMapping
ANDROID_SERIAL=SERIAL ./gradlew :capture:encoder-jpeg:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class="$testClass#$method"
```

Alternatively, run the full suite. **The four projection histories can
request whole-display consent up to four times.**

```shell
ANDROID_SERIAL=SERIAL ./gradlew :capture:encoder-jpeg:connectedDebugAndroidTest
```

For each history, check cleanup even if the image passes.

1. For a created session the fixture requests stop and awaits it. A normal
   `awaitStopped()` return confirms logical shutdown, though a `Failed` outcome
   still fails the test. If session creation throws, only the fixture’s own
   successful `projection.stop()` settles ownership.
2. The fixture separately awaits any JPEG consumer. It attempts service
   and activity teardown, checks closure of any pending consent UI and
   leaves unidentified UI untouched. Once the service is gone, it attempts
   to remove any channel it created. It also stops observers.
3. The fixture registers one history at a time. It releases registration
   only if no projection was acquired or its stop was confirmed, pending
   consent UI has cleared, observers have completed, no service start is
   pending and no service or activity remains registered. Otherwise it
   rejects further histories in that process. Other cleanup errors can
   still fail the test.
4. Confirm the projection, service and test UI have closed and the device
   is back in its initial state. Report anything still open.

## Native artifact evidence

After changing native code, JNI declarations, consumer rules or native
packaging, verify the affected items below. Host tests and a successful `Auto`
run cannot establish them.

Compare the exact artifact and variant with the
[ABI and build configuration](native-abi.md#exports-and-packaging).

1. Check the ABI entries and `libscreenstream_jpeg.so` in each delivered package.
   Inspect the ELF dynamic symbols for the weak `AndroidBitmap_compress` import
   and the intended defined export `JNI_OnLoad`.
2. Inspect consumer rules in the emitted AAR. Exercise registered JNI in a
   minified external consumer of that AAR. Record the actual ABI loaded.
3. For [16 KB page-size support](https://developer.android.com/guide/practices/page-sizes),
   verify ELF load segment alignment, applicable APK ZIP alignment and operation
   on a device confirmed to use 16 KB pages. Record each result separately.

## Check the public API

Compile the [capture example](../docs/usage.md#run-capture) in a separate
Android Kotlin module with only the [encoder dependency](../README.md#add-the-encoder).
Apply the [monitoring changes](../docs/monitoring.md#show-live-metrics) in place.
The example should compile using public APIs alone. An inaccessible symbol
can expose a dependency on an internal declaration.

## Inspect results

Record the revision and any uncommitted changes. Include the command,
result paths and outcomes by method. Separate fresh execution from up-to-date
tasks and cached results. Distinguish passed, failed and skipped tests from
methods excluded by filters. For device tests, confirm the device, API level
and methods that ran.

Under `capture/encoder-jpeg/build/`, inspect the following files.

| Run | HTML | XML and logs |
| --- | --- | --- |
| JVM | `reports/tests/testDebugUnitTest/index.html` | `test-results/testDebugUnitTest/TEST-*.xml` |
| Device | `reports/androidTests/connected/debug/index.html` | `outputs/androidTest-results/connected/debug/TEST-*.xml` and per-device `logcat-*.txt` files under that directory |
| Host native | None from CTest | `host-native-test/Testing/Temporary/LastTest.log` |

Check the native method names against the device API. A filtered method
can be absent even with zero skips. Include the build fingerprint, target
SDK, ABI and backend actually established. Through API 29, a successful
`Auto` encode establishes framework compression. From API 30, `Auto` alone
cannot identify the backend.

Confirm collection of [projection evidence](image-oracles.md#diagnose-a-checkpoint)
separately under `outputs/connected_android_test_additional_output/debugAndroidTest/`.
Match the history and run ID. Record unreached stages and cleanup failures.
