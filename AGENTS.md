# Repository Guidelines

## Project Map
ScreenStream has Local (MJPEG, video only), Global (WebRTC), and RTSP modes. RTSP server mode serves the stream from the device. RTSP client mode publishes to an external media server. The `FDroid` and `PlayStore` flavors both include MJPEG and RTSP. Ads and WebRTC are exclusive to `PlayStore`.

- `app`: Compose shell, DI, and flavor integration.
- `shared` provides shared logging, QR code, and settings utilities.
- `analytics` defines streaming analytics events and tracks sessions.
- `streaming/core`: module lifecycle, capture consent, permissions, and notifications.
- `streaming/mjpeg`, `streaming/rtsp`, `streaming/webrtc`: mode implementations.
- `streaming/webrtc-runtime`: vendored Java/JNI runtime; follow its [README](streaming/webrtc-runtime/README.md) before modifying it.
- `capture/engine`: standalone Capture Engine for transformed screen frames.
- `capture/encoder-jpeg`: JPEG capture composition, encoding, and delivery. Both libraries have their own `AGENTS.md`.

## Change Approval

- Get explicit user approval for production code changes, including public API changes and test seams. A direct request authorizes the changes it specifies.
- Before changing logging, get explicit approval for the exact call site, trigger, level, message, fields, frequency, and purpose. An audit or high-level plan alone does not authorize logging edits.
- Before changing dependencies, frameworks, or test configuration, consult current official guidance and present the rationale. Temporary test configuration changes require explicit approval. Use the latest stable version for new dependencies unless the user chooses otherwise.

## Sources & Verification

- Read relevant module documentation before changing behavior: [Core](streaming/core/internal/README.md), [MJPEG](streaming/mjpeg/internal/README.md), [Capture Engine](capture/engine/internal/README.md) and [JPEG encoder](capture/encoder-jpeg/internal/README.md). Update the owning documentation when behavior changes; investigate conflicts rather than silently rewriting a promised contract.
- Use the [adaptive layout contract](docs/adaptive-layout.md) when changing adaptive UI behavior.
- Build files own SDK, dependency, and toolchain versions: root/module `build.gradle.kts`, `gradle/libs.versions.toml`, and `gradle/gradle-daemon-jvm.properties`. Do not confuse the Gradle/test JVM with the Kotlin compilation toolchain.
- Build from the repository root: `./gradlew :app:assembleFDroidDebug` or `./gradlew :app:assemblePlayStoreDebug`.
- Run focused checks using the affected module's testing guide when available. Use `./gradlew :shared:testDebugUnitTest` for the shared module's unit tests. Distinguish compilation, executed tests, and device verification, and report skipped or blocked checks.
- Update or add coverage for affected behavior in modules with existing suites. Get separate user approval for any exception to the rule against introducing tests or test infrastructure in modules without tests. Keep tests and their documentation in the owning module, with no dependencies on other modules' tests.
- Follow official Kotlin style and existing formatting; keep public Kotlin APIs explicit and well typed.
- MJPEG's viewer asset is generated: edit and verify its [web-client sources](streaming/mjpeg/tools/web-client/README.md), then regenerate and commit the asset with them.

## Localization

- Android strings live in `app`, `streaming/core`, and the three mode modules. Avoid hardcoded UI text.
- For each locale, preserve the order and grouping of translatable keys in the module's English `values/strings.xml` and keep formatting placeholders such as `%1$s` intact.
- Use compact AOSP-style UI terms; prefer “stream”/“device”. Use standard loanwords where appropriate.

## F-Droid Listing

- When an app or documentation change affects an F-Droid listing claim, update the affected English descriptions and their translations in the same change. Follow the [F-Droid listing guide](fastlane/README.md).

## Configuration & Tools

- Keep `local.properties` uncommitted. Never hardcode credentials or use `debug-key.jks` for release signing.
- For crashes/ANRs, fetch relevant Firebase Crashlytics issues and details when its MCP tools are available. Otherwise state the limitation and use available stack traces, logs, or reproduction evidence.
- Prefer Android CLI for Android tasks, Android Studio MCP for IDE integration, and terminal/Gradle for unsupported operations, verification, or debugging.
- Use a connected physical Android device when available. Ask before launching an emulator unless already authorized.
