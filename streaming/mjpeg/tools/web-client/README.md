# MJPEG web client

This workspace builds the browser viewer that Android serves and runs a desktop preview for working on it. [Web-client internals](../../internal/web-client.md) explain the page's state ownership and recovery rules. The [HTTP and WebSocket protocol](../../docs/server.md) defines the requests and state messages the page uses.

## Sources and generated asset

Edit the HTML template, CSS, JavaScript and locale catalogs in [`src/`](src). [build.cjs](build.cjs) combines them with the packaged logo into one self-contained Android asset, [`streaming/mjpeg/src/main/assets/mjpeg/index.html`](../../src/main/assets/mjpeg/index.html). Don't edit that file by hand. Gradle packages it as is and doesn't run this builder. Commit it together with the sources that produced it.

Register new scripts and locale catalogs in `build.cjs`. The builder leaves unlisted files out of the page. `npm test` checks that the build includes every locale catalog. It has no equivalent check for all scripts.

Every listed catalog must have the same message keys in the same order as [English](src/locales/en.json) and keep the required placeholders. Each template marker must appear exactly once. The builder wraps the scripts in one strict-mode function in the listed order, from `strings.js` through `page.js`. It escapes the inline script and checks that it parses as ES2015.

## Commands

Use Node.js and npm meeting the minimum versions in [package.json](package.json). `npm test` also needs IPv4 and IPv6 loopback. Start at the repository root.

```sh
cd streaming/mjpeg/tools/web-client
npm ci
```

Run the remaining commands in this directory. After editing the sources, regenerate the Android asset.

```sh
npm run build
```

Check that the asset is current without changing it, then run the tests.

```sh
npm run check
npm test
```

`npm test` runs the [preview server tests](preview/server.test.cjs), [build tests](preview/viewer-build.test.cjs) and [viewer tests](test). The viewer tests exercise the authored scripts, including the [`page.js` wiring](test/page.test.cjs), in a Node `vm` with mock timers and browser doubles. `npm test` doesn't check whether the Android asset is current. Use `npm run check` for that.

The [local MJPEG tests](../../internal/testing.md#run-local-tests) cover how Android serves the page. For real browser behavior, follow [Browser checks](#browser-checks).

## Preview

After `npm ci`, run `npm start` in `streaming/mjpeg/tools/web-client`. Open the preview panel at `http://127.0.0.1:8765/`. **Open viewer** opens `/viewer`, a page built in memory from the current sources. To choose another port and stop watching sources, use `npm start -- --port 8877 --no-watch`.

With watching enabled, edits rebuild the viewer in memory and leave the Android asset unchanged. Select **Reload viewer** or refresh the standalone tab to apply a rebuild. If a build fails, open **Diagnostics** in the panel. The last successful page stays available. Until the first successful build, `/viewer` returns `503`. Restart the server after editing `build.cjs`.

All tabs share one virtual device, with its settings and credentials. Loading the panel page resets that device to its defaults for every tab and disconnects open viewers. The preview doesn't reproduce Android capture, Ktor or CIO, or real network permissions.

The preview uses PIN `123456` and a shared 20-second block after five wrong entries. Its retained image is a fixture. Check per-IP limiting and actual last-frame retention on Android.

The preview accepts titles up to 16,384 UTF-16 code units for layout checks. The [Android editor](../../internal/settings.md#validation) limits names to one line and 64 units.

## Browser checks

Use the standalone `/viewer` in a real browser to check image decoding, reconnection, cookie handling, keyboard focus and screen reader announcements, touch controls, fullscreen and picture in picture. Check layout, reduced motion and native user activation on the browsers you support. The preview simulates the server. To check the complete integration, [use the packaged app in a browser](../../internal/testing.md#check-the-packaged-app-in-a-browser).

Switching to or from **PIN required** or **PIN blocked** in the panel reloads the embedded viewer after a successful change. Use the standalone page to observe how an existing connection reacts.

## Browser compatibility

The compatibility targets are Chrome 81, Firefox 68, Safari 12.1 and iOS 12.2. This target comes from source review and compatibility data, not from runs in those browsers, and older browsers aren't a goal. The ES2015 parse proves syntax only. New code should stay within the target or detect the feature first.
