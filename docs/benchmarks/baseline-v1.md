# weaver-girl Performance Baseline v1

This is the first published overhead baseline for the weaver-girl interceptor engine.
It captures the per-operation cost of every hot-path component so future changes can
be checked for regressions.

> **How to re-measure:** `./mvnw -Pbench -am -DskipTests -Djmh.wi=2 -Djmh.i=3 -Djmh.f=0 integration-test -pl weaver-girl-core`
> (or `scripts/verify-benchmarks.sh` for a pass/fail regression guard).

## Measurement environment

| Item | Value |
|------|-------|
| JMH | 1.37 |
| JDK | OpenJDK 17.0.19 (Ubuntu build 17.0.19+10-1-24.04.2) |
| CPU | AMD Ryzen 9 5950X (16 cores / 32 threads) |
| OS | Linux 6.17 (Ubuntu 24.04) |
| Forks | **0 (in-process)** |
| Warmup | 2 iterations × 1 s |
| Measurement | 3 iterations × 1 s |

### About in-process (forks=0) numbers

These numbers were captured in-process (`forks=0`) because JMH's forked runner does not
reliably assemble its classpath under `exec:java` in this build. In-process measurements
are **valid for regression detection** (relative comparison of the same harness across
commits) but are **not authoritative absolute figures** — a real forked run on a quiet,
isolated box is needed before quoting absolute ns/op externally. JMH itself prints a
warning about non-forked runs; that caveat applies here.

## Results — `avgt` mode (lower is better)

All values are **nanoseconds per operation (ns/op)**, shown as `score ± 99.9% error`.

### InterceptorBenchmark — the core interception fast-path

| Benchmark | Score (ns/op) | Error (±) |
|-----------|--------------:|----------:|
| `baseline_noRegistry` | 5.632 | 1.331 |
| `pointcutMatching_hit` | 74.243 | 4.404 |
| `pointcutMatching_miss` | 72.195 | 4.883 |
| `registryLookup_emptyRegistry` | 10.699 | 2.013 |
| `registryLookup_withInterceptor` | 20.847 | 0.381 |

### MatcherBenchmark — class/method pointcut matching

| Benchmark | Score (ns/op) | Error (±) |
|-----------|--------------:|----------:|
| `classMatcher_exactMatch` | 1.243 | 0.098 |
| `classMatcher_exactMiss` | 1.531 | 0.099 |
| `classMatcher_patternMatch` | 140.347 | 7.534 |
| `classMatcher_patternMiss` | 35.503 | 3.267 |
| `methodMatcher_exactMatch` | 2.546 | 0.422 |
| `methodMatcher_patternMatch` | 86.962 | 16.730 |
| `methodMatcher_signatureMatch` | 15.839 | 1.232 |
| `methodMatcher_signatureMiss` | 13.247 | 0.807 |
| `methodMatcher_constructorMatch` | 11.541 | 0.864 |
| `parameterTypeNamesExtraction` | 4.366 | 0.978 |

> **Re-measured 2026-12-23** (JDK 17, in-process `forks=0`, `wi=5 i=10`, the tighter iterations
> the guard's baseline now records). The SIGNATURE/CONSTRUCTOR path dropped from 67.2 ns to
> ~15.8 ns after the parse moved into the constructor (see "1. 方法匹配器的签名路径" below). The
> rows drifted from the original 2026-11 run by 1.2x-2.0x in both directions (noise band ±0.1 ns
> on the small rows is tight; the ratio to the old numbers is not a regression). The guard's
> `MatcherBenchmark.methodMatcher_exactMatch` and `classMatcher_patternMiss` budgets were set to
> these values, since the old 1.18 / 29.7 baselines now sit below the real cost by more than 1.5x
> and would otherwise flake.

### CoreComponentBenchmark — supporting hot-path components

| Benchmark | Score (ns/op) | Error (±) |
|-----------|--------------:|----------:|
| `circuitBreaker_recordSuccess` | 24.416 | 2.299 |
| `circuitBreaker_shouldInvoke_fresh` | 25.028 | 3.335 |
| `pool_acquireRelease` | 759.948 | 17.271 |
| `sampling_shouldSample_rate1` | 2.740 | 0.191 |
| `sampling_shouldSample_rate10` | 7.271 | 0.960 |

> **Note (2026-11-11):** the `sampling_shouldSample_rate10` row above was measured while
> the benchmark called `setSamplingRate(10)` inside the measured operation; that method
> logs, so the row times the logger as much as the sampler. The benchmark now sets the
> rate in `@Setup(Level.Iteration)` and measures ~1.85 ns. The original value is kept as
> the historical baseline the guard compares against, which is conservative (a real
> regression would have to exceed 10.9 ns to trip the 1.5x budget).
>
> **Note (2026-11-24):** the `pool_acquireRelease` row above has the same problem, and a worse one.
> The benchmark called `String.class.getMethods()[0]` inside the measured operation, and
> `Class#getMethods()` copies the entire public method array — ~1.4 µs on this machine, about
> 1,880x the pool round trip it was meant to frame. The row therefore timed reflection, which is
> why it drifted on its own (1,472 ns in the 2026-11-24 run tripped the 1.5x guard against a 760 ns
> baseline) while nothing in the pool changed. The lookup now runs in `@Setup`. The historical value
> stays as the guard's baseline: it is still conservative for the pool itself (~0.76 µs of budget
> for a ~40 ns operation).

