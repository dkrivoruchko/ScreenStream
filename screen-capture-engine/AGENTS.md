# ScreenStream Capture Engine module

These instructions apply under `screen-capture-engine/`.

## Product and public API

- This module is a standalone, embeddable Android screen-to-JPEG SDK. Kotlin consumers are primary. Keep it usable independently of the ScreenStream app and streaming modules.
- Add Java convenience only when it is simple and useful, on a best-effort basis; do not add compatibility promises solely for Java.

## Documentation and authority

- Start with the [internal documentation index](internal/README.md), follow its task-oriented path, and read only the relevant public and internal sections.
- The module's Markdown documentation (README, `docs/`, `internal/`), its KDoc, and its source and build files must agree. Markdown states the contract and design logic, covering every key contract and design decision without restating code-level detail; KDoc documents the code it annotates; source and build files are the implementation.
- Check each form against the others in both directions and align them. Report a clear code bug for a fix; the documentation keeps the intended rule. Otherwise, investigate and report the conflict. Do not silently change documentation to fit the code, and do not drop contract statements when simplifying.
- Get user agreement before changing what the documentation states, Markdown or KDoc, public or internal, unless the approved scope already authorizes the change.
- With an implementation change, update the affected owning documentation and verification evidence.
- Keep KDoc and code comments self-contained and grounded in source behavior. Do not link them to repository Markdown; Kotlin symbol references are allowed. Review KDoc together with the Markdown that covers the same code, and make point fixes rather than bulk rewrites.

## Build and verification

- Take module settings from `build.gradle.kts` and the root `build.gradle.kts` values and `gradle/libs.versions.toml` entries it reads, not from the `app` module. Do not maintain a duplicate version table.
- Use the testing guide's [commands and prerequisites](internal/04-testing/testing.md#commands-and-prerequisites). When creating or changing tests, follow its [contract-test rules](internal/04-testing/testing.md#contract-test-rules) and [traceability-marker rules](internal/04-testing/testing.md#traceability-markers).
- Run the smallest checks that establish the affected behavior; broaden only when the change or a failure justifies it.
- Report what was inspected, assembled, executed, or skipped as distinct evidence, and state whether a physical-device or other runtime check actually ran.
