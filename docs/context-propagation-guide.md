# 上下文传播机制开发指南

## 概述

weaver-girl 框架提供了完善的上下文传播机制，支持在切面拦截过程中、跨线程、跨异步边界传递上下文信息。

## 一、上下文传播层次

### 1. 单调用附件层（MethodInvocation Attachment）

**范围**：单次拦截调用的 before -> after

**API**：
```java
invocation.setAttachment("startTime", System.nanoTime());
Long start = (Long) invocation.getAttachment("startTime");
```

### 2. ThreadLocal 层（ThreadContext）

**范围**：单线程内所有拦截器

**API**：
```java
ThreadContext.put("traceId", "abc123");
String traceId = ThreadContext.get("traceId");
ThreadContext.clear();
```

### 3. 全局上下文层（GlobalContext）

**范围**：整个 JVM 进程，所有线程

**API**：
```java
GlobalContext.put("counter", new AtomicLong(0));
AtomicLong counter = GlobalContext.get("counter");
```

### 4. 跨线程传播层（ContextSnapshot/ContextScope）

**范围**：跨线程、跨异步边界

**API**：
```java
ContextSnapshot snapshot = ContextSnapshot.capture();
try (ContextScope scope = ContextScope.activate(snapshot)) {
    // 使用上下文
}
executor.submit(ContextPropagators.wrap(() -> {
    String traceId = ThreadContext.get("traceId"); // 自动传播
}));
```

### 5. 跨进程传播层（Tracer.inject/extract）

**范围**：跨进程、跨服务

**API**：
```java
Tracer.inject(span, headers);
SpanContext extracted = Tracer.extract(headers);
```

## 二、内置上下文传播器

| Propagator | 优先级 | 功能 |
|-----------|--------|------|
| ThreadContextPropagator | -200 | ThreadContext 传播 |
| TracerPropagator | -100 | Tracer span 传播 |
| TenantContextPropagator | -50 | 租户上下文传播 |
| MdcPropagator | -40 | MDC 日志上下文传播 |
| TaintContextPropagator | 20 | 污点追踪上下文传播 |

顺序：capture/restore 按优先级升序（最低先跑），cleanup 逆序（LIFO 展开）。ThreadContext 必须最先恢复，
因为 Tracer/Tenant/MDC 都是从 ThreadContext 的桥接键里读值的；污点排在最后，是因为它要在其它上下文都就位后
才恢复污点 scope。

## 三、Executor 集成

```java
ExecutorService contextExecutor = ContextExecutorService.wrap(rawExecutor);
contextExecutor.submit(() -> {
    String traceId = ThreadContext.get("traceId"); // 自动传播
});
```

## 四、MDC 自动注入

框架自动将 ThreadContext 中的 trace/span/tenant 注入到 SLF4J MDC，无需手动调用。

## 五、Reactor 与协程：框架不替你接的异步边界

上面所有层都要求「包装点由你的代码显式调用」（`ContextExecutorService.wrap`、`ContextPropagators.wrap`）。
但 Reactor 流水线和 Kotlin 协程的线程切换发生在框架内部，应用侧没有那个包装点可插。两个插件因此把包装
做在框架自己的 seam 上，由字节码织入自动完成 —— 默认开启，配置键 `propagateContext=false` 关闭。

### 5.1 Reactor（`weaver-girl-plugin-reactor`）

**seam**（`ReactorPlugin`，priority -100，`AdviceMode.ARGUMENT_REWRITE`）：

| 定义名 | 类匹配 | 方法 |
|---|---|---|
| `reactor-context-subscribe-flux` | `byName(Flux)` | `subscribe(org.reactivestreams.Subscriber)` |
| `reactor-context-subscribe-mono` | `byName(Mono)` | 同上 |
| `reactor-context-operator-flux` | `bySuperClass(Flux)` | `subscribe(reactor.core.CoreSubscriber)` |
| `reactor-context-operator-mono` | `bySuperClass(Mono)` | 同上 |

`subscribe(Subscriber)` 在 `Flux`/`Mono` 上是 `public final`，所有 lambda 重载（`subscribe(Consumer)`、
无参 `subscribe()`）以及 `subscribeWith` 最终都走到它，所以两个基类各织一次就覆盖了全部公开入口；第三个
seam 覆盖算子链 —— 每个由 assembly 方法构造的算子都重写 `subscribe(CoreSubscriber)`（`InternalFluxOperator`
与叶子 publisher 都是），Reactor 内部互调 `subscribe(CoreSubscriber)` 时也在此被包装。

**做法**：拦截器把下游 subscriber 换成 JDK 动态代理（`SubscriberContextWrapper`），代理实现运行时按 target
类加载器解析出的 `reactor.core.CoreSubscriber`，在每个回调外层 `ContextScope.activate(snapshot)` 套住，
回调返回即 `close()` 复原。快照在 `subscribe` 调用点（业务线程）捕获，因此 `publishOn`/`subscribeOn`
把它切到调度线程后，`onNext`/`onSubscribe`/`onComplete` 里 `ThreadContext.get(...)` 仍能读到订阅时的值。

**已知限制**：

