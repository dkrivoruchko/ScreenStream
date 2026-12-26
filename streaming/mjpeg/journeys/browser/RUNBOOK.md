# MJPEG browser checks

Agents operate the browsers and inspect screenshots **between** Android Journey fragments.
Reuse MJPEG-102 through MJPEG-104 in the [MJPEG runbook](../RUNBOOK.md). The browser steps have no XML.

## Assign the clients

1. Cover **Safari, Chrome and Firefox on Mac** and **Safari and Chrome on a physical iPhone**.
   Run MJPEG-401 once per client. Each required Android version needs at least one viewer.
   Credit the same run to both lists. Use dedicated English test sessions. Keep one controller
   per device and session, including the shared Mac desktop.
2. The Mac agent can use three visible, nonoverlapping windows. If desktop control is insufficient,
   enable Safari remote automation for one safaridriver session and use compatible ChromeDriver
   and geckodriver sessions in the installed browsers.
3. The iPhone agent runs one browser at a time. Check that the agent can tap, rotate, background,
   resume and capture the whole screen. If needed, use [Appium XCUITest](https://appium.github.io/appium-xcuitest-driver/latest/getting-started/device-setup/)
   in native mode with each installed app's bundle ID. This requires compatible Xcode, a trusted Mac,
   Developer Mode, UI Automation and a signed WebDriverAgent. ChromeDriver doesn't target iOS.
4. Mac and iPhone can observe the same stream concurrently. Separate independent streams by
   endpoint and execution ID within the shared run. Isolate network interruption and PIN lockout checks.
5. Allow 15 seconds per expected frame change from the source action or return to the foreground.
   Capture each viewer within that window. Hold the source until all participating viewers report
   their observations for this execution. A confirmed stale frame at the deadline fails the check.

## MJPEG-401 — Start, stop and restart

1. During MJPEG-102, open the supplied PlayStore Release APK's plain HTTP page from **Stream addresses** on a trusted
   network. Use **App logo**, **PIN protection** off and default overlay controls. The iPhone needs
   a reachable LAN address. Record Mac loopback forwarding separately from LAN. Confirm the logo
   and **More** → **Status** → **Connected** before Start.
2. Keep every assigned tab open. The Android agent runs MJPEG-103. On the live page open **More**,
   read **Dimensions** on a screenshot, confirm **MJPEG** under **Streaming method**, then close the menu.
   Reveal hidden controls by moving the pointer or tapping the picture.
3. Read `A31` then `B42` inside the streamed search field. Report the actual text, run ID and
   execution ID for each marker before the Android agent clears the field with `MJPEG-103-clear.xml`.
   **Connected** alone cannot establish delivery.
4. During MJPEG-104, allow buffered frames to drain. Confirm the logo returns. Watch it for
   15 seconds while Android shows `C53`. That marker must never appear in the browser.
   After restart, require `D64` then `E75` in the same tab without reloading.
   Pass only clients that showed the entire sequence.

## While the restarted stream is live

For each new marker, alternate `MJPEG-103-marker-f.xml` (`F86`) and `MJPEG-103-marker-g.xml` (`G97`)
from an empty search field. Confirm each change before clearing as above. Keep Android orientation
and capture settings fixed.

| ID | Agent actions | Required observation |
| --- | --- | --- |
| MJPEG-402 | In each iPhone browser, with **More** closed, wait for controls to hide after four idle seconds. Tap the picture. Open **More**, rotate the iPhone and compare **Dimensions**. Close the menu, background the browser for 35 seconds and return. Request the next marker. | Controls reappear on tap. The menu is accessible in both orientations and the dimensions match. A new marker appears after return without a manual reload. |
| MJPEG-403 | Once per release, after the initial MJPEG pair, use **More** → **Streaming method** in one live tab. Switch to **JPEG**, then back to **MJPEG**. After each switch keep **More** open until the selected method is correct and **Image** shows **Displayed**. If browser tools are available, also check just the visible stream image’s path (`/jpeg`, then `/mjpeg`). | **Restoring image…** and **Image unavailable** do not confirm a switch. After each confirmed switch close the menu and require two fresh markers before proceeding. |
| MJPEG-404 | In each iPhone browser reveal the controls. Enter and exit **Full screen**, then **Picture in picture**. Tap again if prompted. Check each mode separately. | Two markers appear in sequence inside the full screen or floating window. A fresh marker appears on the page after exit. Mark only an absent control **N/A**. |

## Record and restore

Record the execution ID, client, version, APK, Android API, route, observed markers and result under
`build/reports/journeys/<run-id>/` in this module. Keep only safe test screenshots.
Use **FAIL** for a confirmed mismatch and **BLOCKED** for unavailable control or inconclusive
evidence. A page screenshot cannot prove a floating window updated.

Return to the Android runbook with at least one viewer still open for MJPEG-105 when scheduled
and through MJPEG-106. At session end, even after failure, close test PiP, tabs and sessions
and restore orientation.
