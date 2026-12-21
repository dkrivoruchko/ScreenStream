# Testing Streaming Core

[Maintainer guide](README.md) · [Host integration](app-integration.md)

[Choose a check](#choose-a-check) · [Local tests](#run-local-tests) · [Packaged app](#interactive-checks-in-the-packaged-app) · [Restore](#restore-the-device) · [Results](#inspect-results)

Choose the smallest check that can distinguish the outcomes. Use a real Core owner with controlled collaborators. Keep the expected behavior, the assertions in a test, a fresh run and evidence from Android separate.

## Choose a check

1. **Can a stale read open a module?** In [selection tests](../src/test/kotlin/io/screenstream/core/manager/StreamingModuleSelectionTest.kt), let a settings read fail and delay resuming its caller until Exit and fresh entry return the manager to `NoModule`. Check that the call returns false, the state stays unchanged and no Service starts. Follow with a successful new opening.
2. **Did a report hide a timeout?** In [status tests](../src/test/kotlin/io/screenstream/core/manager/StreamingModuleStatusTest.kt), queue a valid status, then an invalid newer one. The valid status must survive, and its own heartbeat must still expire. For stale-launch checks use a valid report from the old launch so validation cannot mask an identity error.
3. **Which action affected the replacement?** Test [receiver decoding](../src/test/kotlin/io/screenstream/core/manager/StreamingModuleActionReceiverTest.kt) with explicit actions and malformed intents. Then exercise [delivery across a transition](../src/test/kotlin/io/screenstream/core/manager/StreamingModuleTransitionTest.kt). Deliver an old Stop and recovery after replacement, then the original Exit. Only Exit closes the replacement. Observe command recipients before Exit can make every target ineligible.
4. **Did the Service build or post?** During [notification construction](../src/test/kotlin/io/screenstream/core/module/ServiceCaptureOwnershipTest.kt), revoke admission and verify that the Service never posts the stale content. Repeat with admission already closed and verify that construction never starts. Record attempted builds, returned content, attempted posts and successful posts separately. For [destruction](../src/test/kotlin/io/screenstream/core/module/ServiceDestructionTest.kt), inspect the hook, shutdown request and receipt independently.
5. **Who owns the projection?** In [creation tests](../src/test/kotlin/io/screenstream/core/capture/ProjectionCreationTest.kt), hold the platform call, cancel the attempt and try an early finish. Return a projection. Check its identity and ensure the guard still blocks a successor until the matching finish. Check [saved consent](../src/test/kotlin/io/screenstream/core/capture/ConsentReuseTest.kt) with no resumed host and a second request after the slot is consumed.
6. **Which host received the result?** In [coordinator requests](../src/test/kotlin/io/screenstream/core/capture/ConsentRequestTest.kt), inject a stale key and verify that the next request completes only with its own result. Use the recreated Activity’s registry for [consent](../src/test/kotlin/io/screenstream/core/compose/ScreenCaptureConsentLauncherTest.kt) and [permission results](../src/test/kotlin/io/screenstream/core/compose/RuntimePermissionRestorationTest.kt) arriving before launcher registration. Check that the host handles the result without relaunching. A direct coordinator call bypasses registration and disposal.
7. **Did state survive the right boundary?** Inspect [settled settings bytes](../src/test/kotlin/io/screenstream/core/settings/StreamingSettingsStoreTest.kt) after cancellation. For [instance content](../src/test/kotlin/io/screenstream/core/compose/StreamingModuleInstanceContentTest.kt), keep the same composition site through revocation. For a [moved section](../src/test/kotlin/io/screenstream/core/compose/StreamingModuleModalHostTest.kt), identify the destination modal host as well as the content.
8. **Was an address withdrawn or filtered out?** In the [address tests](../src/test/kotlin/io/screenstream/core/networkaddress/NetworkAddressMonitorTest.kt), change the filter without another scan. Compare [a delayed read and expiry](network-addresses.md#evidence-and-timing) independently of listener readiness.

Check observer calls and fault isolation separately from app telemetry. Capture facts inside callbacks and assert them after the call returns if a production boundary can catch a thrown failure. Avoid private fields, log text and incidental shutdown counts. Compare identities by value unless the contract requires the same object.

## Run local tests

Run from the repository root. Check the [root SDK settings](../../../build.gradle.kts), [daemon properties](../../../gradle/gradle-daemon-jvm.properties) and [module build](../build.gradle.kts). The Kotlin toolchain uses JDK 17. The daemon and unit-test launcher use JDK 21. The resource-enabled local tests use JUnit rules and Robolectric for Android behavior.

Select one class, for example the [permission predicates](../src/test/kotlin/io/screenstream/core/permission/RuntimePermissionTest.kt).

```shell
./gradlew :streaming:core:testDebugUnitTest \
  --tests 'io.screenstream.core.permission.RuntimePermissionTest'
```

For one method, append a dot and its name to the class name. For a method configured for several SDKs, include a trailing `*` inside the quotes to match Robolectric’s SDK suffixes. Check the selected variants in the XML. Run the full local suite after changes that cross owners.

```shell
./gradlew :streaming:core:testDebugUnitTest
```

Select both sides of any changed SDK gate. Examples include waiting promotion versus restoration at 34, microphone type at 30, permission refresh at 33, legacy consent at 33/34 and local network access with independently varied device and target SDK at 36/37. Label supplied inputs that a normal collaborator would never produce.

## Control clocks and callbacks

For the [first status check](../src/test/kotlin/io/screenstream/core/manager/StreamingModuleStartupTest.kt), separate reporting from application on Main.

1. Queue the first status before expiry. Hold Main until elapsed realtime exceeds the deadline. Release Main and expect generic failure.
2. Repeat with the check exactly at the deadline and a fresh heartbeat to expect Running.
3. Compare [heartbeat and cleanup boundaries](module-lifecycle.md#deadlines-and-report-ordering) independently. Simulate deep sleep to advance elapsed realtime without advancing uptime.

Drive the Android clock, then run the work that observes it. A coroutine test scheduler advances delays on its test dispatchers. A paused Android Looper needs its due tasks drained separately. Leave Android Main available for Activity lifecycle and Compose work when using the Compose rule. Use its idling APIs for UI checkpoints.

For real threads, including Default cleanup and store I/O, wait for entry at a named barrier, perform the competing operation, release the barrier and observe completion. Bound waits with a diagnostic naming the missing event. Avoid sleeps. For a negative check, establish that the operation had a chance to run and exercise a valid successor. A StateFlow collector can miss intermediate values. Hold each required snapshot until the collector has observed it.

## Retire fixtures

1. Isolate the process container and any [test logger](../src/test/kotlin/io/screenstream/core/CoreKoinTestRule.kt). Serialize global Koin fixtures within a JVM. Make sure the Service and receiver resolve the intended manager.
2. Use [a separate settings directory](../src/test/kotlin/io/screenstream/core/settings/CoreSettingsTestContext.kt) per store. Seed before construction. Wait for admitted edits to settle before inspecting bytes. To test reopening, copy the file to another path.
3. Release held callbacks and workers even after assertion failure. Request manager shutdown, settle controlled cleanup, destroy Services and close Activity scenarios. Restore static factories and [Activity content](../src/test/kotlin/io/screenstream/core/compose/CoreComposeTestHost.kt). Reset any replaced Main dispatcher and stop the test container after its dependents finish. Report cleanup failures alongside the first failure.

## Check integration on Android

A supplied Android outcome establishes Core’s response. Check the host graph, merged manifest and process startup separately. Verify actual Service admission, type enforcement, delivery, system permission and consent UI, projection and media shutdown on an authorized device with a recorded build and target SDK. Record cleanup and any unverified steps.

Core has no `src/androidTest` suite. An app integration run must exercise the relevant mode. A fake controller returning true cannot establish media release. Check the original Service and any surviving resources independently. For process startup, distinguish [clearing old error cards](notifications.md#clear-errors-at-process-startup) from recreating an Activity.

### Interactive checks in the packaged app

Use a trusted test network and harmless changing content. Keep credentials, private windows and notifications out of the capture.
Check that no other projection is active. [Starting a new projection](https://developer.android.com/media/grow/media-projection#resource_recovery) ends the previous one, even in another app.
Record the starting grants, network state and settings so you can [restore the device](#restore-the-device).

Use the actual system UI for the outcome under test. Distinguish an in-app explanation from a system decision. If the required prompt cannot be reached or identified, leave that interaction unverified.

1. **Capture consent.** On API 24–33, start a fresh app process for the decline check. Saved consent can survive a mode change or Exit while the process stays alive.
   Decline the system request and verify that the mode remains usable without starting capture. Start again, approve sharing and confirm the selected scope at the viewer.
   After a user Stop and confirmed cleanup, start again in the same process. On API 34+ every new session needs fresh consent.
   On API 24–33 each [eligible Stop](screen-capture.md#reuse-and-invalidation) can save the consent result again. A new prompt is also valid.
   Each attempt needs its own single-use grant, even when it reuses a saved result.
2. **Notifications and Stop.** When [delivery is enabled](notifications.md#delivery-and-permissions), expect Exit while waiting, Stop after capture is confirmed and Exit again on return to waiting. Check that Stop ends the current capture and the app allows another start. From API 33, denying notification permission must leave in-app controls usable. Hidden notifications alone cannot establish that the Service stopped.
3. **System stop.** End an active projection through an available Android control. Confirm that the app leaves active capture and no new source changes reach the viewer. For a lock test, distinguish Android's automatic stop from a mode's own stop-on-sleep setting.
4. **Local network.** Core requires [local network permission](runtime-permissions.md#permission-meanings) only when both the device API and target SDK are 37 or higher. Compare denial and grant on a route that needs it. Verify the mode's response and reachability separately. Revocation can kill the process.

## Restore the device

1. Even after failure, stop any active test projection, close the mode and disconnect the test viewers.
2. Restore the original grants, network state and settings. Record anything you could not restore.

## Inspect results

Inspect XML under `streaming/core/build/test-results/testDebugUnitTest/` and HTML under `streaming/core/build/reports/tests/testDebugUnitTest/`. Match the results to the command and selected methods.

Record the patch, command, result path, SDK configuration and observed outcomes. Separate compilation, fresh passes, failures, skips, filtered methods and work never reached. Cached or up-to-date output alone gives no fresh execution evidence. For an integration run include the device, API, build fingerprint, variant, target SDK, supplied inputs and any cleanup still outstanding.
