# Regional consent journeys

Run these four cases separately from the release suite on one authorized Android emulator.
Use only PlayStore Debug (`info.dvkr.screenstream.dev`) on a disposable English test profile.

## Prepare

1. Confirm connectivity, an approved AdMob account and [published messages](https://support.google.com/admob/answer/10114020)
   for the publisher’s `admob_app_id` used by Debug. EEA needs a European message and
   US needs coverage for the regulated test region. For US and OTHER, confirm the European
   message does not target **Everywhere**. OTHER requires no applicable message, including
   extra personalization controls. Record which settings the publisher confirmed.
   If a required message is missing or targeting is unknown or conflicts with the case,
   mark affected checks **BLOCKED** and continue independent cases.
   Never infer targeting from a missing form.
   Check that `admob_banner_unit_id` in `app/src/PlayStoreDebug/res/values/playstore_private.xml`
   matches the demo banner in the [PlayStore configuration guide](../../src/PlayStore/res/values/playstore.xml).
   Never tap ads.
2. Emulators are [UMP test devices](https://developers.google.com/admob/android/next-gen/privacy#testing)
   by default. If no authorized emulator is available, mark all four cases **BLOCKED**.
   Do not use a physical device.
3. From the repository root, run `./gradlew :app:assemblePlayStoreDebug -PumpGeography=EEA`.
   Save the APK under a geography-specific name and record its SHA-256 before the next build.
   Repeat for `REGULATED_US_STATE` and `OTHER`. Omitting the property defaults to `OTHER`.
4. Reuse the EEA APK for both EEA cases. Start each case with fresh DEV data. Clear or reinstall only
   an explicitly authorized disposable DEV installation. Verify the APK against its recorded hash.
   Install without launching and observe from first launch. Leave system settings and other apps alone.

## Run

Use the Android CLI skill. Check the visible layout and inspect screenshots for visual results.
Handle system prompts and Google forms outside XML. Select **Direct browser sharing (MJPEG)**
if prompted. After the startup checks, confirm the app responds by opening **About** with
[`APP-04-about.xml`](../APP-04-about.xml). Inspect the entire panel, scrolling between checks.
To open privacy options, bring the row into view, run [`APP-04-privacy.xml`](../APP-04-privacy.xml)
and verify the expected form actually opens.

Allow up to 30 seconds per pending transition. For a no-prompt check, observe the full 30 seconds
from launch. To relaunch, close the panel and confirm **Exit** from the header. After the app closes,
run `adb -s "$SERIAL" shell am force-stop info.dvkr.screenstream.dev` to end any remaining process.
Reopen the same installation without clearing data.

1. **UMP-EEA-accept · EEA.** Verify the European consent form at startup. Accept and verify
   return to the app. Open privacy options and check the saved choice. Dismiss without changes.
   Relaunch, verify no repeat prompt and reopen privacy options to check the choice again.
2. **UMP-EEA-decline · EEA.** Verify the same startup form. Decline or manage choices and
   save a refusal. Open privacy options and verify the refusal. Change the choice to consent
   and save. Relaunch, verify no repeat prompt and reopen privacy options to verify the change.
3. **UMP-US · REGULATED_US_STATE.** Verify no startup form. Open privacy options and verify
   the US sale or sharing opt-out form. Opt out and verify return to the app. Relaunch, verify
   no startup form and reopen privacy options. Check whether the form shows the saved opt-out.
4. **UMP-OTHER · OTHER.** Watch from launch in a [window that allows banners](../../../docs/adaptive-layout.md).
   Verify no startup form for the full 30 seconds. Before opening **About**, require a visible
   **Test Ad** from this fresh launch. It shows banner readiness only. The empty slot can close
   on load failure or after 15 seconds of accumulated visible time in the foreground.
   Inspect all of **About** for absence of **Privacy options**. Bring **Privacy policy** and
   **License** into view together and run [`UMP-OTHER-absent.xml`](UMP-OTHER-absent.xml).
   If initialization is uncertain, mark affected checks **BLOCKED**, including the absence check.

## Report

Record each case, APK hash, geography, observations and unexecuted steps under
`app/build/reports/journeys/<run-id>/`. Stop the case on a confirmed mismatch, crash or freeze
(**FAIL**). Mark the affected checks **BLOCKED** for missing prerequisites or uncertain initialization.
If the form hides the saved choice, mark only persistence **BLOCKED** and continue independent checks.
Use **PASS** only for observed results.
Never collect the user's location, infer choices from ad delivery or read private preferences.
Exit DEV after each case.
