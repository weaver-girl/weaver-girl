# ClassLoader Architecture

How weaver-girl loads itself, and the one invariant that must never break.

This matters because weaver-girl is a **Hook base for APM/IAST products**: it is
attached (`-javaagent`) into arbitrary JVMs that already carry their own ByteBuddy,
slf4j, and libraries. The agent must not collide with the host, and — crucially — the
host must never observe a broken agent.

## Topology

```
                        ┌──────────────────────────────────────────────┐
   bootstrap loader ───▶│  JDK classes                                 │
                        │  + advice-bridge helpers injected here by     │
                        │    AgentBuilder.InjectionStrategy (for        │
                        │    bootstrap-loaded instrumented targets)     │
                        └──────────────────────────────────────────────┘
                                              ▲
                                              │ parent
                        ┌──────────────────────────────────────────────┐
   system (app) loader ▶│  host application classes                     │
                        │  + the agent jar (via -javaagent)             │
                        │  + the ADVICE BRIDGE classes (parent-first):   │
                        │    core.InterceptorHolder, core.status.*,     │
                        │    core.sampling.*, core.switches.*,          │
                        │    core.circuit.*, core.management.*,         │
                        │    core.interceptor.*, api.*, relocated slf4j │
                        └──────────────────────────────────────────────┘
                                              ▲
                                              │ parent (system loader)
                        ┌──────────────────────────────────────────────┐
   AgentClassLoader ────▶│  the agent BODY (child-first):               │
   (child-first)         │    WeaverGirl, WeaverTransformer,             │
                        │    PluginLoader, config, metrics, event,      │
                        │    registry, plugins,                         │
                        │    shaded.net.bytebuddy.*  ← ISOLATED         │
                        └──────────────────────────────────────────────┘
```

