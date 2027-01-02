# MJPEG release journeys

Use only the supplied PlayStore Release APK on a disposable English profile. Prefer available hardware, otherwise use at most one Android emulator globally. Assign one subagent per independent device or session. Run independent streams in parallel with separate endpoints and one coordinator per stream. Match viewers to the shared run ID, unique source and stream execution IDs, host and port.

## Schedule

1. **Android 7 (API 24), 12 or 12L (31 or 32), 15 (35), 17 (37)** each require MJPEG-102–104 and MJPEG-106 with actual pictures. On 35 deny notifications in Android. On 37 allow notifications, prepend MJPEG-101 for target SDK 37+ and insert the system stop and MJPEG-105 before exit.
2. **Viewers** follow the [browser runbook](browser/RUNBOOK.md). Fold MJPEG-401–404 into the Android cycles before interrupting or protecting the stream. Keep at least one viewer through shutdown.
3. **Settings and isolation** run once per release. Use 35 for MJPEG-201–202 and 24 for MJPEG-308. Combine MJPEG-302 with 105. Start a separate session for incompatible cases.
4. **Targeted regressions** — for permission or tile changes recheck denied notifications on 33. For service or capture changes compare full-display restarts on 33 and 34 with a viewer. Repeat MJPEG-201 on 34 only if Android offers single-app sharing. Otherwise record the missing capability and keep the isolation check on 35. Do not infer QPR coverage.

## Prepare

1. Record the build, API, route, original permissions, orientation and settings. Use a new process, no prior projection, safe content, no personal notifications and free port 8080. Use only a trusted isolated network because HTTP is unencrypted. In **Streaming method** select **Direct browser sharing (MJPEG)**. Start with defaults, including App logo, PIN protection off and MJPEG in the browser.
2. On a phone select only IPv4, Wi-Fi and Private in **Network filter**. Connect viewers to the same LAN without client isolation. Use the listed numeric HTTP address and port under **Stream addresses**.
3. For emulator MJPEG-101 use Ethernet as described below. For regular Mac viewing on an emulator select only IPv4, Other and Loopback. Run `adb -s "$SERIAL" forward --no-rebind tcp:8080 tcp:8080` and open `http://127.0.0.1:8080/`. Match ports for Host and Origin. This covers loopback only. Keep mappings until shutdown probes finish.
4. Execute XML from this directory with the Android CLI skill. Clear search before marker work. Before opening an editor, clear **Search settings**, hide the keyboard if visible and press Tab if search still has focus. Verify the field is empty without `FOCUSED` in the layout and the keyboard is hidden.

   Expand the relevant group in [Settings](../docs/settings.md) and bring each fragment's first target into view. Tap the row body for editors and the trailing switch only when specified. Close saves valid changes. Allow saves and address discovery to settle. Use portrait layout and a hardware keyboard as needed. Never interact during a Verify action.
5. Agents handle system UI, optional education dialogs, secrets, network actions and viewer checks **between** fragments. Use a clean browser profile for each fresh session. On dedicated test devices and clients use automation commands, temporary UI dumps, screenshots and clipboards for disposable PINs, protected links and QR codes. Remove inter-character spaces only from a spelled-out PIN accessibility description. Keep real accounts, personal data, keychains and signing keys out of the test. Never publish test values or include them in reports, even in commands or screenshots. Mark unavailable operations or missing evidence BLOCKED.

## Shared controls

