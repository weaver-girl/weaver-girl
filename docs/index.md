# Documentation index

All 60 documents under `docs/` (plus this index), grouped by the question each one answers.
The four groups are the four kinds of reader:

- **[Using it](#using-it)** — an application team that runs the agent and wants to configure,
  troubleshoot, or understand what it intercepts.
- **[Building on it](#building-on-it)** — a product team writing its own plugin (an APM agent, an
  IAST scanner) against `weaver-girl-api`.
- **[Operating it](#operating-it)** — whoever runs it in production: deployment, monitoring,
  releases, and the supply chain behind them.
- **[Decisions and history](#decisions-and-history)** — why the project is shaped the way it is,
  audits that were run, assessments that were made, and the process documents that drove the work.
  Read these to understand a choice, not to use the product.

Start with [`positioning.md`](positioning.md) if you have never seen the project: it says what
weaver-girl is and, just as usefully, what it is not.

## Using it

| Document | What it covers |
|---|---|
| [`positioning.md`](positioning.md) | What this project is, and what it is not — the base, not the product |
| [`ARCHITECTURE.md`](ARCHITECTURE.md) | Module layout, hook pipeline, plugin lifecycle, and the class-loader boundaries |
| [`yaml-config-reference.md`](yaml-config-reference.md) | Every configuration key the agent reads, with defaults and valid values |
| [`compatibility-matrix.md`](compatibility-matrix.md) | Which libraries each of the 126 plugins covers, and how far each is tested |
| [`plugin-catalogue.md`](plugin-catalogue.md) | Every plugin (143 of them) with its module, pinned version, instrumented libraries, configuration keys and evidence level — generated from the sources and checked against the packaged jars |
| [`troubleshooting.md`](troubleshooting.md) | A hook that does not fire, an agent that does not start, a plugin that fails to load |
| [`versioning-and-compatibility.md`](versioning-and-compatibility.md) | Version scheme, supported JDKs, and what a 1.x upgrade may change |
| [`supply-chain.md`](supply-chain.md) | What a release contains: SBOM, reproducible jars, wrapper pin, NOTICE |
| [`notifications.md`](notifications.md) | Build and repository events delivered to the Feishu group bot |
| [`examples/`](examples/) | Runnable example plugins: audit log, custom metric, custom observability, stack helpers |
| [`benchmarks/baseline-v1.md`](benchmarks/baseline-v1.md) | The measured per-hook overhead of v1, and how the numbers were taken |
| [`benchmarks/virtual-threads.md`](benchmarks/virtual-threads.md) | 100,000 short-lived virtual threads measured on JDK 21: per-task cost, per-thread state, no leak |

## Building on it

| Document | What it covers |
|---|---|
| [`plugin-developer-guide.md`](plugin-developer-guide.md) | Writing a plugin: SPI discovery, descriptor, hook registration, config, and teardown |
| [`extension-point-guide.md`](extension-point-guide.md) | The observability extension points a plugin can plug into (exporters, metrics, topology) |
| [`context-propagation-guide.md`](context-propagation-guide.md) | Carrying context across threads and async boundaries with the `ContextPropagator` SPI |
| [`pointcut-capability-matrix.md`](pointcut-capability-matrix.md) | Which pointcut expressions the matcher supports, and which are approximations |
| [`pointcut-preview.md`](pointcut-preview.md) | Asking "which classes would this expression weave?" without loading them (API + `/pointcuts/preview`) |
| [`hook-capability-vs-jvm-sandbox.md`](hook-capability-vs-jvm-sandbox.md) | The same matrix against jvm-sandbox: where this base reaches further, where it does not |
| [`late-loaded-class-matchers.md`](late-loaded-class-matchers.md) | How `bySuperClass`/`byInterface` decide on the definition path for late-loaded classes |
| [`string-reentry-chains.md`](string-reentry-chains.md) | How one logical string edit maps to one write and one propagation edge |
| [`jit-deopt-explained.md`](jit-deopt-explained.md) | Why installing a hook can deoptimise a hot method, and how the weaver avoids it |
| [`jit-regression.md`](jit-regression.md) | The full design record of the deopt-free weaving approach |
| [`jit-deopt-attach-scenario.md`](jit-deopt-attach-scenario.md) | The concrete scenario: attaching and swapping hooks on a running, hot JVM |
| [`taint-iast-capability-audit.md`](taint-iast-capability-audit.md) | What the taint engine covers, and the gaps an IAST product still has to fill |
| [`iast-base-capabilities.md`](iast-base-capabilities.md) | The hook capabilities the base offers an IAST product, summary form |
| [`jdk8-compatibility-review.md`](jdk8-compatibility-review.md) | How the code stays runnable on JDK 8 while building on newer JDKs |
| [`api-compatibility-enforcement.md`](api-compatibility-enforcement.md) | The japicmp baseline that fails the build on a binary-incompatible API change |
| [`otel-collector-example.yaml`](otel-collector-example.yaml) | A working OpenTelemetry Collector configuration for the OTLP exporter |

## Operating it

| Document | What it covers |
|---|---|
| [`runbook.md`](runbook.md) | Deploying the agent, validating a rollout, and what to do when a target misbehaves |
| [`observability.md`](observability.md) | Metrics, logs, JMX, and the health-check surface the agent exposes |
| [`plugin-health-check-implementation.md`](plugin-health-check-implementation.md) | How plugin health and per-hook cost are measured and reported |
| [`publishing.md`](publishing.md) | Publishing the artifacts (JitPack, GitHub Packages, Central), and verifying signatures |
| [`publishing-to-central-tutorial.md`](publishing-to-central-tutorial.md) | Maven Central step by step, for the first release and every one after |
| [`release-signing-key.asc`](release-signing-key.asc) | The public key releases are signed with |
| [`repository-layout-decision.md`](repository-layout-decision.md) | Why the repository is laid out the way it is, and what that means for consumers |

## Decisions and history

Read these for the reasoning behind the shape of the project. The assessments are dated on
purpose: each one measures the tree as it stood that day, and the newest one supersedes the older.

### Assessments

| Document | What it covers |
|---|---|
| [`maturity-assessment-2026-12-26.md`](maturity-assessment-2026-12-26.md) | **The current assessment.** Five dimensions, each score backed by a reproducible command |
| [`maturity-assessment-2026-12-02.md`](maturity-assessment-2026-12-02.md) | The previous assessment. Kept for comparison; several of its P0/P1/P2 items are now done |
| [`release-assessment-2026-11-19.md`](release-assessment-2026-11-19.md) | Release readiness before v1.0.0 |
| [`code-quality-baseline.md`](code-quality-baseline.md) | The quality-gate baseline: SpotBugs, Checkstyle, JaCoCo thresholds, and why each exists |
| [`hook-capability-gap-review-2026-12-22.md`](hook-capability-gap-review-2026-12-22.md) | What the base still lacks as of 2026-12-22 |

### Design decisions

| Document | What it covers |
|---|---|
| [`ant-aspect-base-decision.md`](ant-aspect-base-decision.md) | Choosing a bytecode weaver over an aspect framework as the base |
| [`agent-repository-decision.md`](agent-repository-decision.md) | Where the agent repository lives and why |
| [`module-granularity-review.md`](module-granularity-review.md) | How the reactor's modules were cut, and the alternatives rejected |
| [`plugin-architecture-audit.md`](plugin-architecture-audit.md) | An audit of the plugin architecture against reference agents |
| [`isolation-lessons-from-reference-agents.md`](isolation-lessons-from-reference-agents.md) | Class-loader isolation lessons taken from SkyWalking, OTel, and jvm-sandbox |
| [`classloader-architecture.md`](classloader-architecture.md) | The child-first loader model and the advice-bridge invariant it preserves |
| [`hook-framework-classic-problems.md`](hook-framework-classic-problems.md) | The canonical hook-framework problems, and how far each is solved here |
| [`context-propagation-review.md`](context-propagation-review.md) | A review of the context-propagation mechanism and its failure modes |
| [`extension-point-improvement-plan.md`](extension-point-improvement-plan.md) | The plan that produced the extension points, kept as the design record |
| [`hook-skills-repository-proposal.md`](hook-skills-repository-proposal.md) | The case for a separate skills repository for plugin authors |
| [`first-release-readiness.md`](first-release-readiness.md) | The 2026-10-29 readiness review (superseded by the later assessments) |

### Process and archive

These tracked the work as it happened. They are kept for the record, not maintained as current
documentation: [`TODO.md`](TODO.md) is the live roadmap, and the rest are historical.

| Document | What it covers |
|---|---|
| [`TODO.md`](TODO.md) | The live roadmap and current repository statistics |
| [`LOOP-TODO.md`](LOOP-TODO.md) | The 2026-06 capability backlog, archived |
| [`superpowers/TODO.md`](superpowers/TODO.md) | An earlier backlog, archived |
| [`superpowers/plans/2026-05-31-java-agent-framework.md`](superpowers/plans/2026-05-31-java-agent-framework.md) | The original framework implementation plan |
| [`superpowers/plans/2026-06-01-core-capability-fix.md`](superpowers/plans/2026-06-01-core-capability-fix.md) | P0 defect remediation |
| [`superpowers/plans/2026-06-04-framework-generality-extensibility.md`](superpowers/plans/2026-06-04-framework-generality-extensibility.md) | Generality and aspect extensibility |
| [`superpowers/plans/2026-06-06-generality-deep-improvement.md`](superpowers/plans/2026-06-06-generality-deep-improvement.md) | Deepening generality of the aspect weaver |
| [`superpowers/plans/2026-06-08-deep-extensibility-compatibility.md`](superpowers/plans/2026-06-08-deep-extensibility-compatibility.md) | Dependency extensibility and compatibility |
| [`superpowers/plans/2026-06-11-critical-bugfixes-architecture-hardening.md`](superpowers/plans/2026-06-11-critical-bugfixes-architecture-hardening.md) | Critical fixes and architecture hardening |
| [`superpowers/plans/2026-06-11-phase3-observability-completion.md`](superpowers/plans/2026-06-11-phase3-observability-completion.md) | Phase 3 observability completion |
| [`superpowers/plans/2026-06-12-annotation-enhancement.md`](superpowers/plans/2026-06-12-annotation-enhancement.md) | Annotation system enhancement |
| [`superpowers/plans/2026-06-15-apm-iast-hook-base-release-readiness.md`](superpowers/plans/2026-06-15-apm-iast-hook-base-release-readiness.md) | APM/IAST hook-base release readiness |
| [`superpowers/plans/2026-07-14-context-propagator-spi.md`](superpowers/plans/2026-07-14-context-propagator-spi.md) | The ContextPropagator SPI and span bridging |
| [`superpowers/plans/2026-07-19-hook-propagation-enhancement.md`](superpowers/plans/2026-07-19-hook-propagation-enhancement.md) | Hook propagation system completion |