- **Bootstrap loader** — JDK classes, plus the advice-bridge helpers that
  `AgentBuilder.InjectionStrategy.UsingInstrumentation` injects so that
  *bootstrap-loaded* instrumented targets (rare in practice) can resolve the bridge.
  In practice this path is **not triggered**: the built-in plugins match
  **implementations** via `ClassMatcher.byInterface` (e.g. an app-loaded
  `org.h2.jdbc.JdbcStatement`, not the JDK's own `java.sql.Statement`), so the
  inlined advice always runs on an app/system-loaded target where the parent-first
  bridge resolves correctly. (If a future plugin *does* instrument a bootstrap
  class directly, the injected bridge copy would be a distinct `Class` from the
  system-loaded one `setRegistry` targets — that is the one caveat to revisit.)
- **System (app) loader** — the host app, plus the agent jar (that is how
  `-javaagent` works), plus the **advice-bridge classes** (see below).
- **`AgentClassLoader`** — a child-first `URLClassLoader` (parent = system loader)
  that holds the **agent body**: the orchestration, the transformer, plugins, and
  ByteBuddy. ByteBuddy is shaded (`net.bytebuddy` → `shaded.net.bytebuddy`) and lives
  only here, so the agent's ByteBuddy never collides with a host's own `net.bytebuddy`.

## The advice-bridge invariant (read this before touching core)

ByteBuddy `@Advice` is **inlined**: the advice method's bytecode is copied into each
instrumented target and runs on whatever `ClassLoader` loaded that target. The advice
(`core.InterceptAdvice`) references a small set of "bridge" classes at runtime —
`InterceptorHolder`, `AgentStatus`, `SamplingController`, `MethodInvocationPool`, the
public `api.*` interfaces, and their transitive closure.

> **Invariant:** those bridge references must resolve to the **same `Class` objects**
> that the agent wrote the interceptor registry into. If the advice resolves
> `InterceptorHolder` to a different `Class` than the one `InterceptorHolder.setRegistry`
> wrote to, the advice reads a **null registry** and interception silently stops — every
> endpoint stays green, nothing errors.

This is why `AgentClassLoader` is child-first for the agent body but **parent-first for
the bridge closure**: the bridge resolves on the system loader, exactly as it did before
isolation, and `setRegistry` (called from the isolated `WeaverGirl`) targets that same
system-loaded instance.

### The parent-first set

`AgentClassLoader` delegates these to the parent (system loader) **first**:

- JDK packages (`java.`, `javax.`, `sun.`, `jdk.`, …) and `com.sun.` (the JDK's
  `com.sun.net.httpserver` used by the health/metrics servers).
- The relocated SLF4J facade (`…shade.org.slf4j.`) — used by the bridge, kept on the
  system loader to avoid a split binding. It is namespaced, so it still never clashes
  with the host's `org.slf4j`.
- `com.github.cc11001100.weavergirl.api.` — the public API, referenced by the advice
  **and** by plugins; must be one shared set of `Class` objects across the boundary.
- The advice-bridge packages: `core.interceptor.`, `core.sampling.`, `core.status.`,
  `core.switches.`, `core.circuit.`, `core.management.`
- `core.InterceptorHolder` by FQN — it shares the `core` root package with `WeaverGirl`
  and `InterceptAdvice` (which must stay isolated), so the whole package cannot be
  parent-first.

Everything else — including `core.WeaverGirl`, `core.transformer.*`, `core.plugin.*`,
`core.config.*`, `core.metrics.*`, `core.registry.*` (the `DefaultInterceptorRegistry`
impl), the plugins, and `shaded.net.bytebuddy.*` — is **child-first** (isolated).

### Maintaining the set

The bridge closure must stay **closed**: a parent-first (bridge) class must only
reference other bridge classes, the JDK, the public API, and the relocated slf4j —
**never** an isolated class (a downward reference would throw `ClassNotFoundException`).

If you add a class that the inlined advice (`InterceptAdvice`) references at runtime,
**add it to the parent-first set** in `AgentClassLoader`, or interception will silently
break. The set is verified empirically by the cross-JDK smoke's interception assertion.

## Wiring

`WeaverGirlAgent.premain`/`agentmain` are a thin stub: build the `AgentClassLoader`,
reflectively invoke `init` on the **isolated** copy of `WeaverGirlAgent`, and on any
failure fall back to running `init` directly on the system loader (the agent always
still attaches). The isolated `init` owns all runtime state (health server, registry,
metrics). `/stats` reports `byteBuddyClassLoader` and `agentBodyClassLoader` so isolation
is observable — both should read `AgentClassLoader`.

## What the regression net checks

The cross-JDK smoke (`scripts/cross-jdk-smoke.sh`) and CI
(`.github/workflows/agent-smoke.yml`) attach the packaged jar and assert:

1. `/health`, `/ready`, `/metrics` respond (attach + bootstrap works).
2. `/stats` exposes the live counters (observation plumbing loads).
3. **Interception actually fires** — after driving servlet traffic,
   `weavergirl_operation_duration_ms_count{plugin="servlet"} > 0`. This is the net for
   the advice-bridge invariant: a split-bridge regression makes this assertion fail.
4. **ByteBuddy is isolated** — `/stats` reports `byteBuddyClassLoader=AgentClassLoader`.

A packaging or classloader change that breaks interception will fail (3); one that leaks
ByteBuddy onto the host loader will fail (4).

## Isolation audit (2026-11-29)

What is actually enforced, with the test that pins each property:

| Property | How it holds | Test |
|---|---|---|
| Agent body (transformer, plugin loader, shaded ByteBuddy) never collides with the host | `AgentClassLoader` is child-first for all non-bridge agent classes | `AgentClassLoaderTest.theAgentBodyResolvesChildFirst` |
| The inlined advice sees the registry the isolated engine wrote | API, annotations and the bridge packages are parent-first (one shared Class object) | `AgentClassLoaderTest.theAdviceBridgePackagesResolveParentFirst`, `aParentFirstClassIsTheSameObjectAsTheParents` |
| Two plugins cannot see each other's classes | one `PluginClassLoader` per jar; an unexported class falls through to the parent, never to a sibling | `PluginClassLoaderTest.twoPluginsUnderOneParentDoNotSeeEachOthersClasses` |
| A plugin cannot shadow the agent API / JDK | `PluginClassLoader` loads api, annotation and JDK packages parent-first | `PluginClassLoaderTest`, `AgentClassLoaderTest` |
| No instrumentation plugin compiles against core | enforced at compile time (they depend on api only) | the 126 plugin POMs depend on `weaver-girl-api` only |
| Every parent-first class references only parent-first classes | the parent-first set is closed over its own references | `ParentFirstClosureTest` (whole-set), `AdviceBridgeClosureTest` (advice) |
| A plugin cannot shadow JDK classes (incl. `com.sun.*`, `org.w3c.dom`, `org.xml.sax`) | those JDK packages resolve parent-first in `PluginClassLoader` | `PluginClassLoaderTest.jdkClassesResolveParentFirst` |
| The agent never weaves `java.lang.*` / `java.util.regex.*` | `WeaverTransformer.isNeverRewritten` skips them on install and retransform | `TransformIsolationTest` |

Known, accepted reaches (not vulnerabilities, recorded so a change is visible):

- **A plugin can load the bridge packages through its parent.** `PluginClassLoader`
  falls back to the parent on a miss; in the real agent that parent is the
  `AgentClassLoader`, which resolves `core.status.*`, `core.sampling.*`, etc.
  parent-first. So a plugin *could* touch `AgentStatus` even though none compiled
  against it. This is the same shared-bridge property that makes interception work;
  narrowing it would require refusing bridge packages in `PluginClassLoader`, which
  would also block the intended `runtime-*` capability plugins. Covered by
  `PluginClassLoaderTest.aPluginCanReachTheSharedBridgePackagesThroughTheParent`.
- **A plugin still cannot reach `core.WeaverGirl`, `core.transformer.*`,
  `core.plugin.*`, the plugins' own packages, or shaded ByteBuddy** — those are
  child-first in the agent loader and are not in the plugin jar, so the parent
  miss ends in `ClassNotFoundException`.
- **Every plugin jar is loaded by its own loader, in every deployment.** Earlier
  versions preloaded a directory named with `plugins=<dir>` onto the agent loader
  as well, which loaded each plugin twice (two `init()` calls, two registered
  copies of each interceptor, doubled shutdown work). `WeaverGirlAgent` no longer
  preloads anything; `PluginLoader.loadPluginsFromDirectory` is the only path. Pinned
  by `PluginJarSelectionTest` and reproducible: the range's duplicate-directory
  scenario counts one `Loading plugin:` line per plugin.

## Stress range: N products, same names, same FQNs

`../weaver-girl-isolation-range` (its own repository, `weaver-girl/weaver-girl-isolation-range`) builds
a real JVM fixture and asserts the claims above, so a regression in the loader policy fails the run
instead of going unnoticed. Run it with `scripts/run-range.sh` there, or point
`WEAVER_GIRL_AGENT` at a release jar. It generates and skins (compiles + jars) a handful of products
whose classes deliberately collide:

| Scenario | What it proves |
|---|---|
| two products each shipping `clash.Marker` | each interceptor sees its **own** copy (`plugin-A` vs `plugin-B`), same class loader per plugin, no `ClassCastException` |
| 20 products each vendoring `sharedlib.Thing` with a different version | all 20 load; each logs its own version (`v1`…`v20`); one product's copy never shadows another's |
| two products each carrying their own `twin.Twin`, one exporting it | a plugin that `depends()`/`exports` sees the shared copy; one that does not keeps its private copy and its callbacks never run on the app's or the other product's `twin.Twin` |
| a class-named plugin bundling `weavergirl.core.*` | the jar is **refused** by `PluginVerifier` before any class loads, naming what to remove |
| a plugin declaring a third-party dependency absent from the app | refusal log names the missing class and the fix (`lib/` or bundle/relocate) |
| the shipped plugin directory loaded via an explicit `plugins=<dir>` | each plugin loads once (no double `init`) |

Known reaches the range documents rather than hides:

- **A plugin that vendors an application library can weave that vendor's copy too.** The
  `twin.Twin` scenario shows a vendored copy intercepted as well as the app's own `twin.Twin`
  once it is loaded late. Weaving is by class *name* over every loader, which is what makes
  cross-loader instrumentation work; a product that vendors a library the app also carries
  should expect its copy to be woven too.
- **A plugin's `getResource` used to be parent-first.** `URLClassLoader` asks the parent first,
  so a plugin's own `i18n/*.properties` lost to the application's copy of the same path. Fixed:
  `PluginClassLoader` now looks its own resources up child-first.

## How jars are loaded, and the four scopes

There is no single "the class loader". Four scopes, each with one job:

| Scope | Loader | Sees | Cannot see |
|---|---|---|---|
| Bootstrap | bootstrap loader | JDK, plus the advice-bridge helpers injected by ByteBuddy when a bootstrap class is woven | — |
| System (app) | system loader | the host app, the agent jar (`-javaagent` puts it on the class path), the parent-first bridge closure | the agent body's private classes |
| Agent body | `AgentClassLoader` (child-first, parent = system) | its own engine classes from the agent jar, shaded ByteBuddy, the enabled capability jars it was built with | classes only in the plugin `plugins/` directory |
| Capability (plugin) | `PluginClassLoader` (child-first, one per jar, parent = agent loader) | its own jar, the API + annotations + JDK from above | another plugin's jar classes (unless exported), the agent body |

The properties that keep a call from failing at runtime, each pinned by a test:

- A plugin and the inlined advice share one API / annotation Class object (parent-first in the agent
  loader) — `ScopeMatrixTest`, `AgentClassLoaderTest`.
- A plugin does not get a second copy of the engine; it reaches the agent's one copy or nothing —
  `ScopeMatrixTest`.
- Two plugins do not see each other's classes unless one declares the package in
  `META-INF/services`…`exports` — `PluginClassLoaderTest`, `PluginLoaderCoverageTest`.
- The bridge closure the advice reads is closed over itself — `ParentFirstClosureTest`,
  `AdviceBridgeClosureTest`.

### Module identity: class-path jars, not named modules

A capability jar is loaded through a `URLClassLoader` on the class path, so it must not carry a
JPMS descriptor. It used to: shading slf4j-api dragged its own
`META-INF/versions/9/module-info.class` into every plugin jar. A multi-release jar whose descriptor
is under `META-INF/versions/9` has a package set equal to the *versioned* classes only, so the jar
root's real classes (the plugin and the relocated SLF4J) fell outside the module — a module-path
launch then threw `NoClassDefFoundError: ...shade.org.slf4j.LoggerFactory`. Both shade
configurations now drop `module-info.class` (root and `META-INF/versions/**`), so a capability jar
is a plain class-path jar with one identity (its `PluginClassLoader`) and still resolves as an
automatic module if someone puts it on a module path. The library modules keep their descriptors
because they are not shaded. `scripts/check-module-descriptors.sh` enforces the capability-jar
rule in `release-check.sh`.

### Cross-plugin class conflicts: the one that was real

Every capability jar shades its own copy of SLF4J (its `artifactSet` bundles `slf4j-api`). If a
`PluginClassLoader` loaded that copy child-first, a full distribution would hold 126 separate
`...shade.org.slf4j.Logger` classes, and any Logger, handler or log record passed between two
plugins (or into a shared API callback) would fail with `ClassCastException`. Measured before the
fix: two plugin loaders over one parent each resolved their own `Logger` — `same Class object? false`.

The fix is one line of policy: the relocated SLF4J package is parent-first in `PluginClassLoader`,
so every plugin resolves the single copy the agent loader provides (which is itself parent-first in
`AgentClassLoader`, so it is the same set the engine and the bridge use). Measured after: two
plugin loaders resolve one `Logger` class from the parent. `PluginClassLoaderTest` pins the
decision.

What else is shared, and why there is no conflict left:

- The public API and the weave annotations are parent-first and are **not** packaged into any
  plugin jar (each plugin's shade `artifactSet` includes only itself and `slf4j-api`), so they are
  one set of classes across the whole JVM.
- No plugin jar carries any third-party class other than the relocated SLF4J, so two plugins cannot
  ship different versions of the same library.

### The one shared-loader mode

If `plugins=` points at a directory other than the shipped one, `WeaverGirlAgent.selectPluginJars`
preloads those jars onto the agent loader (so the directory is not also scanned by the plugin loader
and double-loaded). In that mode plugins share the agent loader. The default deployment (jars in
`plugins/` beside the agent) gives each jar its own `PluginClassLoader` — the strictly-isolated
path the cross-JDK smoke exercises (140 `Loaded plugin JAR … PluginClassLoader@…` lines, 0 on the
agent loader).

