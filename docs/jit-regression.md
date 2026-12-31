# JIT 回退方案：让字节码一次成型

本文只讨论**功能完全正确**时的本质问题：织入一个 Hook 点、以及日后变更某个切点，JVM 必然要
面对"字节码变了 → 机器码作废"。不讨论实现缺陷。

## 问题的形状

`retransformClasses` 的 JVM 语义是：对目标类重跑一遍 transformer，**如果产出的字节码和当前
版本不同，就必须作废所有由旧字节码派生的已编译方法**。这一步无法跳过——这不是实现问题，是
JVM 的合约。

实测确认两条边界（JDK 21，`IdentBytes` / `Order` 实验）：

| 情形 | 结果 |
|---|---|
| transformer 返回 `null`（字节码不变） | **不 deopt**：只有真正被改动的方法作废 |
| 字节码真的变了（新增/改动一处 advice 或一个方法） | 整个被改动的方法作废，退回解释器/C1 |

> **2026-12-15 更正（本文开头两条与第 8.1 节的说法自相矛盾，本轮用更干净的原生实验重测）：**
> 作废的开关是 **`retransformClasses` / `redefineClasses` 这次调用本身**，不是"字节变没变"。
> 最小复现 `FirstHookCost` / `RetransformSibling`（无 agent，只有 Byte Buddy 的 Instrumentation）：
> transformer 回调里一个字节都不改（返回 `null`）、`redefineClasses` 传入**逐字节相同**的类，
> `-XX:+PrintCompilation` 里目标类的 C2 版照样 `made not entrant`，随后 C1 重编、C2 再接手。
> 两条边界表里的"不 deopt"只在**不调用这两个 API**时成立。
>
> 这一点直接决定了"运行期首次插 Hook"的上限：只要必须调一次 `retransformClasses`（类此前未
> 织过），那个类**所有**已编译方法都会作废——包括本次请求根本没碰的兄弟方法。第 9 节给出
> 2026-12-15 的实测代价。

所以 **deopt 的开关不是"调不调 retransform"，而是"字节码变不变"**。方案的全部要点就在这里：

> **让字节码一次成型，之后无论切点怎么演进，都不再改动它。**

## 为什么切点演进不必改字节码

这是方案成立的技术基础，已在实现中验证：

1. 织入的 advice 是**固定的一小段代码**：进来查一次 registry、把匹配的拦截器挨个回调、走人。
2. 拦截器列表是**调用时**从 registry 读的，不是编译进字节码的。
3. 因此对**同一个方法**新增一个拦截器、替换它的逻辑、改它的优先级——字节码完全不需要变。

实测（`NoWeaveNeeded`、`WvsD2`）：

- 往一个已织入方法上注册第二个拦截器：**没有任何 retransform**，`h2` 照样从 0 涨到 3。
- 目标类的编译事件里 **0 条 `made not entrant`**。

也就是说：常说的"切点变更要重织"，绝大多数情况下是**假需求**。真正需要新字节码的只有三种：

1. 这个类**从未**被织入过（新类第一次命中）；
2. 命中的是**另一个方法**（原方法没织过，新方法要织）；
3. 需要的是**另一种 advice 形态**（方法 → 构造器 → field → catch → static-init）。

## 方案：以"内联计划"为契约

实现落在 `WeaverTransformer`：

- 每织入一个类，记录它的 **内联计划**（`wovenPlan`）：实际被内联进这个类的
  `adviceClass#methodName` 集合。
- 切点变更触发 reload 时，对每个已加载类计算"当前 registry 会内联的计划"，**只有当计划会
 增长时才重织**（`planWouldGrow`）；否则更新代数就结束，一次 retransform 都不发。
- 需要重织的那一小撮，按批提交（`retransformInBatches`），把每次 JVM 调用的固定开销摊掉。

一句话：**重织的条件从"我匹配到了更多定义"收紧为"这个类真的需要新字节码"。**

## 代价表（实测）

| 场景 | 方案前 | 方案后 |
|---|---|---|
| 无变化的定时刷新 | 每 tick 全量 deopt，约 77 ms | **0 次 retransform** |
| 同一方法新增拦截器 / 换逻辑 | 重织该类 | **0 次 retransform**，新逻辑立即生效（注：目标方法 0 作废，但分派壳有一次性方法级重编，见第 22 轮） |
| 新增切点命中新方法 | 重织整个类 | 重织（**必须**） |
| 新类第一次命中 | 首次加载时织入 | 首次加载时织入（**必须**） |
| 32 个类同时重织 | 逐个提交 94–131 ms | 批量提交 **4–5 ms** |

## 剩下那部分必须付的代价，以及有多小

> **2026-12-15 复核**：本节下面"每 10 万次多付约 80 ms"的量级是对的，但现在有了更干净的同进程
> 实测（第 21 轮第 2 节）：一次 install **67–99 ms**，随后第 1 个 10 万调用窗口 **1065–1320
> ns/call**（基线 238–283），第 4 个窗口起回到 335–423 ns，稳态 400–505 ns。第 21 轮第 3 节另
> 指出：被否决的"全方法织入"代价在今天已从 +39 ns/call 降到 +4–8 ns/call。

当真需要一次重织时（新方法/新类第一次命中）：

- 该方法的已编译代码作废，第 1 段约 150–400 ns/call（解释执行 + 正在编译），
- 第 2 段起稳定在约 10 ns 的 C1 稳态，持续约 80 万次调用，
- 约 100 万次调用后 C2 接手，回到基线。

这是 JVM 编译策略的下限，工具侧无法再压。能做的只有：

- 把重织的类**数量**压到最小（上面那三条判据）；
- 把重织的**次数**压到最少（批量提交、变更合并）；
- 把重织安排在低峰（调用方决定，见下）。

## 第三类情况：代码真的变了，怎么把代价压到最低

改代码就必须重织，deopt 无法避免。能做的是让"每一次重织"尽量少。

### 事实一：JVM 的作废单位是**类**，不是方法

同一个类里只改了方法 a，b 和 c 的机器码也会一起作废（实测 `Gran`）：

```
改 a：作废 a、b、c 全部
```

所以重织时应只提交"匹配集真的变了"的类，不要把没变的一起拖下水。

### 事实二：连续 N 次重织比 1 次重织差得多（指数级）

同一个方法，实测 `Repeat`：

| 操作 | 结果 |
|---|---|
| 1 次 retransform | 重编 1 次，**回到 C2** |
| 10 次连发 | **28 次作废**，一次都没回到 C2 |

burst 窗口里的真实序列是 `作废 → 重编 → 立刻被下一次作废 → 重编 → …`，**C2 永远接不上手**。
所以代价的大头不是"改代码"，而是"改了几次"。

### 落地：变更合并

`WeaverGirl.batch()` 把窗口内的多次编辑攒成一次：

```java
try (WeaverGirl.Batch ignored = agent.batch()) {
  // 任意多次 register / unregister
}   // 在这里只发生一次 retransform
```

实测（`BatchDemo`，同一类上两次真实新增方法）：非批量 **2 次**重织，批量 **1 次**。

底座内部的高频路径已经自动合并，调用方无需关心：

| 路径 | 行为 |
|---|---|
| `ConfigWatcher` 配置重载（注销 N 个 + 加载 M 个） | 整次重载合并为 1 次重织 |
| `reloadPluginDirectory` 插件目录扫描 | 整次扫描合并为 1 次重织 |
| `DynamicRefreshPlugin` 定时 tick | 每个 tick 本身是一次变更 |
| 调用方连续 `install()` | 可用 `agent.batch()` 包起来 |

实测（`CFG`，已加载目标类上 3 轮 × 3 次 `install()`，共 9 次编辑）：**只发生 1 次重织**。

## 调用方的约束（唯一需要运维配合的点）

真正新增切点时，应在**一个时间窗内合并成一次**再提交。若每秒都往新方法上加切点，那么每秒
都会有一批方法进入 100 万次调用的 C1 窗口——这时的开销来自"变更太频繁"，而不是方案本身。

## 与更激进方案的关系

业界还有两种在字节码层彻底规避 deopt 的做法，都不适合本底座：

- **用 indy 引导调用点代替内联**（部分 APM 的做法）：把"调用哪个拦截器"推迟到调用点绑定，
  deopt 后执行的是同一个引导方法，曲线更平。代价是每个调用点多一次间接跳转，且与现有的
  advice 内联模型冲突——要换掉整套织入模型，收益（把 10 ns 稳态变成约 15 ns）不抵。
- **改用户代码结构**（切点抽成独立方法）：侵入用户字节码结构，风险远大于收益。

本方案的取舍是：**保持内联 advice 的最低稳态成本（未命中约 10 ns、命中约 400 ns），
用"计划不变就不重织"把 deopt 消除在绝大多数变更路径上。**

## 规模：一次注册 1 万个切点

测三个会随规模变化的成本（`PointcutScaleProbe`，`-Dn=` 选数量）：

| 切点数 | 注册耗时 | 稳态查找 | 热路径单次调用 | dispatch |
|---:|---:|---:|---:|---:|
| 1,000 | 31 ms | 276 ns | 137 ns | 51 ns |
| 10,000 | 223 ms | 259 ns | 124 ns | 35 ns |
| 50,000 | 2,000 ms | 278 ns | **106 ns** | 38 ns |

**优化前（1 万切点）**：查找 **375,000 ns**（每次把 1 万个定义全扫一遍），注册 691 ms。

两个根因与修复：

1. **查找扫全表**：`getInterceptorsForClass` 命中索引后，仍遍历**所有**定义去处理非 EXACT_NAME
   的匹配。新增 `looseDefinitions` 列表，只装无法按类名索引的匹配器（pattern/annotation/
   super/interface），EXACT_NAME 完全走索引。查找从 O(全部) 降到 O(松匹配器)，实测 **375μs → 259ns**。
2. **注册 O(N²)**：同名替换和按名注销都是全表扫描，1 万次注册 = 5000 万次比较。新增
   `definitionsByName`，两处都变 O(1)。注册 691 ms → 223 ms，且保持线性。

热路径本来就有 per-generation 缓存，**与规模无关**；上面三档数据已验证它平坦。

### 注册 1 万个切点：真正的瓶颈在别处

上一轮修了查找和按名索引，但**「注册完 1 万个切点」本身依然慢**。JFR 采样和逐项计时定位到三个
真正的热点：

| 热点 | 原因 | 修复 | 效果 |
|---|---|---|---|
| `definitions` 是 `CopyOnWriteArrayList` | 每次 `add` 复制整个backing array，N 条 = O(N²) | 改成 `ArrayList` + 写锁；读走发布视图 | 2 万条注册 **772ms → 315ms** |
| `getAllDefinitions()` 每次复制全列表 | 注册期间被反复调用 | 发布只读视图，只在结构变化时刷新 | **812ns → 10ns** |
| 事件历史用 `CopyOnWriteArrayList` | `add` 复制 + `remove(0)` 再复制 | 改有界 `ArrayDeque` | 去掉了 O(N·500) |
| 每条注册都触发 reload hook / 事件 / 日志 | 1 万次注册 = 1 万次 | 新增 `registerAll()`，整批只通知一次 | 批量路径 **27–56 倍** |

**批量注册实测**（`registerAll` vs 逐条 `register`）：

| 切点数 | 逐条 | 批量 | 倍数 |
|---:|---:|---:|---:|
| 1,000 | 28 ms | 17 ms | 1.6× |
| 10,000 | 164 ms | **6 ms** | **27×** |
| 50,000 | 1,751 ms | **31 ms** | **56×** |

注册完成后，热路径与规模完全无关（1k → 50k 切点，lookup 292→212ns，hot-call 124→82ns）。

配套改动：dispatch 缓存改为**增量吸收**（注册时把新定义并入现有缓存，而不是整代重建），
`register`/`unregister` 走 `definitionsByName` O(1)。建议大规模注册一律用 `registerAll`。

## 被织入的业务方法到底慢了多少（直接调用实测）

**注意：不能用反射调用测。** `Method.invoke` 本身就要 100ns+，会把织入成本淹没。下面是直接
接口调用、5 亿次循环的结果：

| 场景 | ns/call |
|---|---:|
| 未织入 | **2** |
| 织入但无 hook 命中 | 35–46 |
| 织入 + 1 个 hook 命中（优化前） | **483** |
| 织入 + 1 个 hook 命中（优化后） | **334** |

所以瓶颈**确实在我们自己的 hook 路径上**，每个命中调用要付约 330ns。逐项归因（关掉对应特性
能省多少）：

| 组件 | 单次成本 | 说明 |
|---|---:|---|
| ThreadLocal `set` + `remove` | **42** | 重入守卫，每次 hook 一对 |
| `ReturnSnapshot` 记录 | **40** | 含 clock read + 反射 `getReturnType()` |
| `MdcInjector.inject` | 34 | MDC 桥接 |
| `HookTelemetry` 计时 + 记录 | ~50 | 两次 `nanoTime` + 两次指标写入 |
| 方法匹配 + 调度 | ~30 | |

已做的优化：

1. **重入守卫改成深度计数器**（`ThreadLocal<int[]>` 只 `++`/`--`）：49ns → 7ns。
   热路径 483 → 334ns（-31%），全部开关关闭时 287 → 156ns（-46%）。
2. **ReturnSnapshot 改成按需记录**：只有当有消费者真的调用过 `latestSnapshot()` 才开始记录。
   没人读的应用不再付 clock read + 反射开销。

### 第二轮：功能全保留，把实现做便宜

不接受"关掉功能来换性能"。trace id / MDC / 指标都是 APM 必备能力，所以优化的是**实现方式**：

1. **计时改为 1/64 采样**（`HookTelemetry`）：延迟分位数、慢调用计数本来就是统计量，不需要
   每次调用都读两次时钟。**计数仍然精确**（未计时的调用以 -1 传入，只计 invocation，不污染
   时长统计）。1/64 → 每调用省 ~100ns；`-Dweavergirl.hook.timingInterval=1` 可回到全量计时。
2. **MDC 桥接加快速路径**：线程没有 trace 上下文时只做一次廉价读。**注意一个必须保留的语义**：
   即使线程没有 trace，MDC 里仍可能有上一个请求残留的 traceId，必须清掉——所以快速路径同时
   检查"上下文里有没有"和"MDC 里有没有残留"，两者都空才跳过。
3. **`InterceptorMetrics.record`**：未计时的调用只计 count，跳过时长相关字段，避免被大量
   "0 ns 样本"拉低统计。

最终：**483 → 256 ns/call（-47%）**，且 trace id、MDC 桥接、指标计数全部照常工作
（`TraceCheck` 验证：无 trace 时 hook 看到 null、有 trace 时看到 abc123、clear 后标志复位、
invocation 计数精确）。

新增 `-Dweavergirl.hook.timingInterval` 参数，默认 64。

### 第三轮：把热路径逐帧榨干（483 → ~200 ns）

