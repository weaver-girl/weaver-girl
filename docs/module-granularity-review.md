# Module Granularity Review

Status: reviewed 2026-11-29. This records the measurement behind the current
module split, and what was deliberately **not** split.

## Question

Is the Maven module split right, and should `weaver-girl-api` or
`weaver-girl-core` be split further?

## Measured shape

| Module | Classes | Lines | Depends on (engine modules only) |
|---|---:|---:|---|
| `weaver-girl-annotation` | 61 | 2,710 | — |
| `weaver-girl-api` | 151 | 23,315 | annotation |
| `weaver-girl-annotation-runtime` | 3 | 3,758 | api, annotation |
| `weaver-girl-core` | 89 | 22,081 | api, annotation-runtime |
| `weaver-girl-bridge-*` | 2 each | <200 | api |
| `weaver-girl-testkit` | 2 | 555 | api, core |
| `weaver-girl-agent` | 2 | 708 | core, annotation-runtime, bridges, runtime-*, plugin-* (all `provided`) |
| `weaver-girl-plugins/*` | 1–3 each | 100–550 | api only |
| `weaver-girl-runtime-plugins/*` | 1–5 each | 50–2,300 | core, api |

The dependency graph is acyclic and every arrow points toward `api`:
`annotation ← api ← (plugins, bridges, runtime-plugins) ← core ← agent`. That is
the property the split is for, and it holds.

## Findings

- **`weaver-girl-api` should not be split.** Its 23 sub-packages (600–3,400
  lines each) are the SDK surface a plugin codes against. Every one of them
  (except `circuit`, which core and the Prometheus plugin read) is imported
  directly by shipped plugins — `plugin` alone is imported by
  every one of the 127 plugin modules. Splitting would force 127 plugin modules to add dependencies for no
  isolation benefit, because plugins already depend on the whole api jar anyway.
- **`weaver-girl-core` should not be split.** Its sub-packages are
  interdependent in one direction (e.g. `exporter ← trace ← graceful ← sampling`),
  and every package has at least one consumer outside itself. There is no
  self-contained slice worth a module.
- **`weaver-girl-annotation-runtime` is a correct split even though it is small.**
  It separates the reflective `@WeaveClass` loader (which depends only on api +
  annotation, never on the engine) from core, so the annotation-driven mode can
  ship and be tested without the bytecode engine.

## Fixes made in this pass

- **JPMS split package removed.** `AnnotationPluginLoader` /
  `AnnotatedClassScanner` lived in `weaver-girl.core.plugin` / `core.scanner`
  while belonging to `annotation-runtime`, and both `module-info` files exported
  `com...core.plugin`. They moved to
  `com.github.cc11001100.weavergirl.annotation.runtime.{loader,scanner}`.
- **Dead subsystem removed.** `weaver-girl.core.health` (4 classes) had no
  consumer outside its own package; the shipped health signal is
  `api.observability.HealthChecks`. Deleted with its 31-test self-contained suite.

## Nested module hierarchy (added 2026-11-29)

The 126 instrumentation plugins were a flat list under one `weaver-girl-plugins`
aggregator. They are now grouped into ten family aggregator POMs
(`spring`, `jdbc`, `redis`, `http`, `web`, `messaging`, `nosql`, `cloud`,
`scheduling`, `observability`), each `packaging=pom`, parented on
`weaver-girl-plugins`, listing its plugins as modules -- a third level of the
Maven tree.

Why this is navigation only, and why it does not touch isolation:

- **Artifacts are unchanged.** Every plugin is still its own jar with the same
  `artifactId`, inherits the single shade execution from `weaver-girl-plugins`,
  and is copied flat into `plugins/` by the agent. Verified: a full
  `install` + `agent package` still produces 140 plugin/capability jars, and a
  family-relative build (`-pl weaver-girl-plugins/weaver-girl-plugins-spring/...`)
  shades once and ships the same jar.
- **Class isolation is unchanged, because it never came from the Maven tree.**
  It comes from per-jar `PluginClassLoader` instances (each plugin jar its own
  child-first loader, seeing only `api`/`annotation`/JDK from the parent) and
  from `AgentClassLoader` isolating the agent body. Nesting POMs moves nothing
  on a class path.

## Not changed, and why

