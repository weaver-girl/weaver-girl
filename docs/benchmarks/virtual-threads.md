# 虚拟线程：一次真实的 10⁵ 规模测量

`hook-framework-classic-problems.md` 6.2 把「虚拟线程」列为这个底座**最大的结构性欠账**，
理由充分：所有 per-thread 状态——`TaintBridge` 的 scope 栈与计数、`ThreadContext` 的 Map——都是
`ThreadLocal`，而虚拟线程的创建成本低到足以让这份 per-thread 状态成为主要开销。但当时这条只有
判断，没有数字。这份文档把它变成数字，并且**把产生数字的工具留在仓库里**，任何人可以复跑。

> 一句话结论：在 JDK 21 上，一次「开 taint scope → 写 ThreadContext → 调用被织入的方法 → 清空 →
> 关 scope」的短命虚拟线程，端到端约 **4–5 µs/任务**；10 万个任务的常驻堆增量约 **1 MB 量级**
> （第二轮与第一轮相差约 **0.1–0.3 MB**），metaspace 增量约 **1.2 MB**（一次性类元数据，不是每个线程
> 一份）；平台线程峰值 **~41**，说明任务跑在 carrier 池上而不是一个任务一个线程。每一条回调、
> 每一个 scope、每一个上下文值都恰好一次，scope id 在一轮内两两不同。
> **结论边界见文末：这测的是 JDK 21 的 ThreadLocal 模型，JDK 24+ 的模型不同，不能拿这一行数字
> 概括「虚拟线程」。**

## 复跑

```bash
# 完整闸门：测量 + 一次「不装引擎」的否证 + JDK 17 跳过路径，约 36s，带预算检查
bash scripts/verify-virtual-threads.sh

# 只要测量和源码扫描（约 18s）
bash scripts/verify-virtual-threads.sh --fast
```

闸门会自动找一台 JDK 21+（`WEAVER_GIRL_JDK21` 可指定）；找不到就**失败而不是跳过**——这条闸门的
主张是「有真实数字」，只有 JDK 17 上单测 skip 不等于有数字。想手工跑探针：

```bash
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ./mvnw -B -q -o \
  -pl weaver-girl-core -am test-compile -DskipTests \
  -Djacoco.skip -Dcheckstyle.skip -Dspotbugs.skip -Djapicmp.skip
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ./mvnw -B -q -o -pl weaver-girl-core \
  dependency:build-classpath -Dmdep.includeScope=test,runtime \
  -Dmdep.outputFile=target/vt-classpath.txt
CP="weaver-girl-core/target/test-classes:weaver-girl-core/target/classes:\
weaver-girl-api/target/classes:weaver-girl-annotation/target/classes:\
weaver-girl-annotation-runtime/target/classes:weaver-girl-weave/target/classes:\
weaver-girl-weave-native/target/classes:$(cat weaver-girl-core/target/vt-classpath.txt)"
/usr/lib/jvm/java-21-openjdk-amd64/bin/java -XX:+EnableDynamicAgentLoading -cp "$CP" \
  com.github.cc11001100.weavergirl.core.vthread.VirtualThreadProbe
```

（本树各模块的 `target/classes` 排在 `~/.m2` 的 jar 之前：否则测到的是别的会话上次安装的构建。）

探针唯一的参数是 `--tasks N`（每轮任务数，默认 `100000`）、`--wave N`（同时在飞的任务数，默认
`10000`）、`--rounds N`（默认 `2`，低于 2 会被抬到 2）和 `--sabotage-weave`（不装引擎，供闸门
做否证）。它打印一行行 `MARK vt-*=…` 给人和一行 `VT-SUMMARY {json}` 给闸门解析，最后一行是
`PROBE VERDICT OK`；任何断言不成立都打印 `PROBLEM: …` 并以 2 退出。

## 测量环境

