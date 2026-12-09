# Image test oracles

The codec fixture starts with literal RGBA pixels and checks the decoded JPEG and the codec's ownership boundary. The real-projection fixture qualifies a visible source scene and checks a fresh callback JPEG from the public Engine and JPEG composition. See the [verification catalogue](02-verification-contracts.md) for obligations and [Testing](01-testing.md#instrumentation) for selection and result inspection. The Engine owns the independent [raw RGBA oracle](../../../engine/internal/03-testing/03-image-test-oracles.md#raw-rgba-fixture).

## JPEG fixture and oracle

The Framework and Native JPEG procedures use a top-down opaque RGBA fixture. It measures `64 x 48` at quality 80, with `16 x 16` tiles.

```text
#E02020  #B34D26  #20B0C0  #20C040
#C020C0  #404040  #808080  #D0D0D0
#2040E0  #7030B0  #26994D  #E0C020
```

[DeviceJpegFixture](../../src/androidTest/kotlin/io/screenstream/capture/jpeg/internal/encoding/DeviceJpegFixture.kt) fills the exact direct carrier using absolute RGBA writes, leaving its position at zero. Instrumentation must encode and decode these pixels through Framework JPEG and, on eligible API 30+ devices, the registered-JNI Native path. A successful decode must report `BitmapFactory.Options.outMimeType` exactly `image/jpeg` before the pixel oracle runs.

The decoder must report `64 x 48`, preserve the tile orientation, and return alpha 255 for every pixel. Each tile at column `c`, row `r` uses the half-open interior `[16c+4,16c+12) x [16r+4,16r+12)`.

- Each channel's interior mean absolute error (MAE) is at most `24`.
- Each channel's per-row interior MAE is at most `36`.
- For each of the three gray tiles, the spread between channel means is at most `8`.
- Gray-tile means strictly increase, with adjacent separation at least `32`.

Local row and tile bounds prevent one region's error from being diluted into a whole-image average. Do not use JPEG byte equality, decoded backend-to-backend equality, encoded size, quality monotonicity, an aggregate score, or performance as a correctness oracle.

### Runtime procedures and API eligibility