- The 13 classes in the `core` root package (5 `*Advice`, `WeaverGirl`,
  `InterceptorHolder`, `AgentInstrumentation`, …) are left where they are.
  Moving the `*Advice` classes changes their binary names, and ByteBuddy inlines
  them into application packages with a parent-first visibility contract; a
  package move is a real regression risk for no module-level gain (they stay in
  core either way).
- The 127 one-plugin-per-module layout is deliberate: each plugin can ship
  independently and compile without the library it instruments.

## JPMS descriptors and what actually loads modules (2026-11-29)

Two facts checked against the packaged artifacts, not the build scripts:

- **The agent is not a named module and must not claim to be.** Shading core used to copy
  `META-INF/versions/9/module-info.class` (module `weaver-girl.core`) into the agent fat jar, so the
  jar advertised a module name while containing the whole engine. The shade filter now drops
  `module-info.class` (root and `META-INF/versions/**`) from the fat jar. The jar is loaded through
  `-javaagent` on the class path (the unnamed module), which is the only supported launch.
- **Each plugin jar is a real named module too, and that was broken.** The plugin `module-info.java`
  declared `requires org.slf4j`, but the shade step relocates SLF4J into
  `com.github.cc11001100.weavergirl.shade.org.slf4j` inside the plugin jar, so on the module path
  `org.slf4j` does not exist and resolution failed with
  `FindException: Module org.slf4j not found`. The descriptor is only consulted when a jar is on
  the module path (the agent loads plugins through a `URLClassLoader`, which ignores it), so the
  class-path launch never noticed. The 126 plugin descriptors no longer `requires org.slf4j` (the
  relocated SLF4J is a package inside the jar, not a module); `weaver-girl-bridge-micrometer` keeps
  `requires org.slf4j` because it does **not** shade and genuinely depends on the external module.

Verified: all 126 plugin jars now **resolve** on a module path
(`java --module-path <jar>:<api> --add-modules <module> --list-modules`), and the class-path
attach smoke still passes on JDK 11 and 17. Plugin discovery stays a `ServiceLoader` over the
class path; the descriptor is for consumers who place plugins on the module path, not for the
agent itself.

**Resolved.** Earlier the plugin descriptor could only *resolve*, not run: `ServiceLoader` found
`JdbcPlugin` on the module path but instantiating it hit
`NoClassDefFoundError: ...shade.org.slf4j.LoggerFactory`. The cause was not a shade bug but a
JPMS rule: a multi-release jar whose descriptor is under `META-INF/versions/9` has a package set equal to the *versioned* classes only — and the plugin jar's descriptor was never its own, it was slf4j-api's `module-info.class` dragged in by the shade `artifactSet`. So the jar root's real classes (the plugin and the relocated SLF4J) fell outside the module and could not load.

The fix is to stop shipping a descriptor in a jar that is a class-path capability jar: both shade
configurations (the plugin aggregator and the runtime-plugin aggregator) now filter out
`module-info.class` at the root and under `META-INF/versions/**`. A capability jar is then a plain
class-path jar with a single identity — the one its `PluginClassLoader` gives it — and it still
resolves as an **automatic** module if a consumer puts it on a module path. Verified: all 140
capability jars carry no descriptor, each resolves as an automatic module, and a plugin jar now loads
and instantiates on both the class path (the agent's path) and a module path.

The library modules (`api`, `core`, `annotation`, `annotation-runtime`, the two bridges) keep their
descriptors: they are not shaded, so a named module there is real and useful to a consumer on the
module path.

Open gap found during the module review (not fixed here)

`weaver-girl-runtime-prometheus` ships two metric-reporting paths:

- `PrometheusExporter` — the HTTP `/metrics` pull endpoint, used by `PrometheusPlugin`.
- `MetricReporter` + `MetricFormatter` + `runtime.metrics.MetricSnapshot` — a periodic
  text/JSON/log push reporter (LOOP-TODO P77), with 30 unit tests, **instantiated only by its
  tests**: no production code constructs a `MetricReporter`, and `PrometheusPlugin` does not wire
  it. The feature is implemented but unreachable.

This is a feature-wiring gap, not a module-split problem: the classes are in the right module and
compile cleanly; nothing turns them on. It is recorded here rather than fixed, because the fix is
a product decision (expose a `metricReportIntervalMs` key and start a reporter, or delete the
unused path), not a packaging one.