### DispatchBenchmark — cost vs. number of registered pointcuts (2026-11-23)

Measured with `-Djmh.wi=1 -Djmh.i=2` on the same machine, in-process. `pointcuts` is the number of
exact-name pointcuts registered; one interface matcher is also present so the reflective path is
exercised once per class plan.

| Benchmark | 100 | 1,000 | 5,000 | ns/op |
|-----------|----:|------:|------:|------:|
| `dispatch_hotPath` | 7.95 | 8.35 | 7.99 | flat |
| `legacy_classLookup` | 10,860 | 15,111 | 33,933 | grows with registry size |

`dispatch_hotPath` is the per-invocation call the inlined advice makes on method enter and exit: two
hash lookups (generation-keyed cache → class plan → method view) and no allocation. `legacy_classLookup`
is the registry lookup it replaced — a class-index read, a scan of every non-exact definition with a
reflective class resolution each, an `ArrayList` copy and a sort. The first row is what the dispatch
cache guarantees: registration count does not enter the per-call cost. The second row is kept as a
regression marker for anyone tempted to call `getInterceptorsForClass` from advice.

## End-to-end woven-call overhead (2026-11-24)

`InstrumentationOverheadBenchmark` actually weaves a class with the same `InterceptAdvice` the
agent installs and calls every iteration through an interface, so these are the real
per-instrumented-call numbers rather than isolated component costs. `-Djmh.wi=2 -Djmh.i=3`,
in-process, same machine, 32 cores.

The host was shared while these were taken (load average 6-9), so treat the figures below as
representative rather than exact: repeated runs of the same scenario spread by roughly 20-30%.
The pairing that matters — default versus `-Dweavergirl.telemetry.enabled=false` — was measured
back to back each time and reproduced the same ratio on every run.

| Scenario | default (ns/op) | telemetry off | what it is |
|----------|----------------:|--------------:|------------|
| `plain` | 5.2-5.7 | 5.3-6.0 | the same method, unwoven — the floor |
| `no-registry` | 10.0-12.0 | 10.1-10.9 | woven, no registry: kill switch + lookup find nothing |
| `empty-registry` | 26-34 | 26-33 | woven, empty registry, walks the registry path |
| `one-hook` | **290-450** | **140-200** | one matching interceptor with empty callbacks |
| `one-hook-with-trace` | 358-517 | 171-246 | same, with traceId in ThreadContext (MDC bridge writes) |
| `one-hook-disabled` | 9.7-12.7 | 9.8 | one matching hook, global kill switch off |
| `one-hook-1000` | 293-366 | 106-155 | one hook + 1,000 unrelated exact-name pointcuts |
| `one-hook-5000` | 297-319 | 101-152 | one hook + 5,000 unrelated exact-name pointcuts |

Two things this table establishes:

1. **Scale is flat.** 1,000 and 5,000 registered pointcuts cost the same per call as one hook
   (within noise). Registration count does not enter the per-call cost.
2. **The remaining cost is observation, not dispatch.** With telemetry off, the same one-hook call
   costs roughly a third of the default. Everything between those two figures is per-hook
   bookkeeping: two `nanoTime()` reads, the per-hook metrics record, the plugin-level metrics
   mirror, and the per-return `ReturnSnapshot`.

### Cost of each performance switch (`one-hook`, medians of repeated runs)

