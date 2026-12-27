# Test the VNC encoder

[Maintainer guide](README.md) · [Inspect results](#inspect-results)

## Choose a check

Start with the smallest check that can expose the failure. For example,
a round trip can hide a packing mistake shared by the encoder and decoder. Compare
[literal tile bytes](#run-local-tests) when changing the Screen Sharing profile.

| Change | First check | What it cannot show |
| --- | --- | --- |
| Missing or stale [input](input.md#preserve-image-continuity) | [CaptureSessionTest](../src/test/kotlin/io/screenstream/capture/vnc/input/CaptureSessionTest.kt) checks lender replacement, availability, continuity and late returns. [EncoderFailureTest](../src/test/kotlin/io/screenstream/capture/vnc/input/EncoderFailureTest.kt) covers setup failure and cutoff with storage in use. | Whether projection supplied fresh pixels. |
| Missing pixels or [fragmented requests](encoding.md#dirty-regions-and-rectangle-limits) | [PixelRegionTest](../src/test/kotlin/io/screenstream/capture/vnc/region/PixelRegionTest.kt) compares masks with a pixel raster. [RectangleLimitTest](../src/test/kotlin/io/screenstream/capture/vnc/region/RectangleLimitTest.kt) checks ZRLE splits, count overflow and retry within demand. | How a client handles a large update. |
| Wrong [colors or coverage](encoding.md#raw-and-zrle-encoding) | [FramebufferUpdateTest](../src/test/kotlin/io/screenstream/capture/vnc/encoding/FramebufferUpdateTest.kt) checks negotiated colors, odd rows, standby placement and exact Raw BGRA crops spanning output blocks. | Whether a device loan exposes an array. |
| [ZRLE tiles](encoding.md#encode-zrle-tiles) or stream corruption | [ZrleTest](../src/test/kotlin/io/screenstream/capture/vnc/encoding/ZrleTest.kt) checks palettes, run lengths and independent viewer streams across updates and capture runs. | Android’s platform flush behavior. |
| [Screen Sharing](encoding.md#macos-screen-sharing) packing | [AppleZrleTest](../src/test/kotlin/io/screenstream/capture/vnc/encoding/AppleZrleTest.kt) checks literal bytes and independent settings. Adding Apple IDs preserves pending Raw. A profile change preserves committed ZRLE. | Which IDs a live client sends. |
| Lost requests after [renegotiation](delivery.md#commit-or-restore) or resize | [ViewerSessionTest](../src/test/kotlin/io/screenstream/capture/vnc/viewer/ViewerSessionTest.kt) checks renegotiation, isolated failures and callback order. [ViewerResizeTest](../src/test/kotlin/io/screenstream/capture/vnc/viewer/ViewerResizeTest.kt) checks clipping, the claim’s encoding and resize cancellation when the profile changes but packing stays the same. | How the server orders incoming messages. |
| [Stop or expiry](delivery.md#stop-and-expiry) | [ViewerStopTest](../src/test/kotlin/io/screenstream/capture/vnc/viewer/ViewerStopTest.kt) races stop against commit and expiry against delivery. It checks the claim’s encoding after renegotiation and handle reuse across runs. | Cutoff during ZRLE compression. |
| [Truncated or stale output](encoding.md#flush-and-seal-output) | [UpdateOutputTest](../src/test/kotlin/io/screenstream/capture/vnc/output/UpdateOutputTest.kt) checks block reuse and flush boundaries. [OutputSdkTest](../src/test/kotlin/io/screenstream/capture/vnc/output/OutputSdkTest.kt) selects heap and direct output under Robolectric on APIs 34 and 35. | Platform deflation on a device. |
| [Encoder totals](delivery.md#account-for-work) | [VncEncoderStatsTest](../src/test/kotlin/io/screenstream/capture/vnc/encoding/VncEncoderStatsTest.kt) compares sizes with RFB bytes across viewers and checks cancellation, failed delivery, cutoff and fresh runs. It injects samples for exact means. `RectangleLimitTest` checks that overflow increments the failure count for screen updates and leaves it unchanged for standby. | Bytes delivered over the network. |

## Run local tests

Run commands from the repository root. Prepare the Android SDK using the
[root settings](../../../build.gradle.kts). The [Gradle daemon](../../../gradle/gradle-daemon-jvm.properties)
is configured for JVM 21. The [module build](../build.gradle.kts) sets the
Kotlin toolchain to JDK 17. It sets no separate unit-test launcher, so expect JDK 17.
Add `--info` to check which Java executable starts the test worker.

Run the full JVM suite, one class or one method. The last command uses
[`--rerun`](https://docs.gradle.org/current/userguide/java_testing.html)
to rerun just the selected task.

```shell
./gradlew :capture:encoder-vnc:testDebugUnitTest
./gradlew :capture:encoder-vnc:testDebugUnitTest --tests ViewerStopTest
./gradlew :capture:encoder-vnc:testDebugUnitTest --rerun \
  --tests UpdateOutputTest.syncFlushWithZeroThroughSevenBytesLeftDrainsEachRectangle
```

The [filtered method](https://docs.gradle.org/current/userguide/java_testing.html#test_filtering)
uses [CompressedOutputChecks](../src/test/kotlin/io/screenstream/capture/vnc/output/CompressedOutputChecks.kt)
to flush two segments on one zlib stream. It works below the RFB framing layer.

1. Leave 0 through 7 bytes free in the first heap block. Flush 511 input
   bytes and record the boundary. If an output buffer fills, flush again.
2. Compress another 150,000 bytes, flush and seal the output.
3. Give one inflater only the first segment’s compressed bytes. Expect all
   511 original bytes before supplying the second segment. If decoding needs
   later bytes, check for an incomplete flush. Continue with the same inflater
   and expect the entire second input.

For wire failures, [RfbDecoder](../src/test/kotlin/io/screenstream/capture/vnc/rfb/RfbDecoder.kt)
keeps one inflater per connection and uses only each rectangle’s declared bytes.
[TestPixels](../src/test/kotlin/io/screenstream/capture/vnc/rfb/TestPixels.kt)
checks decoded colors and coverage.

For a packing change, also check literal tile bytes in
`AppleZrleTest.onlyBgrxDepth32UsesApplePacking`. With both Apple IDs and
little-endian BGRX, expect `01 563412` at depth 32 and `01 56341200` at depth
31. Compact bytes at depth 31 mean the exception is too broad.

## Test concurrent work

Use the module’s [RgbaFixture](../src/test/kotlin/io/screenstream/capture/vnc/fixture/RgbaFixture.kt)
to control ordering. Use deadlines to bound waits. Elapsed delays cannot
establish that the worker reached a decision.

1. Hold the worker at a barrier and wait for entry. Use `capture.barrier()`
   to create a [WorkerSync.Barrier](../src/test/kotlin/io/screenstream/capture/vnc/fixture/WorkerSync.kt).
   Call `hold()` in the callback and `awaitEntry()` in the test. Both waits
   have a 10-second timeout.
2. Make the competing change, release the barrier and inspect the loan,
   signal or update. Before asserting that no work ran, check that the worker
   had a chance to run. `CaptureSessionTest.awaitGateWait` checks the waiting
   state and the identity of the encoder gate. A worker still in a callback
   could hide a missing wakeup.
3. Even on assertion failure, release barriers and wait for cleanup.
   Nest `RgbaFixture(fixture.encoder).use` inside `ViewerFixture().use`. The input
   fixture stops the run, discards tracked loans, closes the session and
   awaits the observed input worker. [ViewerFixture](../src/test/kotlin/io/screenstream/capture/vnc/fixture/ViewerFixture.kt)
   closes the encoder, finishes outstanding peer claims as `Failed`, closes
   decoders and waits for encoding workers observed in ready callbacks.

For example, `FramebufferUpdateTest` and `ZrleTest` use
`ViewerFixture.withHeapFrame` to publish a heap slice at array offset 7 with
a detached owner. Reservation and compression still run, but the slice
bypasses the real loan pool.

## Run device tests

Assembly checks compilation and packaging only.

```shell
./gradlew :capture:encoder-vnc:assembleDebugAndroidTest
```

Connect and authorize the intended device. Replace `SERIAL` with its serial
number. Use `ANDROID_SERIAL` alone. Explicit device selectors can override it.
Without a device selector, tests can run on several devices.

Run the full suite.

```shell
ANDROID_SERIAL=SERIAL ./gradlew :capture:encoder-vnc:connectedDebugAndroidTest
```

To isolate the RGB/BGR tile method on API 28 or later, run this command.

```shell
testClass=io.screenstream.capture.vnc.VncEncodingDeviceTest
method=actualLoanBackingSelectsRgbAndBgrTilesAndPreservesTheStream
ANDROID_SERIAL=SERIAL ./gradlew :capture:encoder-vnc:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class="$testClass#$method"
```

[VncEncodingDeviceTest](../src/androidTest/kotlin/io/screenstream/capture/vnc/VncEncodingDeviceTest.kt)
uses synthetic data without projection, TLS or a live client.

1. Check platform flush retries and readable output on both sides of API 35.
   Expect heap output below 35 and direct output from 35 onward.
2. Compare direct buffers with unaligned rows and an odd tail. On the 67 × 65
   image, the test changes a byte in the second row and another in the last
   pixel. Expect only blocks 0 and 3 to change.
3. Only the tile test requires API 28 or later. It checks RGB then BGR on one
   stream. With array access, expect tile modes `128, 2, 3, 4, 0` for each
   format. Without it, expect five mode-zero tiles per format.

## Check the public API

Compile the [capture example](../docs/usage.md#run-capture) in a separate
Android Kotlin module with only the [encoder dependency](../README.md#add-the-encoder).
Apply the [monitoring changes](../docs/monitoring.md#show-live-metrics) in place.
Add the [writer](../docs/rfb.md#write-an-update) and
[connection example](../docs/rfb.md#connect-the-writer) in separate files.
Keep all three files in the same package. The examples should compile using
public APIs alone. An inaccessible symbol can expose a dependency on an
internal declaration.

## Inspect results

Record the revision and any uncommitted changes.
Include the command, result paths and outcomes by method. Separate
fresh execution from up-to-date tasks and cached results. Distinguish passed,
failed and skipped tests from methods excluded by filters. For device tests,
confirm the device, API level and methods that ran.

Under `capture/encoder-vnc/build/`, inspect the following files.

| Run | HTML | XML and logs |
| --- | --- | --- |
| JVM | `reports/tests/testDebugUnitTest/index.html` | `test-results/testDebugUnitTest/TEST-*.xml` |
| Device | `reports/androidTests/connected/debug/index.html` | `outputs/androidTest-results/connected/debug/TEST-*.xml` and per-device `logcat-*.txt` files under that directory |

Below API 28, the tile method can be absent from the report even with zero
skips. For an executed tile test, record the SDK, `hasArray` and `arrayOffset`
from instrumentation status if available. Saved reports and logcat can omit
this line. Without it, a pass alone cannot establish which tile path ran.