1. **包装只针对已是 `CoreSubscriber` 的下游**。`subscribe(Subscriber)` 收到的是 plain `Subscriber` 时原样放过 ——
   用一个只实现 `Subscriber` 的代理去顶替会绕过 Reactor 的 `StrictSubscriber` 契约，代价大于收益。
2. **fused 快路径关闭**。代理不是 `Fuseable`，也不是 `ConditionalSubscriber`，被包装的订阅不走
   Flux/Mono 的 fused/conditional 优化；每次信号多一次 `activate()` + 一次 `Method.invoke`。
   上下文传播的收益对可观测性/审计类场景值得这个代价，热路径高频流可以设 `propagateContext=false`。
3. **零上下文也捕获**。`ContextSnapshot.isEmpty()` 在内置 5 个 propagator 时常为 false，无法当「没有上下文」
   的判据，所以订阅时总做一次 capture（空快照的成本就是几个 ThreadLocal 读）。
4. **`currentContext()` 被代理转发**。`contextWrite(...)` 往 Reactor Context 写的值不会因为包装而丢失 ——
   代理把 `currentContext()` 原样转给真实下游。
5. **只验证了自研 weave 引擎**。回退引擎（`weavergirl.weave.engine=agent`，ByteBuddy）走的是 ARGUMENT_REWRITE
   的另一条实现，未在 E2E 里覆盖这条路径。

### 5.2 Kotlin 协程（`weaver-girl-plugin-kotlin`）

**seam**：`kotlin-context-dispatch` —— `bySuperClass(kotlinx.coroutines.CoroutineDispatcher)` +
`bySignature("dispatch", "kotlin.coroutines.CoroutineContext,java.lang.Runnable")`，priority -100，
`ARGUMENT_REWRITE`。`dispatch` 是所有调度器把协程交给线程的唯一汇聚点；拦截器把第 2 个参数
`Runnable` 换成 `ContextPropagators.wrap(runnable)`（已是 `ContextRunnable` 则幂等跳过），于是任务在
目标线程执行时用 `dispatch` 调用点的快照恢复上下文，任务返回即复原。

**跳过的调度器**（`CoroutineContextPropagationInterceptor.isExcludedTarget`，沿父类链按类名判断，遇
`CoroutineDispatcher` 截断防同名误判）：

- `kotlinx.coroutines.Unconfined` —— 它的 `dispatch` 只认 `YieldContext`，收到别的 Runnable 直接抛
  `UnsupportedOperationException`；而且它本来就在当前线程执行，没有需要传播的线程切换。
- `MoreExecutorsKt` 的 `MissingMainCoroutineDispatcher.dispatch` —— 转发后必抛 `IllegalStateException`（无 main
  调度器），包装没有意义。

**已知限制**：

1. **只覆盖走 `dispatch` 的恢复点**。`Unconfined` 与原线程 `resume` 不经过任何调度器，没有 seam 可织，这类
   协程上下文不传播。
2. **被 `withContext`/`async` 等切线程的协程才受益**；仍在同一线程恢复的协程即使不再捕获也无差别，因为
   ThreadLocal 本来就在。
3. **回退 weave 引擎未验证**（同上一条 5.1-5）。

## 六、Reactor/协程传播的回归闸门

```bash
bash scripts/verify-reactive-context.sh          # 全量：传播用例 + sabotage 对照 + 源码扫描
bash scripts/verify-reactive-context.sh --fast   # 跳过 sabotage 对照
```

闸门做四件事：(1) 用 `weaver-girl-plugins-tests` 跑 `ReactorContextPropagationIntegrationTest`（4 例）与
`KotlinContextPropagationIntegrationTest`（3 例），要求逐类 0 failure/0 error/0 skipped；(2) 用
`-Dweavergirl.reactive.sabotage=true` 把插件配置成 `propagateContext=false` 再跑同一批断言，要求**必须失败**
且失败文案命中各绿例的断言文本 —— 保证通过不是因为「断言写空了」；(3) 源码扫描：用例里真的
`ThreadContext.put` → 切线程 → `ThreadContext.clear` 后再断言，且两个插件 `src/main` 不得出现
`reactor/`、`kotlin/`、`kotlinx/`、`org.reactivestreams/` 的 import（零编译依赖成立）；(4) 装了 stale 插件
jar 时先重新 `install`（模型跑的是 `~/.m2` 里的 jar，不是 `target/classes`）。

## 七、最佳实践

1. **选择合适的传播层**：单次调用用 Attachment，同线程用 ThreadContext，跨线程用 ContextPropagators，进程级用 GlobalContext
2. **防止 ThreadLocal 泄漏**：使用 ContextScope + try-with-resources 或 ContextPropagators.wrap()
3. **异步上下文传播**：使用 ContextExecutorService 或 ContextCompletableFuture

## 八、总结

手动层（Attachment / ThreadContext / GlobalContext / ContextSnapshot）负责你自己的代码边界；Executor 集成
负责线程池；两个 observability 插件负责你无法插手的框架内部异步边界（Reactor、Kotlin 协程），且默认开启、
有回归闸门保底。框架内部异步边界之外的部分（例如非 `dispatch` 的协程恢复、plain `Subscriber`）按上面的
限制清单处理。
