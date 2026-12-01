# Isolation lessons from reference agents

Reviewed 2026-12-01 against the source of four high-star hook bases, cloned shallowly and read
directly (not from blog posts):

- **Apache SkyWalking Java agent** (`apm-sniffer/apm-agent-core/.../plugin/loader/AgentClassLoader`)
- **OpenTelemetry Java agent** (`javaagent-bootstrap/io/opentelemetry/javaagent/bootstrap/AgentClassLoader`,
  plus `AgentClassLoaderTest` and the `jvmbootstraptest` loader fixtures)
- **Alibaba Arthas** (`agent/.../ArthasClassloader`, `core/.../util/ClassLoaderUtils`,
  `ClassLoaderMetaspaceCommand`)
- **Byte Buddy** (the library both agents and this project build on)

The point was to find class-management problems a hook base hits that we had not.

## Confirmed issues, fixed here

### 1. Parallel-capable class loading and per-name locks

SkyWalking's `AgentClassLoader` opens with `registerAsParallelCapable()` and a comment pointing at
the classloader deadlock it fixed (apache/skywalking#2016). OpenTelemetry does the same and locks
`synchronized (getClassLoadingLock(name))`; its `AgentClassLoaderTest` has a dedicated
`agentClassloaderDoesNotLockClassloadingAroundInstance` case. Arthas and Byte Buddy use
`findLoadedClass`-first child-first without a global monitor.

Ours used `synchronized (this)` around the whole loader: `AgentClassLoader` registered
parallel-capable but never used the per-name lock (inert), and `PluginClassLoader` did not register
at all. Two threads loading different classes from one plugin serialized on one monitor, and a
parent/child chain could deadlock. **Fixed**: both register and lock on
`getClassLoadingLock(name)`. `getClassLoadingLock` is Java 7+, so this stays JDK 8 compatible.

### 2. Cross-plugin relocated SLF4J duplication

OTel made the point that everything a loader defines is either shared deliberately or isolated
deliberately. Our capability jars each shaded their own `slf4j-api`, and the child-first
`PluginClassLoader` loaded it per plugin, so a full distribution held one `Logger` class per plugin
and any Logger/handler crossing plugins would `ClassCastException`. **Fixed** earlier this session by
making the relocated SLF4J package parent-first, so all plugins share one copy.

### 3. Unloading leaves references that pin the loader

Arthas ships `ClassLoaderMetaspaceCommand` specifically to find classes pinned by a leaked loader.
Our plugin hot-unload closed the loader but left surviving plugins' export maps pointing at it,
pinning the loader, its classes and its open jar. **Fixed** by `removeExportsFrom(gone)` on unload.

## Differences seen in the reference agents, evaluated and not adopted (with reasons)

### Parent of the agent loader: platform loader vs system loader

OpenTelemetry (JDK 9+) makes its agent loader's parent a `PlatformDelegatingClassLoader` (the
platform loader), so the agent's own classes cannot see the application's classes at all. Ours uses
the system loader. Adopting the platform-loader parent would require moving the whole advice bridge
(`InterceptorHolder`, status/sampling/switches, the `api` module) onto the bootstrap loader via
`appendToBootstrapClassLoaderSearch`, because the platform loader cannot see the class path or the
agent jar. That is a large, high-risk change to the exact mechanism that makes inlined advice find
the registry (the bridge invariant in `classloader-architecture.md`), for a bound the agent body
already enforces by ignoring its own packages and having no reason to touch app classes. Recorded as
a deliberate divergence, not a defect.

### One loader for all plugins (SkyWalking) vs one per jar (ours)

SkyWalking loads every plugin jar through a single `AgentClassLoader`. We give each jar its own
`PluginClassLoader`. Per-jar isolation is strictly stronger (two plugins cannot see each other's
classes at all unless they export a package); SkyWalking's single loader is simpler but lets one
plugin's same-named class shadow another's. We keep per-jar and provide explicit `exports` for the
one case that needs sharing. This is a deliberate choice, already tested (`PluginClassLoaderTest`
two-plugins case).

### Jar-in-jar (nested jar) loading (OpenTelemetry)

OTel stores its agent as a jar inside the javaagent jar and reads entries from the inner jar. We
shade to a flat jar instead. Flat shading is simpler and the multi-release/module-descriptor pitfalls
were already handled; switching to jar-in-jar would gain nothing for our packaging.

