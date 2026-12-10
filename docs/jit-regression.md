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
| 同一方法新增拦截器 / 换逻辑 | 重织该类 | **0 次 retransform**，新逻辑立即生效 |
| 新增切点命中新方法 | 重织整个类 | 重织（**必须**） |
| 新类第一次命中 | 首次加载时织入 | 首次加载时织入（**必须**） |
| 32 个类同时重织 | 逐个提交 94–131 ms | 批量提交 **4–5 ms** |

## 剩下那部分必须付的代价，以及有多小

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
