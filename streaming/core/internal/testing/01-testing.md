# Testing Core

[Core internals](../README.md) · [Verification scenarios](02-scenarios.md)

This guide explains how to verify Core with local tests: what the scope covers, which environment to use, how to drive Core through observable inputs, and what counts as evidence. The [contract owners](../README.md#contract-owners) table names the guide or KDoc that defines each behavior, and the [scenario catalogue](02-scenarios.md) lists the histories that verification must cover.

## Scope

Local tests exercise production Core with controlled collaborators. The catalogue owns verification histories; public guides and KDoc own behavior.

| Area / permanent IDs | Test source | Boundary |
| --- | --- | --- |
| Manager · `CORE-MGR-01–16` | [StreamingModuleManagerTest](../../src/test/kotlin/io/screenstream/core/manager/StreamingModuleManagerTest.kt) | Catalog, selection, startup, admission, commands, health, cleanup waits, Exit and problem episodes |
| Consent · `CORE-CAP-01–10,12–14` | [ScreenCaptureAccessTest](../../src/test/kotlin/io/screenstream/core/capture/ScreenCaptureAccessTest.kt) | Host selection and admission, education-read eligibility, correlation, cancellation, abandonment, grants, acquisition, reuse and observer fault isolation |
| Base Service · `CORE-SVC-01–06` | [StreamingModuleServiceTest](../../src/test/kotlin/io/screenstream/core/module/StreamingModuleServiceTest.kt) | Foreground ownership/presentation, supplied failures, refresh, stop/destruction and defensive timeout input |
| Notification actions · `CORE-ACT-01–03` | [StreamingModuleActionReceiverTest](../../src/test/kotlin/io/screenstream/core/manager/StreamingModuleActionReceiverTest.kt); retained actions after a real replacement in [StreamingModuleManagerTest](../../src/test/kotlin/io/screenstream/core/manager/StreamingModuleManagerTest.kt) | Factory PendingIntents delivered through Core's declared receiver, target identity, a rejected Exit, retained actions after replacement and direct malformed-input rejection |
| Permission predicates · `CORE-PERM-01–03` | [RuntimePermissionTest](../../src/test/kotlin/io/screenstream/core/permission/RuntimePermissionTest.kt) | OS/target/grant policy, rationale hints and settings destinations |
| Permission host UI · `CORE-PERM-04–08` | [RuntimePermissionHostTest](../../src/test/kotlin/io/screenstream/core/compose/RuntimePermissionHostTest.kt) | Request admission, saved UI lifetime, initial history, current persistence callback, published states, supplied or recreated-registry permission results and missing-provider failure |
| Settings · `CORE-SET-01–04` | [StreamingSettingsStoreTest](../../src/test/kotlin/io/screenstream/core/settings/StreamingSettingsStoreTest.kt) | Independent reads, read recovery and retries, independent durable fields and admitted cancelled edits |
| Consent host UI · `CORE-UI-01–10,14` | [ScreenCaptureConsentHostTest](../../src/test/kotlin/io/screenstream/core/compose/ScreenCaptureConsentHostTest.kt) | Education and read failures, Activity lifecycle, supplied launcher/results, recreated-registry results and finishing hook |
| Instance content UI · `CORE-UI-11–12` | [StreamingModuleInstanceContentTest](../../src/test/kotlin/io/screenstream/core/compose/StreamingModuleInstanceContentTest.kt) | Controller-owned layout, fallback, revocation with active collection, and rendering with paused collection |
| Section modal hosts · `CORE-UI-13` | [StreamingModuleModalHostTest](../../src/test/kotlin/io/screenstream/core/compose/StreamingModuleModalHostTest.kt) | Missing-provider failure and destination-host rendering after a section moves |

App-owned rationale persistence and notification-provider rendering/delivery are outside Core. Observer telemetry, log output, screenshots and trivial getters/defaults are not assertions. Observer failures are supplied inputs: tests check that consent remains correct, not what analytics observed. Core has no `src/androidTest` suite. See [Required behavior versus evidence](#required-behavior-versus-evidence) for what a local run can establish.

## Required behavior versus evidence

A scenario states required behavior; it doesn't claim that a test exists or passed. Keep four claims separate:

1. **Scenario.** The catalogue entry and its owner define what must hold.
2. **Test source.** A test that names a scenario ID shows intent. It counts only when its fixtures and assertions match current production and the owning contract.
3. **Fresh run.** A run with inspected results is evidence for the environment it ran in.
4. **Platform qualification.** Behavior that depends on the real platform, such as foreground admission, Android's consent dialog or a real `MediaProjection`, needs a recorded Android build and device. The local suite does not establish those platform outcomes.

Mark the scenarios a test targets with a comment such as `// Cases: CORE-MGR-05`, so that the catalogue and the tests can be cross-checked. A marker states intent; it doesn't mean the test covers every variant of that scenario. Keep run reports with the change or release that produced them, listing commands, SDK levels, results and scenario IDs. This guide is not a coverage dashboard.

## Choosing an environment

Core tests use JUnit4 runners and rules with Kotlin test assertions. They run as **local tests on the host JVM under Robolectric**, in `streaming/core/src/test/kotlin`, for Android services, clocks, lifecycle and UI. Android's [local tests guide](https://developer.android.com/training/testing/local-tests) describes this source set.

- **Robolectric setup.** Core's resource-enabled Gradle tests load the module's merged test manifest. Robolectric ignores `@Config(manifest = Config.NONE)` with this build setup. The action suite sends factory PendingIntents through that manifest's receiver and idles Main. It supplies invalid Intents directly to `onReceive`. App manifest merging is outside this check. Compose fixtures use an empty rule and explicitly register their own test Activity.
- **Use public lifecycle drivers.** Start a test `StreamingModuleService` subclass through Robolectric's Service controller with the Intent recorded from the manager's `startService` request. To deliver a different Intent to the same live Service, invoke its public `onStartCommand` with that Intent and the supplied start ID. The instance-content UI suite is the exception: it checks rendering, not Service lifecycle, so it admits Controllers through the manager's internal Service-start callback. Robolectric's [best practices](https://robolectric.org/best-practices/) recommend public lifecycle APIs over test-only entry points and advise against mocking `Context`.
- **Fidelity is limited.** Robolectric doesn't replicate the complete Android environment ([best practices](https://robolectric.org/best-practices/)). Foreground-service start restrictions, foreground-type enforcement, Android's consent UI and real projection creation need platform qualification.
- **Ordinary Service dispatch.** A test-owned `Context` wrapper can record `startService`, reject unexpected `startForegroundService` calls and supply startup exceptions. This verifies the chosen call and the manager's response, not Android's decision. [Background start limits](https://developer.android.com/about/versions/oreo/background) and [foreground-promotion restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start), including transitions between dispatch and delivery, need a recorded device and build. The local assertions cover supplied acceptance or rejection, not background eligibility on a device.
- **Platform results.** Where a history needs a platform result that Robolectric doesn't produce, such as a `MediaProjectionManager` acquisition that returns or throws, define a Robolectric shadow in the test source. It is a supplied input, not platform evidence.
- **Koin.** Use `CoreKoinTestRule` as the outer rule for fixtures that need the shared `Logger`. It starts a test-owned global container with a no-op logger and stops it after fixture cleanup. Construct the manager and consent coordinator directly with controlled collaborators. The manager, Service and consent-host fixtures register their supplied instances in that container. The standalone action suite starts and stops its own global container with a recording manager. These fixtures verify behavior with supplied bindings. Run global-context tests serially within each JVM. [Koin testing guide](https://insert-koin.io/docs/reference/koin-test/testing).
- **SDK levels.** Behavior that changes across Android versions needs runs on both sides of the boundary, chosen with Robolectric's `@Config(sdk = …)`. Legacy consent reuse and the projection-acquisition retry change at SDK 34 ([Screen Capture Access](../../docs/screen-capture.md)). Manager tests use SDK 28, consent defaults to 34 with legacy cases on 24/33. Permission tests bracket 25/26, 32/33 and device/target 36/37, check rationale routing on 30/31/32, and run the host's notification Settings path with app-wide notifications disabled on 32/34 and with a denied grant and matching rationale history on 34. The SDK 34 combination of a held runtime grant and app-wide notifications disabled is a supplied defensive input. Service tests check initial waiting foreground on 24/33/34 and capture presentation on 24/29/34, with type assertions from API 29. They check the microphone type on 29/30, the permission watch on 32/33 and both timeout forms on 34/35. Use one representative SDK for invariant behavior; record which levels actually ran.

## Observable inputs and results

Drive Core through the inputs its real collaborators use, and assert what those collaborators can observe.

| Inputs a test controls | Results a test asserts |
| --- | --- |
| Manager commands: `selectModule`, `restartModule`, `exit`, `requestStreamStart`, `requestStreamStop`, `requestRecovery` | The Boolean results of selection and Exit, and snapshots of `StreamingModuleManager.state` |
| Module catalog, including invalid catalogs | Catalog order and construction failures |
| Service start delivery through the Robolectric Service controller or the live Service's public start callback | Services the manager asked Android to start, and the Service's foreground state |
| A test Controller factory: return, throw or return a mismatched identity | Calls the fake Controller receives: `startModule`, commands, `requestModuleShutdown` and `awaitCleanup` |
| Reports through the `ManagerHandle`: `reportRunning` and `reportFailed` | `ManagerHandle.isCurrent()` at explicit checkpoints |
| Controller cleanup outcomes: true, false, throwing or held | Calls the fake notification provider receives |
| Consent requests with a controlled attempt `Job` and foreground callback | `ConsentResult` values, thrown exceptions and their causes |
| The calls `ScreenCaptureConsentHost` makes: resume, inactive, submit, education cancel, education-read failure, abandonment, result delivery and launch failure | Whether a request is waiting for a host, and which host can submit it |
| Projection acquisition, finish and save-for-reuse calls | Returned projections, exceptions and later admission outcomes |
| Permission grants, app enablement, target SDK and rationale | Availability, hints and launched settings Intent |
| Seeded settings, queued edits, caller cancellation and supplied storage or settings-directory faults | Values returned by `read` and durable values after writes settle |
| Compose actions, Activity lifecycle and Activity results from a supplied registry or the recreated Activity's own registry | Education, one launch/result association, published permission states and controller content or fallback |
| Section placement and inline test modal hosts | Which host shows an open section modal after the section moves |

Avoid assertions on private fields, log output, reflection or internal Intent extras. The [consent test boundary](02-scenarios.md#consent-test-boundary) separates coordinator and Compose evidence. Settings fixtures seed before construction and inspect durable bytes after edits settle; never create a second DataStore on an active path.

## Clocks and coroutine scheduling

Core reads two Android clocks, and neither is a coroutine clock.

- **Android clocks.** The manager measures startup and shutdown deadlines with `SystemClock.elapsedRealtime()`, which includes deep sleep, and heartbeat age with `SystemClock.uptimeMillis()`, which excludes it. Projection retry eligibility uses elapsed realtime. The retry wait uses uptime. Under Robolectric, [ShadowSystemClock](https://robolectric.org/javadoc/latest/org/robolectric/shadows/ShadowSystemClock.html) controls both: advancing it moves both clocks, and simulated deep sleep moves only elapsed realtime.
- **Coroutine scheduler.** Virtual time in [kotlinx-coroutines-test](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-test/) skips delays only on test dispatchers. `TestCoroutineScheduler` and `SystemClock` advance independently. Unreplaced Android Main schedules delayed work through its looper using uptime.
- **Fixed dispatchers.** The manager takes a dispatcher for its transitions and reports, but waits for Controller cleanup on `Dispatchers.Default`. Consent admission and the Service's capture-notification, foreground-release and stop calls switch to `Dispatchers.Main.immediate`. Core runs settings reads and edits on its dispatcher, `Dispatchers.IO` by default. Preferences DataStore has a separate I/O scope that remains on real threads when the test replaces Core's dispatcher. Work on `Dispatchers.Default` and `Dispatchers.IO` runs on real threads outside the test scheduler. A `reportFailed` from a worker thread closes admission before it returns, but state changes only after the manager's dispatcher runs. Admission also reads the Android clock directly, so `isCurrent()` can turn false as soon as elapsed realtime passes the startup deadline, before the scheduler publishes `Failed`.

For a deadline driven by a test dispatcher, advance the relevant Android clock to the checkpoint, then advance or drain the test scheduler until Core observes it. For a deadline driven by Android Main, advance the relevant Android clock and run the paused looper's due work. Choose one strategy for coroutine Main work per test class, either Robolectric's main looper or `Dispatchers.setMain` with a test dispatcher, and reset a replaced dispatcher afterward. The Service suite uses the paused main looper: `Main.immediate` work called from the test thread runs inline, while a worker's call, such as `stopAndAwaitDestruction`, waits until the test idles the looper. With a replaced Main dispatcher, consent admission can stay queued until its scheduler runs. Use the Compose rule's scheduler and idling APIs for composition work. Leave Android Main available to the Activity and its lifecycle callbacks.

## Checkpoints and cleanup

- **Use explicit checkpoints.** Hold fakes with `CompletableDeferred` gates or latches, for example a Controller whose `awaitCleanup` waits until the test releases it. Assert state only after a checkpoint you can name. Delays and incidental call counts are not checkpoints.
- **Keep waits bounded.** Every wait on real-thread work needs a timeout that fails the test with a message. `runTest` has its own default timeout; don't rely on it as the assertion.
- **Remember `StateFlow` conflation.** Use the [manager's state contract](../../docs/module-contract-and-manager.md#observable-process-and-instance-health) to choose the expected snapshot. Assert it at a checkpoint. For a sequence assertion, establish a checkpoint at which the collector can observe each required value before the next publication.
- **State which outcomes are allowed.** A race history needs entry and completion barriers and a statement of every permitted outcome.
- **Clean up.** The manager lives for the process and has no close operation, so confine its dispatcher to the test. After each test, release held fakes, stop Robolectric Services the test started, stop Koin and reset a replaced Main dispatcher. Give each settings store its own preferences directory; a store left running keeps its file active.

## Running local tests

The [module build](../../build.gradle.kts) owns Core's test dependencies and test JVM settings. Run from the repository root:

```shell
./gradlew :streaming:core:testDebugUnitTest
```

- To select one class, add `--tests 'fully.qualified.TestClass'`.
- To force the test task to execute, add `--rerun` after `:streaming:core:testDebugUnitTest`. Gradle handles dependencies as usual. `UP-TO-DATE`, `FROM-CACHE`, `SKIPPED` and `NO-SOURCE` provide no fresh test results.
- Inspect `streaming/core/build/reports/tests/testDebugUnitTest/` and `streaming/core/build/test-results/testDebugUnitTest/`.

A successful build without fresh test results isn't execution evidence.

In Android Studio, run a test class from its gutter icon using the Gradle runner, or run `:streaming:core:testDebugUnitTest` from the Gradle tool window. Use the checked-in Gradle configuration without adding a custom runner, init script, alternate Gradle home or cache, or manual JVM flags. The module build sets the Kotlin compilation toolchain and the unit-test Java launcher separately, and the test task applies JVM options from the module build and AGP.

## Evidence rules

1. **Use independent expectations.** Derive expected values from test inputs or from an earlier observation when the contract relates two observations. Compare identities by equality, or by reference identity when the contract promises the same object. Avoid assumptions about identity formatting.
2. **Label supplied inputs.** A fake Controller or provider, a test shadow or a `Context` wrapper shows how Core responds to that input. It doesn't show how a real module, provider or the platform behaves. Inputs a conforming collaborator never produces, such as a Controller with a mismatched identity, are defensive checks; label them so. A fake `awaitCleanup` result is likewise supplied: platform cleanup, restart and Service-ownership qualification requires a Controller that actually stops and awaits its original Service, or a real module run.
3. **Keep lifecycle facts apart.** Closing admission, requesting shutdown, the end of the manager's bounded wait, the end of Controller cleanup and physical release are separate facts. So are consent, foreground preparation, grant delivery and projection acquisition.
4. **State evidence limits.** Shadows establish responses to supplied platform outcomes. State which real-platform behavior the local result does not establish.
5. **Prefer existing boundaries.** Reach behavior through the entry points real collaborators use, Kotlin `internal` access from the module's own tests, test-defined shadows and observable outputs. Don't use reflection on private members, and don't widen production APIs for a test. A production change made for testability, even a read-only accessor or a forwarding parameter, is a design change of its own: explain it separately and get explicit approval before making it.
