# Capture Engine

## SDK changes

1. Keep this standalone Android SDK independent of app and streaming modules. Design for Kotlin only. Do not add Java-specific conveniences or Java compatibility guarantees.
2. Before editing, consult relevant guides through the [SDK overview](README.md) and [maintainer index](internal/README.md). Respect the [host](docs/usage.md), [settings](docs/settings.md) and [RGBA sink](docs/encoder-plugin.md) contracts outside approved changes. Explain how proposed breaking changes affect hosts and sink authors.
3. Prefer the simplest correct design with clear ownership and encapsulation. Trace affected work across threads through cancellation, failure and cleanup. Distinguish logical shutdown from resource release.
4. Preserve optimizations by default. Consider per-frame allocations, copies, dispatch, target reuse and readback. Separate estimates from measurements.
5. Verify external requirements against official Android, Khronos, Kotlin and tool documentation. Read versions from the build. Get user approval for dependency changes, including upgrades.

## Documentation

1. Investigate conflicts among guides, KDoc, comments, code and tests. Explain what needs correction and why. Obtain user approval before changing what Markdown or KDoc states unless already authorized.
2. Prioritize clarity, completeness and accuracy. Make Markdown easy to navigate and read on GitHub, including on narrow screens. Avoid length quotas. Give each rule a primary home. Repeat what readers need locally.
3. Keep the README and public guides usable without internal material. Explain integration, sink obligations and essential architecture.
4. In `internal/`, explain requirements, invariants, verification and the reasons for decisions across components. Link directly to evidence without verification IDs.
5. Cover guarantees, limits, failures and caller obligations in public KDoc. Use internal KDoc selectively for responsibilities and constraints. Explain local decisions, races and platform quirks inline. Keep KDoc and comments self-contained and grounded in source. Avoid signature paraphrases. Kotlin symbol links are fine. Keep repository Markdown links out of source.

## Verification

1. Update affected documentation and evidence when behavior, design or checks change. For Markdown alone, inspect changed claims, examples, links, anchors and layout. Skip builds and test suites unless requested or needed to verify a specific claim.
2. Choose the smallest [check](internal/07-testing.md) that addresses the risk. Check external API compilation claims with a [separate Kotlin consumer](internal/README.md#check-the-public-api). For device runs, follow precautions and verify restoration. Use [image oracles](internal/08-image-oracles.md) for pixel accuracy and freshness.
3. Update or add coverage for affected behavior. Report unresolved gaps. For a confirmed bug fix, inspect related tests first. Prefer fixing, refactoring or strengthening an existing test when it can clearly expose the regression and preserve prior checks. Improving an existing test needs no separate approval.
4. Add a new regression test only for a distinct gap that existing tests cannot reasonably cover. Explain the gap and obtain user agreement before adding the test unless already approved.
5. Follow the [contract-test rules](internal/07-testing.md#contract-test-rules) for observable outcomes, isolation and deterministic scheduling. Make scenarios and expectations clear. Justify overlapping coverage. Prefer simple fixtures, real objects and fakes. Mock when simpler. Follow current testing guidance and use the latest stable test libraries and tools for approved changes.
6. Distinguish specified behavior, source inspection, compilation and executed results. Report skipped or blocked checks.