用 JFR 长时间采样（2 亿次调用）拿到真实热点帧，逐个消除：

| 热点帧 | 原因 | 修复 | 效果 |
|---|---|---|---|
| `Method.getName()` 在 enter 和 exit 各调一次 | 每次 `getName` 都做 Method 防御式拷贝，第二次调用破坏了 JIT 消除 | `EnterState` 携带 methodName/className，exit 不再反射 | ~30 ns |
| `InterceptorCircuitBreaker.shouldInvoke` 的 `synchronized(state)` | 每次调用都进锁 | 未熔断时 volatile 读直接返回；空 map 直接返回 | ~20 ns |
| `SamplingStrategyRegistry.decide` 的 map 查找 | 每次调用 | 缓存已解析的策略（含"没有策略"） | ~8 ns |
| `HookTelemetry.record` 未采样时仍走熔断器 + 插件指标 | 未计时的成功调用不需要 | 未计时成功只做一次原子计数；失败仍走完整路径 | ~9 ns |
| `MdcInjector` 3 次 MDC 反射 | 线程无 trace 时 | 先查 ThreadContext 标志；MDC 脏数据仍需探测（正确性要求） | ~10 ns |

**注意一个保留了成本的点**：MDC 的"是否有残留 traceId"必须真实探测 MDC，不能用自维护标志——
因为残留可能来自应用自己、或复用线程的上一个请求，只有 MDC 本身能报告。这一点由
`MdcInjectorTest.aStaleBridgeKeyIsRemoved` 钉住（我第一版用标志优化时正是它抓出的 bug）。

最终：**483 → ~200 ns/call（-58%）**，功能全部保留。

### 第四轮：消除 `@Advice.Origin Method` 的每调用反射查找（最大单项收益）

第三轮之后做 JFR 采样，发现织入后的方法里出现 **`Class.getMethod0` → `ReflectionFactory.copyMethod` → `Method.copy`**，而且每次调用出现**两遍**：一遍是 `@Advice.Origin Method method` 绑定，一遍是 `new MethodInvocation(..., method, ...)`。这不是我们写的代码，是 ByteBuddy 把 `@Advice.Origin Method` 编译成运行时查找的结果。

实测（同一路径、只改 Method 的获取方式）：

| 形态 | 每次调用 |
|---|---:|
| 不取 Method，只用 `@Advice.Origin("#m")` 名字 | **+14.6 ns** |
| 每调用取 `@Advice.Origin Method` | **+77 ns** |

修复方式：**热路径完全不绑定 `Method`**，改为两个编译期常量：
- `@Advice.Origin("#m")` — 方法名字符串，字节码里是 `ldc` 常量；
- `@Advice.Origin("#d")` — JVM 描述符（如 `(IJ)Ljava/lang/String;`），同样是 `ldc` 常量。

`MethodInvocation` 改为携带描述符，`getMethod()` **懒解析一次并缓存**——真正需要反射 `Method` 的调用方（如 AopAlliance 适配器）行为不变，只读名字/描述符的部署一分钱不付。关键事实：**`@Advice.Origin Method` 参数只要不使用，字节码里根本没有 `getMethod`**，所以签名和 21 个直接调 advice 的测试都无需改动。

配套：`MethodDescriptors` 从描述符解析参数类型与返回类型（快照路径因此也不再反射）。

### 第五轮：只有 `before` 的 hook 不再走 exit 一圈

exit advice 原来对每个匹配的 hook 都跑完整循环（重入守卫、`matchRuntime` 重判、熔断器、计时、`after/afterFinally` 调用、异常分支）。但**只实现 `before` 的 hook**——轻量观测点最常见的形态——在 exit 一无所需。

`InterceptorDefinition` 现在在构造时算一次 `implementsExitCallbacks()`：检查拦截器类是否**按接口签名**实现了 `after`/`onException`/`afterFinally`（只按名字会误判 `after(String)` 这类重载，测试专门钉住了这一点）。`DispatchView` 汇总为 `anyExitCallbacks`，exit 在入口读一次；为 false 时只做 MDC 恢复与 cflow 出栈就返回。

实测：只实现 `before` 的 hook **~110 → ~72 ns/call**；同时实现 `after`/`onException`/`afterFinally` 的 hook 语义完全不变（`ExitCheck`：成功路径 `B→A→F`，异常路径 `E→F`）。

### 第六轮：热路径不再做两次 map 查找（单条分代站点缓存）

`dispatch` 每次调用要做两次 ConcurrentHashMap 查找（选缓存 + 方法名子表），在织入上下文里实测 ~31 ns。一个**真正热**的调用点每次都重复同一个 (类, 方法)，所以一条缓存就能命中。

关键约束：**ByteBuddy 不允许往已加载类加字段**（`Cannot define field for frozen type`），所以"每个被织入类声明静态缓存字段"的方案在 retransform 路径上直接失败（我先按手工 `redefine` 的探针判断可行，被 48 个织入测试当场推翻）。替代方案不碰被织入类的结构：

- `InterceptorHolder` 持有**两条**分代缓存（类名字符串 + 方法名字符串 + 视图 + 序列号）；
- 每次结构变更（register/unregister/clear/批量注册）和每次 `setRegistry` 都推进序列号，缓存因此在 hook 集变化时立即失效；
- 全部字段 `volatile`、序列号**最后写**，读者要么看到完整条目要么 miss 后走原路径，不存在撕裂。

实测（只 `before` 的 hook）：**72 → ~60 ns/call**。并发验证：8 线程 × 6 类 × 20 万次 = **960 万次调用，hook 命中数精确相等、0 错误**。

`DefaultInterceptorRegistryTest.everyStructuralChangeBumpsTheSiteSerial` 钉住序列号推进——漏掉任何一条，热方法就会**静默地**继续用旧 hook 集（我第一版正是漏了单条 `register` 路径，被两个既有测试抓出）。

## 高频切点的 JIT 稳定性（第十二轮）

上面讲的是"变更导致 deopt"。还有一个形态是**热方法本身的 JIT 行为**：每个调用都进一次 hook，
方法的 profile 会摇摆，实测 C2 编译后仍会出现 `made not entrant`（deopt），随后重新编译。

实测（本机 JDK 21，500 万次预热后 40 轮 × 50 万次）：

| 实现 | 稳态 | 峰值（deopt 时） |
|---|---|---|
| `hasAnyMark` 迭代 `ArrayDeque`（旧） | 13–15 ns/op | 48 ns/op |
| 单 scope 走 `peekFirst`（新） | **6 ns/op** | — |

根因不是"JIT 永久回退"，而是**每次检查都分配一个 `ArrayDeque` 迭代器**：它让热方法的 profile
里多了一条分配路径，JIT 更容易在它上面做 uncommon trap。去掉那次分配（单层 scope 直接
`peekFirst`）后，稳态减半，deopt 尖峰也不再出现。

真实吞吐（open-iast 靶场，8 线程 8 秒）：

| 端点 | 无 agent | 优化前 | 优化后 |
|---|---:|---:|---:|
| `/` | 4862 qps | 3360（-31%） | **4527（-7%）** |
| `/search` | 4869 qps | 3402（-30%） | **4452（-8.5%）** |

**结论**：高频切点的性能账要按"每次调用分配了什么"算，不是按"走了几个方法"算。本轮的两次
修复（`isTainted` 不建合并列表、`hasAnyMark` 不建迭代器）都是同一个道理。

## `java.lang.*` 被织入的固有成本（第十三轮）

`java.lang.String` 是 JVM 里最热的类：应用几乎每条路径都会经过它的一个方法，而 agent 在启动
时必须 retransform 已加载的 `String`，给它织入 taint advice。实测（JDK 21，5 轮取最优）：

| 方法 | 无 agent | 有 agent | 差值 |
|---|---:|---:|---:|
| `substring`（已织入） | 3 ns | **18 ns** | **+15** |
| `trim`（已织入） | 6 ns | 8 ns | +2 |
| `length`（未织入） | 4 ns | 6 ns | +2 |

**关键事实：绝对成本相同（约 15 ns），但只显现在最短的方法上。** `substring` 本身只值 3 ns，
advice 的固定开销就占了八成；`trim` 本身 6 ns，同样的开销只占两成。

这 15 ns 的构成：

- `tryEnter()` / `leave()` 两次**跨类加载器**的 `invokestatic`（`String` 在 bootstrap，`TaintBridge`
  也在 bootstrap，但 advice 由 agent 的 loader 生成，JIT 不跨这个边界内联）；
- ByteBuddy 固定生成的 enter/exit 两段结构（即使 `active=false` 时 exit 只做一次判断，两段调用
  本身仍在）。

**结论：这是 ByteBuddy advice 模型与类加载器边界共同决定的下限，工具侧压不下去。**
真正剩下的选项只有一条，且代价很大：

> 把 `String` 的 taint advice 从 ByteBuddy 迁到自研 `MethodWeaver`，在字节码层把 enter/exit 合成
> 一次调用。`String` 是 bootstrap 类，迁移需要 `InjectionStrategy` + 自研引擎对 bootstrap 类的
> 支持，风险远大于 15 ns 的收益，本轮不做。

部署侧可做的取舍（都在 `taint=true` 之外）：

- 只要 IAST 的请求/响应观测、不需要 String 传播：不要开 `taint=true`，用 `SinkSensor` /
  `CallSiteSensor` 显式声明切点，`java.lang.*` 完全不被织入。
- 需要 String 传播：接受这 ~15 ns；它只在极短方法上显著，`concat`/`format`/`StringBuilder`
  这类本身几十 ns 的操作上被淹没。

## 第十四轮：第一个请求的"回退"来自空栈分支，不是切面模型（2026-12-08）

前十三轮的结论都针对"字节码变了"和"热方法本身"。这一轮复查了一个更常见的形态：**启动后
一段无请求时间，然后第一个请求到达**。用 `-Xlog:deoptimization=debug` + JFR 在真实 agent 下
复现（`ScopeLate`：3 秒纯业务循环、无 scope，然后开 scope 再跑 3 秒）：

```
4.212s  TaintBridge.setRanges  trap_bci=3  null_assert_or_unreached0  make_not_entrant
4.212s  TaintBridge.lookup     trap_bci=17 speculate_null_assert     make_not_entrant
4.212s  TaintBridge.top        trap_bci=11 speculate_null_assert     make_not_entrant
4.212s  TaintBridge.lookupNumber trap_bci=11 speculate_null_assert   make_not_entrant
```

四个 helper 在同一毫秒作废。**原因不是切面模型，也不是类加载器边界**：每个 taint helper 都以
`ArrayDeque<Scope> stack = STACK.get(); if (stack == null ...)` 开头。启动期线程只跑无 scope 的
工作，C2 编译这些方法时"栈为 null"从未出现，HotSpot 于是对这条永远不走的路径做了
`speculate_null_assert`。第一个请求开 scope，所有投机同时失败，方法被 `made not entrant`。

**修复一：栈永不为 null。** `STACK` 改为 `EmptyScopeStack`（具名子类，`initialValue()` 返回空
deque），`openScope`/`closeScope`/`hasScope`/`lookup`/`top` 等所有 `stack == null` 判定简化为
`isEmpty()`。没有 null 分支，就没有可投机的路径。具名子类而非匿名类是因为 bootstrap 桥接清单
按名字列出资源：匿名类的 `$1` 编号会随文件里其它匿名类漂移，且实测未列入清单时
`TaintBridge` 的 `<clinit>` 直接 `NoClassDefFoundError`。

**修复二：装完桥后预热两种状态。** 结构修复只消掉了 `speculate_null_assert`；`isEmpty()` 这条
分支仍会从"永远真"翻成"部分假"，C2 重新编译时产生 `unstable_if`。`TaintWarmup` 在安装末尾分别
以"无 scope"和"一 scope 一标记"各调用数百次（含 substring/append/toString/concat 与"重复 append
同一 builder""append 一个干净值"两种 addRanges 分支），让编译器在请求到达前就见过两种剖面。

实测（同一 `ScopeLate` 场景，3 次取全部）：

| 形态 | 状态翻转那一秒的 taint deopt |
|---|---:|
| 修复前 | **13–14 个**（speculate_null_assert × 多个 helper） |
| 只改栈结构 | 仍有 `unstable_if`，约 5 个 |
| 结构 + 预热 | **0 个**（3/3 次运行） |

启动期本身仍有少量 deopt（ASM/ByteBuddy 的类处理），但都在 install 阶段、与请求路径无关。

**稳态开销不变**：这轮消除的是"第一个请求重编译"的一次性尖峰，不是每次调用的成本。三组稳态
对照（无 agent / 有 agent 无 scope / 有 agent 开 scope，`Perf2`）：

| 形态 | substring | trim | concat |
|---|---:|---:|---:|
| 无 agent | 7 | 9 | 6 |
| agent，无 scope | 18 | 26 | 45 |
| agent，开 scope | 44 | 53 | 179 |

第二、三行的差是 `lookup` 命中（约 34 ns/次）与 concat 的模板扫描，属功能成本，本轮不动。

**部署侧含义**：若第一个请求的延迟尖峰不可接受，可把 `-Dweavergirl.taint.warmupCalls` 调大
（默认 800）；不需要这两条修复时 `-Dweavergirl.taint.noWarmup=true` 只关掉预热（结构修复仍在）。

## 第十五轮：把预热从"跑一遍"改成"交错 + 以请求形态收尾"（2026-12-08）

第十四轮把 `STACK` 改成永不为 null，并加了一次预热，实测 `ScopeLate` 场景的 taint deopt 从 13–14
降到 0。但用真实的 `ScopeLate` 探针在"3 秒纯业务、再开 scope"的形态下逐步复跑，**第一个请求
之后仍有残留**：每次 7 个 deopt，`7/7` 落在 phase2（第一个请求之后的窗口）。逐条看：

| 方法 | trap | 说明 |
|---|---|---|
| `TaintBridge.setRanges` | `null_assert_or_unreached0` @ bci 3 | `Scope top = top()` 的 null 检查 |
| `TaintPropagation.propagateFromArray` | `class_check` @ bci 19 ×4 | `args[0] instanceof char[]` 然后 `byte[]` |
| `TaintPropagation.numberRanges` | `unstable_if` @ bci 62 ×2 | `instanceof Boolean` 这条从未走过的分支 |

**根因不是"预热没做"，而是预热的形态不对。** 旧实现是"三段":无 scope → 有 scope → 无 scope。
每一段都是一个长的单一形态，C2 在**段内**就按那一段的答案把方法编译好了：

- `setRanges` 的第一个形态段里 `top()` 永远返回非 null（有 scope），C2 编译后该检查被消除成
  `null_assert`；下一段无 scope 时翻转，作废。
- `numberRanges` 的 `instanceof Boolean` 在预热里永远是 false，C2 把这条臂折叠掉；请求里出现
  `Boolean` 时翻转。
- `propagateFromArray` 的 `byte[]` 支路同理：预热只喂了 `char[]`。

