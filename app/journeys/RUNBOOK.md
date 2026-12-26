# ScreenStream app journeys

Run once per listed Android branch, shared across streaming methods. Use only the supplied PlayStore Release APK and a disposable English profile with English system default and no personal content. Prefer a physical device for each version, otherwise use an emulator. Only one Android emulator may run globally. One agent controls each device or client session. Run independent devices in parallel. Keep other cases off a device while changing its settings.

Use the Android CLI skill to execute the XML files here in order. Open ScreenStream and handle initial permission prompts and any Google consent form on the test profile. Select **Direct browser sharing (MJPEG)** if the method chooser appears. Start each English settings visit at the app header with `APP-01-open-settings.xml`. For each fragment, bring its first target into view beforehand. A required control missing from the full panel is a failure. Execute each action exactly. Only inspect the current screen for Check or Verify. Agents handle system UI, relaunches, permission choices, viewer observations and expected exits outside XML. Relaunch by exiting from the header, confirming Exit, then opening the installed app again without clearing data.

## Cases

1. **APP-01 · API 24 and 35.** Begin with System default. Open settings and use `APP-01-language.xml`.
   On 24 use the built-in picker. On 35 use Android's app language page when available, otherwise the built-in picker.
   Choose Russian on the system page or bring **Русский** into view and run `APP-01-russian.xml` in the built-in picker.
   Return to the app, let the language change settle, close any settings panel and run `APP-01-russian-header.xml`.
   Relaunch and run `APP-01-reopen.xml` from the Russian header.
   If Android opens its language page, verify Russian remains selected and restore the system default there.
   Otherwise, in the built-in picker bring **Русский** into view for `APP-01-russian-selected.xml`, then return to the top for `APP-01-default.xml`.
   Relaunch again and run `APP-01-open-settings.xml` to check the restored language.

2. **APP-02 · API 24 and 35.** Record the original app and system settings. Open settings.
   If the starting policy is **Always**, select **Never** during setup before testing the transition.
   After each selection or system change, let the transition and any activity recreation finish.
   If settings closed, reopen with `APP-01-open-settings.xml`. Bring the **Dark theme** row into view before each observation.
   Never reselect the policy to obtain the expected result.

   1. Run `APP-02-dark.xml`, then `APP-02-dark-selected.xml` and `APP-02-dark-surface.xml`.
   2. Run `APP-02-light.xml`, then `APP-02-light-selected.xml` and `APP-02-light-surface.xml`.
   3. On 24 run `APP-02-battery.xml` then `APP-02-battery-selected.xml`. On 35 run `APP-02-system.xml` then `APP-02-system-selected.xml`.
      Always pair the selection with its result. The default policy alone can look like a successful change.
   4. With that policy active, toggle **Battery Saver** on 24 or the **system dark theme** on 35 in both directions.
      Confirm each actual system state outside XML. Return to ScreenStream and repeat only the corresponding
      observation from step 3 without tapping a policy, then run `APP-02-dark-surface.xml` when on and `APP-02-light-surface.xml` when off.
      Record **BLOCKED** for a state you cannot set. Restore the original system state.
   5. On 24 inspect the full settings list for absence of **Dynamic color** and **Add Quick Settings tile**.
      On both versions run `APP-02-notifications.xml`. Verify Android opens ScreenStream app details on 24,
      and app notifications or the app details fallback on 35. Return without changing permissions.

3. **APP-02 · API 31 or 32.** Use a distinguishable system palette. Start with Dynamic color off. Run `APP-02-color-on.xml`, `APP-02-color-off.xml` and `APP-02-color-on.xml`. Compare app accents with the system palette and baseline after each change. Relaunch, open settings and run `APP-02-color-saved.xml`. Confirm system colors remain applied.
4. **APP-03 · API 31 or 32, and 35.** Start without an installed tile. Confirm the intended mode even on a reused profile and wait for the idle **Start stream** button to appear. On 12/12L add ScreenStream in the Quick Settings editor. On 15 open settings, run `APP-03-add.xml` and accept Android's tile prompt. From Home while idle, tap **Open ScreenStream** in Quick Settings. Verify the app opens without starting capture. Use a dedicated stream on a trusted network, for example Direct browser sharing (MJPEG) with an agent viewing the listed Wi-Fi address. On an emulator select only IPv4, Other and Loopback in Network filter and use `adb -s "$SERIAL" forward --no-rebind tcp:8080 tcp:8080` for `http://127.0.0.1:8080/`. Share one run ID across modules. Assign a unique execution ID to each source and stream attempt. Match each viewer session to its source and endpoint (host and port). Use default logo on stop. Start stream, approve full screen and show two distinct changes. Before advancing each time, wait for the viewer agent to report the actual picture with both IDs. Tap the active **Stop stream** tile. Verify idle controls and tile return, the viewer shows the logo and a subsequent change stays private. Allow 15 seconds for each picture change. Repeat the API 35 tile path with notifications denied on API 33 only for permission or tile regressions.
5. **APP-04 · PlayStore once when applicable.** Establish applicability from the publisher’s configuration and test region. Record N/A only for confirmed NOT_REQUIRED. Record BLOCKED if applicability is unknown or initialization remains pending. For REQUIRED, after initialization run `APP-04-about.xml` from the header. Match the displayed version to the supplied APK. Inspect the full About panel for **Privacy options**. Run `APP-04-privacy.xml` and verify the form opens. Dismiss without changing consent and verify return to ScreenStream.

## Finish

Write action reports under `app/build/reports/journeys/<run-id>/` from the repository root. Identify each report by case, execution, device and attempt. Include both IDs, viewer and endpoint for streams, build, API, device, branch, safe commands, observations and unexecuted actions. Stop the affected journey at the first mismatch, crash, freeze or unexpected exit (FAIL). Missing access, unsuitable fixtures or unobservable results are BLOCKED. Require actual observations for PASS. Never retain secrets or sensitive captures.

Even after failure, end the stream, close viewers, exit the app, remove only the tile and forwarding created here (`adb -s "$SERIAL" forward --remove tcp:8080`), and restore original app and system settings, permissions and network.
