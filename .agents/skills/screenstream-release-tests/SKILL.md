---
name: screenstream-release-tests
description: Test the supplied ScreenStream PlayStore Release APK with Android Journeys and real viewers. Use for named APP, MJPEG or VNC cases, focused device checks, pre-release testing and explicit comprehensive diagnostics. Run Gradle suites separately.
---

# ScreenStream release tests

## 1. Select the work

| Request | What to run |
| --- | --- |
| “Use `$screenstream-release-tests` to run VNC-403 with the supplied APK.” | Read only the VNC runbook. Bring both viewers through marker D in the paired sequence. Check the departure and return, finish VNC-401 and clean up. |
| “Use `$screenstream-release-tests` for a full release check.” | Plan all four runbooks together. Cover all 55 IDs subject to their applicability rules. |

For a named case include its prerequisites, all applicable XML fragments and all external checkpoints.
A standalone XML result covers only its own actions and observations. An interaction alone establishes
that the agent could perform it without unexpected behavior. It cannot establish the resulting state.
For a focused feature or OS question, use the smallest setup and relevant sections of the
[MJPEG](../../../streaming/mjpeg/internal/testing.md#check-the-packaged-app-in-a-browser),
[VNC](../../../streaming/vnc/internal/testing.md#check-the-packaged-app) and
[Core](../../../streaming/core/internal/testing.md#interactive-checks-in-the-packaged-app) guides.
Stop once you have the requested observation, failure or blocker.

For a mode on a named Android version without a narrower question, run that mode’s packaged checks
and the applicable Core checks on that version. Reserve both full checklists for a full release run.

For **explicit comprehensive diagnostics**, also cover both packaged guides and shared Core checks once.
Check launch, mode switching, Exit and [adaptive layouts](../../../docs/adaptive-layout.md).
Include LTR and RTL, phone and tablet layouts, foldable posture changes with an editor open, draft retention,
focus, keyboard visibility and live resizing. Use the clients listed below even when a linked guide lists others.
Include Windows, Edge, noVNC or broader compatibility matrices only on separate explicit request.

## 2. Plan the run

Use only the supplied **PlayStore Release APK** for every check, including diagnostics and linked guides.
Run each selected case once unless the runbook specifies repetitions. Follow its order, UI labels and exceptions.

| Cases | Count | Runbook |
| --- | ---: | --- |
| APP | 5 | [Settings, system controls and privacy](../../../app/journeys/RUNBOOK.md) |
| MJPEG 1xx–3xx | 28 | [Android source and streaming settings](../../../streaming/mjpeg/journeys/RUNBOOK.md) |
| MJPEG 4xx | 4 | [Browser checks reusing the Android fragments](../../../streaming/mjpeg/journeys/browser/RUNBOOK.md) |
| VNC | 18 | [Android source and native viewers](../../../streaming/vnc/journeys/RUNBOOK.md) |

Keep source and client checklists. Pair uncovered entries first. Use one execution for both lists
and share observations across cases only when the setup, trigger and required sequence match.
Add a session only for a remaining requirement or an incompatible setup.

1. **Sources** — Android 7.0 (API 24), 12 or 12L (31 or 32), 15 (35) and 17 (37).
   Add 33 or 34 only for targeted regressions. Check available images with `android sdk list --all 'system-images/*'`.
   Use the actual single-app picker for window tests. API 34 or an extension number alone cannot establish
   [Android 14 QPR2 support](https://developer.android.com/about/versions/14/features/app-screen-sharing).
2. **Clients** — Safari, Chrome, Firefox, TigerVNC and Screen Sharing on Mac, plus Safari and Chrome
   on iPhone. Prefer hardware. Use the browser runbook's Simulator fallback where feasible.

When device API and target SDK are both 37+, plan separate fresh **Nearby devices** permission states
for MJPEG-101 and VNC-101. The grant is shared across modes. If reusing a test profile, finish the previous
session and exit before resetting only the disposable test permission state. Revocation can kill the process.

## 3. Reserve devices and clients

Agents perform every action and assessment. Ask the user only for initial setup details, access or device connections.

1. Confirm the supplied PlayStore Release APK, package, version and target SDK. Never build, sign or substitute an APK.
   Check the source serial, OS and existing package across device users before deployment.
   Reuse the exact build on a test profile or install on a free target. Replace only an authorized test installation.
   Leave unrelated installs and data intact. If necessary, choose another authorized device or mark deployment **BLOCKED**.
   Use a clean, disposable English test profile. Check grants and the required starting state after deployment or reuse.
   Avoid unrelated tabs and active projections. Return to English after APP-01 or an explicit RTL check.
2. Prefer a physical device for each version. Otherwise confirm [launch authorization](../../../AGENTS.md#signing-and-devices)
   during setup. One coordinator checks for running Android emulators before each launch.
   **At most one may run globally**, including pre-existing instances. Reuse a suitable authorized AVD unchanged
   or obtain the required image and create a test AVD. Stop your emulator before switching versions.
   If an unrelated emulator occupies the slot, leave it running and block only affected checks.

   **Fresh Play Store AVDs.** At boot, record the active Google Play services version name and code
   with `adb -s "$SERIAL" shell dumpsys package com.google.android.gms`. Set a deadline. Leave the guest
   idle and charging on unmetered Internet for Play Store auto-updates without signing in. Continue
   independent work. If progress stalls, check connectivity and the Package Manager install session.
   Before the first ScreenStream launch (including `android run`), confirm a completed install with a newer
   active version or verify explicitly that the image's Play services package is already current.
   Store self-updates and Dynamite configuration changes do not count. Recheck that the version is stable
   and confirm in scoped logs that related Dynamite restarts have ended. Honor any stricter launch condition.
   If unconfirmed by the deadline, do not launch. Mark only the affected checks **BLOCKED**.
3. Assign one subagent per independent device or session. Run ready work in parallel on separate endpoints
   and ports. One subagent owns the shared Mac desktop. Serialize tasks needing its focus or timed observations.
   Before timed work, confirm input, a timestamped test frame and any required controls such as TigerVNC Refresh.
   Reserve all viewers before the trigger. Use free devices for independent work during measured waits.
   Share one run ID across modules. Assign a unique execution ID to each source and stream attempt.
   At handoff record both IDs, source device, viewer, route, controller and next step. Recheck state before resuming.
4. Use a trusted network. Track direct LAN and forwarded routes separately. Isolate network interruptions,
   throttling and login limits. Use dedicated test windows. Keep personal data, real accounts, keychains
   and signing keys out of the test.
5. On dedicated test devices, emulators and clients, agents may read, transfer, enter and compare disposable
   PINs, passwords, protected links and QR codes using automation commands, temporary UI dumps, screenshots
   and clipboards. Use ADB for compatible test inputs. Strip inter-character spaces only from a spelled-out
   accessibility description. Never publish values or include them in reports. Redact commands and evidence.
   Follow the case’s reveal and hide steps. Hide credentials before Start except in MJPEG-312.
   Mark the affected check **BLOCKED** if an operation or its verification is unavailable.

## 4. Run to each checkpoint

1. Prefer Android CLI and Device Hub. Record `android --version`. On API 32 and lower prefer 1.0.16406183
   or newer for `android layout`. Deploy the supplied APK when needed with `android run --device="$SERIAL" "$APK"`.
   Handle startup prompts, including any Google consent form, on the test profile before interacting with the app.
   Follow the case’s permission choices and check the intended mode even if the app reopens without a chooser.
   The agent evaluates the [Journey XML](https://developer.android.com/tools/agents/android-cli/journeys)
   separately under the `android-cli` skill. Execute one action at a time in order.
2. Check the required setup before starting a fragment. Bring its first target into view.
   Check `android layout --device="$SERIAL"` as soon as the UI is ready. Recheck only while transitions,
   saves or discovery are pending. Bound the wait even without a case deadline.
   Advance on success. Observe negative checks, sampling windows and timed behavior for the full required interval.
   Never restart timing at a later check or wait past a stable mismatch.
   For a scroll-until action stop as soon as its target is visible, including when already in view.
3. Evaluate each **Check** or **Verify** on the current visible screen without input or scrolling.
   Ignore hidden and off-screen nodes. Match the requested row, field or menu item, allowing for line wrapping
   and nonbreaking spaces in UI labels and values. Use a screenshot for visual checks. Inspect every screenshot immediately.
   Stop at the first mismatch, impossible interaction, crash, freeze or unexpected exit.
   A failed expectation always fails the fragment, even on its first step. Never bypass or retry a failed check.
   Report malformed actions without rewriting them. After an unexpected exit, record the trigger time,
   package, PID and available exit reason before reinstalling or clearing data. Keep only short, redacted
   app and system log excerpts relevant to that exit. Correlate Play services updates, Dynamite restarts
   and process exits by timestamp and PID. Distinguish coincident events from a proven cause.
4. Between fragments handle system dialogs, device changes, credentials, intentional exits and viewer steps.
   On each Start verify consent as applicable, capture scope and app readiness. After Stop verify standby.
   Start timestamped viewer capture before each timed trigger. Measure from the trigger to the frame,
   excluding later review or file writes. Require the first live marker and a subsequent update at each viewer.
   Hold each marker until every viewer reports the picture with both IDs. After Stop, show a new marker
   in the previously shared content and verify it stays private in every viewer. Observe the full interval
   specified by the runbook. If none is specified, hold the marker until each viewer confirms the expected
   standby picture in a fresh screenshot taken after the change. Record the observed interval and reuse
   the same evidence across overlapping checks.
5. **MJPEG-312 only.** Use a disposable PIN on isolated IPv4 Loopback with no viewers or forwarding.
   Locate **Show** and **Start stream** before revealing the PIN. Confirm automatic masking on Start.
   Skip only the viewer checks for this isolated Start and Stop.

## 5. Close and report

1. Even on failure, stop capture, exit and verify projection and listeners have ended. Close test clients and tabs.
   Restore settings, permissions, locale, orientation, posture and network state. Remove only run-owned forwards.
   Clear test clipboards and remove temporary test material on the source, host and clients even if the app
   was removed. Stop emulators you started and delete only AVDs created for the run. Keep installed SDK images.
   As soon as a physical Android device or iPhone has no remaining scheduled work and cleanup is verified,
   the coordinator tells the user in chat which device they can disconnect. Do not wait for other tests to finish.
2. Write Markdown under the owning module’s `build/reports/journeys/<run-id>/`.
   Identify each report by case, execution, device and attempt. Include the APK, API and relevant QPR, Android CLI and client versions,
   route, safe per-action commands and results, viewer observations and cleanup status. Preserve the first failure
   and list skipped steps. Report released devices and outstanding changes.
   Log UTC times for setup, first action and final cleanup. Per execution record queued, ready, timed trigger,
   frame, acknowledgement and release times, plus any wait reason. Link shared evidence instead of copying it.
   Before sharing externally, replace device serials, local paths and network addresses with consistent
   aliases in the shared copy, including commands, screenshots and attachments.
3. Record **PASS** only for observed success across the requested scope. A case requires all applicable
   fragments and external observations. Record **FAIL** for a confirmed mismatch, including a required result
   missing after a previous step. Use **BLOCKED** for unavailable setup, access or evidence and **N/A**
   only where the runbook permits it. Continue independent work. Never retry a FAIL. To recover missing
   evidence after a BLOCKED attempt, link both attempts and repeat the smallest complete sequence
   that preserves any required continuity of process, tab or connection.
   Require evidence for every applicable check on both lists before passing a full release.