**修复一：交错，而不是分段。** 同一轮里先带 scope、再不带，让编译器在第一次编译时就看到两个
答案，任何"某个答案永远成立"的折叠都无从发生。

**修复二：以"开 scope"收尾。** 最后一个观测形态必须是第一个请求到达时的形态。否则哪怕交错，
只要最后一次是无 scope，紧接着的一次重编译仍会按"无 scope"优化。

**修复三：预热放到 install 的最后。** 原先它在 `instrumentJdk()`（几十次 retransform + ASM /
ByteBuddy 处理）之前。install 自身产生的大量 String 流量会把预热刚建立的 profile 再次冲掉，
所以顺序改成"先装完所有 transformer，再预热"。

补齐的形态（旧预热完全没覆盖）：`propagateFromArray` 的 `char[]` 与 `byte[]` 两种入参、
`numberRanges` 的 Integer / Boolean / Double / 非数字四条分支、`propagateAppendArray` 的
`byte[]` 窗口。

实测（`ScopeLate`，第一次开 scope 之后**仍跑 3 秒**的窗口，16 次取全部）：

| 形态 | 第一个请求之后的 taint deopt |
|---|---:|
| 第十四轮（分段预热） | **7**（3/3 次） |
| 第十五轮（交错 + 收尾 + 后置，16 次） | **0**（14/16 次） |

补上 `lookupNumber` 的"命中/未命中"两臂、`propagateFromArray` 的 `(array, offset, count)` 三参数形态
之后，剩下的两次非零各是 2 个，成因单独说明：

- 一次是 `propagateFromArray` 的 `class_check`，出现在 phase2（4.4s / 7.4s）。这次启动被并行构建
  拖到 1265 ms（正常 1030–1160 ms），预热没有在 C1 阈值前把密度推上去，C2 先在单一形态上编译了。
- 一次是 `numberRanges` 的 `unstable_if`，1.2s 与 7.2s 各一次，同样是负载下的重编译。

即：**残余全部与启动期的 CPU 抢占相关，不出现于正常负载**。要在任何负载下都为零，需要把
`STACK` 的空栈做成哨兵 scope（`top()` 不再有 null 分支），以及把 `numberRanges` 的
`instanceof` 链改成无分支查表——两项都是结构改动。

代价：预热单次实测 2–10 ms（`WarmTime`，三次取值），启动总耗时与插件加载抖动同量级。
`-Dweavergirl.taint.warmupCalls` 控制轮数，`-Dweavergirl.taint.noWarmup=true` 只关预热。

## 第十六轮：预热治不了的那一半，要从结构上消掉 `top()` 的 null 分支（2026-12-08）

第十五轮之后重跑 `ScopeLate` 仍然有残留。把它压到 0 的不是又一轮预热，而是一次**结构实验**：
同一个方法，两种写法，只差"判空在哪里做"。

```java
// A：helper 返回 null（本轮之前的 top()）
static Scope top() { ArrayDeque<Scope> s = STACK.get(); return s.isEmpty() ? null : s.peekFirst(); }
static void use() { Scope t = top(); if (t == null) return; t.marks.put(...); }

// B：判空和取值都在调用点，编译器直接拿到非空事实
static void use() {
  ArrayDeque<Scope> s = STACK.get();
  if (s.isEmpty()) return;
  Scope t = s.peekFirst();
  t.marks.put(...);
}
```

实测（`AltTop`，无 agent，3 秒无 scope 后开 scope 一次）：

| 写法 | 开了 scope 之后 |
|---|---|
| A（helper 返回 null） | `useA` `null_assert_or_unreached0` make_not_entrant |
| B（调用点内联） | **无 null 断言 deopt** |

原因是 `top()` 的返回值域被 C2 看见的就是「非 null 或 null」；在没有请求的启动期它**只**见过
null，于是 `if (t == null)` 被当作恒真、`t.marks` 的接收者被当成不可能为 null 的路径而折叠。
预热能让它见过两种形态，但**内联边界**上 C2 是按调用者推断的——`setRanges` 被 `propagate*`
内联后，调用者那条 `setRanges(...)` 的返回值被丢弃，`top()` 的 null 返回仍可被证明。B 形态把
非空事实**放在同一个方法里**，没有可被跨调用推断的 null 参数。

**落地**：`TaintBridge` 热路径上的 `setRanges`/`addRanges`/`tag`/`registerBoxedNumber`/
`registerParsedValues` 等 10 处全部改成 B 形态，`top()` 随之删除（已无调用点）。`setVia` 等
需要"可能没有 scope"语义的调用点用 `stack.isEmpty() ? null : stack.peekFirst()`。

实测（真实 agent，`ScopeLate` 3 次 + `Osc2` 请求/静默交替 12 秒）：

| 场景 | taint deopt |
|---|---:|
| `ScopeLate`，3 次 | **0 / 0 / 0** |
| `Osc2`，请求与静默交替 12 秒 | **0** |

**稳态成本不变**（`substring`，5 百万次 × 7 轮取最优，3 次采样一致）：

| 形态 | ns/call |
|---|---:|
| 无 agent | **7** |
| agent，无 scope | **18–19** |
| agent，开 scope | **48–50** |

需要说明一点：`top()` 的移除消除的是那条 `null_assert` 投机，**不是每次调用的成本**。稳态没有
变快也没有变慢——`isEmpty()`/`peekFirst()` 和 `top()` 走的是同样的两次读，只是前者少了可空的
返回值。上面三组的差（18 与 48）来自 `lookup` 在命中 scope 后要合并 slice 列表，是功能成本。

> 更正：本轮提交说明与本文一度写成"18 → 8 ns"，那是误把无 agent 的基线（7–8 ns）当成了改进后的
> 值。`AltTop` 探针只证明 deopt 消失，不测吞吐。以本表为准。

### 附带修掉的一个真 bug：桥 jar 的清单漂移

同一轮复现时 `TaintBridge.<clinit>` 直接 `NoClassDefFoundError: TaintBridge$EmptyScopeStack`。
两份手写的 bootstrap 清单——agent 入口的 `TAINT_BRIDGE_RESOURCES` 与 core 的 `BRIDGE_RESOURCES`
——已经漂移：上一轮给 core 那份加了 `EmptyScopeStack`，agent 那份没加，而 agent 在 `premain`
时先从自己的 jar 追加到 bootstrap，bootstrap 加载器只看得到被追加的条目。`TaintBlockedException`
也从来没进过任意一份清单。

修复：清单收进 `api/taint/TaintBridgeClasses`（唯一来源），agent 与 core 都读它；把
`TaintBridge` 里三个匿名的 `Comparator<Range>` 改具名嵌套类（`$1/$2/$3` 编号会随编辑漂移，
无法稳定列入清单）。新增 `TaintBridgeClassesTest`：读 `TaintBridge`/`TaintPropagation`/
`TaintConcat` 的常量池，断言**每个被引用的桥类都在清单里**，且每个嵌套类都存在。

## 第十七轮：「JIT 回退」到底指哪一件事，各自解决到什么程度（2026-12-08）

前十六轮把"JIT 回退"当成一个词来用，这是不清楚的。它实际是**三件互不相同的事**，解决程度也
不同。先分类，再逐条给实测数字。

### 第一类：切点演进引发的重织 deopt —— 已解决（可证明为 0）

新增/替换**同一个方法**上的拦截器、改它的逻辑或优先级，字节码不变，因此**根本不重织**。这是
`planWouldGrow` 那条判据的功劳（第一轮）。实测：往一个已织入的热方法上注册第二个钩子后，
该方法的 `made not entrant` 次数为 **0**，而钩子立刻生效。

### 第二类：请求路径上我们自己代码的 deopt —— 已解决（0 个）

启动期只跑无 scope 流量，C2 把热路径按"没有请求"编译；第一个请求开 scope 时投机失败。这一类
是第十四～十六轮的对象。现在**请求窗口（第一个请求之后）里，我们自己的类 deopt 是 0**：

| 场景 | 我们的类在请求窗口的 deopt |
|---|---:|
| `ScopeLateProbe`，真实 agent，5 次 | **0 / 0 / 0 / 0 / 0** |
| 无切点钩子（只有 taint） | **0** |

> **2026-12-16 补充：这里的"0"只覆盖预热喂过的形态。** 用真实 `TaintBridge` 加真实的
> `TaintWarmup`，把第三个请求形态加进来——filter 开一个 scope、servlet 再开一个（两个 scope 嵌套）——
> 旧预热下**第一个嵌套请求**稳定作废 `hasAnyMark`（bci 30，`size()==1` 快路径）和
> `ArrayDeque` 一个方法，每一次运行都出现（run 1–3 与修复前复跑全部复现）。原因是每个 helper 的"单 scope 快路径 / 多 scope 遍历"
> 是两种剖面，预热只喂过前者；"询问一个从未被标记的值"又额外只走遍历末尾的 `hasNext` 分支
> （bci 131，miss 请求实测 2/2 次）。修复：`TaintWarmup.withNestedScope` 每 8 次 scope 再开一个
> 嵌套 scope，并同时喂命中与未命中两种答案；修复后 miss/hit/none 三变体 × 3 次、应用形态 3 次
> **全部 0**。细节与探针见 `docs/hook-framework-classic-problems.md` 11.4。新增一类请求形态时，
> 必须同步补预热。

### 第三类：JVM 自身的重编译 —— 消除不了，也与 agent 无关

同一段业务代码，**不挂 agent 也会有** deopt。下面两个探针在"3 秒静默后开始跑请求"的形态下，
统计**请求窗口（>=3s）里、排除探针自身**的 deopt：

| 形态 | 请求窗口的 deopt |
|---|---:|
| **不挂 agent** | **6**（`String.substring`、`AbstractStringBuilder.ensureCapacityInternal`、`Arrays.copyOfRange`） |
| 挂 agent + taint | **5**（`ThreadLocal.get`、`Arrays.copyOf`） |

即：挂上 agent 之后，请求窗口里 JVM 自身的重编译**没有变多**。这一类的绝对数量取决于应用自己的
代码形状，工具侧不可能、也不应该去消除。

更直接的判据是**延迟**，不是 deopt 计数。`FirstRequestLatencyProbe`（每个"请求"500 次 substring +
一次 indy concat，6000 次请求）3 秒静默后开始计时：

| 形态 | mean | p50 | p99 | max |
|---|---:|---:|---:|---:|
| 不挂 agent | 3.8–4.0 µs | 3 | 5–7 | 18 / 630 |
| 挂 agent + taint | **3.9 µs** | **3** | **5** | **14–15** |

**首包延迟与不挂 agent 完全一致**——这才是"有没有回退"该看的数。

### 真正付不起的那一次：动态新增切点命中已热方法

以上三类之外，还有一次 deopt 是**必须**付的：运行中新增的定义匹配到一个已经很热、但之前没被
织入的方法。JVM 的合约是"字节码变了就必须作废派生方法"，绕不开（`DynamicPointcutProbe` 与
`DynamicPointcutBaselineProbe`，3 秒热身后装一个 `before` 钩子；目标类在 `probefixture` 包里）：

| 项 | 实测（3 次） |
|---|---|
| `install()`（含一次 retransform） | **39 / 42 / 67 ms** |
| 重织后第 1 个 100k 调用 | **107–151 ms**（无切点基线 26–29 ms） |
| 重织后第 2 个 100k 调用 | **43–75 ms** |
| 第 3 个起稳定 | **42–48 ms**（基线 33–58 ms，波动大） |

也就是说：这一次安装让该方法在头 10 万次调用里每 10 万次多付约 80 ms，之后回到钩子本身的稳态
成本。**这是一次性的、有上限的代价，不是持续回退**，且只在"运行中新增切点"时发生——启动时就
把切点装好，或用一个 `agent.batch()` 把多笔变更合并成一次，都不会遇到。

> **探针自身的坑（值得记一笔）**：第一版探针把目标类放在 `core.bench` 包下，结果 `install()`
> 只花 11–12 ms、没有任何恢复窗口——因为引擎**从不改写 `com.github.cc11001100.weavergirl.*`**
> （`TransformIgnorePolicy.isNeverRewritten` + `ignoredTypes` 排除自身命名空间），钩子注册成功但
> 类根本没被织入，测了个空。目标类必须放在 `probefixture` 这类应用命名空间里。诊断信号是
> `reloadAndRetransform()` 返回 0 且钩子命中数为 0——**注册成功不等于织入成功**。

本探针**没有**测"头 10 万次调用里每次延迟的分布"，上面第 1 段的大头包含 C1/C2 重新编译本身的
时间，不能直接当作单次请求的额外延迟；单次请求的影响在此数量级上远小于上表数字。

### 一句话总结

- **能消除的都消除了**：切点演进不重织（0）、请求路径上我们的代码不 deopt（0）、首包延迟与
  不挂 agent 一致（3.9 µs vs 3.8–4.0 µs）。
- **不能消除的是 JVM 合约**：改字节码（新增命中已热方法的切点）必然作废该方法，代价是一次性
  重编译窗口。工具侧能做的是**把它的次数压到最少**（不重织没变的、合并 batched 变更），而不是
  假装它不存在。



```bash
# 1) 字节码不变时是否 deopt（两条边界）
javac -cp <core-cp> -d . IdentBytes.java Order.java
java -XX:+PrintCompilation -cp . Order

# 2) 新增拦截器是否需要重织
javac -cp <core-cp> -d . WvsD2.java
java -Xlog:jit+compilation=info -cp . WvsD2 | grep -E "Retransformed|made not entrant"
```

### 第七轮：去掉一次本来就多余的参数数组拷贝

ByteBuddy 每次调用都会给 `@Advice.AllArguments` **新建**一个数组（实测三次调用三个不同对象），而 `MethodInvocation` 构造时又 `clone()` 了一次——这次拷贝的对象在同一帧里马上就会变成垃圾。

新增 `MethodInvocation.forWovenCall(...)` 供内联 advice 专用：直接采用 ByteBuddy 的数组，不做拷贝。公开构造函数与 `getArguments()` 的防御性拷贝语义**不变**（调用方自己传进来的数组仍必须被复制，否则 hook 改参数会反过来改到调用方的数组）。

实测收益在噪声内（约 1–2 ns）；保留它是因为它删掉的是**一次确定多余的分配**，而测试 `publicConstructorsCopyTheArgumentArrayButTheWovenFactoryDoesNot` 钉住了两边的不同语义。

### 第八轮：每个 hook 回调少一次 ThreadLocal 查找

`InterceptorHolder.callbackDepthSlot()` 本来就是为这件事写的（注释写明"取一次避免每次回调再查"），但 advice 一直没用它：每个 `before`/`around` 回调都是 `enterCallback()` + `exitCallback()` 两次 `ThreadLocal.get()`。

改为每个回调取一次 slot，直接 `++`/`--`。收益在噪声内（约 1 ns），但删掉的是每次回调一次确定的查找。

