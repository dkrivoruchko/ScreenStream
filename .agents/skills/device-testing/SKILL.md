---
name: device-testing
description: Interactively check ScreenStream on an Android test device or emulator using a supplied Release APK. Use for focused UI, capture or viewer questions and explicit comprehensive device runs. Automated test suites run separately.
---

# Test ScreenStream on Android

## Choose the scope

State the requested outcome and the smallest setup that can show it. Follow links relative to this file. Read only the relevant sections. A dependency can explain an observation without adding another check.

For a focused request, use one suitable source and only the viewers needed for the requested OS or feature. Stop once you have observed the outcome, reproduced a failure or identified a blocker. Restore the setup in every case. Expand only to resolve ambiguity or at the user's request.

| Request | What to observe |
| --- | --- |
| Check the PIN | [Browser access](../../../streaming/mjpeg/internal/10-testing.md#browser-access) in a clean session, one wrong PIN, then an authorized live picture. |
| Rotate during MJPEG | [Live picture](../../../streaming/mjpeg/internal/10-testing.md#live-picture) before and after rotation. Check geometry and new content at the viewer. |
| Check MJPEG Stop | [App controls and the notification, if visible](../../../streaming/core/internal/06-testing.md#interactive-checks-in-the-packaged-app), return to waiting. The [viewer](../../../streaming/mjpeg/internal/10-testing.md#stop-restart-and-exit) shows the selected pause image without further live updates. |
| Check foldable UI | [Adaptive layout](../../../docs/adaptive-layout.md) during posture changes with an editor open. Check the draft, focus and reachable controls. |
| Check MJPEG on Android 17 | One [packaged MJPEG run](../../../streaming/mjpeg/internal/10-testing.md#check-the-packaged-app-in-a-browser) on that version. Include the applicable [system interactions](../../../streaming/core/internal/06-testing.md#interactive-checks-in-the-packaged-app). |
| Compare MJPEG browsers | Use the [browser compatibility sample](../../../streaming/mjpeg/internal/10-testing.md#browser-compatibility) only when requested. Respect any narrower browser selection. |

For an explicitly comprehensive run, cover all sections below. Otherwise select only the requested checks, even for a single mode or layout described below.

## Run the check yourself

1. Use only the Release APKs the user supplies. Identify the artifact, flavor, version and target SDK. Do not build, sign or substitute a Debug APK. If a prerequisite is missing, mark the affected checks **NOT VERIFIED** and continue independent work.
2. The test devices and emulators the user identifies at run time are already authorized. Prefer physical devices. Choose the smallest set covering distinct needs. Verify the OS and record the initial state you will change. Avoid overwriting unrelated data or interrupting another projection.
3. Reuse suitable Android Virtual Devices (AVDs) without changing their configuration. You may download missing SDK system images and create needed AVDs without asking. Track AVDs you create separately from pre-existing ones for cleanup.
4. Assign one controller per device and browser session. Use only dedicated test tabs in every browser. Leave all other tabs untouched. At handoff, record the source, browser and version, tab, route, controller and remaining work. Recheck the current state after a pause or user intervention.
5. Install and launch the supplied APK on the source. Prefer Android CLI and Device Hub where available. Verify the target before actions and screenshots. Use the current UI tree and inspect screenshots visually. Confirm the starting state, refresh the UI tree after animations settle and verify the effect of the action. Adapt to the locale and system dialogs. Confirm which app or display Android will share. Use test content only, including visible notifications.
6. For viewer checks, open the actual page in a real browser or connect the appropriate player. Prefer direct Wi-Fi. Degrade the network only if you can retain control and restore it.

**On every stream start, on every Android version**, distinguish consent when required, app readiness, the first decoded live marker visible at the viewer and a subsequent change. If delivery fails, record the last confirmed stage. This applies even on the minimum API and does not require an extra restart.

## Comprehensive coverage

### Android versions

Confirm the latest stable Android release against [released builds](https://source.android.com/docs/setup/reference/build-numbers). The December 2026 baseline is [Android 17 QPR2](https://developer.android.com/blog/posts/android-17-qpr-2-is-live-in-aosp) (API 37, SDK 37.2). Check the [project SDK levels](../../../build.gradle.kts) against the supplied APK. Select OS coverage independently of form factor.

| Android | Scope |
| --- | --- |
| Latest stable | Full [packaged MJPEG run](../../../streaming/mjpeg/internal/10-testing.md#check-the-packaged-app-in-a-browser) including Core checks. |
| 17 (API 37) | Local network denial and grant with a LAN viewer for target SDK 37+. Combine with the full run while 17 is current. |
| 16 (36) | LAN access without the new permission request. Verify the address list follows a network change. |
| 14 (34) | Fresh consent on restart. If offered, share one app and verify only its content reaches the viewer. |
| 13 (33) | Deny notifications and use in-app controls. Observe consent on restart after a normal Stop. |
| 10 (29) | Live JPEG delivery below the platform native compressor boundary. |
| 7.0 (24), minimum | Launch, start, verify the first marker and a change, then stop. Keep other Android 7–9 checks this small and only for a specific risk. |

For relevant changes, sample API 30 for JPEG delivery where native compression first becomes available, 31/32 for scaling, or [Android 15 QPR1](https://developer.android.com/media/grow/media-projection#status_bar_chip_auto_stop) for automatic stop on lock.

### App shell and modes

1. Sample the [adaptive layout](../../../docs/adaptive-layout.md) once across available configurations. Include phone portrait and landscape, folded and unfolded, book and tabletop postures, a tablet and freeform resizing where supported. Sample LTR and one shipped RTL locale. Observe the 840 dp pane threshold and the 600 × 480 dp adaptive overlay thresholds where a hinge does not take precedence. Check reachable controls and assess draft retention, focus and keyboard visibility separately through transitions. Include one transition during live capture.
2. Check mode availability and switching in each supplied flavor. FDroid and PlayStore have MJPEG and RTSP. Only PlayStore has WebRTC and ads. PlayStore ads, consent forms and update prompts are conditional. If absent, mark them **NOT VERIFIED** only when in scope. Check launch, return to the app and Exit without a crash or stuck UI. Avoid repeating the OS matrix per flavor or mode.
3. External services are authorized for test content. Check RTSP server mode once with a compatible player at an address without a bind error. For RTSP client mode, verify publication at the test media server with a subscriber. Skip that delivery check if no endpoint is available. For WebRTC use the configured PlayStore service and the app's viewer link in a browser. Check that the app sees the viewer. For each live check verify changing content and that Stop ends updates.

## Restore and report

If a result is unexpected, capture only the evidence needed to distinguish app, system, network and viewer behavior. Use a sanitized screenshot, UI tree excerpt or brief relevant logcat extract. Keep PINs, protected links, credentials and unrelated screen content out of reports.

Even after a failure or blocker, end test streams, exit the app, close test viewers and remove temporary forwarding. Verify projection and listeners have ended. Restore changed settings, permissions, locale, orientation, posture and network state where applicable. Stop emulators you started. Delete every AVD created for this run and no others. Keep all installed SDK system images. Notify the user when releasing a device and report any remaining changes or cleanup failure.

Briefly report the APK and target SDK, device and OS/API (including QPR where relevant), viewer, route and observations on both sides. Identify evidence from a browser, HTTP client, preview or simulation separately. Mark each requested outcome **PASS** when observed as expected, **FAIL** for a confirmed mismatch, or **NOT VERIFIED** with the missing prerequisite or inconclusive evidence. Include restoration status.
