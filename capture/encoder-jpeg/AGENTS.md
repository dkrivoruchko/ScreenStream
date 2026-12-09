# JPEG Encoder

## SDK changes

1. Keep the encoder usable with Capture Engine independently of the app and streaming modules. Design public APIs for Kotlin only. Do not add Java-specific conveniences or compatibility guarantees.
2. Consult the [SDK overview](README.md), [usage guide](docs/usage.md) and [maintainer index](internal/README.md) before changing behavior. Explain how proposed API changes affect callers.
3. Prefer the simplest correct design with clear ownership. Preserve optimizations by default. Consider per-frame allocations, copies, buffer reuse, encoding time and delivery latency. Separate estimates from measurements.
4. Verify platform and tool requirements against official documentation. Read versions from the module build and root settings. Obtain approval for dependency changes, including upgrades.

## Engine integration

1. Use the engine’s public [RGBA sink contract](../engine/docs/encoder-plugin.md). Keep JPEG independent of engine internals and test fixtures.
2. Trace each buffer from preparation and lending through submission or discard. Check backpressure, deferred completion and safe reuse across reconfiguration, failure and shutdown.
3. Keep JPEG bytes paired with the capture metadata and encoding options that produced them. Check cache validity and [borrowed frame lifetime](internal/02-output/03-delivery.md#borrowed-frame-lifetime) when consumers change.
4. Trace callbacks across threads. Distinguish stopping capture, completing outstanding encoding, unregistering a consumer and releasing storage.

## Native implementation

1. Keep Kotlin declarations, JNI registration, C++ data layouts, error reporting and packaging consistent with the [native ABI](internal/02-output/02-native-abi.md).
2. Validate dimensions, byte counts and buffer bounds before native access. Track ownership of native allocations, direct buffers and JNI references through partial failure and cleanup.
3. Check [backend selection and fallback](internal/02-output/01-encoding.md#backend-selection-and-fallback) when native support is unavailable or encoding fails. Never publish partial output.

## Documentation

1. Investigate discrepancies among guides, KDoc, comments, code and tests. Explain what needs correction and why. Obtain user approval before changing what Markdown or KDoc states unless already authorized.
2. Give each rule one primary home. Keep public guides usable without internal material. Explain integration, frame ownership and caller obligations. Reserve internal guides for invariants, design rationale and verification. Repeat only what readers need locally.
3. Make public KDoc self-contained. Cover guarantees, limits and failures. Use internal KDoc selectively and explain non-obvious decisions, races and platform constraints near the code. Avoid restating signatures. Kotlin symbol links are fine. Keep repository Markdown links out of source.

## Verification

1. Update affected documentation and evidence. For Markdown alone, check claims, examples, links, anchors and layout. Run builds or tests only when requested or needed to verify a claim.
2. Choose the smallest [check](internal/03-testing/01-testing.md) that covers the risk. Test observable outcomes with deterministic scheduling, isolated fixtures and simple fakes. Justify duplicate coverage.
3. For bug fixes, strengthen existing tests when they can expose the regression and preserve prior coverage. Explain any distinct gap and obtain user agreement before adding a new regression test unless already approved.
4. For native changes, run `testHostNative` with ASan and UBSan. Verify affected [Android artifacts](internal/03-testing/01-testing.md#native-artifact-evidence) separately, including ABI packaging, JNI loading and shrinking where relevant.
5. Use the [image oracles](internal/03-testing/03-image-test-oracles.md) for decoded pixels and frame freshness. Report the backend and ABI actually exercised. Distinguish inspection, compilation and executed checks. Report skipped checks and unresolved gaps.