**一个被我自己否决的方向**：我一度想进一步把"重入守卫检查"和"深度自增"也合并成一次查找。那会要求把入口的守卫窗口一直保持到 exit——这是**语义错误**，窗口必须只覆盖 hook 回调本身，否则 service 方法里调用 repository 时，repository 的 hook 会全部被当成"重入"而静默跳过。回退后测试全绿，以此确认窗口范围不变。

### 第九轮：正则方法名匹配加字面前缀/后缀快速筛选

`matchRuntime` 在**每个回调**上重跑一次匹配。实测三种形态：

| 匹配器 | 每次成本 |
|---|---:|
| `byName`（精确名） | **0 ns**（JIT 常量折叠） |
| `byNamePattern` 且**不匹配** | **60 ns** |
| `byNamePattern` 且匹配 | 62 ns |

也就是说，**匹配失败的正则拒绝是纯浪费**——而大候选集里绝大多数候选都是失败的那一类。模式 `get.*`、`.*DAO` 这类写法，匹配的名字必然以固定字面前缀开始、以固定后缀结束，所以先用 `startsWith`/`endsWith`（约 2 ns）拒绝，再交给正则。

实测：不匹配 **60 → 5 ns**（省 55 ns），匹配仍 62 ns。收益随"不匹配的候选数"线性增长。

安全设计（这是会**静默丢 hook** 的地方，所以推导刻意保守）：
- 只在能证明"任何匹配名都必须以它开头/结尾"时产出该边界，否则为 null（等于不筛）；
- 量词、分组、择一、锚点、任何改变语义的转义都会中止扫描；
- 边界只是**必要条件**，通过后仍由正则裁决；
- `theLiteralEdgeFilterNeverRejectsANameTheRegexAccepts` 用 14 种模式 × 18 个名字交叉验证，钉住"绝不误杀"。

开发过程中这条测试抓出我两版实现错误：`get*` 的后缀被推成 `"get"`（实际 `*` 作用于 `t`，最后固定字符是 `e`），以及更早一版把量词前的字符一起吃掉。

### 第十轮：薄壳委托 + 一次 MDC 键集查询

两个改动都来自同一个观察：**热点分布决定了优化方向**。

**一、advice 只保留守卫内联，其余外置。**
把 hook 逻辑外置到独立方法的原型实测 22ns，但补齐 MDC/采样/遥测后回到 74ns——说明外置本身不是万能药，原型的 22ns 是因为它跳过了这些工作。外置的真实价值是把织入字节码从 ~1500 字节压到 146 字节（13 处调用），让 JIT 能正常编译目标方法。守卫（volatile 读 + ThreadLocal 读 + 一次缓存查找）留在内联体内，因为它们便宜且能让常见的"关闭/重入/无匹配"分支被折叠掉。

**二、"MDC 里有没有桥接键"用一次 `getKeys()`。**
之前是三次 `MDC.get`（~23ns）。改用 adapter 的 `getKeys()`：

| 方案 | 空 MDC | 有 trace |
|---|---:|---:|
| 三次 `MDC.get` | 23 ns | 12 ns |
| `MDC.getCopyOfContextMap`（整表拷贝） | 20 ns | **89 ns** |
| **`adapter.getKeys()`** | **9–11 ns** | **~11 ns** |

`getKeys` 比三次单键读快一倍多，且不拷贝任何值。它只是 `inject()` 的**第一道问题**——答"有一个桥接键吗"；真正存在时仍逐个按键比较值（空值仍会被清掉），所以残留 traceId 的清理语义不变。

适配器是进程级单例（已验证），两个句柄缓存。绑定不暴露 `getKeys()` 时自动回退到三次单键读（所有非 Logback 场景行为不变）。

实测：74 → **63 ns/call**。

### 第十一轮：重入守卫与采样计数器共用一次 ThreadLocal 查找

热路径上原本有四次 `ThreadLocal.get()`：重入检查、回调深度、采样计数，以及 ThreadContext 的桥接标志。前三个都是**每线程的 int 计数器**，现在放在同一个 `int[2]` 里（第 0 格深度、第 1 格采样计数），一次查找拿到。

收益落在噪声内（约 59–64 ns），但删掉的是每次调用一次确定的查找。测试钉住两件事：深度与采样下标不能串（我第一版漏改下标，把采样计数写进了深度格，`HookTelemetryTest` 当场抓出），以及 `setEnabled` 后第一次调用必须被计时。

## 自研 Hook 引擎（第十阶段）：脱离 ByteBuddy 的织入

### 为什么必须自研

上一阶段的结论是"60ns 的差额来自功能本身"，但还有一层限制来自 ByteBuddy 本身：它把 advice **内联**进被织入方法，而 HotSpot 在内联调用者超出预算后停止优化——实测整段逻辑内联进目标方法后，目标方法膨胀到 ~1500 字节，里面 `InterceptorDefinition.getName()` 这类**平凡 getter 反而不再被内联**（字节码里出现 13 次真实调用）。这个上限在 ByteBuddy 外部改不动。

### 自研引擎是什么

`core/weave/` 下三个类，直接读写 ASM：

| 类 | 职责 |
|---|---|
| `MethodWeaver` | 方法体重写：`hookEnter` 插在 `visitCode`，每个 RETURN 前插入 `hookExit`（返回值先存局部变量），try/catch handler 调 `hookThrowable` 后 `athrow` |
| `SelfTransformer` | `ClassFileTransformer`：忽略规则（JDK/框架自身）、失败隔离（异常一律返回 null）、批量 retransform |
| — | 不再继承 ByteBuddy 的 inlining 决策 |

### 实测

| 形态 | 每次调用 |
|---|---:|
| ByteBuddy 全内联 + 完整功能 | **~60 ns** |
| **自研引擎 + 同一条完整功能链** | **~25 ns** |
| 自研引擎 + 空 hook（织入脚手架本身） | **+0.5 ns** |

即：**织入脚手架几乎免费（0.5ns），完整 hook 路径比 ByteBuddy 版本快 2.4 倍**。

### 实现中踩到的三个真 bug（都被测试抓出）

1. **enter 不能懒插在第一条指令**——第一条指令可能已在 `if` 分支内部，hook 只落在一条路径上（`branchy` 调用两次却只进了一次）。必须在 `visitCode()` 插。
2. **返回值栈平衡**——RETURN 时返回值已在栈上，直接 `invokestatic` 会栈下溢。必须先 store 到新局部变量，调用后再 load。
3. **handler 栈平衡**——catch 进来的 Throwable 若被 hook 消费，`athrow` 就无值可抛。必须 store → load → 调用 → 再 load → athrow。

测试：`MethodWeaverTest`（6 项，含返回值等价、分支出口、void/引用返回、异常路径、未匹配返回原字节）+ `SelfTransformerTest`（5 项，含真实 JVM retransform、忽略规则、失败隔离、批处理过滤）。

### 引擎的第二轮：plan 按方法名索引

自研引擎每织入一个类要遍历全部 plan。实测 41 个 plan 织入一个 350 字节的类耗 **108µs**，而其中 40 个 plan 针对的是别的方法名——比较空转。

改为在 `Weaver` 构造时按方法名建一次索引（并单列"任意方法名"的 plan）：**108 → 80µs**（-26%）。收益随 plan 数量线性放大，这与早期修掉的 `getInterceptorsForClass` 全表扫描是同一类问题。

热态下织入一个类 80µs，而 JVM 一次 `retransformClasses` 的固定开销就在几十 µs 量级——所以这块已不再是批量加载的瓶颈。

## 第十一阶段：抽出独立的 `weaver-girl-weave` 模块

自研引擎此前是 `weaver-girl-core` 里的一个包，和拦截器注册表、插件加载、配置混在一起。问题：
说不清"切面底座本身"是哪块代码，且织入层的坑没有地方记录。

现在它独立为 `weaver-girl-weave`，只依赖 `asm` 和 `slf4j-api`：

```
weaver-girl-weave     引擎：改写字节码、插入 hook 调用
weaver-girl-core      业务：注册表、插件、配置、trace 上下文
weaver-girl-agent     入口：classloader 隔离、config 装载
```

`weave` 不认识"拦截器/切点/插件"，只知道"在方法的什么位置插入什么调用"。这样引擎的每次改动
都能只用本模块的测试验证，不用起整个 agent。

模块 `README.md` 记录了七条织入层的坑（enter 必须插在 visitCode、返回值出栈、handler 重载
Throwable、栈帧不加载目标类、JDK/自身不可改写、transformer 不可抛异常、plan 必须索引），
每条都对应一个测试。

模块测试 11 项，core 测试 1521 项，四个模块联动构建通过。

## 第十八轮：attach 到热 JVM 后换切点，不该再让已编译的方法回退（2026-12-08）

前十七轮都假设"切点变更发生在启动期"。真实运维里更常见的是另一种：**JVM 已经跑了几小时，
业务方法早已 C2 编译完成、机器码常驻；这时以 attach 模式插入一个新切点，或者把某个切点的
逻辑换掉**。这一轮量化了这个场景，并修掉了其中一处本不该发生的回退。

### 场景与基线

`AttachAfterC2Probe`：目标方法先在 8 秒无切点流量下跑热（`DynamicPointcutTarget.business`，
每次 300 次 `substring`），然后依次做三次编辑，每次之后跑一段 100k 调用并核对：

1. **first** —— 给该方法插入第一个切点。方法此前未织入，计划增长，字节码必须变。
2. **second-hook** —— 在刚织入的方法上再加一个拦截器。
3. **logic-swap** —— 同名定义原地替换成另一个 lambda 实现。

`-Xlog:deoptimization=debug` 里数 `DynamicPointcutTarget` 的 deopt，并记录每次
`install()` 后 JIT 的恢复窗口（首段 100k 调用耗时）。

### 修复前：三次编辑，三次重织

自研引擎的 `retransformNewlyMatching()` 里，走自研引擎时这段是**无条件**的：

```java
if (selfTransformer != null) {
  toRetransform.add(clazz);   // 没有任何"计划会不会变"的判定
  continue;
}
```
（`WeaverTransformer.java`，注释写明"re-weaving it is the only way to find out"）

于是每次 `install()` 都重织匹配类，包括**计划根本没变的** second-hook 和 logic-swap。
实测每次 `install()` 都打一行 `Retransformed 1 newly-matching classes`，目标方法被
`make not entrant`，首段恢复窗口在 48–280 ms。

### 根因：计划里没有拦截器身份

自研引擎的 `MethodWeaver.Plan` 只由四样东西组成：

```java
methodName | methodDescriptor | hookOwner | mode | hookNames(enter,exit,throwable,skipCheck)
```

**没有任何发送到"当前注册了哪个拦截器"的字段。** 织进去的那段代码在**调用时**才去 registry
里查拦截器（`SelfWeaveHooks` → `InterceptorHolder` 分派）。对同一个方法：

- 加第二个拦截器 → 计划不变；
- 换掉拦截器的 lambda 实现 → 计划不变；
- 只有"新的一个**方法**被选中"或"新的 mode" → 计划才变。

所以"计划不变 ⇒ 字节码不变 ⇒ 不该重织"这个判据，在自研引擎上完全可以成立，只是没实现。

### 落地：把"计划指纹"给引擎

1. `MethodWeaver.Plan` 新增 `signature()`：把上述五个字段拼成稳定字符串（`then` 链一并拼）。
2. `SelfTransformer.retransformNewlyMatching` 的调用方（`WeaverTransformer`）在提交前问一句
   `plansUnchangedFor(clazz)`：重算当前计划指纹，与上次织入时记录的比。相同就不加入提交集。
3. 记录必须**跨 install 存活**：每次 reload 都新建一个 `SelfTransformer`，若用实例字段，
   每个新实例都从"什么都没织过"开始，判定永远为"变"，优化失效。记录放在
   `SelfWeavePlanner.PLAN_SIGNATURES`（进程级），通过新增的构造器注入。
4. `SelfTransformer.transform` 里**不做**跳过：字节写不写由调用方决定；transform 若自行
   返回 null，`retransform` 的计数器会把"调用方明确提交过的类"报成 0，破坏既有语义
   （`TransformIsolationTest` 抓出）。

### 两个必须保守的地方（都是测试抓出来的）

**指令级 weaver（extra weaver）的产物不在指纹里。** 它改写 call/throw/常量/分支，
`ExtraWeaver.apply` 是黑盒，同样的计数器看不出两个不同 probe 的差别。所以指纹里额外记
"上次织入时是否有 extra weaver 生效"：

- 现在有 → 一律重织（其输出可能变）；
- 上次有、现在没有 → **也必须重织**，因为类字节里还留着那次改写的产物。这一条
  正是 `FieldAccessDirectWeavingTest` 抓出来的：关掉 `fieldAccess` 开关后若不重织，
  类会保留旧的字段访问改写，断言"未开开关时读到 41"就失败。

**`retransformLoadedClasses()`（attach 首轮）不做过滤。** 它的契约是"每个匹配的类至少
交给 JVM 一次"，跳过会让 attach 语义改变。

### 实测（3 次运行一致）

| 指标 | 修复前 | 修复后 |
|---|---|---|
| `Retransformed` 行数（三次编辑合计） | **3** | **1**（仅 first，必须的） |
| `second_install_us` | 220–280k | **28–58k** |
| `swap_install_us` | 150–240k | **9–17k** |
| `DynamicPointcutTarget` 的 deopt | 每次编辑一次 | **0** |

三次编辑中，只有"给一个从未织过的方法插入切点"会重织——这是 JVM 合约，无法避免；
往已织入方法加 hook、换 hook 逻辑，现在**零重织、零 deopt**，新逻辑在下一次调用立即生效
（钩子读 registry）。

测试：`SelfTransformerPlanSignatureTest`（3 项：同计划不提交、计划增长要提交、无记录要提交）；
全量 `weave + core + api` **2749 项、0 失败**。

## 第十九轮：高频 Hook 点不再按名解析类（2026-12-10）

### 问题

被织入方法的 enter 钩子天然要回答"这次调用属于哪个类"，因为点切的运行时匹配（`matchRuntime`）
以 `(类, 方法)` 为键。此前这个类身份是用**类名字符串**传进去的，钩子内部再 `Class.forName`
把它解析回来：

```java
// 旧：每次调用都做一次类解析
public static Object methodEnter(String className, ...) {
  Class<?> targetClass = loadClass(className);   // SelfTransformer.wovenClass → 否则 Class.forName
  return InterceptAdvice.enterOutOfLine(targetClass, ...);
}
```

`loadClass` 先查织入表（未命中），再 `Thread.currentThread().getContextClassLoader()` 上
`Class.forName`。本机实测单次 `Class.forName`（context loader）约 **165 ns**；在隔离/子优先
加载器（插件、生成类）下还要更贵。对一个本身只有几十纳秒的 Hook 路径来说，这一项占了大头。

### 做法：把类身份做成 `ldc` 常量

