# Code-quality baseline (2026-12-02)

Reference numbers so each refactoring round has something to compare against. Re-measure with the
commands at the bottom; update this file when a change moves a number materially.

## Coverage (from the last quality gate, `-Pquality-gate clean verify`)

| Module | Instruction | Branch | Line |
| --- | ---: | ---: | ---: |
| `weaver-girl-api` | 92.9% | 76.8% | 91.5% |
| `weaver-girl-weave` | 86.0% | 70.1% | 84.2% |
| `weaver-girl-core` | 92.6% | 79.4% | 90.7% |
| `weaver-girl-annotation-runtime` | 90.2% | 79.3% | 86.8% |

The floor is **80% instruction / 70% branch** on the engine modules, enforced by the default build
(`mvn verify`, not only under `-Pquality-gate` — the two limits live in the default `jacoco` `check`
execution so a plain verify cannot skip the branch floor). Exempt (ratio check off, tests still
run): `weaver-girl-sample`, `-agent`, `-testkit`, and the 126 plugins — their behaviour is covered by
`weaver-girl-plugins-tests`, the packaged-agent smoke and the per-plugin unit tests.

Coverage is blind to the `@Advice` nested classes (they are inlined at weave time and never invoked
directly); their behaviour is pinned by the real-weaving tests (`*RealWeavingTest`,
`IastHookLaunchTest`), not by line coverage. `MdcAvailability` shows 0% for the same reason — it is
reached only through reflection against a real SLF4J binding.

## Test volume

- `weaver-girl-api`: 899 `@Test`
- `weaver-girl-core`: 1,496 `@Test`
- reactor total in the last gate: **3,854 tests, 0 failures**

## API surface

| Module | source files | public types |
| --- | ---: | ---: |
| `weaver-girl-api` | 153 | 110 |
| `weaver-girl-core` | 88 | 67 (all non-contract) |
| `weaver-girl-annotation-runtime` | 3 | 2 |

`weaver-girl-api` is the contract; binary compatibility against v1.0.0 is enforced by `japicmp` (see
[`api-compatibility-enforcement.md`](api-compatibility-enforcement.md)).

## Largest classes (watch for god-object drift)

| Class | Lines |
| --- | ---: |
| `api/pointcut/PointcutExpression` | 1,529 |
| `core/taint/TaintInstrumentation` | 1,451 (mostly nested `@Advice` types — expected) |
| `core/WeaverGirl` | 1,267 |
| `core/plugin/PluginLoader` | 1,112 |
| `core/transformer/WeaverTransformer` | 1,103 |
| `api/plugin/AbstractPlugin` | 1,019 |

## Module boundary invariants (must stay zero)

```
# api / annotation must never import core (the dependency is one-way: core → api)
grep -rn "import com.github.cc11001100.weavergirl.core" weaver-girl-api/src/main weaver-girl-annotation/src/main weaver-girl-annotation-runtime/src/main | wc -l   # expected 0
```

## Refactoring pattern (how extractions are done safely)

- **`weaver-girl-core` is non-contract** (`versioning-and-compatibility.md`): internals may be
  reorganised freely. **`weaver-girl-api` / `-annotation` / `-annotation-runtime` are the japicmp
  contract**: only additive changes, or package-private extraction that leaves every public signature
  — and therefore every `TaintInstrumentation.Xxx` nested-class FQN — untouched.
- When a whole static helper block moves out of a class that callers/tests name, the old class keeps
  a **same-name static delegate** so nothing referencing it changes (done for
  `WeaverTransformer` → `TransformIgnorePolicy`).
- `@Advice` classes inlined by ByteBuddy must stay `public` and keep their names; extraction moves
  the container, never the visibility.
- One gate run per change. Do not run a second Maven build against the same `target/` while a
  quality gate is running — that corrupts classes mid-build and reports spurious errors.

## Refactors landed so far (2026-12-02)

| Commit | What |
| --- | --- |
| `68ee1507` | branch-coverage floor enforced on plain `verify`; this baseline doc |
| `66cba918` | api→annotation dead edge removed; core declares+requires annotation; ConfigWatcher WatchService leak |
| `05fdbe92` | registry user code moved out of the lock (deadlock); FieldAdvice `ClassValue` field cache |
| `b0526d30` | `PluginHealthMonitor` extracted from `DefaultPluginManager` |
| `d27e4729` | 126 plugin poms deduplicated (~5k lines); `TransformIgnorePolicy` extracted |
| `44f865f5` | `TaintBridgeBootstrap` extracted from `TaintInstrumentation` |
| `8a2f5aae` | `PluginCallStackTracker` extracted from `DefaultInterceptorRegistry` |
| `3ecbb618` | `buildWeaveGroups()` extracted from `WeaverTransformer.install()` |
| `0a2e8fb4` | `buildListener()` extracted; thread-count test flake fixed (32→128) |
| `b5488e23` | `registerGroupTransformers()` extracted from `install()` |
| `f238d9ea` | `buildPackageAllowMatcher()` extracted — `install()` down from 243 to ~88 lines |
| `b94b6a97` | `PluginJarRegistry` extracted from `PluginLoader` (~90 lines) |
| `4f1f6920` | `TaintInstrumentation`'s 6 transformers + 36 advice split into `TaintTransformers` + `TaintAdvice` containers; controller down 1358→89 lines |

Remaining: api-side internal extraction (`PointcutExpression` runtime evaluator/cflow/compiler) —
package-private only, and blocked until the working tree's uncommitted `bean()` change in that file
is committed separately. The `ternary-less` (route A) nested-container split used for TaintAdvice is
the pattern to follow when a nested-class FQN must be preserved without rewriting its tests.

## Re-measure

```bash
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ./mvnw -B -Pquality-gate clean verify
# coverage per module:
for m in weaver-girl-api weaver-girl-core weaver-girl-annotation-runtime; do
  python3 - "$m/target/site/jacoco/jacoco.xml" <<'PY'
import sys,xml.etree.ElementTree as ET
r=ET.parse(sys.argv[1]).getroot()
for c in r.findall('counter'):
    t=c.get('type'); m=int(c.get('missed')); c2=int(c.get('covered'))
    if t in ('INSTRUCTION','BRANCH','LINE') and m+c2:
        print(t, f"{100*c2/(m+c2):.1f}%")
PY
done
```