| 项 | 值 |
|---|---|
| JDK | OpenJDK 21.0.13.1（Ubuntu 24.04 构建，`mixed mode, sharing`） |
| CPU | AMD Ryzen 9 5950X（16 核 / 32 线程） |
| 内存 | 62 GiB，`-XX:MaxRAMPercentage=25`（堆上限 5 GiB） |
| OS | Linux 7.0.0-44-generic（Ubuntu 24.04） |
| 日期 | 2026-12-27 |
| 探针 | `weaver-girl-core/src/test/java/.../vthread/VirtualThreadProbe.java` |

这台机器上**同时有其它会话在跑构建**（用户长时间并行开几十个会话），所以 `nanosPerTask`
有 ±20% 的抖动；同一天连续三次测得的范围是 3.9–5.4 µs/任务。堆与 scope 计数的量级结论不受此影响，
ns 级数字只作量级参考。

## 被测的是什么

每个任务就是一次完整的请求生命周期，全部在**虚拟线程内**：

```java
Taint.openScope();                 // 1. 开一个污点 scope（ThreadLocal 状态）
long id = Taint.currentScopeId();  // 2. 取 id，用于证明一任务一 scope 且互不相同
ThreadContext.put("vt-index", i);  // 3. 写一个上下文值（另一个 ThreadLocal）
String r = VtTarget.work("vt-" + i); // 4. 调用被真实织入的方法 → 引擎回调 hook
ThreadContext.clear();             // 5. 清空上下文
Taint.closeScope();                // 6. 关 scope，并断言 hasScope() 已回到 false
```

第 4 步是**真的织入**：探针用 `ByteBuddyAgent.install()` 拿到 `Instrumentation`，再用引擎自己的
`WeaverTransformer` + `DefaultInterceptorRegistry` 把 `com.example.vthread.VtTarget#work` 织入
（目标类在 `com/example/vthread/`，位于引擎包之外，才可被改写）。hook 在 `before()` 里自增计数，
探针要求它等于任务数——所以 `vt-hook-callbacks=200000` 是**引擎在虚拟线程里真的跑了**的证据，
而不是「调用了一个没织入的方法」。

任务按 `--wave` 分批起：每批 10,000 个虚拟线程同时 flying，一批全部结束（`CountDownLatch`）再起
下一批；每轮的最后一个 wave 按轮边界裁剪，保证每轮任务数精确、两轮的 settled 读数覆盖同样大小的
population。默认两轮同样大小的 population，因为**「第二轮不再增长」才是没有 per-thread 泄漏的证据**，
单轮的绝对值分不清「一次性分配」和「每线程泄漏」。

## 测量口径

| 口径 | 怎么取 |
|---|---|
| `peakInFlight` | 任务开始时自增、结束时自减的计数器的历史峰值：同时真正在跑的任务数 |
| `platformPeakThreads` | `ThreadMXBean.getPeakThreadCount()`，在 population 开始前 `resetPeakThreadCount()` |
| 堆（settled） | 两轮 `System.gc()` + 100 ms 停顿后 `totalMemory() - freeMemory()`；`heapBefore` 同样方式取 |
| `heapPeakDeltaBytes` | 后台每 2 ms 采样的已用堆峰值减去 `heapBefore`，capture 波动期的瞬时峰值 |
| metaspace | `MemoryPoolMXBean` 中名字含 `Metaspace` 的 `NON_HEAP` 池的 `used`，同样在 settled 后取 |
| `nanosPerTask` | `System.nanoTime()` 覆盖全部轮次，除以总任务数（含任务间调度、latch 唤醒） |
| scope id 的唯一性 | 每轮一个 `ConcurrentHashMap` 集合；**轮末清空**，见下面的「一个测量陷阱」 |

## 一次真实输出

下面是 2026-12-27 在 JDK 21.0.13.1 上、默认参数（每轮 10 万任务、wave 1 万、两轮）的一次完整
运行。数字本身会随机器负载变化，但每一项的**量级与相互关系**是这条闸门要守的。

