# Testing and verification

Use this guide to select and run a JPEG codec, native ABI, or real-projection check. The [verification catalogue](02-verification-contracts.md) maps obligations to tests, and the [image oracles](03-image-test-oracles.md) define fixtures and tolerances.

## Choose the evidence

- **Local.** JVM and Robolectric checks establish managed outcomes, ownership, layout, and injected fault behavior at the exercised seams.
- **Host C++.** The writer and fake-JNI checks exercise native bounds, registration packets, transfer, cleanup, and sanitizer behavior against host stand-ins.
- **Inspection and artifacts.** Source and build inspection establish configured paths. Inspect emitted binaries and packages directly for their contents, exports, and alignment. Assembly establishes compilation and packaging.
- **Device.** Instrumentation establishes Android Bitmap behavior, registered-JNI loading, or real projection for the executed procedure, installed package, API, and ABI. Record filtering, assumption skips, unmet prerequisites, and executed outcomes separately.

See the [evidence rules](02-verification-contracts.md#read-the-evidence-method) and [native ABI contract](../02-output/02-native-abi.md#exports-shrinking-and-packaging).

## Commands and prerequisites

Run commands from the repository root and use the [shared Android SDK, JDK, and Robolectric prerequisites](../../../engine/internal/03-testing/01-testing.md#commands-and-prerequisites).
The JPEG module also requires the configured NDK and SDK CMake version.

`testHostNative` uses CMake and Ninja from the configured SDK CMake installation and requires host Clang with its ASan and UBSan runtimes. If the default host compiler is different, select Clang with `CXX=clang++` on the first configuration. An existing CMake build directory retains its configured compiler. The [host workflow](../../src/test/cpp/CMakePresets.json) configures, builds, and runs both executables through CTest.

### Local and host-native checks

```shell
./gradlew --configure-on-demand :capture:encoder-jpeg:testDebugUnitTest
./gradlew --configure-on-demand :capture:encoder-jpeg:testHostNative
./gradlew --configure-on-demand :capture:encoder-jpeg:check
```

`testDebugUnitTest` runs the JVM and Robolectric suite, which declares 98 test methods in 17 classes. `testHostNative` runs two CTest executables: `native_jpeg_runtime_test` with 14 writer/runtime cases and `screen_capture_engine_jni_test` with 10 fake-JNI cases. `check` includes the routine unit-test path and explicitly depends on `testHostNative`. These are source counts. For execution counts, use the report from the selected run, including any expanded Robolectric SDK configurations.

Filter a unit test when one contributor observes the change:

```shell
./gradlew --configure-on-demand :capture:encoder-jpeg:testDebugUnitTest \
  --tests 'io.screenstream.capture.jpeg.internal.output.JpegOutputContractTest.busyAndExceptionAccountOnceAndDispatchRejectionFailsWithoutCallback'
```

### Instrumentation

Assembly checks compilation and packaging only:

```shell
./gradlew --configure-on-demand :capture:encoder-jpeg:assembleDebugAndroidTest
```

Use the [engine device selection procedure](../../../engine/internal/03-testing/01-testing.md#instrumentation).
Specify `--serial <serial>` for the intended device when several are available, especially for the opted-in
projection lab that changes display settings.

```shell
./gradlew --configure-on-demand :capture:encoder-jpeg:connectedDebugAndroidTest

./gradlew --configure-on-demand :capture:encoder-jpeg:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=io.screenstream.capture.jpeg.internal.encoding.EncodingOwnerFrameworkJpegTest
```

The JPEG module configures `androidx.test.runner.AndroidJUnitRunner`. See the [runner and filtering conventions](../../../engine/internal/03-testing/01-testing.md#instrumentation) and the [method-level codec selectors](03-image-test-oracles.md#runtime-procedures-and-api-eligibility).

### Android suite boundaries and selection

The JPEG Android suite declares 14 methods in six classes: four codec methods, nine ordinary real-projection histories, and one explicitly opted-in source-size lab.

| Evidence layer | Fully qualified class | Methods / contract |
| --- | --- | --- |
| JPEG codec | `io.screenstream.capture.jpeg.internal.encoding.EncodingOwnerFrameworkJpegTest` | 1 method for `ENC-01` |
| Native selection and registered JNI | `io.screenstream.capture.jpeg.internal.encoding.NativeJpegRuntimeTest` | 3 methods for `ENC-02`, `ENC-04`, `ENC-07`, and `ENC-09` |
| Public projection with changes to output parameters | `io.screenstream.capture.device.ScreenCaptureProjectionSizingTest`, `io.screenstream.capture.device.ScreenCaptureProjectionReconfigurationTest` | 4 sizing and 3 reconfiguration methods for JPEG `IMG-02`. Recovery also contributes to `SES-03` and quality to `SES-06`. |
| Public projection with actual phone rotation | `io.screenstream.capture.device.ScreenCaptureProjectionDisplayChangeTest` | 2 methods for JPEG `IMG-02` |
| Public projection in the opted-in emulator source-size lab | `io.screenstream.capture.device.ScreenCaptureProjectionSourceResizeLabTest` | 1 method for JPEG `IMG-02` |

Use the [JPEG procedures](03-image-test-oracles.md) for codec eligibility and projection qualification. On API 37 the below-30 codec procedure is ineligible. The Engine's [raw procedures](../../../engine/internal/03-testing/03-image-test-oracles.md) define the graphics-precision qualification for its own raw fixture.

The real-consent histories below use the public factory. Each runner selector has package prefix `io.screenstream.capture.device.`. History and stage IDs remain stable when source methods move or are renamed, so archived evidence must be bound to its original APK, class/method and run UUID.

| Runner selector after the package prefix | Stable history ID |
| --- | --- |
| `ScreenCaptureProjectionSizingTest#defaultsPreserveWholeDisplayAndFreshContent` | `untouched-defaults` |
| `ScreenCaptureProjectionSizingTest#explicitHalfSizeStretchPreservesWholeDisplayAndFreshContent` | `equal-output-full-input-control` |
| `ScreenCaptureProjectionSizingTest#liveScaleRoundTripPreservesMapping` | `live-full-downscale-full` |
| `ScreenCaptureProjectionSizingTest#liveScaleSequencePreservesWholeDisplayAndFreshContent` | `shrink-regrowth-growth` |
| `ScreenCaptureProjectionReconfigurationTest#regionAndCropRoundTripsPreserveMapping` | `fixed-output-restriction-crop` |
| `ScreenCaptureProjectionReconfigurationTest#invalidCropSuspendsAndRecoveryProducesFreshContent` | `invalid-crop-recovery` |
| `ScreenCaptureProjectionReconfigurationTest#qualityOnlyUpdatesPreserveGeometryAndDeliverRequestedQualityMetadata` | `quality-only-reconfiguration` |
| `ScreenCaptureProjectionDisplayChangeTest#rotationAtFullScalePreservesMapping` | `actual-rotation-full` |
| `ScreenCaptureProjectionDisplayChangeTest#rotationAtDefaultScalePreservesMapping` | `actual-rotation-default` |
| `ScreenCaptureProjectionSourceResizeLabTest#sourceAspectShrinkRoundTripPreservesMapping` | `source-aspect-shrink-lab` |

For example, select one ordinary projection history:

```shell
./gradlew --configure-on-demand :capture:encoder-jpeg:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=io.screenstream.capture.device.ScreenCaptureProjectionSizingTest#defaultsPreserveWholeDisplayAndFreshContent
```

Select the source-size lab separately and opt in explicitly:

```shell
./gradlew --configure-on-demand :capture:encoder-jpeg:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=io.screenstream.capture.device.ScreenCaptureProjectionSourceResizeLabTest#sourceAspectShrinkRoundTripPreservesMapping \
  -Pandroid.testInstrumentationRunnerArguments.engine.sourceResizeLab=true
```

All real-consent procedures require an awake, unlocked device, mounted external media for evidence, a qualified SystemUI confirmation selector, and a test APK targeting 37. Verify the target with `aapt2 dump badging <test-apk>` and check the fixture's runtime qualification. On API 34 and above the fixture requires a selectable and confirmable whole-display option. Earlier releases can qualify with the confirmation-only dialog. Rotation additionally requires a natural-portrait device with `smallestScreenWidthDp < 600` and an observed change in actual display rotation and dimensions.

The isolated size lab requires the API 37 emulator at logical `1080×2400`, density 420, and rotation 0. An absent argument triggers a JUnit assumption before host construction. An invalid argument or unqualified opted-in environment fails before changing any size override. The lab saves the reported physical and logical override state, executes `480×960 → exact original` through test `UiAutomation`, and restores a preexisting override by value or resets when none existed. Physical-device and app-window-sharing qualification require their own procedures.

[ProjectionCaptureFixture](../../src/androidTest/kotlin/io/screenstream/capture/device/ProjectionCaptureFixture.kt) owns session and checkpoint progression, copied callback frames, source qualification, verdicts, and failure accounting. [ProjectionEvidence](../../src/androidTest/kotlin/io/screenstream/capture/device/ProjectionEvidence.kt) stores and exports snapshots. [ProjectionRotationControl](../../src/androidTest/kotlin/io/screenstream/capture/device/ProjectionRotationControl.kt) owns platform rotation state and commands. [ProjectionSourceResizeLab](../../src/androidTest/kotlin/io/screenstream/capture/device/ProjectionSourceResizeLab.kt) owns opted-in size mutation and restoration. The [test host](../../src/androidTest/kotlin/io/screenstream/capture/device/ProjectionTestHost.kt) owns the Activity, foreground service, and measured source View. [ProjectionImageOracle](../../src/androidTest/kotlin/io/screenstream/capture/device/ProjectionImageOracle.kt) judges source and JPEG content independently. Establish an image pass with a reached checkpoint that satisfies the [projection procedure](03-image-test-oracles.md#real-projection-procedures).

Optional runner argument `engine.captureGeometryDiagnostics=true` records SurfaceFlinger `--frontend` then `--comp-displays` once per history, after its first source-qualified, recorded image failure. All-pass histories capture nothing. Each stdout dump is capped at 1 MiB and paired with command `System.nanoTime` brackets, the run, history and stage, and metadata for the last matched JPEG. Snapshots are non-atomic. The collection has no exit status or separate stderr. Denied, missing, truncated, or failed output is inconclusive. Diagnostic errors remain secondary to the image verdict and cleanup. Acceptance runs leave this flag absent or false.

### Inspect results and artifacts

The projection fixture attempts to export `first-frame-receipt` after cleanup, with the available elapsed-realtime milestones and callback and send counts. If the first JPEG wait reaches an outcome, the receipt includes the latest Engine capture and readback statistics from `session.stats.value`. This observation may lag. The fixture records the final Engine capture statistics when `stop()` returns normally.

Use the [shared result inspection and recording procedure](../../../engine/internal/03-testing/01-testing.md#inspect-results-and-artifacts)
with `capture/encoder-jpeg/build/` as the module's output directory. For real projection, match the executed APK, class and method, run UUID, stage results, and copied attachments. Verify host collection independently of JUnit XML. The host workflow writes to `capture/encoder-jpeg/build/host-native-test/`, with CTest logs in `Testing/Temporary/`.

### Native artifact evidence

For the [native ABI obligation](02-verification-contracts.md#abi-01), record the exact package and variant inspected. Check the delivered ABI entries and the corresponding ELF exports. For register-and-load evidence, record the artifact that ran and the ABI it loaded. For the consumer rules, inspect the emitted AAR and exercise registered JNI from a minified external consumer of that AAR. When claiming 16-KiB support, inspect ELF segment alignment and applicable APK ZIP alignment, and run on a device or emulator verified to use 16-KiB pages. Each check needs its own result. [Android page-size verification](https://developer.android.com/guide/practices/page-sizes)

## Arrange deterministic execution

The JPEG module supplies its own [test fixtures](../../src/test/kotlin/io/screenstream/capture/testutil/),
including `ControlledNonInlineDispatcher` and `MutableElapsedRealtimeClock`. Apply the engine's
[deterministic execution rules](../../../engine/internal/03-testing/01-testing.md#arrange-deterministic-execution)
to these controls. Observe the JPEG codec result, immutable payload, or exact callback closure as the verdict
for the affected boundary. Delayed Control scheduling belongs to the engine.

## Traceability and test rules

Apply the Engine's [traceability marker rules](../../../engine/internal/03-testing/01-testing.md#traceability-markers) and [contract-test rules](../../../engine/internal/03-testing/01-testing.md#contract-test-rules) to the local JPEG assertions. Use one JPEG [verification ID](02-verification-contracts.md) per marker line above the narrowest contributing test. The `src/test/cpp` tree follows the same marker convention as Kotlin. Search all JPEG test sources for contributors.

```shell
rg -n -F '// Verification: <ID>' capture/encoder-jpeg/src/test capture/encoder-jpeg/src/androidTest
```