1. **Start** with `MJPEG-103-start.xml`. Use Continue on capture education if shown. Approve the entire screen in Android unless testing denial or one app. After denial and on every start from API 34 require a new system request. Through 33, after a normal stop in the same process, immediate restart or another request is valid. After approval run `MJPEG-103-live.xml` when ScreenStream is foreground.
2. **Markers** start with an empty visible Search settings field. Before clearing or advancing each marker, wait for every assigned viewer agent to report the actual picture with the run ID and execution ID. Match each report to the assigned endpoint. Then run `MJPEG-103-clear.xml`. Allow 15 seconds per expected picture change, including buffered frames. A confirmed stale frame at the deadline fails the check. For additional live checks alternate `MJPEG-103-marker-f.xml` (F86) and `MJPEG-103-marker-g.xml` (G97). Require a new transition each time. A connected status or fresh HTTP response alone cannot prove a displayed picture.
3. **Stop** with `MJPEG-104-stop.xml` or the specified system, notification or sleep trigger. After cleanup run `MJPEG-102-idle.xml`. Except in 312, verify the returning logo unless testing Last frame, then change the previously shared content and confirm the new marker stays private. Use the case's own privacy check where specified.
4. **PIN checks (105, 302 and 311)** — for a rejected PIN require the form, no stream picture and **Incorrect PIN. Try again.**
   On the fifth failure in 311 require **PIN entry temporarily blocked** with a countdown instead.
   A network error such as **Couldn’t check PIN. Retry the connection.** is BLOCKED.
   For every standby admission, including a copied link, require no PIN form, the logo and **More → Status → Connected** in that same tab. The form itself contains a logo.

## Core sequence

1. **MJPEG-101.** On API 37 with target SDK 37+ begin with only the private IPv4 route and a fresh Nearby devices request. The app shares the grant across modes. If needed, reset only disposable permission state after ending the previous session and exiting the app. Run `MJPEG-101-request.xml`, continue through education and deny Android's Nearby devices request. Run `MJPEG-101-denied.xml`, then bring the address link into view for `MJPEG-101-inactive.xml`. On Mac probe the actual URL with `curl --noproxy '*' --max-time 5 -i "$BASE/jpeg"`, where BASE is the listed origin without a trailing slash. Expect zero HTTP response bytes.

   Use the button with **Local network permission required**. For **Request permission** repeat `MJPEG-101-request.xml` and allow access. For **Open settings** run `MJPEG-101-settings.xml`, tap **Open settings** in the permission dialog and follow **Permissions → Nearby devices**. After granting access return to ScreenStream, match the address to the denied route and run `MJPEG-102-address.xml` and `MJPEG-102-idle.xml`. Repeat the probe without headers, saving and decoding the returned JPEG to verify the logo.

   On the emulator first confirm private Ethernet `eth0` at `10.0.2.15` and use `adb -s "$SERIAL" emu redir add tcp:18080:8080`. Use `http://10.0.2.15:8080` as BASE and add `--connect-to 10.0.2.15:8080:127.0.0.1:18080` to both probes. A missing route blocks this case. Continue the others using regular forwarding.
2. **MJPEG-102.** Run `MJPEG-102-address.xml` and `MJPEG-102-idle.xml` on the viewer route. Reuse the post-grant checks if the route and state are unchanged. Open the plain page in a clean profile. Require the logo and **More → Status → Connected**. Run `MJPEG-103-start.xml`, continue through education, then cancel the actual Android capture request. Repeat the idle check. Expect no capture error and the logo to remain.
3. **MJPEG-103.** Start. Confirm `MJPEG-103-marker-a.xml` (A31) then `MJPEG-103-marker-b.xml` (B42) using the marker procedure. Leave the tabs open.
4. **MJPEG-104.** Stop. Run `MJPEG-104-marker-c.xml` (C53), observe the logo for 15 seconds with no C53, then clear. Restart without reloading or changing process. Confirm `MJPEG-104-marker-d.xml` (D64) then `MJPEG-104-marker-e.xml` (E75). Complete assigned browser checks. Before 105 only, use the Android projection status chip to stop, check standby, then confirm another marker stays private and clear it.
5. **MJPEG-105.** While idle run `MJPEG-105-protect.xml`. The open page must ask for a PIN. Open the plain page in a fresh profile. Read the disposable PIN with Show and use Hide before capture. Check rejection of one different six-digit PIN, then admission with the correct PIN using the shared PIN checks. Start and confirm two changes. Tap **Stop** in the streaming notification. Require standby, no subsequent marker in the viewer and **Exit** on the waiting notification.
6. **MJPEG-302 and remainder of 105.** Before rotation run `MJPEG-302-link.xml` on the single address. Use test automation to transfer the copied link from the Android clipboard to a clean browser profile. Confirm admission in that tab without typing a PIN before rotation. Run `MJPEG-105-rotate.xml`. Verify the applied PIN changed. Existing viewers must lose access. Open the old protected link in another fresh profile and require the PIN form. Check rejection of the previous PIN and admission with the new one, then mask it on Android, start again and confirm two changes.
7. **MJPEG-106.** While live run `MJPEG-106-exit.xml`. Confirm Exit outside XML. Verify the app closes and the viewer disconnects. A retained frame is possible. Before removing any forwarding, require a fresh bounded GET to the previous plain page to receive no ScreenStream response.