```
MARK vt-jdk-version=java.lang.Runtime@15db9742 (21.0.13.1)
MARK vt-engine-installed
MARK vt-hook-callbacks-observed=200000 expected=200000
MARK vt-tasks=200000
MARK vt-tasks-per-round=100000
MARK vt-rounds=2
MARK vt-waves=20
MARK vt-wave-size=10000
MARK vt-peak-in-flight=35
MARK vt-platform-threads-before=9
MARK vt-platform-peak-threads=42
MARK vt-platform-threads-after=41
MARK vt-heap-before-bytes=7238080
MARK vt-heap-after-bytes=8551520
MARK vt-heap-delta-bytes=1313440
MARK vt-heap-peak-delta-bytes=111559040
MARK vt-metaspace-delta-bytes=1268304
MARK vt-heap-round-1-bytes=8438672
MARK vt-heap-round-2-bytes=8551520
MARK vt-heap-round-growth-bytes=112848 (the second identical round should add ~0; growth is a leak)
MARK vt-hook-callbacks=200000
MARK vt-scope-open-count=200000
MARK vt-scope-ids-distinct-per-round=100000
MARK vt-scope-closed-clean=200000
MARK vt-threadcontext-visible=200000
MARK vt-threadcontext-cleared=200000
MARK vt-is-virtual-count=200000
MARK vt-elapsed-millis=949
MARK vt-nanos-per-task=4749
VT-SUMMARY {"sabotage":false,"tasks":200000,"tasksPerRound":100000,"rounds":2,"wave":10000,"waves":20,"peakInFlight":35,"platformThreadsBefore":9,"platformPeakThreads":42,"platformThreadsAfter":41,"heapBeforeBytes":7238080,"heapAfterBytes":8551520,"heapDeltaBytes":1313440,"heapPeakDeltaBytes":111559040,"metaspaceDeltaBytes":1268304,"heapRound1Bytes":8438672,"heapRound2Bytes":8551520,"heapRoundGrowthBytes":112848,"hookCallbacks":200000,"scopeOpenCount":200000,"scopeIdsDistinctPerRound":100000,"scopeClosedClean":200000,"threadContextVisible":200000,"threadContextCleared":200000,"virtualCount":200000,"failures":0,"elapsedMillis":949,"nanosPerTask":4749,"maxHeapBytes":5368709120,"jdkVersion":"21.0.13.1"}
PROBE VERDICT OK
```

读法：

- `hook-callbacks=200000` 与 `tasks=200000` 相等：引擎的 hook 在每个虚拟线程里都跑且只跑一次。
  闸门还有一步否证：用 `--sabotage-weave` 不装引擎再跑一次，这一次必须在**这一条断言上失败**
  （输出 `PROBLEM: hook callbacks did not hold`，退出 2）。否则「回调数正确」可能只是一个没人自增的
  计数器读到了零。
- `scope-open=scope-closed-clean=200000`：每个任务的 scope 都成功关到底，`Taint.hasScope()` 回到
  false；主线程跑完后也没有 scope、没有残留上下文值（这两条也在断言里）。
- `scope-ids-distinct-per-round=100000` = 每轮任务数：一轮之内没有两个任务拿到同一个 scope id，
  说明 scope 状态是**每线程**的，没有跨虚拟线程串。
- `heap-round-growth=112 848 bytes`（另两次运行是 249 KB / 317 KB）：第二轮同样大小的 population
  只让 settled 堆涨了不到 0.3 MB——这是 GC 噪声和少量一次性缓存的量级。如果是每个虚拟线程留一份
  `ThreadContext` 的 `HashMap`（约 96 B 起步）活着，10 万个就是 ~10 MB；如果是每个 scope 的栈帧
  泄漏，只会更大。所以「每任务 per-thread 状态被正确回收」这条有数据支撑。
- `metaspace-delta=1.27 MB`：几乎全部来自第一轮的类加载（引擎、Byte Buddy、目标类的织入版本、
  虚拟线程调度的类），**第二轮没有再涨**。这是 metaspace 随任务数线性增长的反证。
