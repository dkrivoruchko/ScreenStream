# VNC release journeys

Use only the supplied PlayStore Release APK in English. Follow the case and viewer assignments below.
Use the [packaged app guide](../internal/testing.md#check-the-packaged-app) for reference.
Agents perform every action and check. The user provides initial access and devices only.

## Assign runs

1. **Android checklist** — Android 7 (API 24), 12 (31) or 12L (32), 15 (35) and 17 (37).
   Prefer available hardware, otherwise use at most one Android emulator globally.
   Run VNC-102 → VNC-103 on each API. Start with a fresh process on 24 and 31/32.
   Deny notifications on 35, allow them on 37. Apply the API-specific steps below.
2. **Mac checklist** — include VNC-401 in every VNC-103 using either TigerVNC or Screen Sharing.
   Fold VNC-402 and VNC-403 into one such run. Prefer Screen Sharing for the single viewer on 24.
   Use TigerVNC for VNC-404 on 24 to cover TLS at the minimum API.
   Run each other case once. Reopen VNC for independent cases. Keep combined cases in the same session.
3. **Targeted regressions only** — on notification or consent changes, check denial of notifications and VNC-102 → VNC-103
   on API 33 with a fresh process. For service or capture changes compare restarts on 33 and 34 using
   full-display capture. For geometry, encoder or RFB write changes, put the paired rotation on an API below 35.
   For service, capture, geometry, encoder or RFB write changes repeat VNC-104 with VncAuth on 34 only if Android offers
   single-app sharing. Otherwise record that combination as untested and keep VNC-104 on 35.
   Do not infer QPR or the internal write path from pixels.

## Prepare and coordinate

1. Assign one subagent per independent device or session. Run independent Android work in parallel. Reserve the Mac console
   for one agent using Computer Use. Confirm access to window pixels, precise input and local networking.
   Open Screen Sharing as a **client**. Keep incoming Mac sharing off. Disable automatic reconnect where offered. Do not
   save credentials in clients or the keychain. Use viewers supporting DesktopSize for transitions without reconnecting.
2. Use an isolated test profile, harmless content, a trusted network and disposable credentials.
   Record initial settings and grants. Choose **Sharing via a viewer app (VNC)** from the app's mode picker.
   Start with VncAuth, port 5900, New password on open and default image settings.
   VncAuth leaves images unencrypted. Use **Connection settings → Network filter** to select a single route.
3. On a phone use only **IPv4 / Wi-Fi / Private** on the Mac's LAN.
   On an emulator, after VNC-101 where applicable, choose **IPv4 / Other / Loopback**.
   For a free local port run `adb -s "$SERIAL" forward --no-rebind tcp:15900 tcp:5900` on the Mac.
   Use 127.0.0.1 and 15900 on that path. Record this as loopback coverage only.
   For each filter group select the new option before removing the old one. **Close** applies valid edits.
4. Wait for an enabled link in **Stream addresses**. Connect to its host and port using
   `host::port` in TigerVNC or `vnc://host:port` in Screen Sharing, substituting the forwarded endpoint when applicable.
   Outside XML, read the disposable password in standby via **Show**, then **Hide** immediately.
   Keep it temporarily for reconnects without revealing it live. On dedicated test devices and clients use
   automation commands (including ADB for compatible passwords), temporary UI dumps, screenshots and clipboards
   to handle test credentials and QR codes. Strip inter-character spaces only from a spelled-out password
   accessibility description. Exclude personal data, real accounts, keychains and signing keys.
   Never publish values or include them in reports, even in commands or screenshots.
   Mark unavailable operations or missing evidence BLOCKED.
5. Files below are relative to this directory. Wait for UI transitions to settle between actions.
   Expand the relevant group and scroll to the named row first. Use **Stream addresses** for links and the password.
   Clear **Search settings** before opening settings. Before opening an editor, hide the keyboard
   if visible and press Tab if search still has focus. Verify the field is empty without `FOCUSED`
   in the layout and the keyboard is hidden.
   In an editor keep fields visible with portrait layout and a hardware keyboard when needed.
   Evaluate XML actions in order with the Android CLI skill. Never scroll during a Verify action.
6. Begin timestamped capture before each timed trigger. Hold Android steady while the Mac agent inspects
   **each** viewer window in turn.
   For each observation match the run ID, execution ID and viewer endpoint (host and port) to the source.
   Check the exact marker, orientation and expected picture before advancing. Confirm the next distinct update
   after resize. Reject black, stale, paused or reconnecting output. Statistics alone cannot establish freshness.
   Allow 15 seconds per expected picture change from the triggering action. A confirmed stale picture at
   the deadline is FAIL. Missing observations are BLOCKED. After each Stop allow a final in-flight update,
   then require the logo. Display a new marker on Android (C at the first VNC-401 Stop) and watch every
   connected viewer for 15 seconds. Use this same observation for VNC-401. In TigerVNC confirm the menu
   opens and select **Refresh screen**. Only the logo may appear.

## Common actions

1. **Start** — with credentials hidden run `VNC-102-hidden.xml`, then `VNC-103-start.xml`. Accept any app
   explanation and handle the system prompt outside XML. Approve the entire display unless directed otherwise.
   Require new consent on every start from API 34. Through API 33 a clean in-app stop can allow immediate restart
   in the same process. Return to ScreenStream for `VNC-103-live.xml`. Confirm fresh content in the selected scope.
2. **Stop** — `VNC-103-stop.xml`, then wait for cleanup, run `VNC-102-ready.xml` and confirm the logo.
   For system stop replace only the first fragment with the Android projection indicator's stop action.
3. **Markers** — focus **Search settings** and enter a short unique nonsecret run prefix before A.
   Keep the cursor at the end with no selection before each suffix change. Refocus after rotation or app switches.
   Press Backspace only where the XML specifies it. Append the requested suffix at the cursor, for example with
   `adb -s "$SERIAL" shell input text A` for A. Avoid `android input text` here because it replaces the field.
   Check the entire resulting string locally and on the Mac while live. For independent checks use a new
   prefix and `VNC-103-marker-a.xml`, then `VNC-103-marker-b.xml`.

## Consent and live pictures

1. **VNC-101** — first on API 37 with target 37+, only private Wi-Fi and a fresh Nearby devices grant request.
   The app shares this grant across modes. If needed, reset only disposable permission state after ending the
   previous session and exiting the app. Use `VNC-101-request.xml`, deny in Android and run `VNC-101-denied.xml`.
   On a phone verify that the Mac cannot connect. Use the button with **Local network permission required**.
   For **Request permission** repeat `VNC-101-request.xml`. For **Open settings** run
   `VNC-101-settings.xml` and tap **Open settings** in the permission dialog. Grant in Android,
   return and check `VNC-101-ready.xml`. Confirm phone connectivity in VNC-102. Credit only UI on an emulator.
2. **VNC-102** — connect one viewer before Start. Check `VNC-102-one.xml` in **Statistics** and the logo.
   Use `VNC-102-hidden.xml` and `VNC-103-start.xml`. Continue to Android's capture request and cancel it.
   Check `VNC-102-ready.xml`, the same viewer connection and unchanged logo.
3. **VNC-103 / VNC-401** — add the second viewer now for the paired run only. Start. In **Access settings**
   run `VNC-103-locked.xml`. Show A with `VNC-103-marker-a.xml`, then B with `VNC-103-marker-b.xml`.
   Include the VNC-402 checks at the points below. Stop. Use `VNC-103-marker-c.xml` for the 15-second
   privacy check in every viewer.
   Start again without signing in. Confirm the first live picture in each window before editing the marker.
   Show D with `VNC-103-marker-d.xml` and verify the update in each window.
   Include VNC-403 in the paired run. Stop again, via the system on 37.
   Repeat the 15-second logo check with a new marker. Leave one viewer connected.
4. **VNC-402** — use both native clients with VncAuth. Require two logos and `VNC-402-two.xml` before Start.
   After A rotate Android and verify that both frames resize and still show A. After B, with TigerVNC's
   **View only** disabled and the search field focused on Android, click the remote **Clear search** and send X.
   Run `VNC-402-input.xml` and check the exact original B string on Android and both clients. Require the rest of VNC-401 in both.
5. **VNC-403** — after D disconnect only Screen Sharing. Once Statistics settles run `VNC-102-one.xml`.
   Refocus at the end of the intact marker and run `VNC-403-marker-e.xml`. TigerVNC must show E without interruption.
   Rejoin with the same credentials. Require E in Screen Sharing before editing or scrolling away.
   Check `VNC-402-two.xml` in Statistics, refocus at the end of E and run `VNC-403-marker-f.xml`.
   Require F in both windows. Finish VNC-401.
6. **VNC-404** — after VNC-103 on API 24 in standby, use **Access settings** and `VNC-404-tls.xml`.
   The previous connection must close. Select X509Plain in TigerVNC. A remembered key can suppress the
   certificate dialog even after a failed login. Use fresh isolated trust state supported by the installed
   build for **each** connection (wrong password, correct password and reconnect). Leave existing trust untouched.
   Before entering credentials each time, check the certificate validity dates
   and compare the complete SHA-256 fingerprint with **Server certificate → Fingerprint** or compare the quoted
   `pin-sha256` with the exact case-sensitive text after `sha256/` under **Public key pin**.
   [Compare like values](../docs/settings.md#server-certificate). Cancel on mismatch and fail.
   If verification is unavailable or the viewer rejects the host name, stop before entering credentials and record BLOCKED.
   Never replace the certificate. For username `screenstream` require rejection of a deliberately incorrect test password,
   then sign in correctly with the TLS password. Require the logo, Start, fresh A and B, Stop and the logo.
   Disconnect and sign in again. Require the logo. Outside XML use **Exit** and confirm **Exit ScreenStream?**.
   Require disconnect and no new connection to that endpoint.

## Image settings

Use one connected viewer. For each change return to the test content, update its marker and inspect the new
frame without reconnecting. Use actual framebuffer dimensions from viewer information or a calibrated 1:1
pixel view. Window size and Android estimates are insufficient.

1. **VNC-104 / VNC-201** — on API 35 Start with just a disposable editor app selected. Enter E, rotate and
   verify the resized editor. Open another app displaying F. Inspect the transition and return to the editor for G.
   Require E and G and exclude F, ScreenStream and system bars throughout. In this same capture use a wide editor document with distinct
   left and right edge labels. From ScreenStream apply `VNC-201-left.xml`, `VNC-201-right.xml` and
   `VNC-201-full.xml` in order. Refresh both labels in the editor after each change.
   See only the left, only the right, then both. Stop.
2. **VNC-202** — Start with a non-square color chart, a 100-source-pixel left stripe and an upward arrow.
   Run `VNC-202-crop.xml` with all other insets zero. Require the stripe gone.
   Apply `VNC-202-rotate.xml` then `VNC-202-mirror.xml`. The arrow points right then left.
   Apply `VNC-202-grayscale.xml` and verify the colored patches become gray. Stop and restore the chart settings.
3. **VNC-203** — Start with a fixed non-square source containing a circle. Measure at 50%, run `VNC-203-scale.xml`
   and expect both dimensions to double within rounding. Record the 100% framebuffer dimensions.
   Run `VNC-203-fit.xml` with stretch off. Require a round circle and exactly 640 px on the longer side.
   The other side must equal 640 × shorter / longer using the 100% dimensions, rounded to the nearest pixel
   (half up, minimum 1 px). For example, 1080 × 1920 gives 360 × 640 and 1920 × 1080 gives 640 × 360.
   Run `VNC-203-stretch.xml`.
   Require exactly 640 × 640 with a distorted circle. Stop and restore scale and sizing.
4. **VNC-204** — Start with a continuously moving fractional stopwatch. Sample the real viewer fast enough
   to distinguish changes over several seconds per setting. Run `VNC-204-fps.xml` for a 2 FPS ceiling,
   `VNC-204-interval.xml` for roughly two-second steps skipping whole seconds, then `VNC-204-auto.xml`
   for frequent updates again. Compare displayed timer values. Exact delivery rates are not guaranteed. Stop.

## Access, network and sleep

Use VncAuth and one viewer in standby unless specified. Check the logo on each successful standby login.
Restore changed settings after each case.

1. **VNC-301** — in **Access settings** run `VNC-301-generate.xml`. The viewer stays connected until
   `VNC-301-save.xml` closes the editor. Require disconnect. Wait for the replacement to be ready.
   Require rejection of the old password and a successful login with the new one.
2. **VNC-302** — with independent USB or emulator control, keep the default 60-second delay and Start.
   Disconnect the last viewer. Run `VNC-103-live.xml` and `VNC-302-normal.xml`.
   Before each removal begin timestamped screenshots of the stream button. Keep sampling through recovery
   or expiry, including time spent in XML. Bound settled loss of the last usable listener by the last normal
   frame and the first countdown frame. Run the countdown fragment only within the window.
   If the window is missed or timing is ambiguous, mark the affected check BLOCKED before verification.
   A proven early stop or a failed Verify is FAIL.
   In **Connection settings** use `VNC-302-remove-wifi.xml` on a phone with no Ethernet or
   `VNC-302-remove-loopback.xml` on the emulator. Wait for discovery to settle with no usable address.
   Run `VNC-302-countdown.xml`. The accessibility label stays **Stop stream** throughout the countdown.
   Optionally run `VNC-302-no-address.xml` only when the filter excludes all addresses and the expanded card and Stop button
   are already visible together. Use the same view without scrolling or delaying recovery.
   Immediately restore via `VNC-302-restore-wifi.xml` or
   `VNC-302-restore-loopback.xml` before expiry. Run `VNC-302-normal.xml`, reconnect and show fresh A and B
   without restarting. Record the loss and recovery times. If the agent misses the window, mark recovery BLOCKED.
   After recovery clear search and use `VNC-302-delay.xml` in **Automation settings**. Disconnect again.
   Repeat removal and run `VNC-302-countdown.xml` again. Bound the stop by the last countdown frame
   and the first frame without it. Require no stop before 30 seconds and a stop at expiry within the sampling resolution.
   After cleanup, with the route still absent, run `VNC-302-expired.xml` for disabled **Start stream**.
   Restore the route, then run `VNC-102-ready.xml` for enabled **Start stream**.
   Reconnect to the logo. New source changes must stay hidden.
   Leave shared Wi-Fi running.
3. **VNC-303** — reserve free port 5901. Start and in **Connection settings** run `VNC-303-name.xml`
   and `VNC-303-locked.xml`. Confirm fresh markers over the original connection. Stop.
   Run `VNC-303-invalid.xml`. Verify the viewer remains connected on 5900. For emulator testing retain 15900
   and add `adb -s "$SERIAL" forward --no-rebind tcp:15901 tcp:5901`. Run `VNC-303-port.xml`.
   Require disconnect. After discovery run `VNC-303-address.xml` on Android.
   Require failure at the old endpoint and login at the new one. Verify **Demo** in the viewer's
   desktop name or connection information.
4. **VNC-304** — in **Access settings** run `VNC-304-permanent.xml`. Replace the masked value
   with seven disposable ASCII letters. Check `VNC-304-invalid.xml`. Append one letter and run `VNC-304-valid.xml`
   with the field and error area in view. Run `VNC-301-save.xml` then `VNC-304-saved.xml`.
   Reopen VNC mode and log in with the same eight letters.
   Apply `VNC-304-generated.xml`. Keep the current password temporarily for comparison. It stays in effect until VNC mode reopens.
   Reopen VNC mode again. Require a different password, rejection of the previous value and successful new login.
5. **VNC-305** — isolate this test endpoint and source IP. Stay in standby with the default enabled limiter,
   no previous failures and one connected viewer. In **Access settings** run `VNC-305-limit.xml`.
   Use a separate test viewer on the same IP for five deliberate wrong-password submissions to this test account.
   Time new connections from the fifth failure. Try immediately and again late in the block, for example
   after 40–50 seconds. Both must be refused before a password prompt. Expect **Login unavailable** in TigerVNC.
   After expiry (for example at 61 seconds), require a fresh successful login and the logo. Record elapsed times.
   Mark a missed observation window BLOCKED. The original viewer must stay connected throughout.
6. **VNC-306** — on 31/32 establish normal idle timeout with charging overrides and conflicting power policies off.
   In **Automation settings** enable both switches using `VNC-306-awake.xml` and `VNC-306-sleep.xml`.
   Start, confirm a fresh marker and leave Android untouched beyond that timeout. Require the screen still on.
   Put Android to sleep explicitly, wake it and check `VNC-102-ready.xml` and the viewer logo.

## Record and restore

Write action results and external checkpoints under `build/reports/journeys/<run-id>/` in this module.
Assign each independent stream a unique execution ID. Link the Android and viewer checklists by run ID,
execution ID and endpoint (host and port). Include build, flavor, target, device API, route, consent,
client versions, profile, actual frame sequence, timing, last confirmed marker and cleanup. A mismatch is FAIL.
Missing access, fixtures or observable evidence is BLOCKED. Stop the affected sequence and report unexecuted steps.
Require all assigned checks to pass. Never retry a FAIL. To recover missing evidence after a BLOCKED
attempt, link both attempts and use fresh execution IDs and markers.

Even after failure stop projection, disconnect viewers, exit VNC and restore orientation, timeout, permissions,
filters, ports, settings and viewer preferences. Clear disposable credentials, test clipboards and temporary
material on Android and Mac. Discard only run-owned TigerVNC trust state. Remove only forwards created here
with `adb -s "$SERIAL" forward --remove tcp:15900` and the corresponding command for 15901.