织入的类可以把**自己**作为 `Class` 常量 `ldc` 出去（实测合法，`constant-pool Class` 指向自身、
由定义该类的加载器解析），于是钩子签名从"名称字符串"换成"类常量"：

```java
// 新：类身份是编译期常量，钩子直接拿到
public static Object methodEnter(Class<?> targetClass, String methodName, ...) { ... }
```

- `MethodWeaver.HookNames` 新增 `identity` 字段：`"name"`（默认，旧签名）或 `"class"`。
  默认仍为 `name`，所以只提供名称签名的自定义 holder 完全不受影响（有测试钉住）。
- 引擎对 **CARRY（普通方法）与 CATCH（异常出口）** 两种形态发射 class 常量；构造器与静态初始化
  按次数不频，保持名称形态，把改动面压到最小。
- `SelfWeaveHooks` 增加 `Class` 版的重载；`SelfWeavePlanner.hookNamesFor` 给这两种形态选 `class`。
- 计划指纹 `Plan.signature()` 带上 `identity`：身份形态变了就是字节变了，`plansUnchangedFor`
  会正确地重织，不会把旧字节当成"没变"。

### 实测（`HookOverheadProbe`，同一探针内 A/B，直接接口调用，`2M` 次调用取最优）

| 形态 | ns/call |
|---|---:|
| 未织入 | ~0 |
| 织入、无定义命中 | 3–5 |
| 名称身份 + `before` | **772** |
| 类身份 + `before` | **67** |
| 名称身份 + `before/after` | **813** |
| 类身份 + `before/after` | **107** |
| 类身份、定义存在但运行时匹配不到（`before-miss`） | 17 |

同一份字节、同一个钩子，只差"类身份怎么传"：**772 → 67 ns/call（-91%）**。省掉的就是每次调用
那次 `Class.forName`。命中回调本身的成本（`before` 约 60 ns、`after` 再加约 40 ns）不变。

> 探针的两个坑（都修正了才拿到可信数字）：① 循环若把结果算成编译期常量，JIT 会把整个循环折叠掉，
> 未织入行会报 0 ns 而 hooked 行照常计费——现在每轮把结果写进 `volatile` 字段；② 探针原先在测量前
> 把 registry 清空，等于测"没有 hook 的钩子"——现在按场景注册、每个场景独立扇出。

### 另一个顺带修掉的真 bug

`SelfWeavePlanner.emitPlans` 的名称路径把方法表传的是 `null`，而后面对它做了 `table.isEmpty()`。
一个 `byNamePattern` 方法匹配的切点在**类定义期**走到那一行时抛 `NullPointerException`，被引擎兜成
"转换失败、类保持原样"——表现为"注册成功、钩子从不触发"的静默失效（`WildcardWeavingTest` 抓出：
`NegativeArraySizeException: -1` 只是它在栈帧计算阶段的下游症状）。修法是把空表归一成
`Collections.emptyList()`。

### 回归

- `MethodWeaverTest` 新增 3 项：class 形态把**织入类本身**交给 enter/exit、name 形态仍按名传递、
  catch 形态把类常量交给 handler。
- 全量：`weave` 261、`api`、`core` 1573、`agent` 48，**0 失败**。

## 第二十轮：复核「第二类」在新增派生值 helper 之后是否还成立（2026-12-15）

第十七轮把"JIT 回退"分成三类，其中**第二类（请求路径上我们自己代码的 deopt）**当时实测为 0。
2026-12-13 的 `494471d6`（follow derived values）之后，本轮用同一份 `ScopeLateProbe` /
`FirstRequestLatencyProbe` 复测，结论变了：**第二类一度重新打开，不是 0 了。**

### 复测数据（修复前，HEAD 构建）

`ScopeLateProbe`（3 s 静默 → 开 scope → 再跑 3 s），`-Xlog:deoptimization=debug`，按 uptime ≥ 3 s 归因：

| 运行 | 请求窗口内 taint deopt |
|---|---:|
| 1 | 7（3.0 s 前后集体作废） |
| 2 | 7 |
| 3 | 7 |

`FirstRequestLatencyProbe` 同样：每次运行 10–13 条，全部落在第一个流量秒。逐条看分为三组：

| 组 | 方法 | 说明 |
|---|---|---|
| A | `TaintPropagation.derivedRanges` / `derivedRangesDecimal` / `numberRanges` / `collectNumberSources` | 2026-12-13 新增的装箱类型分派链，每条臂启动期没被喂过 |
| B | `TaintBridge.tryEnter` | `DEPTH.get()` 返回可空的 `int[]`，新线程第一次 advice 调用翻掉 |
| C | `collectNumberSources` 在 format 路径里（`Math.rint` 判断） | 浮点数非整值的分支从未走过 |

**根因与第十七轮一致**：不是引擎出错，而是新增的 helper 没跟上预热的"覆盖每条分支"。第十七轮的 0
只对**当时存在的**方法成立，这是一条容易忘的回归点。

### 修复（本轮）

1. **补全 `TaintWarmup` 的形态覆盖**：装箱类型逐种喂（Integer / Character / Boolean / Double /
   Float / 非装箱 String）、`Math.rint` 判断的真/假两种答案都喂（整值 double 与 `i / 3.0`）、
   `String.format("%.1f", …)` 渲染一个浮点数、`numberRanges/derivedRanges/collectSources`
   的数组/Iterable/普通值三条臂、`propagateArrayCopy` 的 char[] 与 byte[] 窗口。
2. **每线程计数器改成 `initialValue()` 分配**：`DEPTH` / `RENDER_DEPTH` / `DISPATCH_DEPTH` 原先在
   调用点 `get(); if (x == null) new int[1]; set(x)`，返回值可空，启动期只见过 null，新线程第一次
   调用踩 `null_check`（实测 4–6 条同毫秒）。改为具名 `PerThreadCounter`，`get()` 永不返回 null。
   `EXEC_FRAMES` 同样改成 `ExecFrames`（永不 null 的 deque），`beginExecObservation` 不再判空。
3. **bootstrap 清单漏类（本轮又发生一次，换了形式）**：新增的 `VIA_DEPTH` 是匿名 `ThreadLocal` →
   `TaintBridge$1`，随匿名类增删漂移，无法稳定列入清单，因此没列。后果比"少一个类"严重得多：
   `resolveVia` 在任何 via 链上第一次运行就抛 `NoClassDefFoundError: TaintBridge$1`，
   `TaintBridge.<clinit>` 随即变成 `Could not initialize class`，**整个污点功能失效**
   （实测日志：`Taint instrumentation failed: java.lang.NoClassDefFoundError:
   com/github/cc11001100/weavergirl/api/taint/TaintBridge$1`）。修法：四类 ThreadLocal 全部改成
   具名嵌套类并加入 `TaintBridgeClasses`；`TaintBridgeClassesTest` 的这个用例抓到了遗漏。

### 修复后实测

| 场景 | 修复前请求窗口 | 修复后请求窗口 |
|---|---:|---:|
| `ScopeLateProbe`，5 次 | 7 / 7 / 7 | **0 / 0 / 0 / 0 / 0** |
| `FirstRequestLatencyProbe`，8 次 | 10–13 | 7 次为 **0**，1 次为 1 |
| 对照：同构建 `-Dweavergirl.taint.noWarmup=true`，3 次 | — | 7–13（证明是预热在起作用，不是别的改动） |

那 1 次是一条 `TaintPropagation.copyShifted` 的 `unstable_if`（bci 112），落在 5.4 s、不在头几秒；它对应
"带 `via` 链接的切片（`range.end <= range.start`）"这一臂——前缀遍历的每轮标记都带间隔，所以这条臂
只有"溢出/整段链接"时才出现。它在 `-Xlog` 暴露了一个本轮没补的预热缺口：`exercise` 里的
`propagateVia` 标记都来自 `marked`（前缀 + 有长度），从不经过"vias 链接、整段切片"形态。补齐的
形态见 `exercise` 末尾的 `propagateWritten` / `propagateSerialized` 与 `setVia(clean, marked)`
一组（clean 无间隔、carrier 被链接）；补齐后再跑 8 次（其中 1 次把探针请求数调到 2 万以延长
流量窗口）：7 次为 0，1 次仍有 6 条，全部落在 2.27–5.65 s 的"预热循环自己的编译"带里（
`numberRanges`/`derivedRanges`/`collectNumberSources` 同一组、外加 `copyShifted` 另一条臂），属于
预热流量本身在 CPU 抢占下被 C2 延后编译，不是请求带来的形态翻转。

残留全部在 install 期（1.4 s / 2.2 s 的 `numberRanges` / `derivedRanges` / `collectSources`），即
预热循环自身的编译过程，不在请求路径上。

### 一个不能消除的残留（记录在案）

`java.util.ArrayDeque.isEmpty()` 本身仍会在第一个 scope 打开时作废一次：启动期它的答案**永远**是
true，C2 据此折叠 `head == tail`。有界/无界 deque 都一样（最小复现 `docs/examples/DequeFlip.java`）。
这与第十～十六轮的 `null_assert` 不同：那条在**我们自己**的方法里，可以改结构消掉；这一条在 JDK
的 `ArrayDeque.isEmpty` 里，结构上唯一能改的是"让栈永不为空"，而栈在无请求时本来就是空的。预热
交错能把它从请求窗口推到 install 期，但消不掉它本身。它是 JDK 的错误概要方法，每次调用 ~1 ns，
不在我们要压的成本里。

### 附带的、不属于 JIT 的问题：native hook 层的陈旧 `cd`

复测过程中 `FirstRequestLatencyProbe` 间歇性 `SIGSEGV`（`FileSystemWatchService` 在
`LinuxWatchService.inotifyRmWatch`）。A/B 结论：

| 版本 | 崩溃次数 |
|---|---:|
| 完整构建（`NativeBridge` 载入 `.so`） | 2 / 8 |
| 同一构建、`NativeHookActivator.install` 直接返回 false（`.so` 不载入） | 0 / 8 |
| 同一构建、`.so` 载入但 C 侧不开 `NativeMethodBind` 事件 | 0 / 8 |
| 删掉 `/tmp/weaver-girl-native-*.so`（强制重抽最新产物） | 0 / 10 |

即：**不是本轮 taint 改动引起的**，而是 `NativeBridge.extract()` 用固定路径
`/tmp/weaver-girl-native-<name>.so` 覆盖写出，构建期间（或与其它会话共用 `/tmp` 时）可能留下了与
新 JVM 不匹配的库里被 `System.load`。删掉后重新抽取即不再复现。另有两次崩溃是
`SIGSEGV ... si_addr: 0x10a0`（`inotifyRmWatch` 的 JNI 调用经 libffi 闭包），与上面同一现象。建议
后续把抽取路径改为带内容哈希的临时文件（本轮只记录，不改代码）。

## 第二十三轮：把 callback 改成绑定 MethodHandle，实测换 hook 的作废数与稳态成本（2026-12-15）

第 22 轮提出两条改进，本轮实现了第一条（callback 走绑定 `MethodHandle`），并给出实测。

### 设计实验：四种分发形态，同一个共享调用点（`/tmp/handleswap/Shapes.java`，dontinline 还原真实形态）

| 形态 | 换实现（swap）时共享调用点是否作废 |
|---|---|
| A 直接 `Consumer` 字段（现状，第 22 轮） | `class_check ×4`（+ 第二次 swap 再 ×4） |
| B 把 lambda 换成**静态方法引用** | **同样 `class_check ×4`**——方法引用与 lambda 是**不同的 lambda 类**，换实现照旧增加一种接收者类型 |
| C 一个共享类 + 按 id 查表 | 作废从 `Site.before` 转移到共享类自己的 `accept` 里（`class_check ×4`），只是换了个地方 |
| D 绑定的 `MethodHandle`（`bindTo` 一次，调用点固定） | **共享调用点不作废**，只有 `Invokers.checkCustomized`（JDK 自适应路径的 1–2 行） |

结论：**`static` 方法引用并不能解决**（用户问题里"改成 static 方法引用"这一条被证伪）。有效的是
D：把"变化的类型"从本类的常量池里移除——调用点 `handle.invoke(…)` 的接收者类型永远是
`MethodHandle`，换实现是**重绑一个句柄**，不是一个能被调用点观察到的新类型。

### 落地（`BuilderInterceptors`）

`BeforeCallbackInterceptor` / `AfterCallbackInterceptor` / `OnExceptionCallbackInterceptor` /
`FinallyCallbackInterceptor` 的 `callback` 字段从 `Consumer<MethodInvocation>` 改为
`CallbackDispatch`（同一个具体类）：构造时把 callback 交给
`MethodHandles.lookup().findVirtual(Consumer.class,"accept",(Object)Void).bindTo(callback)`，调用时
`handle.invoke(invocation)`；绑定失败（理论上）回退到直接 `accept`，钩子永不静默失效。

**一个必须记下的坑**：`invokeExact` 在这里是错的。字段是 `MethodInvocation`、句柄签名是
`Object`，静态类型不匹配时 `invokeExact` 会被路由到通用调用器——实测 `SwapCostProbe` 稳态从
447–493 ns/call **塌到 1050–1232 ns/call**。改成 `invoke`（自动适配）后回到 439–548。Java 8 目标
下没有 `privateLookupIn`，`Consumer.accept` 是公开方法，用本类的 `lookup()` 即可。

### 实测（`SwapCostProbe`，同进程 3 次；基线 237–292 ns/call）

| 编辑 | retransform | 目标方法作废 | **我们的方法作废** | 第 1 个 200k | 第 2 个 200k |
|---|---:|---:|---:|---:|---:|
| edit1 首次插切点 | 1 | 0 | 0 | 765–916 | 392–494 |
| edit2 加第二个 hook | 0 | 0 | **4**（全是 `InterceptorHolder` 冷路径，见下） | **387–477** | 383–491 |
| edit3 换 hook 实现 | 0 | 0 | **0–1**（只剩 `cacheFor` 的 1 次） | **490–602** | 462–573 |
| 稳态 | — | — | — | — | **439–548** |

（5 次运行汇总；逐次一致性的关键数字：edit2 的"我们"作废恒为 4、edit3 恒为 0–1、目标方法恒为 0。）

和改动前对比：

| 指标 | 改动前（第 22 轮） | 改动后 |
|---|---|---|
| 换实现（edit3）时我们的作废 | 5（`BeforeCallbackInterceptor.before` ×5） | **0–1** |
| edit2 首个 200k | 844–886 ns/call | **376–477** |
| edit3 首个 200k | 578–772 | **457–602** |
| 稳态 | 447–493 | **439–548**（不变，2 次运行同量级） |

edit2 剩下的 4 个是 `InterceptorHolder` 的**冷路径**：注册使 `SITE_SERIAL` 自增，站点缓存失效，
下一次调用走一次 `cacheFor → plan → dispatchFor → publishSiteCache`，这四个方法平日在稳态里**不
被执行**，它们只是在"第一次重新执行"时被重编。它们不在每请求的热路径上，也不随调用次数放大。