### Metaspace / per-loader leak diagnostics (Arthas)

Arthas is a diagnostic product and exposes `ClassLoaderMetaspaceCommand` / classloader leak search.
We are a hook base, not a profiler. What matters for us is that unloading actually releases a
loader (item 3 above, now fixed and tested); a general per-loader leak scanner is Arthas's job and a
candidate plugin, not core.

## What we already did right (confirmed by the reference code)

- Child-first with a bounded parent-first set (agent body, shaded ByteBuddy, plugin jars) matches
  OTel's `AgentClassLoader.loadClass`: find agent classes first, then `super.loadClass`.
- Keeping the API one shared class object across the boundary is the same reason OTel injects its
  bridge into the bootstrap loader.
- Per-jar plugin loaders with explicit package exports is a stricter model than SkyWalking's single
  loader.

## References

- `weaver-girl-core/.../plugin/PluginClassLoader.java`, `weaver-girl-agent/.../AgentClassLoader.java`
- `docs/classloader-architecture.md` (the four scopes and the bridge invariant)

### 4. Re-entrancy: a hook intercepting its own nested calls

A hook base must stop an interceptor callback from triggering the same weave again. An interceptor
that logs by calling into a Map the JDBC plugin weaves, or a constructor hook that touches a woven
field, would otherwise re-enter and recurse to `StackOverflowError`. SkyWalking and OpenTelemetry
both keep the interceptor callbacks on a bootstrap side that the advice never re-enters; ours relied
only on `proceedDepth`, which bounds one invocation's `@Around` recursion, not the "callback calls
another intercepted method" case.

**Fixed**: `InterceptorHolder` holds a ThreadLocal in-callback flag. Every advice's enter path
(method, constructor, static-init, field, catch) returns the no-op marker when it is set, and every
interceptor callback runs inside enter/exitCallback. The check is one ThreadLocal read on the
common not-in-a-callback path. `InterceptAdviceTest` pins that a nested call inside a callback is
not intercepted and the same call outside it is.

> **Correction (2026-12-02):** this claim was true for the method, constructor and static-init
> advices but not for field, catch or argument-rewrite. Those had the entering `isInCallback()`
> check but never set the flag around the callback itself, so a callback that touched another woven
> call re-entered — the exact recursion the guard exists to stop. All four now wrap the callback in
> `enterCallback()/finally exitCallback()`, `AsyncArgumentAdvice` gained the missing entry check, and
> `CatchAdviceTest.dispatch_callbackRunsInsideTheReEntrancyGuard` pins it.

## 5. Symbol compatibility between a plugin and the instrumented library (muzzle)

OpenTelemetry ships **muzzle**: a Gradle plugin collects, at build time, every class/method/field a
plugin's advice references on the target library, and a runtime matcher checks those symbols exist
on the actual application class loader; a mismatch discards the whole instrumentation instead of
applying it and failing later. SkyWalking solves the same class of problem with per-plugin
version scoping in the plugin YAML.

What we have is weaker on this axis, and it is the one thing the reference code does better:

- Our plugins match by **name** and then call into the target **reflectively**
  (`request.getClass().getMethod("url")`, `inv.getTarget().getClass().getMethod("request")` and ~90
  such call sites). A library upgrade that renames a method, or a type that lacks it, makes the
  handler reflect-fail. We catch `Exception` at each site, so it degrades to "extracted nothing"
  rather than crashing — but the plugin then **silently does less** (no URL/status attributes) with
  no signal that it is stale.
- `PluginCompatibilityChecker` checks the plugin's *agent* contract version, not its *target library*
  symbol references. Nothing records "this plugin expects `Request.url()` to exist".

A full muzzle is a build-system plugin (OTel's is Gradle-specific) and out of scope for a Maven
hook base of 126 name-matched plugins. Two cost-effective steps taken instead:

- **`api.util.ReflectionSupport`**: cached `Class#getMethod` (a per-(type,name,params) map) and a
  total `invokeQuietly`, so the ~90 reflective sites stop paying a hierarchy walk per intercepted
  call and stop needing their own try/catch. It is not a compatibility check; it makes the runtime
  lookup cheap and non-throwing.
- The gap recorded here, not papered over: a future build-time reference collector (a Maven
  analogue of muzzle, or a test that loads each plugin against each supported library version) is
  the honest fix for "plugin silently degrades after a library bump".