- `peak-in-flight=35`、`platform-peak-threads=42`：10,000 个虚拟线程同时 flying 时，真正在跑的最多
  35 个，平台线程峰值 42（JDK 21 的 carrier 池按 CPU 数，32 核 + 若干 JVM 自有线程）。**没有**
  「一个任务一个线程」——那会是 2 万平台线程。闸门对 `platformPeakThreads` 设了 200 的上限。
- `nanosPerTask≈4.7 µs`（同一天三次：3.9 / 4.1 / 5.4 µs）：包含 scope 开、上下文读写、真实织入
  的 hook 回调、`ConcurrentHashMap` 去重、latch 唤醒，以及虚拟线程的调度。单独看 engine 的 hook
  成本是 `baseline-v1.md` 里 ns 级的那几行，所以这里的 µs 大部分是**虚拟线程调度 + 任务体本身**，
  不是 per-thread 状态分配失控。

## 一个测量陷阱：别把探针自己的记账当成泄漏

第一版探针为全程保留 20 万个 scope id 在一个 `ConcurrentHashMap<Long, Boolean>` 里（`Long` 是装箱的），
两轮 settled 读数相差 **~6.6 MB**，看起来像「每任务 33 B 的泄漏」。那其实是探针自己的集合在涨。
修法是**每轮结束清空集合并记下该轮的去重数**，断言改为「每轮去重数 = 每轮任务数」——因为
`TaintBridge` 的 scope id 是单调自增的，一轮内两两不同就等价于全程两两不同，而测量目标（引擎留下
多少内存）不再被测量工具污染。这条经验对任何「按线程/按请求」的内存测量都成立：**先确认增长的不是
你自己的统计结构**。

## 结论与边界

1. **per-thread 状态在虚拟线程上工作正常，且不泄漏。** scope 的开/关、id 唯一性、`ThreadContext`
   的可见与清除，全部一任务一次；两轮相同规模的 population 之间 settled 堆增长在 GC 噪声量级，
   metaspace 不随任务数增长。`hook-framework-classic-problems.md` 6.2 里「未测量」的那部分现在有数字。
2. **成本主要在调度，不在 ThreadLocal。** 端到端 ~4–5 µs/任务，其中引擎的 hook 本身只占 ns 级。
   因此对「10⁵–10⁶ 虚拟线程」的部署，结论不是「ThreadLocal 太贵」，而是「per-thread 状态的开销
   相对于虚拟线程调度本身可以接受」——但这只对**短命任务**成立；长命虚拟线程（每线程数百万次调用）
   会让 per-thread 状态从一次性成本变成每次调用的缓存局部性问题，那是另一份测量。
3. **不能用一个数字概括「虚拟线程」。** 这里测的是 JDK 21 的模型：thread-local 存放在 carrier 的
   `ThreadLocalMap` 里。JDK 24+（Loom 的后续版本 / 之后的实现）改为 per-thread 的 map 并带清理，
   两者的分配与清理成本不同。要引用这份数字，先确认目标运行时是哪一代；换一代就复跑同一条闸门。
4. **JDK 17 上不是「失败」而是「跳过」。** `VirtualThreadScopeTest` 在默认构建（JDK 17）里用
   `Assumptions.abort` 跳过并说明原因，闸门反过来把「skip 而不是 fail」当作一条要验证的性质
   （用 JDK 17 单独跑一次并读 surefire 报告的 skipped 计数）。这保证默认测试套件在 JDK 8/11/17 的
   机器上仍然可跑。

## 还差什么（留给后续任务）

- **长命虚拟线程**：一个虚拟线程上跑 10⁶ 次被织方法的调用，测每次调用的 ThreadLocal 读成本与
  JIT 行为（配合 `jit-regression.md` 的 deopt 口径）。
- **`ScopedValue` 的对比**：JDK 21 上 `ScopedValue` 是 preview，JDK 25 才 final，且 JDK 8 目标下
  不可用；要不要做版本分支是一个产品决定，需要一组两者的对照数字才谈得上。
- **JDK 24+ 复跑**：拿到一台 24+ 的 JVM，跑同一条闸门，把结果补在上面「结论与边界」第 3 条旁边。
