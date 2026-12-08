# ScreenStream Capture Engine internals

The [module README](../README.md) introduces the SDK. [Usage](../docs/usage.md) owns caller behavior and integration. [Encoder plugin contract](../docs/encoder-plugin.md) owns the RGBA handoff contract. [Architecture](../docs/architecture.md) supplies the shared component, ownership, execution, image-flow, and lifecycle model. Read the relevant public section before changing its implementation. These pages extend that foundation with exact algorithms, coordination rules, physical ownership and failure boundaries, and verification methods, without maintaining a second copy of the public contract.

## Find the rule for a change

### Session

| Maintainer task | Read next |
| --- | --- |
| Factory, start admission, startup, configuration or geometry adoption, recovery, Control-turn order, problem mapping, stale results and owner health, exception and cancellation boundaries, or terminal choice | [Session](01-session/01-session.md) |
| What shutdown waits for, the shared shutdown result, or how completion is signaled | [Session retirement](01-session/01-session.md#retirement-and-later-sessions), [Coordination](01-session/02-coordination.md#logical-stop-completion) |
| Dependency direction across owners, lanes, gates, Control ingress and wakes, dispatch, identity and result correlation, Flow publication, diagnostics, or progress limits | [Coordination](01-session/02-coordination.md), [Progress limits](01-session/02-coordination.md#progress-limits) |
| Read bridge, capture cadence, plugin input correlation, and accounting | [Capture production](01-session/03-production.md) |

### Capture

| Maintainer task | Read next |
| --- | --- |
| Projection, virtual display, target attachment and replacement, source-image arrival, rendering and readback, EGL/GLES, or Capture retirement | [Capture](02-capture/01-capture.md) |
| Metrics-source attachment and subscription, built-in display observation, metrics readiness, failure and completion mapping, or subscription close | [Metrics](02-capture/02-metrics.md) |
| Geometry, output size, target eligibility and reuse, sampling, or color arithmetic | [Image pipeline](02-capture/03-image-pipeline.md) |

### Testing

| Maintainer task | Read next |
| --- | --- |
| Choose, run, or inspect checks, arrange a deterministic test, or apply marker and test rules | [Testing](03-testing/01-testing.md) |
| Find a verification obligation or evidence method | [Verification contracts](03-testing/02-verification-contracts.md) |
| Locate the tests contributing to a verification ID | [Traceability markers](03-testing/01-testing.md#traceability-markers) |
| Change or run standalone raw-pixel procedures, fixtures and tolerances | [Raw RGBA oracles](03-testing/03-image-test-oracles.md#raw-rgba-fixture) |

## Keep documentation aligned

The module's Markdown documentation, comprising the module README, Usage, Encoder plugin contract, Architecture, and these internal pages, states the contract and design logic; it, the KDoc, and the implementation are checked against one another. It states every key contract and design decision in its own text without restating code-level detail; a source link is navigation, not a substitute for a stated rule.

Each exact rule has one owning page. Usage owns the caller contract. Architecture supplies the shared design model. Internal pages own the detailed design rules and verification obligations. Other pages explain the dependency they need and link to that owner. Coordination owns how decisions are correlated and published; Session owns when lifecycle decisions and outcomes are selected; Production owns frame and measurement policy; Image pipeline owns the internal geometry, sampling, and color arithmetic; physical-owner pages own the evidence and resources they can settle; the testing pages own verification obligations, evidence methods, and oracles.

Kotlin source describes the implementation. The module `build.gradle.kts` and the root settings it reads own build configuration. Official Android, Khronos EGL/OpenGL ES, and Kotlin coroutine documentation owns external platform rules. Tests provide evidence rather than redefining behavior. Keep specified behavior, source inspection, and executed evidence distinct.

Keep the documentation, KDoc, and implementation aligned in both directions. Investigate and report every disagreement between them, or between documentation pages, instead of silently changing the documentation to fit the code: either the code has a defect and the documented rule stands, or the documentation is wrong, and changing what it states needs the user's agreement unless the approved scope already authorizes that change. When simplifying, keep every contract statement; a rule may move only to its owning page at the same strength. With an implementation change, update the affected owning pages, public and internal, and their verification evidence. Follow the [contract-test rules](03-testing/01-testing.md#contract-test-rules) and use the smallest environment that can observe the affected contract.
