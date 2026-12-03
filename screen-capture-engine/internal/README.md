# ScreenStream Capture Engine internals

The public [Usage](../docs/usage.md) owns caller behavior and integration; [Architecture](../docs/architecture.md) supplies the shared component, ownership, execution, image-flow, and lifecycle model; the [module README](../README.md) introduces the SDK. Read the relevant public section before changing its implementation. These pages extend that foundation with exact algorithms, coordination rules, physical ownership and failure boundaries, native ABI details, and verification methods, without maintaining a second copy of the public contract.

## Find the rule for a change

### Session

| Maintainer task | Read next |
| --- | --- |
| Factory, start admission, startup, configuration or geometry adoption, recovery, Control-turn order, problem mapping, stale results and owner health, exception and cancellation boundaries, or terminal choice | [Session](01-session/session.md) |
| What shutdown waits for, the shared shutdown result, or how completion is signaled | [Session retirement](01-session/session.md#retirement-and-later-sessions), [Coordination](01-session/coordination.md#logical-stop-completion) |
| Dependency direction across owners, lanes, gates, Control ingress and wakes, dispatch, identity and result correlation, Flow publication, diagnostics, or progress limits | [Coordination](01-session/coordination.md), [Progress limits](01-session/coordination.md#progress-limits) |
| Read bridge, pacing, cache compatibility, output identity, production and delivery drop accounting, or statistics calculation and cadence | [Production](01-session/production.md) |

### Capture

| Maintainer task | Read next |
| --- | --- |
| Projection, virtual display, target attachment and replacement, source-image arrival, rendering and readback, EGL/GLES, or Capture retirement | [Capture](02-capture/capture.md) |
| Metrics-source attachment and subscription, built-in display observation, metrics readiness, failure and completion mapping, or subscription close | [Metrics](02-capture/metrics.md) |
| Geometry, output size, target eligibility and reuse, sampling, or color arithmetic | [Image pipeline](02-capture/image-pipeline.md) |

### Output

| Maintainer task | Read next |
| --- | --- |
| Carrier loans, backend selection or fallback, reconciliation, JPEG transactions, immutable storage, or encoder failure and retirement | [Encoding](03-output/encoding.md) |
| JNI registration, input descriptor, native segment transfer, wire status, invocation evidence, or JNI error classification | [Native ABI](03-output/native-abi.md) |
| Native exports, shrinker rules, or packaging | [Packaging](03-output/native-abi.md#exports-shrinking-and-packaging), [ABI-01](04-testing/verification-contracts.md#abi-01) |
| Module SDK, toolchain, dependencies, or build settings | [Module build configuration](../build.gradle.kts), with the [root build values](../../build.gradle.kts) and [version catalog](../../gradle/libs.versions.toml) it reads |
| Consumer admission or replacement, callback handoff or failure, borrowed frames, or unregister | [Delivery](03-output/delivery.md) |

### Testing

| Maintainer task | Read next |
| --- | --- |
| Choose, run, or inspect checks, arrange a deterministic test, or apply marker and test rules | [Testing](04-testing/testing.md) |
| Find a verification obligation or evidence method | [Verification contracts](04-testing/verification-contracts.md) |
| Locate the tests contributing to a verification ID | [Traceability markers](04-testing/testing.md#traceability-markers) |
| Change or run raw-pixel, JPEG, or real-projection image procedures, fixtures, and tolerances | [Image test oracles](04-testing/image-test-oracles.md) |

## Keep documentation aligned

The module's Markdown documentation, comprising the module README, Usage, Architecture, and these internal pages, states the contract and design logic; it, the KDoc, and the implementation are checked against one another. It states every key contract and design decision in its own text without restating code-level detail; a source link is navigation, not a substitute for a stated rule.

Each exact rule has one owning page. Usage owns the caller contract. Architecture supplies the shared design model. Internal pages own the detailed design rules and verification obligations. Other pages explain the dependency they need and link to that owner. Coordination owns how decisions are correlated and published; Session owns when lifecycle decisions and outcomes are selected; Production owns frame and measurement policy; Image pipeline owns the internal geometry, sampling, and color arithmetic; physical-owner pages own the evidence and resources they can settle; the testing pages own verification obligations, evidence methods, and oracles.

Kotlin/C++ source and build files describe the actual implementation, and the module `build.gradle.kts`, with the root values and version catalog it reads, owns module settings. Official Android, NDK, JNI, Khronos EGL/OpenGL ES, and Kotlin coroutine documentation owns external platform rules. Tests provide evidence rather than redefining behavior. Keep specified behavior, source inspection, and executed evidence distinct.

Keep the documentation, KDoc, and implementation aligned in both directions. Investigate and report every disagreement between them, or between documentation pages, instead of silently changing the documentation to fit the code: either the code has a defect and the documented rule stands, or the documentation is wrong, and changing what it states needs the user's agreement unless the approved scope already authorizes that change. When simplifying, keep every contract statement; a rule may move only to its owning page at the same strength. With an implementation change, update the affected owning pages, public and internal, and their verification evidence. Follow the [contract-test rules](04-testing/testing.md#contract-test-rules) and use the smallest environment that can observe the affected contract.