## 第二十二轮：「换 Hook 逻辑不重织」≠「零回退」——回退转移到了我们自己的分派路径（2026-12-15）

第 7 节的判据 A/B（同一方法加 hook、换 hook 实现后目标方法 0 次 `made not entrant`）**只统计目标
方法**。本轮把统计口径放大到"编辑窗口里所有方法的作废"，结论需要更正一句：

> **同一方法上换 Hook 实现确实不再重织（0 次 retransform），但 JIT 会作废我们自己的分派方法**——
> 这是方法级的回退，不是类级，但它真实存在。

### 机制

1. 不重织的根据是**内联计划指纹**：`MethodWeaver.Plan` 的 `(methodName, descriptor, hookOwner,
   mode, hookNames)` 不变就不提交。计划里**不含拦截器身份**，因为织进去的代码是"调用时去 registry
   查"，所以换 hook 实现、加第二个 hook 都不改字节码。`-XX:+PrintCompilation` 里
   `Retransformed … newly-matching classes` 只在 edit1 出现 1 次，edit2/edit3 为 0——这一半是
   正确的。
2. 换实现带来的**唯一**语义变化是：`InterceptorHolder.ClassPlan.dispatchFor(method)` 返回的
   `DispatchView` 里，`definitions[i].getInterceptor()` 指向了**另一个 `Interceptor` 实现**。
3. `InterceptAdvice.enterWithView` 里那一行 `def.getInterceptor().before(invocation)` 是
   `invokeinterface`。C2 按"这个接收者类型只见过一种实现"做了投机；换实现后同一个调用点变成
   **两种以上**（`class_check`，`maybe_recompile`），随后被重编。最小复现（无 agent）：

```java
Holder h = new Holder(x -> x + 1);          // 热了 3 秒，run() 里的 applyAsLong 是单态
h.op = x -> x + 2;                          // 只换一个 lambda
// → LambdaSwap$Holder.run (J)J  trap_bci=5  class_check  x4
```

同一行代码、同一份字节，没有任何 retransform。**所以"换 hook 逻辑的代价"是真实存在的，
只是它落在 `BeforeCallbackInterceptor.before` / `BeforeCallbackInterceptor.accept` / `cacheFor`
这些方法上，而不是目标业务方法上。**

### 实测（`SwapCostProbe`，同进程，目标已 C2，基线 236 ns/call）

| 编辑 | retransform | install | 目标方法作废 | **我们分派路径被作废** | 第 1 个 200k 调用 | 第 2 个 200k |
|---|---:|---:|---:|---:|---:|---:|
| edit1 首次插切点 | **1** | 83 ms | 0（窗口内）| 0 | 869 ns/call | 447 |
| edit2 加第二个 hook | **0** | 26 ms | 0 | **5**（`BeforeCallbackInterceptor.before` ×4、`cacheFor` ×1） | **844** | 524 |
| edit3 换 hook 实现 | **0** | 20 ms | 0 | **5**（`BeforeCallbackInterceptor.before` ×5） | **651** | 536 |
| 稳态 | — | — | — | — | — | 493 |

（上表 3 次运行：edit2 `install_us` 24–31 ms、`first200k` 609–886、`second200k` 398–524；
edit3 `install_us` 19–25 ms、`first200k` 578–772、`second200k` 447–552；基线 236–244、
稳态 447–493。波动主要来自这台机器上并行的其它会话，量级可信，单值仅供参照。）

（`edit1` install 78–83 ms 是把类和 hook 一起装上；`edit2/edit3` 的 20–26 ms 是注册 + 缓存重建，
不含 retransform。`first200k` 明显高于 `second200k`：第一个窗口吞掉了分派方法的 C1→C2 重编。）

### 为什么这仍然算"设计正确"，而不是 bug

- 业务方法一个字节都没变，它的 C2 机器码**没有被作废**（判据 A/B 统计的就是它，那部分成立）。
- 被作废的是**通用的分派壳**（每类一份、与具体业务方法无关）。它在被重编的同一时刻仍在服务，
  并且重编之后（第 2 个窗口）回到稳态。
- 这是一次性的重编译，不是持续的抖动；即便一周换 100 次 hook 逻辑，也仍然是 100 次
  `class_check` 重编，不会累积成"每秒都在回退"。

### 三条可以做的改进（本轮未实施，单独评估）

1. **把 callback 索引化**：`BeforeCallbackInterceptor` 的 `before()` 里 `callback.accept(...)`
   是 `invokeinterface`。给 callback 配一个 `static final` 版本的方法句柄（或把 lambda 折成
   `static` 方法引用 `Name::before`），C2 看到的就是 `invokestatic`，换实现只改一块常量区而不是
   换一套类型——这个投机就消失。代价：每个 builder hook 一次方法引用重绑定。
2. **换实现时不动 dispatch view**：给每个 definition 一个"实现版本号"，实现变了只换版本、不
   重建 `DispatchView`，这样 `dispatchFor` 不会因新对象而被多于一种类型观察到（`cacheFor` 的
   `class_check` 同理）。
3. **接受它**：这是**方法级、一次性**的重编，量级（200k 窗口 +0.4–0.6 ns/call 平均）比首次插
   hook 的类级作废小一个数量级；如果产品目标是"业务方法不回退"，那么现状已经满足；把判据从
   "一律 0 作废"改成"目标方法 0 次、分派壳 ≤5 方法且一次性"，才与实际相符。

## 第二十一轮：运行期「首次插入 Hook」到底解决到什么程度（2026-12-15 实测）

先把问题钉死：**JVM 已在跑、目标方法已 C2、此时定义一个新切点落到该方法上**。这是第 8.5 节
写明的"未解"那条。本轮用三个探针重新量化，结论分三层。

### 1. 必然作废：一次 `retransformClasses` 会作废**整类**，兄弟方法也连坐

原生最小复现（`/tmp/firsthook/RetransformSibling`，无 agent）：`fixture/Pair.business()` 跑热到
C2，transformer 只改 `Pair.other()` 一个方法，然后 `retransformClasses(Pair.class)`。
`-XX:+PrintCompilation`：

```
# business 41 bytes，C2：
291  360       4       fixture.Pair::business (41 bytes)
# retransform 之后（business 的字节一个都没改）：
4282  359 %     4       fixture.Pair::business @ 11 (41 bytes)   made not entrant
4282  360       4       fixture.Pair::business (41 bytes)       made not entrant
4301  550       3       fixture.Pair::business (41 bytes)   # C1 重编
```

即便 transformer 返回 `null`（`-Dnoop=true` 对照组），`business` 同样作废。**所以"只改 other、
business 不受影响"是不成立的**；这是 JVM 的作废单位（类）决定的，任何工具侧方案都绕不开。

### 2. 真实引擎里的首次插 Hook：部署时间 + 恢复窗口（`FirstHookCost`，同进程 3 次）

把 `business` 跑热到 C2（基线 250–300 ns/call，300 次 substring 一次调用），再 `install()` 一个
`before` 钩子，随后连续 10 个 10 万次调用窗口：

| 项 | 实测 |
|---|---:|
| `install_us`（含一次 retransform） | **67–99 ms** |
| 第 1 个 10 万调用窗口 | 1065–1320 ns/call（基线 238–283） |
| 第 2 个窗口 | 431–559 ns/call |
| 第 3 个窗口 | 409–545 ns/call |
| 第 4 个窗口 | 335–423 ns/call |
| 稳态（钩子命中后） | **400–505 ns/call** |

也就是说这一次编辑的代价是 **一次 ~80 ms 的同步部署 + 第一个 10 万次调用多付约 0.8 倍**，
此后不再有回退，只是永久的钩子成本。**目标若为冷方法**（`-DwarmMs=0`，方法此前没被编译过），
同样 90–92 ms 部署、同样"第一个窗口 1.1 µs/call"，与是否已 C2 无关——作废单位是类，热不热都一样。

### 3. 跳过这次 retransform 的两个办法，以及为什么都不彻底

**办法 A（延续第 8.5 节）：类被选中时就把所有方法织上（曾被否决，本轮重测）。**

第 8.3 节否决"一把织上所有方法"时的数字是 **未命中方法每调用多付 ~39 ns**、被 hook 方法 194 ns。
那组数字是在 **2026-12-09** 测的，而第 19 轮（2026-12-10，`dba06818`）用 `ldc Class` 把无命中调用
从 772 ns 压到 3–5 ns——**否决所依据的那一半成本已经大变**。本轮用同样的织入方式重测：

单次实测（`UnhookedCost2`，直接静态调用，12 轮取最优，12 轮后即稳态；词 "ns/call"）：

| 形态 | 被 hook 的 `hot()` | 未命中的 5 个兄弟方法 |
|---|---:|---:|
| 无 agent（基线）  Wide | 18 | 18 |
| 只织 `hot`（现状） Wide | 23 | 19 |
| 全方法织入 Wide（61 → 加 7 个 plan） | 26 | **26**（比基线多 8，比现状多 7） |
| 无 agent 基线  Fat（61 方法类） | 16 | 20 |
| 只织 `hot` Fat | 22 | 23 |
| 全方法织入 Fat（61 方法加 plan） | 26 | **27**（比现状多 4） |

**结论：今天的代价是未命中方法每调用多付 ~4–8 ns，不是当年的 39 ns。** 代价仍有，但对一个纯转发
方法的稳态成本（现状约 20 ns）来说大约是 +25%–40%，不是 3.3 倍。

即使接受这个代价，全方法织入**也只消除了"同一类里新方法"这一种编辑**：命中一个**此前没被选中
的类**（插件新装、类刚进视野）仍然要 retransform 一整类；这是第 8.5 节那组矛盾里剩下的一条边，
本轮不触碰。

### 4. 所以"运行期首次插 Hook"现在到底能不能解决

| 想达到的效果 | 现状 | 能否做到 |
|---|---|---|
| 首次插 Hook **完全零作废** | ❌ 一次 retransform，整类作废（本第 1 节实测） | ❌ JVM 合约，无法消除 |
| 在同一类里**后续再加** Hook / 换实现零作废 | ✅ 0 次（第 7 节判据 A/B） | ✅ 已实现 |
| 首次插 Hook 的代价**可预期、可控** | ✅ 一次 ~80 ms 部署 + 1 个 100k 窗口的恢复；稳态 400–505 ns/call | ✅ 可接受，但不是 0 |
| 首次插 Hook **不拖累兄弟方法** | ❌ 整类作废，兄弟方法一并变慢 | ⚠️ 唯一路径是全方法织入 |

**所以准确的说法是：运行期首次插 Hook 不可能做到零 JIT 回退，但已经把一个"无法预估的尖峰"
变成了"确定的一段：~80 ms 部署 + 第一段流量最多 1.3 µs/call，之后回到稳态"，并且可以靠
`agent.batch()` 把多次编辑合并成一次。要真正消除首次作废，唯一的结构性方向是"全方法织入"，本轮
重测显示代价已降到 ~4–8 ns/call 未命中方法，**是否值得做是一个产品取舍，不是技术不可能**。

### 5. 记录一个与 JIT 无关、但会误判为"回退"的现象

复测中 `-Xlog:deoptimization=debug` 对 `retransformClasses` 的作废**不出现在该日志**里——只在
`-XX:+PrintCompilation` 的 `made not entrant` 行里可见（第 1 节的对照实验）。另有三次 JVM
`SIGSEGV`（`LinuxWatchService.inotifyRmWatch`）来自 `/tmp/weaver-girl-native-*.so` 被并发构建覆盖
（删掉该文件后连续 8 次无崩溃，`-Djava.io.tmpdir` 隔离后同样 0/8）。两者都不属于"运行期首次插
Hook"问题本身，但都会让复测者把别的现象误算进来。

## 第二十四轮：更边界的四个 case（2026-12-15 实测）

本轮不再找"新能力"，而是专门去找**现有规则没覆盖的边**。四个都有结论，其中两个是**真缺陷**（未修）。

### 边界 1：同一方法上注销两个 Hook 中的一个 —— 不重织（正确）

`EdgeCasesProbe`：在已热的 `business` 上装两个 hook（第二个 plan 不变、0 次 retransform），再
`unregister` 一个：**0 次 Retransformed**，剩下那个 hook 照常 100000/100000 命中，窗口
1278 → 550 ns/call（第一个窗口含分派壳重编，第二个回到稳态）。

结论：**计划缩小但仍有 plan 时不"减少织入"是正确的**——多织进去的那段壳服务于"将来任何定义"，
卸掉只会换来一次作废。

### 边界 2：注销**全部**定义 —— 类永久保持织入形态（**真缺陷，已修**）

`UnregisterProbe`（5M 次调用取平均）：

| 阶段 | ns/call | 钩子命中 |
|---|---:|---:|
| baseline（从未织入） | **230** | 0 |
| 装 1 个 hook | 393 | 5,000,000 |
| `unregister` 最后一个定义后 | **279** | **0** |

且全程 `Retransformed` = **1**（只有最初那次）；注销后 registry 定义数为 0，钩子确实不再触发，
但每次调用仍多付 **~49 ns/call（+21%）**——织入的 `methodEnter → dispatch → NOTHING` 空跑壳
永久留在字节码里。

**根因（代码可确认，且不止一处）**：

1. `registry.unregister(name)` 只让快照失效（reload hook 里只有
   `InterceptorHolder.invalidateSnapshot()`），**没有任何调用方会重织**——builder 的 `install()`
   才会；直接 `registry.unregister` 不会。插件卸载走的就是这条路径。
2. 即使走到了 `retransformNewlyMatching`，它在 `matching.isEmpty()` 时 `continue` 掉该类，
   永远不把它提交给 JVM。
3. 而 `retransformClasses` 交给 `transform` 的是**当前（已织入）字节**，所以"返回输入不变"
   还原不出来；要还原必须拿到**定义时的原始字节**。

**修复**（三处改动）：

- `SelfTransformer` 在**定义路径**上保存原始字节（`ORIGINAL_BYTES`，上限 4096 类），并提供
  `restore(Class[])`：对"无 plan 且有快照"的类按原始字节渲染，其余照常。还原成功的类同时从
  `WOVEN_CLASSES` 移除并计入一次计数（否则下一次扫描会再提交它）。
- `WeaverTransformer.retransformNewlyMatching` 增加 `toRestore` 批次：上次织过、这次没有任何定义
  匹配的类走 `restore`，其余仍走普通 `toRetransform`（"计划缩小但还有 plan"的类**不**进这一批，
  保持边界 1 的语义）。
- `DefaultInterceptorRegistry` 的 reload hook 在 `WeaverGirl` 里接通重织
  （`applyPendingRendererChange`），并在 `unweave()` 期间抑制（否则 registry 清空会再触发一次，
  让第二次 `unweave()` 返回 1）；`WeaverGirlBootstrapTest` 抓到了这一点。

