# Repository Guidelines

## Approval

Change dependencies, frameworks, test configuration or production code (including public APIs) only as explicitly requested or approved by the user.

## Project map

### Build flavors
- `FDroid` and `PlayStore` — Local (MJPEG), RTSP and VNC.
- `PlayStore` only — Global (WebRTC) and ads.

### App and libraries
- `app` — Compose UI, dependency injection and flavor integration.
- `shared` — logging, QR codes and settings utilities.
- `analytics` — streaming events and session tracking.
- [`verifier`](verifier/internal/README.md) — Verification Tokens and proofs (PlayStore only).

### Streaming
- `streaming/core` — module lifecycle, capture consent, permissions, notifications and network addresses.
- Modes — `streaming/mjpeg` (Local), `streaming/rtsp`, `streaming/vnc`, `streaming/webrtc` (Global).
- `streaming/webrtc-runtime` — vendored Java/JNI runtime. Follow its [README](streaming/webrtc-runtime/README.md) before editing.

### Capture and encoding
- `capture/engine` — standalone SDK for screen capture and frame transforms.
- `capture/encoder-jpeg` — JPEG encoding and delivery.
- `capture/encoder-vnc` — RFB framebuffer updates.

Keep capture modules independent of app and streaming modules.
Design public APIs for Kotlin only. Use only public APIs across module boundaries.

## Module docs
- Before changing behavior, read the module's `internal/README.md` if present and follow relevant links.
- Update docs with behavior changes. Investigate conflicts before revising documented contracts.
- Keep public guides and KDoc self-contained, covering guarantees, limits, failures and caller obligations.

## Implementation
- Kotlin — follow official style and local formatting. Keep public APIs explicit and well typed.
- Follow the [adaptive UI contract](docs/adaptive-layout.md).
- Edit the [MJPEG web client](streaming/mjpeg/tools/web-client/README.md), regenerate the viewer asset, verify both and include both in one change.

## Build
- Read SDK, dependency and toolchain versions from root and module `build.gradle.kts`, `gradle/libs.versions.toml` and `gradle/gradle-daemon-jvm.properties`.
- Distinguish the Gradle daemon JVM, test JVMs and Kotlin toolchain.

## Tests
- For ScreenStream release tests or named APP, MJPEG or VNC case IDs, use `$screenstream-release-tests`.
- Unless the user explicitly requests new tests, ask for approval and wait for it before adding any, including cases in existing suites.
- In modules without tests, get separate user approval before adding test infrastructure.
- Keep tests and their docs in their module, independent of other modules' tests.
- Never test logging. Check behavior without asserting log calls, messages or delivery to services like Crashlytics.

## Verification

For Markdown-only changes, check affected claims, examples, links, anchors and layout. Skip builds and tests unless requested or needed to verify a claim.
Run focused checks using the module's test guide if available. Run applicable commands from the repository root.

| Task | Command |
|---|---|
| F-Droid debug | `./gradlew :app:assembleFDroidDebug` |
| Play Store debug | `./gradlew :app:assemblePlayStoreDebug` |
| Shared unit tests | `./gradlew :shared:testDebugUnitTest` |

Report compilation, tests run and device checks separately. Note skipped or blocked checks.

## Resources and localization
- Each mode owns its resources. Duplicate as needed. Never reference another mode's resources.
- Android strings belong in `app`, `streaming/core` and mode modules. Avoid hardcoded UI text.
- In every locale, preserve translatable key order, grouping and placeholders like `%1$s` from the module's English `values/strings.xml`.
- Use short AOSP-style UI terms. Prefer “stream” and “device”. Use standard loanwords where appropriate.

## F-Droid listing

If app or doc changes affect listing claims, follow the [guide](fastlane/README.md) and update affected English descriptions and translations in the same change.

## Signing and devices
- Never commit `local.properties`, hardcode credentials or sign releases with `debug-key.jks`.
- Use a connected physical Android device if available. Ask before launching an emulator unless already authorized.
