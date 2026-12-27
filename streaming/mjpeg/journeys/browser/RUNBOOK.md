# MJPEG browser checks

Agents operate the browsers and inspect screenshots **between** Android Journey fragments.
Reuse MJPEG-102 through MJPEG-104 in the [MJPEG runbook](../RUNBOOK.md). The browser steps have no XML.

## Assign the clients

1. Cover **Safari, Chrome and Firefox on Mac** and **Safari and Chrome on iPhone**.
   Run MJPEG-401 once per client during the required Android cycles. Give each Android at least one viewer.
   Assign remaining browsers to the same stream when all can meet the deadline. Run 402 and 404 in each
   iPhone browser and 403 once. Credit the same observations to both checklists.
2. Use dedicated English sessions. Open URLs directly with Return or Go. Never select suggestions.
   Check the origin before entering credentials. For Firefox, connect by bundle ID and bound the control
   request to 15 seconds before starting the case. If desktop control is insufficient, use an available
   safaridriver, ChromeDriver or geckodriver session for the corresponding Mac browser.
3. Assign one subagent per independent device or session. One controls the Mac desktop, including any
   shared windows. Keep them visible and nonoverlapping. Use separate endpoints for independent streams.
   Isolate network interruption and PIN lockout checks.
4. Prefer a physical iPhone on the source LAN. Otherwise use an [iPhone Simulator](https://developer.apple.com/documentation/safari-developer-tools/installing-xcode-and-simulators)
   with the actual target browser and a verified route. Record simulated coverage separately.
   Run one browser at a time per mobile device. Use an available native UI driver such as XCUITest
   for independent control. Verify tap, rotation, background, resume and whole-screen
   capture before testing. Mark unavailable browsers, routes or observations **BLOCKED**. Desktop emulation
   cannot establish mobile coverage.
5. Begin timestamped capture before the source action or foreground return. Allow up to 15 seconds per
   expected picture change from that trigger. Hold the source until every viewer reports its observation.
   A confirmed stale frame at the deadline fails the check.

## MJPEG-401 — Start, stop and restart

1. During MJPEG-102, open the supplied PlayStore Release APK's plain HTTP page from **Stream addresses** on a trusted
   network. Use **App logo**, **PIN protection** off and default overlay controls.
   Record loopback forwarding separately from LAN. Confirm the logo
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
| MJPEG-402 | In each iPhone browser, with **More** closed, wait for controls to hide after four idle seconds. Tap the picture. Open **More**, rotate the iPhone and compare **Dimensions**. Close the menu, keep the browser hidden for [more than 30 seconds](../../internal/web-client.md#page-suspension-and-visibility-return) and return. Request the next marker. | Controls reappear on tap. The menu is accessible in both orientations and the dimensions match. A new marker appears after return without a manual reload. |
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
