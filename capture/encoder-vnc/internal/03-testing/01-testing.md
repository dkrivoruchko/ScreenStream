# Testing VNC Capture

[Internals](../README.md) · [Verification contracts](02-verification-contracts.md)

Find the affected histories in the [verification contracts](02-verification-contracts.md).
Capture tests drive the Engine plugin hooks and observe loans, preparation callbacks, frame notices
and pixels. Rectangle and peer tests check wire payloads and failures through the public encode API.
RFB request value tests cover construction and value behavior.

## Running local tests

Run from the repository root with the configured Android SDK and Gradle JDK. The
[module build](../../build.gradle.kts) owns toolchain, SDK and dependency versions.
[Shared prerequisites](../../../engine/internal/03-testing/01-testing.md#commands-and-prerequisites)

```shell
./gradlew --configure-on-demand :capture:encoder-vnc:testDebugUnitTest
./gradlew --configure-on-demand :capture:encoder-vnc:assembleDebug
```

Select a class or one test method with a fully qualified `--tests` selector.

```shell
./gradlew --configure-on-demand :capture:encoder-vnc:testDebugUnitTest \
  --tests 'io.screenstream.capture.vnc.capture.VncCaptureInputTest'

./gradlew --configure-on-demand :capture:encoder-vnc:testDebugUnitTest \
  --tests 'io.screenstream.capture.vnc.encoding.ZrleRectangleEncodingTest.zrleDecodesClippedTilesInRasterOrderFromTheRequestedRectangle'
```

Inspect the test report under `capture/encoder-vnc/build/reports/tests/testDebugUnitTest/` or
the JUnit XML under `capture/encoder-vnc/build/test-results/testDebugUnitTest/`. A Gradle result of
`UP-TO-DATE`, `FROM-CACHE` or `SKIPPED` records no fresh test execution. Assembly verifies compilation
and packaging and produces `capture/encoder-vnc/build/outputs/aar/encoder-vnc-debug.aar`.
[Shared result inspection](../../../engine/internal/03-testing/01-testing.md#inspect-results-and-artifacts)

## Arranging and checking a history

The [capture fixture](../../src/test/kotlin/io/screenstream/capture/vnc/testutil/CaptureFixture.kt)
writes known top-down RGBA pixels into the plugin's loans. A test can change a revision's live status
before sending an Engine notification or drain deferred work at a chosen point.
[Gated ZRLE encode](../../src/test/kotlin/io/screenstream/capture/vnc/testutil/GatedZrleEncode.kt)
holds an admitted call at compressor creation before pixel packing. Change capture state, then
release the encode. Observe loan settlement, the exact preparation's callbacks, and the encode
result or decoded pixels. Timeouts bound stalled work.
[Engine deterministic execution](../../../engine/internal/03-testing/01-testing.md#arrange-deterministic-execution)

Compare Raw output to literal wire-pixel vectors. The independent
[ZRLE test reader](../../src/test/kotlin/io/screenstream/capture/vnc/testutil/ZrleReader.kt) validates
the length prefix, inflates the body and reconstructs wire pixels from the tiles. Keep one inflater
per peer by reusing its reader across ordered rectangles. Compare the reconstructed pixels against
fixture-derived expectations across legal tile choices.

## Evidence limits

The suite drives capture input directly and checks wire payloads locally. Large ZRLE payloads
exercise ordered decoding and retained output bytes. Batch counts, segment boundaries and
performance timing require separate checks. Real MediaProjection and graphics readback, runtime
behavior on the minimum Android API, and a host's RFB framing, transport and viewer interoperability
require separate runtime evidence.