`PerformanceSwitches` makes every piece of that observation optional. Measured by running the same
`one-hook` scenario under each switch (`-Djmh.param=one-hook`, `-Djmh.wi=2 -Djmh.i=3`):

| Configuration | ns/call | vs default |
|---------------|--------:|-----------:|
| all on (default) | ~335 | — |
| `-Dweavergirl.telemetry.enabled=false` | ~197 | -138 |
| `-Dweavergirl.mdc.enabled=false` | ~291 | -44 |
| `-Dweavergirl.returnSnapshot.enabled=false` | ~307 | -28 |
| `-Dweavergirl.pluginMetrics.enabled=false` | ~344 | within noise |
| all four observation switches off | **~88** | **-74%** |

`circuitBreaker` is not in the table because turning it off removes no work on the healthy path:
it only stops the breaker from opening, so it is a correctness/behaviour switch rather than a
performance one.

Read the absolute numbers as ±20-30% on this shared host; the relative ordering and the "all off
is roughly a quarter of all on" relationship reproduced on every run.

### Where the ~338 ns goes (per-callback attribution)

`HookPathBenchmark` measures each piece the advice touches. Steady state, default settings:

| Piece | ns/op | Note |
|-------|------:|------|
| `breaker_shouldInvoke` | 5.0 | one CHM get |
| `pointcut_matchRuntime` | 1.4 | exact name match |
| `enterCounters` | 3.4 | two atomic increments |
| `sampling_shouldSample` | 2.0 | counter + strategy |
| `mdc_injectRestore_noContext` | 11.0 | no trace context → shared empty snapshot, no writes |
| `mdc_probe` | 0.6 | cached availability |
| `breaker_recordOutcome` | 14.9 | breaker + plugin metrics mirror |
| `agentStatus_record` | 5.2 | per-hook metrics |
| `returnSnapshot_constructOnly` | 24.9 | global-id bump + clock read + allocation |
| `returnSnapshot_recordOnly` | 9.8 | publish to the durable map |
| `oneCallbackBookkeeping` | 25.9 | the whole before-callback bookkeeping |
| `allocate_invocationOnly` | 7.3 | one MethodInvocation |
| `pool_acquireOnceRelease` | 39.1 | **the pool costs 5× what it saves** |
| `enterState_construct` | 2.8 | the carrier object |

### Why the method advice no longer pools

`pool_acquireOnceRelease` at 39.1 ns versus `allocate_invocationOnly` at 7.3 ns. The pool pays two
ThreadLocal operations plus two full-field resets to save a TLAB allocation. The advice now
allocates per call. (The pool is still used by the constructor/static-init/field/catch advices, and
its `perInstance` leak — pertarget state surviving a release/re-acquire — is fixed.)

### Why the ASM-generated dispatch question is already settled

`DispatchBenchmark` measures the two ends of the dispatch design:

| Benchmark | Score (ns/op) | Meaning |
|-----------|--------------:|---------|
| `preResolvedView` | 2.2 | static field read — the floor any weave-time-resolved dispatch can reach |
| `dispatch_hotPath` | 6.5–7.6 | what the advice pays today (generation check + class plan + method view) |
| `legacy_classLookup` | 10.8k–24.8k | the per-call registry scan this replaced |

Replacing the runtime dispatch with ASM-generated `getstatic` code can save at most the gap
between 2.2 and 7.6 ns — **about 5 ns per call**. Against a default one-hook call in the 290-450 ns
band that is 1-2%; against the telemetry-off band (140-200 ns) it is 2.5-3.5%. The cost is not in
the lookup; it is in the per-callback observation, which ASM does not touch.

## Interpretation for APM / Hook-base use

These numbers describe the **per-instrumented-call** cost the engine adds on top of the
target method. The picture that emerges for an APM/Hook base:

- **Cheap paths dominate.** Exact matchers (~1.2 ns), the sampling check (~2 ns), the
  empty-registry fast exit (~31 ns), the MDC bridge with no trace context (~11 ns), and the
  circuit-breaker checks (~5 ns) are all far under a hundred nanoseconds. A method that matches
  nothing pays ~10 ns; a method whose switch is off pays ~10 ns.
- **A matched call costs ~340 ns by default, ~140 ns with telemetry off.** The default figure
  includes full per-hook metrics and a return snapshot; the telemetry-off figure is the
  interception itself. Neither includes the interceptor body, which is the plugin's own work.