## Capture and image

Run 201 separately. For a focused 204, 205 or 210 run, begin with full area and the 100% scale from 202. For 202–210 start with full-screen capture of a safe portrait target containing asymmetrical colored corners, fine text, a circle, edge marks and a moving counter. Return to it after each edit. Compare fresh pictures on the actual client. Read encoded pixels from **More → Dimensions** on each fresh picture. Ignore the scaled browser window size. Leave settings applied into the next row unless explicitly reset.

Before every MJPEG-205 run, open **Image size → Size** and turn **Stretch image** off if needed.
Tap **Close** with **Size** still selected to save the setting. Reopen **Image size**, select **Scale**,
confirm 100% and tap **Close** before starting the first fragment. Switching to **Scale** alone retains the previous stretch setting.
Record the full portrait dimensions W × H at 100%. For the 640 × 360 fit step, require a height of 360 px
and a width of 360 × W / H rounded to the nearest pixel (half up, minimum 1 px).
For example, 1080 × 1920 must yield 203 × 360.

| ID | Android sequence | Expected picture or observation |
| --- | --- | --- |
| MJPEG-201 | Start with only Calculator selected. Enter 41, wait for the viewer to read it, append 7 and wait for 417. Switch to ScreenStream and run `MJPEG-201-marker-h.xml` (H18). Clear, return to Calculator and append 8. Stop in ScreenStream. | Confirm 41 and 417 individually. Watch throughout the switch and for 15 seconds in the other window. Neither H18 nor any unselected content appears. Confirm 4178 after returning. |
| MJPEG-202 | Record the default 50% dimensions. Run `MJPEG-202-scale.xml`, rotate the device to landscape and return to portrait. | Both dimensions roughly double at 100%, then exchange on actual rotation. Edges remain visible. |
| MJPEG-203 | `MJPEG-203-left.xml`, `MJPEG-203-right.xml`, `MJPEG-203-full.xml` | Only the corresponding half appears, then the whole target. |
| MJPEG-204 | `MJPEG-204-crop.xml`, `MJPEG-204-reset.xml` | At 100% each edge loses 20 px, then all edges return. |
| MJPEG-205 | `MJPEG-205-fit.xml`, `MJPEG-205-stretch.xml`, `MJPEG-205-reset.xml` | Require the exact proportional size calculated above, then exactly 640 × 360 with visible distortion. Confirm the original proportions and 100% dimensions return. |
| MJPEG-206 | `MJPEG-206-rotate.xml`, `MJPEG-206-mirror.xml`, `MJPEG-206-unmirror.xml`, `MJPEG-206-upright.xml` | Clockwise 90°, then left and right swap in the rotated picture. Check both reversals. |
| MJPEG-207 | `MJPEG-207-gray.xml`, `MJPEG-207-color.xml` | Colors disappear and return. |
| MJPEG-208 | Compare quality 80 with `MJPEG-208-low.xml`, then `MJPEG-208-reset.xml`. | At 20 inspect the same fine text and edges for stronger artifacts. Compare the restored picture with the original. |
| MJPEG-209 | `MJPEG-209-limit.xml`, `MJPEG-209-interval.xml`, `MJPEG-209-auto.xml` | On a stable fast path compare successive source timestamps on a moving fractional-second counter in the viewer for 15 seconds per mode. Expect a roughly 2 FPS ceiling, then approximately three-second steps, then normal updates. Arrival gaps cannot establish exact capture timing. With the viewer still receiving updates and **Statistics** collapsed, run `MJPEG-209-stats.xml`. |
| MJPEG-210 | `MJPEG-210-half.xml` with Auto encoder. Stop after two markers. Run `MJPEG-210-standard.xml`, start and repeat. Stop, then `MJPEG-210-auto.xml`. | At 50% both saved choices produce fresh marker pairs. Auto does not guarantee use of an optimized backend. |