**修复后实测**（`UnregisterProbe` 3 次）：`unhooked` 从 279/302 降到 **239–264**，与 baseline
232–269 同量级；`-XX:+PrintCompilation` 里还原后编译的是 **41 bytes** 的原始字节码；每次注销恰好
**1 次** `Un-weaved 1 classes`。回归 `WeaverGirlBootstrapTest`（21 项）与新增的
`WeaverTransformerUnweaveTest.removingTheLastDefinitionRestoresTheClass`（3 项）全过，三模块
1103 + 1607 + 267 项 0 失败。

**取舍说明**：原代码注释写着"类丢失所有匹配定义时保持字节，避免一次作废"，这是有意的选择。
改为还原的代价是**注销时一次整类作废**，收益是不再让每次调用永久多付 ~50 ns。对"插件禁用/卸载"
这个低频事件，交换成立；对高频反复注册/注销，应包在 `agent.batch()` 里合并。

### 边界 3：同一类里新增一个方法 —— 必须重织一次（预期内）

`EdgeCasesProbe` 的 `edit3-growth`：`Retransformed 1 newly-matching classes`，与第 21 轮一致。
这是第 8.5 节写明的"JVM 合约"条目，非新发现。

### 边界 4：一次注册命中 20 个已加载类 —— 合并成 **1 次** retransform 调用（正确）

`BulkAttachProbe`（20 个 `probefixture.bulk.Bulk0..19`，先各自跑热，再
`interceptClassPattern("probefixture.bulk.Bulk.*")`）：

```
Retransformed 20 newly-matching classes      ← 1 行日志 = 1 次 retransformClasses(20)
bulk_install_us=95–105 ms
hook hits after 20 calls = 20
```

- `-XX:+PrintCompilation` 里这 20 个类各出现 **2 条** `made not entrant`（C1 + C2，共 40 条）——
  作废是每类独立的，和"1 次 API 调用"不矛盾：JVM 一次调用批量处理 20 个类。
- **`-Xlog:deoptimization` 里 0 条**——再次确认保留这个判据只能靠 `PrintCompilation`。
- 95–105 ms 是 20 个类一起重织的固定开销量级（约 5 ms/类），与第 21 轮的 32 类 4–5 ms 同量级。

### 一个探针层面的坑（与引擎无关，但会误导人）

第一版 `BulkAttachProbe` 用 `agent.intercept("probefixture.bulk.Bulk*")` —— 这是**精确名** API，
`*` 不是通配符（正则里 `*` 只作用于前一个字符 `k`），于是 20 个类一个也没命中、`hook hits=0`。
**"注册成功 ≠ 织入成功"**：日志里 `Registered interceptor` 照常打印。要按模式匹配必须用
`interceptClassPattern(regex)`（`Bulk.*`）。这与第十七轮记录的"目标类放在 agent 自身包里导致
钩子注册成功但从不触发"是同一类误判，值得作为第 4 条诊断信号补进 runbook。


## 第二十五轮：ASM Hook 点的形态兼容矩阵（2026-12-15）

底座已有 30+ 个指令级 weaver（call/field/switch/monitor/instanceof/算术/数组/`invokedynamic`…），
指令覆盖面很宽。真正的兼容缺口不在指令上，而在**形态**上：同样是"一个普通方法"，编译器生成的
lambda 体、接口静态方法、桥方法对引擎来说是不同的结构。本轮写了一个形态矩阵
（`ShapeMatrixProbe` + `probefixture/shapes/Shapes`），逐个实测"能否注册、调用后钩子是否真触发"。

### 测量方式

每个形态：注册切点 → **调用 3 次** → 记录 `calls` 与 `hits`。只看 "hits=1" 分不清"每次调用命中"
还是"注册时命中一次"，所以必须让 `hits == calls`。

### 结果：14 个形态，全部通过

| 形态 | 说明 | 实测 |
|---|---|---|
| bridge-method | 泛型子类经编译器生成的桥方法 | 3/3 |
| default-method | 接口默认方法经实现类调用 | 3/3 |
| enum-method | 枚举上的普通方法 | 3/3 |
| enum-valueOf | 枚举的合成静态方法 `valueOf` | 3/3 |
| record-accessor | record 风格访问器 | 3/3 |
| record-toString | 生成的 `toString` | 3/3 |
| synchronized-inst | `synchronized` 实例方法 | 3/3 |
| synchronized-stat | `synchronized` 静态方法 | 3/3 |
| inner-class-method | 内部类方法 | 3/3 |
| constructor | 构造器链（`this(…)` 两个重载都织） | 6/3（正确：2 个重载各命中一次） |
| **lambda-body** | `lambda$…` 合成方法 | **修复前 0/3，修复后 3/3** |
| static-generic | 泛型静态方法 | 3/3 |
| **interface-static** | 接口的 static 方法（Java 8+） | **修复前 0/3，修复后 3/3** |
| proxy-behind | JDK 动态代理转发到的真实实现 | 3/3 |

（探针里"record"是一个 Java 8 源级别可编译的同形类——本模块测试按 `-source 8` 编译，真正的
`record` 不能出现；引擎关心的形态（生成访问器 + 生成的 `toString`）是一致的。）

### 找到并修复的两个真缺口

**缺口一：lambda 体被当作编译器脚手架过滤掉。** `SelfWeavePlanner.appendMatchingMethods` 原先
对 `isSynthetic() || isBridge()` 一律 `continue`。桥方法确实该跳过（同名重载会重复命中），合成
访问器也确实该跳过，但 **lambda 体是应用自己的代码**——`@Bean` 工厂、`CompletableFuture` 回调
跑的正是它。`javac` 把 lambda 体命名为 `lambda$<enclosing>$<n>`（JVMS 4.7.8），任何访问器都不用
这个前缀。修复：只豁免这个名字前缀，其余 synthetic 仍跳过。

**缺口二：接口整体不可选。** `plansForLoaded` 原先 `loaded.isInterface()` 直接返回 null。这条
规则的本意是"抽象/默认方法没有方法体可织"，但把**有方法体的 static / private 方法一并排除了**
——Java 8 起接口可以有 `static` 方法，框架的静态工厂、`Comparator` 辅助方法就是这种形态。
修复：去掉整类排除，按方法逐个决定——planner 的循环本来就只给有方法体的方法生成 plan，抽象与
默认声明自然不贡献。

### 顺带修掉一个反复干扰复测的稳定性问题

`NativeBridge.extract()` 原先把库写到固定路径 `/tmp/weaver-girl-native-<name>.so`。同一台机器上
两个 JVM（并行测试、重部署、两个 agent）会写同一个文件，后写入者覆盖前者的映射，VM 在下一次
native 调用时 `SIGSEGV`——本轮复测中它两次打断全量测试（崩在
`UnixFileSystem.createDirectory0` 与 `inotifyRmWatch`）。

修复：抽取路径**按内容寻址**（SHA-256 前 16 位十六进制进文件名），先写私有临时文件再 rename 到
目标；已有同长度同内容的文件直接复用。验证：**4 轮 × 2 个 JVM 并发，8/8 全部正常退出**，`/tmp` 下
只留一份 `weaver-girl-native-1252227ea3410e1b-…so`。

### 回归

- 新增 `ShapeSelectionWeavingTest`（3 项）：lambda 体可选、接口 static 可选、对抽象接口方法注册
  切点不破坏引擎（负向）。
- 形态矩阵探针 `ShapeMatrixProbe` 入库，fixture `probefixture/shapes/Shapes` 入库。
- 全量：`api` 1103、`core` 1611、`weave` 267，**0 失败**，无 VM 崩溃。


## 第二十六轮：非 Java JVM 语言的形态兼容（Kotlin / Scala / Groovy / Clojure，2026-12-15）

靶场（open-iast-taint-bench）新增 `PolyglotCases`：11 个 case，Kotlin 5 + Scala 4 + 2 个控制组，
**全部 COVERED**。过程中修掉 1 个传播缺口和 1 个必现崩溃。

### 引擎形态矩阵（本仓库 `ShapeMatrixProbe` 之外的独立探针）

| 语言 | 形态 | 结果 |
|---|---|---|
| Kotlin | 属性 getter/setter、普通方法、`@JvmStatic` 伴生转发、Companion 实例方法、object 单例、data class 方法/`toString`/`copy`、`copy$default`、suspend 函数、inline 函数体 | 12/12 |
| Scala | 属性 getter/setter、伴生静态转发、`MODULE$` 实例方法、case class 方法/`toString`/`apply`、trait 默认方法 | 9/9 |
| Groovy | 普通方法、属性访问器、`@CompileStatic` 静态/实例方法 | 5/5 |
| Clojure | fn 的 `invoke`（IFn 分派）与 `invokeStatic` | 2/2（见下） |

### 传播缺口：`java.util.regex.Matcher.replaceAll` 未被覆盖（已修）

Scala 的 `Regex.replaceAllIn(CharSequence, String)` 字节码只有一句
`pattern.matcher(in).replaceAll(repl)`。`String.replaceAll` 早已被 hook，但 **Matcher 形式没有**，
所以一个经过 Scala Regex 清洗的值到达 sink 时是干净的（`sc-regex` 最初 GAP）。

修复：新增 `PatternTransformer`（记录 `Pattern.matcher(CharSequence)` 的输入到当前 scope）与
`MatcherTransformer` + `MatcherReplaceAdvice`（在 `replaceAll`/`replaceFirst` 出口用记录的输入
`propagateTransform` 到结果）。`Matcher.input()` 是 Java 9+，织进 JDK 类的 advice 不能依赖它，
所以改为在创建时记录——这也让 Kotlin 的 `Regex.replace` 和 Java 的
`Pattern.matcher(x).replaceAll(...)` 同时受益。修复后 `sc-regex` 3/3 轮 REPORT。

### 双计数：跨方法转发的逻辑调用（新增去重能力）

Clojure 的 fn 编译成 `invoke(Object)` 委托 `invokeStatic`；Scala 伴生对象是
「静态转发 → `MODULE$` 实例方法」。一个定义若同时匹配两层，**一次逻辑调用会触发两次**。

新增 `SelfWeaveHooks` 路径上的同线程帧去重（`InterceptorHolder.pushCallFrames/popCallFrames`）：
一个定义已在本线程的调用链上活跃时，内层不再触发。实测
`intercept(...).anyMethod()` 匹配 fn 的两个方法：默认 **3 次调用 3 次命中**，
`-Dweavergirl.interceptor.dedup=false` 恢复为 6 次。去重只放在引擎织入路径（enter/exit 必然成对），
不放在共享 advice，否则「只调 enter 不调 exit」的调用会让帧永久泄漏（`InterceptAdviceTest`
正是这种形状）。

### 必现崩溃：native 分派器未检查 `GetEnv` 失败（已修，最关键）

`NativeBridge` 的 libffi 分派器：
```c
JNIEnv *env = NULL;
(*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_8);   // 返回值未检查
jlong version = registryVersion(env);                   // env 可能为 NULL
```
当 native 方法从 **VM 内部路径**被调用（构造栈帧 `StackTraceElement.initStackTraceElements`、
类加载器解析），线程没有 JNIEnv，`env` 为 NULL，下一次 JNI 调用就在
`si_addr≈0x10a0` 上 SIGSEGV。靶场里表现为**每轮第一个 polyglot case 必崩**——collector 在
`onFinding` 里取调用栈，正好走到那条 VM 内部路径。

修复：`GetEnv` 失败时直接 `ffi_call` 原始实现并返回（没有 JNIEnv 就无法观测，但方法必须照常执行）。
修复后**连续 3 轮 × 11 case，0 崩溃、0 HTTP 错误**。

### 回归

- 新增 `ForwardingDedupWeavingTest`（转发去重）、`ShapeSelectionWeavingTest`（lambda 体 / 接口静态方法）。
- 全量：`api` 1103、`core` 1613、`weave` 267，**0 失败**。
- 靶场：`PolyglotCases` 11 个 case 连续 3 轮 11/11。

### 踩到的坑（靶场）

1. **`target/dependency` 残留旧版 stdlib**：`kotlin-stdlib-jdk7/jdk8-1.6.20` 与 `1.9.25` 混用，
   以及陈旧的 `scala-library-2.13.12`。`copy-dependencies` 不清理旧文件，必须 `rm -rf` 后重建。
2. **验证脚本的 tag 被用例自身改写**：`sc-regex` 用 `[0-9]` 清洗，带数字的 tag 被改写成
   `zz`，`tag in findings` 判定失效——用纯字母 tag 才测得准。设计 case 时要保证
   "负载经用例变换后仍可辨认"。


## 第二十七轮：字符串/正则切点的单次成本，与调用点捕获的惰性化（2026-12-16）

### 一、IAST 场景下字符串切点的真实成本（`StringHotProbe`，1M 次取最优）

| 操作 | 无 agent | agent 无 scope | agent 有 scope | 放大 |
|---|---:|---:|---:|---:|
| `substring` | 0 | 34 | **140 → 102** | ∞ |
| `indexOf` | 2 | 14 | **34 → 22** | 17× → 11× |
| `replaceAll` | 230 | 555 | **1231 → 725** | 5.4× → 3.2× |
| `split` | 39 | 175 | **321 → 291** | 8.2× → 7.5× |
| `+` 拼接 | 2 | 90 | **226 → 156** | 113× → 78× |
| `replace` | 11 | 103 | **230 → 176** | 21× → 16× |

（箭头左侧是本轮优化前，右侧是优化后。）

### 二、三处优化

**1. `lookup` 的单 scope 快速路径（最大收益）**

原实现每 scope 查三次 `IdentityHashMap`（`marks` / `interned` / `vias`），而 `interned` 与
`vias` 只服务于 intern 与流载体这两个罕见形态。单 scope（一个请求线程、无嵌套 filter）是绝对主流，
现在先只看 `marks`：命中再走完整合并，未命中且 `interned`/`vias` 都为空时**直接返回 null**，
不再分配 `merged`。

**2. `propagateSubstring` 在 clean 值上零分配**

原本无条件 `new ArrayList` 再交给 `copyShifted`，clean 值（请求里绝大多数 substring）产出一个
被 `setRanges` 丢弃的空表。改为先 `hasAnyMark(source)`：未命中直接返回。`trim`/`replace` 早已
这么做，`substring` 是漏掉的那条热路径。

**3. `rememberMatcherInput` 是上一轮引入的性能杀手（JFR 定位）**

`-XX:StartFlightRecording=...settings=profile` 在 scoped 模式下采样，**70 个样本里 69 个**落在
`rememberMatcherInput → IdentityHashMap.put → resize`：上一轮为 Scala Regex 加的
`Pattern.matcher` 记录，对**每一个** matcher 入表，而请求里绝大多数 matcher 建在 clean 文本上。
修：只在输入 `hasAnyMark` 时记录，并给每个 scope 一个 256 条的上限（超出清空，等价于"未记录"）。

