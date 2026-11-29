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
- **One deployment mode shares one loader for all plugins.** When `plugins=`
  points at a directory other than the shipped one, `WeaverGirlAgent.selectPluginJars`
  preloads those jars onto the *agent* loader. In that mode plugins share a loader. **The
  default deployment no longer does this**: with no `plugins=<dir>`, `resolveLaunchConfig`
  injects the shipped `plugins/` directory and `isShippedDirectory` sends it to
  `loadPluginsFromDirectory`, so every jar gets its own `PluginClassLoader`. Verified by
  the cross-JDK smoke (JDK 8/17/21): the log shows 140 `Loaded plugin JAR ... (ClassLoader:
  ...PluginClassLoader@...)` lines and 0 jars on the agent loader.
