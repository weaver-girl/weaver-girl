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