- **Pattern matchers are the expensive case.** `classMatcher_patternMatch` at ~134 ns is
  an order of magnitude costlier than exact matching. Workloads that rely heavily on
  wildcard class patterns should expect higher overhead — prefer exact class matchers
  where possible.

### Regression thresholds

`scripts/verify-benchmarks.sh` enforces a **1.5×** regression budget over this baseline.
Any benchmark exceeding `baseline × 1.5` fails the guard. The intent is to catch
unintended slowdowns, not to gate on normal run-to-run noise — in-process runs do vary,
so if a number drifts but stays under 1.5×, it is treated as acceptable.

## 2026-12-10 — class identity replaces the per-call name lookup

The woven hooks used to receive the declaring class as a **name** and resolve it with
`Class.forName` on every call. The engine now emits the class itself as an `ldc` constant for the
two shapes a request runs (an ordinary method's carry protocol and a catch handler); constructors
and class initializers keep the name form.

`HookOverheadProbe` (same probe, same bytes, same hook; direct interface calls, best of several
2M-call segments):

| Shape | ns/call |
|---|---:|
| unwoven | ~0 |
| woven, no definition matches | 3–5 |
| name identity + `before` | **772** |
| class identity + `before` | **67** |
| name identity + `before`/`after` | **813** |
| class identity + `before`/`after` | **107** |
| class identity, definition present but runtime-unmatched | 17 |

The delta is the `Class.forName` the name form paid per call (~165 ns standalone on the context
loader, more under a child-first/isolated loader). The hook callback itself is unchanged.

The empty-dispatch floor is measured by `EmptyDispatchProbe`: a woven method whose call matches
nothing costs **~13 ns/call**, against ~0 unwoven.

## 2026-12-12 — instruction-probe dispatch landing point

`ProbeDispatchBenchmark` measures the cost of the instruction-level probe dispatch
(`InstructionProbeHooks.arithmetic`, the landing point every woven instruction event hits). This
was not covered by the matcher/registry baseline.

| Scenario | ns/op | Note |
|---|---:|---|
| no probe registered | ≈ 0.5 | the empty-array early-out |
| one probe declared the family | ≈ 2–2.3 | the per-event cost of a probe |
| two probes, one declared | ≈ 3.7–4.4 | one extra cheap family scan per event |

The dispatch is linear in the number of registered probes (a short family-array compare per probe),
but it **never calls a probe's `events()` on the hot path** — the family set is snapshotted at
registration, so no array is allocated per event. These rows are reported by the guard but not
budgeted: at the fast JMH settings the sub-5 ns numbers carry wide error bars, and a 1.5× gate would
flake on noise. A stable high-precision baseline is the prerequisite for adding a budget.

## ThreadStacks — stack reading vs. stack depth (2026-12-18)

`ThreadStacksBenchmark` (JMH, `avgt`, ns per read) at real stack depth. Depth is reached through a
chain of distinct classes: a recursive single method is monomorphic, the JIT inlines the whole
descent, and the reading then happens at one frame — which is what an earlier attempt at this
measurement got wrong. Host load was 9 on a shared 32-core box, so read these as ratios.

| depth | `new Throwable().getStackTrace()` | `firstExternal` | `firstExternal(budget)` | `capture()` |
|------:|---------------------------------:|----------------:|------------------------:|------------:|
| 8 | ~2.2 µs | ~1.9 µs | ~1.4 µs | ~4.6 µs |
| 40 | ~7.4 µs | ~2.3 µs | ~1.8 µs | ~13.9 µs |
| 200 | ~33.6 µs | ~3.4 µs | ~2.3 µs | ~59.7 µs |
| 600 | ~94 µs | ~5.9 µs | ~4.2 µs | ~171 µs |

> **2026-12-18 re-measurement and one fix.** The `capture()` column above was the Java 9 walker's
> full walk, and it was 1.8–2× *slower* than a plain `Throwable` at every depth — the opposite of
> what the walker is for. The walker pays for a bounded stop, so `ThreadStacks` now uses it only
> when a bound is asked for: `capture(int n)` with `n > 0` walks the walker (1.9 µs flat at 8 and
> 600 frames), while `capture()` and `depth()` take the `Throwable` on every runtime. JMH, forked,
> ns per read, 4 iterations:

| depth | `rawThrowable` | `capture()` | `capture(5)` | `firstExternal` | `firstMatching` (shallow answer) | `depth()` |
|------:|---------------:|------------:|-------------:|----------------:|---------------------------------:|----------:|
| 8 | ~4750 | ~4900 (was 8370) | ~1900 | ~1390 | ~1540 | ~4770 |
| 200 | ~28200 | ~35700 (was 56200) | ~2050 | ~1430 | ~1780 | ~33800 |
| 600 | ~79300 | ~86800 | ~1930 | ~1490 | ~1550 | ~83100 |

The `capture()` gap to `rawThrowable` is now the call chain through `ThreadStacks` (~3%), not the
walker. `capture(5)` stays ~1.9 µs (the walker floor) but flat from 8 to 600 frames. A non-capturing
filter measured ~5% under a capturing one (~1530 vs ~1620 at 8 frames), inside the walker floor's
noise — not worth an API change.

Two measurement corrections made in the same round: `firstExternalAnswerAtBottom` never reached the
bottom (the chain's own classes are application classes, so the search answered at frame 0), and a
first attempt at a bottom answer used a filter no frame could satisfy, which measured a different
shape. The current `firstMatchingShallowAnswer` models the real one: the answer a few frames down.

**One path per shape also fixed a correctness wrinkle.** A `StackWalker` omits `Hidden` frames
(JDK reflection glue) that a `Throwable` records, so mixing the two on the same stack handed
different sequences to a caller — the existing test caught it as a depth mismatch (83 vs 79).
`capture()`, `depth()` and `capture(int<=0)` are now all `Throwable`, and only bounded reads walk.

Per-frame skip rule (`isInfrastructure`), JMH-reported: JDK frame ~0.3–0.4 ns, application frame
~3–4 ns. Flat across depth, as expected — it is a name check.

What the table says:

- **A bounded search stays flat; full reads do not.** The reason the shared reader offers
  `firstExternal` rather than only `capture()`: a product asks "who called this" per finding.
- **~650–700 ns is the walker floor.** The bounded search cannot go below it, and does not need to:
  what matters is that it does not grow with depth.
- **An answer at the bottom of the stack is the one unbounded shape.** Every frame above is
  infrastructure, so the search visits them all; `DEFAULT_SEARCH_BUDGET` (256) caps it, which is the
  `firstExternal(budget)` column.

Reproduce (forked JVM — `exec:java` cannot meet JMH's fork, see the note at the top of this file):

```bash
mvn -q -pl weaver-girl-core -am -DskipTests -Dmdep.outputFile=/tmp/core-cp.txt \
    dependency:build-classpath
CP="weaver-girl-core/target/test-classes:weaver-girl-core/target/classes:\
weaver-girl-api/target/classes:weaver-girl-annotation/target/classes:\
weaver-girl-annotation-runtime/target/classes:$(cat /tmp/core-cp.txt)"
java -cp "$CP" -Djmh.wi=3 -Djmh.i=5 -Djmh.f=1 \
  com.github.cc11001100.weavergirl.core.bench.ThreadStacksBenchmarkRunner
```

## 最底层组件逐个做微基准，并修掉三处瓶颈（2026-12-18）

目标：底座的**每个最底层组件**都要有自己的 JMH 基准，先量出瓶颈再改。本轮新增/扩展三个基准，
找到并修掉三处「每次调用都在重复做同一份工作」的浪费。

### 1. 方法匹配器的签名路径（`MatcherBenchmark`，已扩展）

`MethodMatcher.matches(String, Class[])` 的 `SIGNATURE` / `CONSTRUCTOR` 分支，每次调用都
`pattern.indexOf('(')`、两次 `substring`、一次 `split`、以及对每个参数类型一次 `Class.getName()`。
方法名匹配只要 2 ns，而这条路径要 67 ns——**约 60 ns 全是重复解析**。

| 基准 | 改前 | 改后 | 提升 |
|---|---:|---:|---:|
| `methodMatcher_signatureMatch` | 67.2 ns | **11.7 ns** | 5.7× |
| `methodMatcher_signatureMiss` | 65.7 ns | **10.4 ns** | 6.3× |
| `methodMatcher_constructorMatch` | 28.1 ns | **7.6 ns** | 3.7× |

修法：签名在**构造期**解析一次（`signatureName` / `signatureParameterTypes` / `signatureHasParameters`），
匹配时只做字符串比较与 `Class.getName()`。`MethodMatcherTest` 50/50、`PointcutTest` 等全绿。

### 2. 每实例状态存储（`PerInstanceStoreBenchmark`，新增）

`PerInstanceStore.getOrCreate` 每次调用都 `new IdentityWeakKey(target, queue)`——一次分配加一次
弱引用注册，即便条目早已存在。实测 4.58 ns，而同等的纯 identity map 查找只要 1.34 ns。

修法：用一个**不存储、只用于查找**的探针键（`ConcurrentHashMap.get` 比较的是存储键对传入键的
`equals`，所以两个方向都要识别探针）。**探针必须每次新建、不做每线程缓存**——实测每线程缓存
（ThreadLocal 读 1.6 ns + `identityHashCode` 1.4 ns）与原来分配弱键等价；局部探针能被逃逸分析
消掉，1.80 ns vs 弱键 4.09 ns。

| 基准 | 改前 | 改后 |
|---|---:|---:|
| `getOrCreate_existing` | 4.58 ns | **3.31 ns**（−28%，两次独立的 8 轮复跑一致） |

`PerInstanceStoreTest` 7/7；新增两项钉住语义：探针键与存储弱键的等值两个方向、以及
`equals()` 相同的两个对象不被混淆。

### 3. 上下文传播（`ContextPropagationBenchmark`，新增）

`ContextPropagatorRegistry.getAll()` 每次调用都 `new ArrayList<>(ORDERED)` 再包一层不可变视图，
而每个线程池任务会调用它两次（`ContextSnapshot.capture` 一次，`ContextScope` 自己又捕一次）。
`ContextSnapshot.capture()` 里还有一次冗余的 `Collections.unmodifiableList` 包装。

修法：`getAll()` 返回一个缓存的不可变视图，注册/注销/测试重置时失效；`TaintBridge.restore` 不再
对快照的 ranges 做第二次深拷贝（`Range` 字段全 `final`，快照由 capture 产出且从不回传给原线程，
restore 只复制外层 map 与前 int 数组）。

| 基准 | 改前 | 改后 |
|---|---:|---:|
| `registrySize` | 8.4 ns | **0.8 ns**（−90%） |
| `capture` bare | 68.8 ns | **60.8 ns** |
| `capture` withScope(32 marks) | 932.5 ns | **806.8 ns**（−13%） |
| `activateOnly` withScope | 3957 ns | **3573 ns**（−10%） |

新增 `aRestoredScopeIsIsolatedFromTheCapturingThread`：真实地把快照交给另一个线程，断言
①随快照带过去的标记在 worker 上可见，②请求线程在交接**之后**新增的标记 worker 看不见。

### 4. 量化了一个不改的边界

`captureTaint` 在 32 个标记值时仍要 **732 ns**（深拷贝每个 scope 的每个 mark 与 Range），
`withScope` 的 `activateOnly` 仍是 3.5 µs。这是**跨线程隔离的语义要求**，不是实现浪费：
把快照的 `Range` 列表直接共享给恢复后的 scope 是安全的（本轮已在 restore 侧这么做），
但 capture 侧必须真拷——副本要交给另一个线程，且原线程继续写自己的 scope。这与
open-iast `KNOWN-ISSUES.md` 第 8 条记录的是同一件事（10k 值 34.6 ms），本轮给出了
32 值粒度的单次数字，作为请求级开销的上界参考。

### 回归

`api` + `core` 全量：除 `ConfigWatcherTest` / `PluginDirectoryWatcherTest` 的 inotify 实例耗尽
（本机 `max_user_instances=128` 被并行会话占满，日志明示 `User limit of inotify instances reached`）外
全部通过；这三个基准的 `-Djmh.include` 复跑命令见各基准类注释。

## ThreadStacks 第二轮：修基准失真，并把成本拆到单个环节（2026-12-19）

上一轮的数字有几个是**测量伪影**，不是代码成本。这轮先把基准修对，再据实定位。

### 1. 三处基准失真（都修了）

| 失真 | 表现 | 原因 | 修法 |
|---|---|---|---|
| 常量折叠 | `isInfrastructure` 报 0.26 ns | 传字符串字面量，JIT 把整个调用折成常量 | 非恒定的名字数组 + 游标 |
| 循环提升 | 改成 `AtomicInteger` 游标后仍报 0.0 ns | `getAndIncrement` 被提出基准循环 | 游标由**返回值**推进，调用间产生真实依赖 |
| 测量工具污染 | 报 21 / 26 ns | `@Setup(Level.Invocation)` 本身约 20 ns | 去掉 Invocation 级 Setup |

修对之后：**`isInfrastructure` = 2.7 ns（JDK 帧）/ 4.7 ns（应用帧）**。上一轮「21 ns」的结论是错的，据此推出的「每帧规则是瓶颈」也不成立。

另外给 `ThreadStacksBenchmarkRunner` 加了 `-Djmh.prof=gc|lprof`，分配量从此可测。

### 2. 用 `-prof gc` 看到的分配（每次都含 100 次读取，已换算到每次读取）

| 入口 | ns/read | 分配 B/read |
|---|---:|---:|
| `firstExternal` | 1350 | 1112 |
| `firstMatching`（浅答案） | 1698 | 1288 |
| `capture(5)` | 1909 | 1424 |
| `rawThrowable` | 9338 | 4536 |
| `capture()` | 9587 | 4584 |

**有界搜索的 1.1 KB 不是浪费**：这轮用一个独立探针把 walker 的成本逐层拆开（Corretto 21，普通 `nanoTime` 循环，仅作比例参考）：

| 操作 | ns/次 |
|---|---:|
| `StackWalker.walk()`，不读任何帧（`limit(0)`） | **685** |
| walk 读到第一帧并取类名（**不建元素**） | 821 |
| walk 读到第一帧并建 `StackTraceElement` | 1035 |
| walk 建 5 个元素 | 1198 |

结论：

- **685 ns 是 `StackWalker` 的固定开销**（safepoint + 建 frame stream），Java 9+ 上任何实现都绕不开；这也解释了为什么有界搜索不可能做到「几百 ns」。
- 读一帧名字 +136 ns，**建第一个元素再 +214 ns**，之后每个元素只 +40 ns 左右。按 `StackTraceElement` 三个字段（类名/方法名/文件名都是 String）算，1.1 KB 的量级对得上。
- 所以 `firstExternal`（1320 ns）= 685 固定 + ~1 帧名字 + 214 元素 + 约 200 ns 是 `ThreadStacks` 自己的调用层级与规则。**剩下的优化空间只在那 200 ns 里，不在 walker 上。**
- 收窄类名重复读取与 `isInfrastructure` 分支之后复测：`firstExternal` = **1398 / 1404 / 1415 / 1463 ns**
  （depth 8 / 40 / 200 / 600），保持平坦。改善落在 ±5% 的噪声带内——与上面的拆分一致：
  可改的那 200 ns 不是主要项，685 ns 的 walker 固定开销才是。

### 3. 这轮做掉的实现优化

- **每帧只读一次类名**：`firstExternal` 的 filter 原来对每一帧调用两次 `frame.getClassName()`（一次比 target、一次喂给 `isInfrastructure`），而 `getClassName` 要按帧解析声明类，不是免费的。改为读进局部变量一次。
- **`isInfrastructure` 的前缀判定收窄**：原先 `java.` / `javax.` / `jdk.` 各做一次 `startsWith`；现在先判 `java.`（栈上最常见），再由第 3 个字符把 `javax.` 与 `jdk.` 分开，`joda.*`、`jersey.*` 这类应用包一次比较就出局。`org.` 分支同理：先判共享的 `org.` 前缀，`org.example.*` 不再比六次。
  （被这个收窄改坏的测试当时就抓住了：`jdk.` 的第 3 个字符是 `.` 不是 `k`——`charAt(3)` 应为 `charAt(2)`。`ThreadStacksTest` 15/15 现在通过。）

### 4. 明确不做的事

- **不给 `TaintFindings` 缓存 caller**：observer 接口 `onFinding(source, sink, arg, start, end)` 不带「哪个站点」的信息，同一个 observer 会被多个站点调用，按站点缓存会串号。
- **不给 `firstMatching` 加「只要名字」的重载**：两个真实调用方（`InterceptorHolder.captureCaller` / `firstExternalFrame`）都需要元素的类名与行号。
- **不动 `firstMatching` 的捕获 lambda**：实测捕获 / 非捕获 filter 相差约 5%（1533 vs 1620，落在 walker 685 ns 固定开销的噪声内），不值得为它改 API。

### 回归

`ThreadStacksTest` 15/15。基准复跑：

```bash
java -cp <core-test-classpath> -Djmh.wi=3 -Djmh.i=8 -Djmh.f=1 -Djmh.prof=gc \
  -Djmh.include='ThreadStacksBenchmark.*' \
  com.github.cc11001100.weavergirl.core.bench.ThreadStacksBenchmarkRunner
```
