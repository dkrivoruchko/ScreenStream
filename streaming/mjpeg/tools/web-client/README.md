# MJPEG web client

This workspace builds the browser viewer that Android serves and runs a desktop preview for working on it. [Web-client internals](../../internal/09-web-client.md) explain the page's state ownership and recovery rules. The [HTTP and WebSocket protocol](../../internal/06-http-protocol.md) defines the requests and state messages the page uses.

## Sources and generated asset

Edit the HTML template, CSS, JavaScript and locale catalogs in [`src/`](src). [build.cjs](build.cjs) combines them with the packaged logo into one self-contained Android asset, [`streaming/mjpeg/src/main/assets/mjpeg/index.html`](../../src/main/assets/mjpeg/index.html). Don't edit that file by hand. Commit it together with the sources that produced it.

The builder checks every locale catalog against English and requires each template marker exactly once. It wraps the scripts, in the order it lists, in one strict-mode function, escapes the inline script, and checks that the final script parses as ES2015.

## Commands

Use Node.js and npm meeting the minimum versions in [package.json](package.json). Run the commands below from the repository root.

```sh
cd streaming/mjpeg/tools/web-client
npm ci          # install the locked dependencies
npm run build   # regenerate the Android asset
npm run check   # check freshness without writing the asset
npm test        # test the preview, build and viewer scripts
```

`npm test` runs the [preview and build fixtures](preview) and [viewer tests](test). The viewer tests exercise the authored scripts, including the [`page.js` wiring](test/page.test.cjs), in a Node `vm` with mock timers and browser doubles. Check the packaged page separately in a real browser. See [Browser checks](#browser-checks) and [running local Kotlin tests](../../internal/10-testing.md#running-local-tests).

## Preview

`npm start` serves the preview panel at `http://127.0.0.1:8765/`, and **Open viewer** opens a page built in memory from the current sources at `/viewer`. To choose another port and stop watching sources, use `npm start -- --port 8877 --no-watch`.

While watching, source changes rebuild the page in memory. The Android asset stays unchanged. Reload the viewer to apply a rebuild. A failed rebuild keeps the last good page. Restart the server after editing `build.cjs`.

All tabs share one virtual device, with its settings and credentials. Loading the panel page resets that device to its defaults for every tab and disconnects open viewers. The preview doesn't reproduce Android capture, Ktor or CIO, or real network permissions.

The preview accepts titles up to 16,384 UTF-16 code units for layout checks. The [Android editor](../../internal/03-settings.md#validation) limits names to one line and 64 units.

## Browser checks

Use the standalone `/viewer` in a real browser to check image decoding, reconnection, cookie handling, keyboard focus and screen reader announcements, touch controls, fullscreen and picture in picture. Check layout, reduced motion and native user activation on the browsers you support. The preview simulates the server. Use the packaged page on Android to check the complete integration.

Switching to or from **PIN required** or **PIN blocked** in the panel reloads the embedded viewer after a successful change. Use the standalone page to observe how an existing connection reacts.

## Browser compatibility

The viewer targets the 2019–2020 browser generation: Chrome 81, Firefox 68, and Safari 12.1 or iOS 12.2. This target comes from source review and compatibility data, not from runs in those browsers, and older browsers aren't a goal. The ES2015 parse proves syntax only. New code should stay within the target or detect the feature first.