Pass each selector to the [instrumentation command](01-testing.md#instrumentation) with the package prefix `io.screenstream.capture.jpeg.internal.encoding.`. Each procedure applies the codec fixture's MIME and pixel oracle. [Framework source](../../src/androidTest/kotlin/io/screenstream/capture/jpeg/internal/encoding/EncodingOwnerFrameworkJpegTest.kt) · [Native source](../../src/androidTest/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegRuntimeTest.kt)

| Selector after the package prefix | Eligibility | Runtime evidence |
| --- | --- | --- |
| `EncodingOwnerFrameworkJpegTest#frameworkOnlyEncodesFixtureAndRelendsExactCarrier` | Supported test devices | The owner follows `FrameworkOnly`, computes the two-sample duration, lends the exact carrier again, and rejects borrowing after successful retirement. |
| `NativeJpegRuntimeTest#belowApi30AutoUsesFrameworkWithoutWeakCompressor` | Below API 30, otherwise assumption-skipped | The packaged DSO loads, the weak compressor is unavailable, and Auto produces Framework output. |
| `NativeJpegRuntimeTest#autoNativeEncodesAndRetiresExactCarrier` | API 30+, filtered below 30 by `@SdkSuppress` | Auto uses the real Native owner path, transfers the encoded bytes, lends the exact carrier again, and frees that carrier on retirement. |
| `NativeJpegRuntimeTest#registeredJniTransfersSegmentsAndManagedCommitAllowsDetach` | API 30+, otherwise assumption-skipped | The registered-JNI facade transfers segments. The managed transaction keeps bytes tentative until commit and supports detachment. The method invokes the facade directly. |

Record filtered, assumption-skipped, and executed outcomes separately. In each `NativeJpegRuntimeTest` method, inability to load the packaged JNI library after API qualification fails the test. Either API 30+ Native procedure also fails if the weak NDK Bitmap compressor is unavailable. For a pass, record the API branch, installed artifact, and ABI that executed.

JVM/Robolectric can check exact visible Bitmap pixels after padded-row transfer. Establish Framework JPEG fidelity, including MIME and decoded pixels, by running the device procedure.

## Additional physical and inspection evidence

Use the Engine's [additional physical and inspection procedures](../../../engine/internal/03-testing/03-image-test-oracles.md#additional-physical-and-inspection-evidence) for unknown or non-sRGB color, large-image and graphics-precision qualification, real projection scaling and Target reuse, and same-Target sampling after renderer Apply. The Engine's Canvas fixture exercises raw pixels when the producer already matches the Target.

## Real projection procedures

[JPEG IMG-02](02-verification-contracts.md#img-02) covers nine ordinary real-consent histories through the public factory. The [sizing histories](../../src/androidTest/kotlin/io/screenstream/capture/device/ScreenCaptureProjectionSizingTest.kt) include untouched defaults, an explicit Stretch target at the same half-size output as a Full-input control, and scale round trips. The longer scale sequence is `0.5 → 0.25 → 0.375 → 0.75 → 0.5`. Larger compatible retained Targets remain permitted. The [reconfiguration histories](../../src/androidTest/kotlin/io/screenstream/capture/device/ScreenCaptureProjectionReconfigurationTest.kt) check fixed-output region and crop changes, invalid-crop suspension with historical applied metadata and fresh recovery output, and quality-only changes. The quality-only update calls the encoder directly and verifies that the immediately observed Engine state remains `Active` with equal `CaptureOutputInfo`. It checks frame quality at `80 → 65 → 80`. Every image checkpoint checks capture parameters and geometry independently of committed JPEG quality.

The [display-change histories](../../src/androidTest/kotlin/io/screenstream/capture/device/ScreenCaptureProjectionDisplayChangeTest.kt) rotate the actual display at full and default scale. The oracle handles ScaleFactor or Stretch and the exercised selection and crop values with default capture rotation, mirror, and color mode. The histories use the default Auto backend. The [codec procedures](#runtime-procedures-and-api-eligibility) supply the backend-specific evidence.

The plain test View draws the literal SDR palette with distributed markers containing a per-run seed and scene epoch. Each stage records measured display/View bounds, insets and layout generation. A bounded native-screenshot condition first qualifies that the requested source scene is actually visible, including after rotation animation. This waits for source presentation and never substitutes native pixels for the JPEG oracle or retries a product verdict as setup.

[ProjectionImageOracle](../../src/androidTest/kotlin/io/screenstream/capture/device/ProjectionImageOracle.kt) independently applies the public sizing, selection, and crop rules to the measured scene. It clips each JPEG patch to the applied source rectangle, maps it to output coordinates with lower edges rounded up and upper edges rounded down, then guards all four edges by 4 pixels. A guarded JPEG interior smaller than `8 × 8` is excluded. A native patch with an interior below that size fails qualification. Native screenshots must match the measured display dimensions. Native patch and row MAE limits are 2 and 6. JPEG patch and row MAE limits are 24 and 36. Sampled pixels must be opaque, and sampled neutral patches allow a channel-mean spread of at most 8.

A passing JPEG must decode as `image/jpeg` at the expected dimensions without an alpha-bearing bitmap. It needs at least four guarded base patches and four guarded epoch-marker patches, with the retained patch set spanning at least two rows and two columns. Consecutive retained neutral base levels must have mean separation of at least 32 in expected level order. A candidate must belong to the run, exceed the preceding checkpoint's matched sequence, carry a nonnegative output-commit timestamp, and match the independently expected parameters, source dimensions and density, applied rectangle, final output dimensions, and committed quality. Copy the borrowed bytes and read the frame metadata on the callback thread. Decode and judge the owned copy afterward. The frame timestamp measures output commit.

After native input and applied state qualify, a 15-second cooperative coroutine timeout bounds the wait for a fresh-sequence JPEG with matching metadata and a passing current-scene image verdict. If the measured scene changes during that wait, repeat native qualification and rebuild the expectation within the remaining time and with the same pixel bounds. A scene change still unqualified at expiry or requalified with unrequested display geometry is a structural source failure. Temporary mapping differences may occur during a transition. The pass condition is convergence within the original time bound, with no fixed bad-frame counter, warmup drop, or extra delay. Persistent incorrect geometry fails the checkpoint.

The fixture records wait completion separately from the retained oracle verdict. At timeout, a source scene that is no longer current causes a structural source failure. With the scene still current, a passing match causes a structural checkpoint timeout and a failing match is recorded as an image failure. If no match was retained, the fixture checks session health and expected applied state before reporting a structural missing-frame failure. The fixture retains available snapshots in each case.

[ProjectionCaptureFixture](../../src/androidTest/kotlin/io/screenstream/capture/device/ProjectionCaptureFixture.kt) records attempted stages, structural qualification, and image verdicts separately. A healthy session may continue after an image failure to establish independent later verdicts. Structural failure ends dependent work and leaves later stages unreached. The first-matched JPEG is historical. A successfully requalified changed scene clears the current match. A replacement match requires expected frame metadata and a scene that remains current through image inspection. The first-matched, latest-received, and current matched JPEGs each retain their own metadata.

[ProjectionEvidence](../../src/androidTest/kotlin/io/screenstream/capture/device/ProjectionEvidence.kt) writes native PNGs, JPEGs with metadata, source facts, verdicts, receipts, and history outcome under `Instrumentation.targetContext` at `cache/engine-projection-evidence/<run-id>/`. UiAutomator's `ResultsReporter` supplies the first mounted external media directory of the same context, and reports each copied file's run-prefixed name and absolute path. Confirm the host copy for the same run UUID separately from the HTML or XML result. Graphics-resource settlement requires its own completion evidence.

The [source-resize lab](../../src/androidTest/kotlin/io/screenstream/capture/device/ScreenCaptureProjectionSourceResizeLabTest.kt) adds `1080×2400 → 480×960 → exact original` at default 0.5 on an explicitly qualified emulator. The smaller source changes aspect and fits the prior requested `540×1200` target on both axes. The lab requires actual controller, window, and View changes followed by fresh native-scene, JPEG, and authoritative frame-geometry checks. It records the initial display size reported as `Physical size` by `wm size`, the reported logical override, measured window bounds, and native screenshot coordinates. Density, rotation policy, and configured and applied night mode must remain unchanged. The fixture restores the saved size override by value or resets when no override was reported, and verifies the original environment in cleanup, including after an image failure. The original default image may fail while the healthy history continues to establish later independent verdicts.

These histories validate the observed pixels and public metadata for the executed device, API, and stages. VirtualDisplay dimensions and attach order, actual producer allocation and Target identity, physical-device qualification, app-window sharing, and encoder-specific extensions require their own observations. API 24–31 uses Full Targets. On API 32+, an eligible full-source downscale can request a smaller Target, using Metrics geometry on API 32–33 and projection resize evidence on API 34+.