修复前后对比（`replaceAll` 1231 → 725，−41%；`+` 226 → 156，−31%；`indexOf` 34 → 22，−35%）。
profile 里 `rememberMatcherInput` 完全消失，热点摊平到 `lookup` / `copyWhole` / `collectSources`。

### 三、调用点捕获：从"每次捕"改成"惰性捕"（`CallerCostProbe`）

现状：`tracksCallSite` 为真的定义，**每次调用**都 `new Throwable().getStackTrace()`。

本机实测（`/tmp/stackbench`，8 轮取最优）：

| 形态 | ns/call |
|---|---:|
| 不捕栈（基线） | **2** |
| `new Throwable().getStackTrace().length` | **777** |
| `StackWalker.getCallerClass()` | **455** |
| `StackWalker` 提前终止（skip+limit 1） | **940**（比不终止更慢） |

提前终止没有意义——成本是**进入 walk 的固定开销**（safepoint + 建立 frame stream），不是逐帧。
因此唯一的优化是**不调用**。

落地：`MethodInvocation.requestCallerCapture(key)` 只记一个 boolean；`getCallerClass()` /
`getCallerMethodName()` / `getCallerLineNumber()` / `hasCaller()` 的**首次**读取才触发
`resolveCaller`（一次 walk，结果缓存到字段）。`InterceptorHolder` 的静态初始化里注册 resolver，
这样**不经 `WeaverGirl.bootstrap`** 的用法（测试直接 `new WeaverTransformer`、平铺 classpath 的
嵌入方）也能拿到。

实测（同一方法、同一钩子，每模式独立 JVM）：

| 模式 | ns/call |
|---|---:|
| 无 hook | 248 |
| hook，不声明调用点 | 407 |
| hook，**声明调用点但不读** | **436 → 与"不声明"同价**（惰性生效，只有一次 boolean 写） |
| hook，**每次读 caller** | 一次 walk ≈ +455–780 |

### 四、修掉两个由惰性化引入/暴露的缺陷

1. **`hasCaller()` 必须先解析**：它原来只读 `callerClass != null`，惰性化后首次调用读到的永远是
   `false`。`CallSiteTrackingIntegrationTest` 4/4 变红，修后 4/4 恢复。
2. **agent 帧判定不能用 loader 单独判**：平铺 classpath（测试、嵌入方）里 agent 的 loader 就是
   应用的 loader，每一帧都会被判成"agent 帧"，caller 恒为 null。改为
   **命名空间前缀 AND loader 双重条件**——前缀是身份，loader 只用来排除复用同名的子加载器。

### 五、回归

`api` 1103 + `core` 1613 + `weave` 267，**0 失败**。


## 第二十八轮：用 JMH 重测字符串切点，并找到 `String.substring` 的真实成本来源（2026-12-16）

上一轮的探针有几处缺陷（JIT 折叠循环、volatile 写被提到循环外、计数器被优化掉）。本轮改用
**JMH 1.37**（fork、warmup、统计、Compiler Blackhole），基准 `StringCutpointBenchmark`，
参数 `scope ∈ {none, clean, marked}`。三个 scope 形态各跑 3 warmup + 5 measurement × 1 s。

### 基线（JMH，ns/op，± 为 99.9% 误差）

| 操作 | 无 agent | agent 无 scope | agent 有 scope（clean） | agent 有 scope（marked） |
|---|---:|---:|---:|---:|
| `substring` | 1.06 | **40.45 ± 8.9** | 117.90 ± 16.2 | 322.74 ± 54.0 |
| `indexOf` | 2.08 | **16.16 ± 1.9** | 26.91 ± 1.9 | 111.00 ± 15.9 |
| `replaceAll` | 240.23 | **597.31 ± 41.6** | 814.24 ± 94.9 | 1417.04 ± 427.1 |
| `split` | 45.59 | **181.20 ± 30.5** | 324.44 ± 14.2 | 558.17 ± 83.5 |
| `+` 拼接 | 16.52 | **108.50 ± 12.4** | 308.53 ± 26.0 | 718.00 ± 196.2 |
| `replace` | 16.76 | **89.42 ± 10.8** | 193.54 ± 21.0 | 476.27 ± 80.5 |
| `trim` | 33.83 | **191.90 ± 41.9** | 551.69 ± 92.1 | 1043.62 ± 140.3 |
| `toCharArray` | 6.25 | **25.62 ± 3.6** | 66.63 ± 8.1 | 643.79 ± 36.1 |

（`marked` 列的误差一度到 ±3081 ns，原因是基准在每个操作上产生新 String、scope 里的
IdentityHashMap 无界增长。改成每 4096 次重开 scope（真实部署是一个请求一个 scope）后误差落回
±36–140，上表是修后的数据。）

### 关键发现：`substring` 在没有 scope 时也要 40 ns

拆解（`ShellCost`，2M 次取最优）：

| 片段 | ns |
|---|---:|
| `TaintBridge.hasScope()` | 1 |
| `TaintBridge.tryEnter()` | 1 |
| `TaintPropagation.propagateSubstring(...)` | 4 |
| **`S.substring(0,4)`（已被织入）** | **40** |

也就是说 helper 合计约 6 ns，**剩下 ~34 ns 是 `String.substring` 自身的织入形态**。

对照实验把范围缩死：

| 形态 | substring ns |
|---|---:|
| agent，**`taint=false`**（不织 String） | **0**（完全内联） |
| agent，`taint=true` | **39** |
| 手写薄壳再调 `S.substring` | 46（说明外层壳不是成本） |

### 根因：`String.substring` 织入后是 163 字节，且被**反复作废 9 次**

`-XX:+UnlockDiagnosticVMOptions -XX:+PrintInlining` 的判定：

```
java.lang.String::substring (163 bytes)   callee is too large
```

`-XX:+PrintCompilation` 里同一个方法反复：

```
46  C1 substring (58 bytes)  →  265  C1 made not entrant  →  546 C1(58) → 568 made not entrant
```

全程 `String::substring` 共 **9 次 `made not entrant`**，时间点全部落在**插件加载期**
（`PluginJarScanner` 正在扫 jar 的那几秒）。`-Xlog:deoptimization` 里一条都没有——再次印证
retransform 引发的作废只出现在 `PrintCompilation`。

即：**taint 的 `String` 织入被插件加载期间的 `retransformNewlyMatching` 反复重织**，
`substring` 永远停在 C1，永远无法内联进调用者，于是每次调用付 40 ns 的解释/C1 边界成本。

### 这条为什么值得单独记

它把前三轮的三条线索连成一条链：

1. 第一轮：retransform 调用**本身**作废整类（与字节变没变无关）。
2. 第十七轮：切点编辑不重织，靠计划指纹。
3. 本轮：**taint 的 JDK 织入（`String`/`StringBuilder`/`Matcher`…）不在那个指纹体系里**——
   它走的是另一条 AgentBuilder，插件加载的每次 reload 都会让它重新变换。

要修的是：**JDK 织入只做一次，插件加载的重织不得波及 `java/lang/String` 这类 taint 目标**。
方向（未实施）：taint 的 AgentBuilder 织入完成后，把 `java/*` 的 JDK 目标记入一个
"taint 已织入、不再 retransform"的集合；或让 `retransformNewlyMatching` 跳过
`TransformIgnorePolicy.isNeverRewritten` 已含的 `java/` 前缀（后者需单独评估，因为业务插件
偶尔确实要 hook JDK 方法）。

### 回归

`api` 1103 + `core` 1613 + `weave` 267，0 失败。JMH 基准 `StringCutpointBenchmark`
与 runner 入库，可用 `-Pbench -Djmh.include=StringCutpointBenchmark` 复跑。


### 附：本轮踩到的构建坑（两次打断测量）

**`~/.m2` 里的 `weaver-girl-weave-native` 是旧版**。只跑
`-pl api,core,weave` 时，core 的测试从仓库取到的 `.so` 仍是**固定路径**
`/tmp/weaver-girl-native-<name>.so` 的旧实现，而不是内容寻址的新实现；并行 JVM 互相覆盖，
表现为 `UnixFileSystem.createDirectory0` / `InetAddress` 一类的 native SIGSEGV
（`si_addr≈0x10a0`）。本轮的 JMH fork 与 surefire fork 都撞上了。

修法不是改代码，而是**把 `weaver-girl-weave-native` 纳入 reactor**：

```bash
mvn -pl api,core,weave,weave-native test      # 不是 ...-pl api,core,weave
```

之后 `-pl api,core,weave,weave-native` 全量 3983 项 0 失败、0 VM crash。
**记住：任何用 agent 的测试/基准，reactor 必须带 weave-native，否则测的是仓库里的旧 .so。**


## 第二十九轮：更正第二十八轮的 `substring` 归因 —— 是第①类，不是第②类（2026-12-17）

第二十八轮把 `String.substring` 稳态 40 ns 归因为"taint 的 JDK 织入不在计划指纹里，插件加载
的每次 reload 都会把它重新变换，所以它永远停在 C1"。本轮用 `-XX:+LogCompilation` 直接读作废
记录的**内联栈**，该归因不成立。

### 一、作废的真实原因：第①类（profile 投机），不是重织

`LogCompilation` 里那次 C2 版（`compile_id=4220`，163 字节）的作废记录：

```
<uncommon_trap reason='unstable_if' action='reinterpret' compile_id='4220' compiler='c2' level='4'
               recompiles2='7'>
  <jvms bci='8' method='java.util.ArrayDeque isEmpty ()Z' unstable_if_traps='8' overflow_recompiles='7'/>
  <jvms bci='17' method='TaintBridge hasAnyMark (Ljava/lang/Object;)Z'/>
  <jvms bci='19' method='TaintPropagation propagateSubstring (Ljava/lang/String;Ljava/lang/CharSequence;II)V'/>
  <jvms bci='132' method='java.lang.String substring (II)Ljava/lang/String;'/>
</uncommon_trap>
```

也就是说：**`ArrayDeque.isEmpty` 被内联进 `substring` 的 C2 机器码后，编译器把它编译成
"恒为 false"（栈永远为空），第一个开了 scope 的调用翻掉它。** 这与第十七轮 `setRanges` 的
`null_assert`、`hasAnyMark` 内的 `size()==1` 是完全同一种成因；和"retransform 让整类作废"
（第②类，第二十四轮）不是一回事。

### 二、重织确实存在，但它是另一条独立事实

同一进程里 `-Xlog:redefine` 只看到 `java.lang.String` 一次 `redefined count=1`（0.66 s，taint
自己的安装期），**插件加载期的 reload 没有重新提交 String**——自研引擎的重织筛选
`mustNotRewrite` 把 `java/` 前缀整条挡住了（探针实测 `jdkWouldSubmit=0`）。所以
第二十八轮那条"reload 反复重织 String"在自研引擎路径上**不成立**；它在 AgentBuilder 路径上
才有理论风险，而那条路径在生产里不跑 JDK 织入。

### 三、为什么开关对照看起来像"插件在重织"

| 启动形态 | substring 作废次数 | 稳态 |
|---|---:|---:|
| 无 agent | 0 | 0.04 ns/call（逃逸分析完全消掉） |
| taint=true，插件目录只有 taint jar | **5**（0.7–6 s） | **26–29 ns/call** |
| taint=true，空插件目录 | 1 | 0（taint 晚到、未启动） |
| taint=true，`-Dweavergirl.taint.noWarmup=true` | **3** | 28 ns/call |
| 只装 taint（`TaintInstrumentation.install`，无引擎） | **5** | — |

"插件目录"与"空目录"的差别**不是插件重织**，而是它改变了 taint 的安装时机与启动流量：
空目录下 taint 插件注册得晚，探针在它织入前就跑完了。`noWarmup` 仍剩 3 次，说明作废不止
预热一条来源。

### 四、修复：预热必须放在启动路径的**最后**（已落地，2026-12-17）

第①类的翻转发生在**首请求**，但根因不只是"预热没覆盖内联形态"，还有一个时序问题：
`TaintBridgeBootstrap.install` 在 taint 自己的安装末尾做预热，而**插件加载还在继续**。
插件扫描、框架适配产生的大量 `String`/`StringBuilder` 调用全是"无 scope"，足以让 HotSpot
把内联进 JDK 方法的那份 `ArrayDeque.isEmpty` 重新折叠成恒真。预热精心铺好的 profile 被这些
启动流量冲掉了。

修法：`TaintInstrumentation.warmForTraffic()`（新公开入口）在 agent 把插件加载、attach 扫描、
延迟扫描全部做完之后**再跑一次预热**（`WeaverGirlAgent.premain` 末尾调用）。预热从 install
内部搬到最后一次观察点，才保证编译器看到的最后一个形态是"有 scope"。

实测（`FirstRequest` 探针：静默启动 → 第一个请求开 scope，按请求到达时刻切分作废）：

| 配置 | 首请求窗口内 `String::substring` 作废 |
|---|---:|
| 无末尾预热 | **2 / 2 / 2 / 2**（4 次运行，每次 2 次） |
| 有末尾预热 | **0 / 0 / 0 / 0**（4 次运行全 0） |

作废总数不变（安装期 5–8 次，发生在任何请求之前、不在用户感知路径上）；消掉的是**首请求
那一段**。`TaintWarmupTest` 4/4、`TaintInstrumentationInstallTest` 2/2 通过。

### 五、真正该修的另一件事

1. **稳态 26–29 ns 不是 C1 的错。** 长跑 10 s 里 substring 只在 0.2–6 s 作废 3–6 次，之后
   C2 版稳定，`PrintInlining` 显示调用方最终 `inline (hot)`。26 ns 是"被织入的 substring
   无法再被逃逸分析消掉"的代价：未织入时可完全标量化（0.04 ns），织入后 advice 让结果必然
   逃逸到一个可观测的数组/哈希路径上。要压它得换 advice 形态，不是修 JIT。
2. **安装期的 5–8 次作废仍是第①类，但已在首请求之前消化完。** 见第四节：把预热搬到启动
   路径最后，首请求窗口实测 4/4 次为 0。安装期残余发生在任何请求到达之前，不在用户感知路径上，
   与第十七轮"install 期 deopt"的定位一致。

### 五、结论

- 第二十八轮"JDK 织入被 reload 反复重织"**撤下**，替换为本条：`substring` 的作废是第①类
  `unstable_if`，在 `ArrayDeque.isEmpty` 被内联进它的 C2 机器码之后。
- "JDK 织入只做一次"这个方向仍然对，但它的收益是**启动期更少重织**，不是"消掉稳态 26 ns"。
- 稳态 26 ns 的真因是 advice 破坏了逃逸分析，归入第 28 轮的成本表，与 JIT 回退无关。
- 本轮修复本身（`TaintInstrumentation.warmForTraffic` + agent premain 末尾调用）是第①类的
  时序修正，不是重织方案；它对第②类（attach 后首次插 Hook）的上限没有任何改变。