## Network, page and automation

Use the default setup for each independent case. Restore the changed settings before moving to the next independent case. Keep a real viewer connected through each live check. MJPEG-302 is part of 105 above.

1. **MJPEG-301.** Start live with one eligible address, USB control and the default 60-second delay.
   Before each loss begin timestamped screenshots of the stream button. Keep sampling through recovery or expiry, including time spent in XML.
   Bound settled loss of the last usable listener by the last normal frame and the first countdown frame. The accessibility label stays **Stop stream**.
   Run the countdown fragment only within the window. If the window is missed or timing is ambiguous, mark the affected check BLOCKED before verification.
   A proven early stop or a failed Verify is FAIL.

   Turn off Wi-Fi on the phone. On emulator use `MJPEG-303-wifi.xml` to exclude Loopback while retaining its address category.
   Run `MJPEG-301-countdown.xml`. Restore Wi-Fi or run `MJPEG-303-other.xml` before expiry.
   Reconnect at the current address and require two changes without a new start.

   Run `MJPEG-301-timeout.xml`. Repeat the loss and run `MJPEG-301-countdown.xml` again.
   Bound the stop by the last countdown frame and the first frame without it. Require no stop before 30 seconds and a stop at expiry within the sampling resolution.
   After cleanup, with the route still absent, run `MJPEG-301-expired.xml` for disabled **Start stream**.
   Restore the route, run `MJPEG-102-idle.xml` for enabled **Start stream** and verify the logo until a manual start produces new changes.
2. **MJPEG-303.** While idle with just one matching route, alternate `MJPEG-303-other.xml` then `MJPEG-303-wifi.xml` on a phone, or the reverse on emulator. Keep only Private on the phone and only Loopback on emulator. On each change check the route-specific address category remains selected. When discovery settles, run `MJPEG-303-empty.xml` after the first change and `MJPEG-102-address.xml` after the second. Check the returning address serves the logo.
3. **MJPEG-304.** While idle with 8080 active and 8081 free run `MJPEG-304-invalid.xml`. Check the old page still works. On emulator add a matching forward for 8081. Run `MJPEG-304-change.xml`. After discovery run `MJPEG-304-address.xml`. Verify the new links work, fresh requests on 8080 fail and the viewer on 8081 shows live changes after Start.
4. **MJPEG-305–306.** Start live. Use a viewer wider than the portrait picture. Run `MJPEG-305-red.xml` and `MJPEG-305-name.xml`. Check red margins, Demo at the top and Demo in the tab title. Run `MJPEG-306-name-bar.xml` then `MJPEG-306-controls-bar.xml`. Require the name below and controls above in separate strips outside the picture. Run `MJPEG-306-name-overlay.xml` and `MJPEG-306-controls-overlay.xml`. Reveal both overlays, close **More**, release input, move the pointer onto the picture clear of controls and tooltips, and remove keyboard focus from the controls and menu. After four idle seconds both overlays must disappear. Run `MJPEG-306-visible.xml`. Repeat the same reveal and four idle seconds under identical conditions. The controls must stay visible while the name disappears. Run `MJPEG-305-hide.xml`. Reveal controls and confirm Demo remains only in the tab title.
5. **MJPEG-307.** While live run `MJPEG-307-last.xml`. Stop after a distinct safe frame. Verify the viewer freezes on a recent frame and cannot see subsequent changes. Run `MJPEG-307-logo.xml`. Require the logo and fresh changes after restart.
6. **MJPEG-308.** On 24 disable any external stay-awake overrides. Confirm a short system timeout works idle. Run `MJPEG-308-awake.xml`, start and leave Android untouched beyond that timeout. Require the display to remain on. Run `MJPEG-308-release.xml` and `MJPEG-308-sleep.xml`, put the device to sleep and wake it. Require standby and a manual start before live changes resume.
7. **MJPEG-309.** From the default on state run `MJPEG-309-off.xml` and `MJPEG-309-on.xml`. Exit and reopen MJPEG, run `MJPEG-309-saved.xml` and start. From the collapsed card use `MJPEG-309-stats.xml`. Keep ScreenStream foreground with continuous motion. Throttle one disposable MJPEG viewer below the stream rate. Observe **Falling behind** and a **Frames skipped** toast, with capture continuing. Restore normal delivery, verify recovery, then wait over 30 seconds. Run `MJPEG-309-off.xml` and repeat the same confirmed slow episode. Expect no toast and continued delivery after recovery. Record persistence separately. Unconfirmed slowdown or inadequate toast observation blocks the effect check.

## Access

1. **MJPEG-310.** Idle with PIN protection enabled using `MJPEG-105-protect.xml` from off. Run `MJPEG-310-permanent.xml`. Compare the applied PIN before and after exiting and reopening MJPEG. It stays the same. Run `MJPEG-310-fresh.xml`. Repeat the comparison. The PIN changes on mode opening. Hide after each inspection.
2. **MJPEG-311.** While protected and idle with the default attempt limit, run `MJPEG-311-minute.xml`. Use a clean source IP with no previous failures. Keep one authenticated viewer. In an independent profile from that IP submit five deliberately wrong six-digit test entries on the plain page. Apply the shared PIN checks to all five attempts. Require no stream picture and time the one-minute block from the fifth failure through expiry. The existing viewer stays authorized. After expiry confirm admission with the current PIN.
3. **MJPEG-312.** Use only IPv4, Other and Loopback with no viewers or forwarding. In standby enable protection from off with `MJPEG-105-protect.xml`, then run `MJPEG-310-permanent.xml`. Reopen **PIN** with the value masked. Select all and replace the six digits with one disposable digit. Run `MJPEG-312-digit.xml`, complete a valid six-digit PIN and close to save.

   Run `MJPEG-312-hide.xml`. Reveal the PIN under **Stream addresses**. Start without changing panes or scrolling the PIN offscreen so recomposition cannot independently reset visibility. Run `MJPEG-312-masked.xml` as soon as the row is visible after Start.

   Set up harmless motion that continues on the captured display without further input, for example a running fractional-second stopwatch beside ScreenStream in split screen where supported.
   Keep the collapsed **Statistics** summary visible and leave viewers and forwarding disconnected. Once motion is visible, wait two seconds to cover a full one-second sampling interval.
   If motion stops or the measurement is unavailable, mark readiness BLOCKED before starting the fragment.
   Otherwise run `MJPEG-312-stats.xml` immediately, even for a zero reading. During Verify inspect a fresh screenshot while motion continues, without input or scrolling.
   Never reuse an earlier reading or retry a failed Verify. Restore the original window layout after the check.
   As an extra check before the live steps, look for **Stop** in the streaming notification or an active tile when available.

   During capture run `MJPEG-312-port.xml`, `MJPEG-312-encoder.xml`, `MJPEG-312-access.xml`, `MJPEG-312-policy.xml` and `MJPEG-312-limit.xml`. Reopen **PIN**. Bring **Generate new PIN** into view for `MJPEG-312-generator.xml`. Return to the masked Permanent field. Attempt the same one-digit replacement. Confirm the field is read-only and run `MJPEG-312-unchanged.xml` before closing. Run `MJPEG-312-off.xml` and `MJPEG-312-on.xml` to verify the exception. Stop, run `MJPEG-310-fresh.xml` and restore normal access.

## Report and restore

Write per-action results in `streaming/mjpeg/build/reports/journeys/<run-id>/` from the repository root. Identify each report by case, execution, device and attempt. Include build, API, device, client versions, endpoint, route, safe commands, actual observations, outstanding actions and cross-credit by both IDs. Stop a journey on its first mismatch, crash, freeze or unexpected exit (FAIL). Use BLOCKED for missing access, unsupported fixtures or inconclusive evidence. PASS requires the specified observations.

After each session, even on failure, stop capture, close the mode and viewers, clear test clipboards, profiles, credentials and temporary material on Android, the host and clients, remove throttles and restore original settings, permissions, network, orientation and timeout. Remove only owned mappings with `adb -s "$SERIAL" forward --remove tcp:8080`, the equivalent for 8081, and `adb -s "$SERIAL" emu redir del tcp:18080` as applicable.
