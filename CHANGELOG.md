# Changelog

All notable changes to the Weaver-Girl project, organized by development phase.

---

## 1.2.0 — long 移位模板的 VerifyError 与"恢复的 scope 属于哪个请求"（2026-12-28）

这一版只为把 IAST 产品从 JitPack `v1.1.0` 迁到源码 HEAD 所需的两个缺口补上，没有接口破坏性变更。

- **`DerivedArithmeticTransformer` 对 `LSHL/LSHR/LUSHR` 套了两个 long 操作数的模板。** 这三个是
  唯一"第二操作数是 int"的 long 型运算：栈上是 `[long, int]`，把移位量当 long 存会多占一个槽，
  校验器直接拒掉整个方法——两个派生开关同开时，任何 `(long) n << 32` 都 class loading 失败
  （`Bad type on operand stack ... long_2nd is not assignable to long`）。移位量现在按 int
  停放、按 `Integer` 交给 `propagateDerived`。回归：新增 `DerivedArithmeticShiftTest`（编译探针
  → 织入 → 新 loader 定义（跑校验器）→ 执行），修复前 3/3 VerifyError；顺手补齐了
  `DerivedArithmeticWeavingTest` 里 long 移位断言，并修掉它那条"反射签名写错所以一直被 assume
  跳过"的主断言（`derivedRanges(Integer)` 应为 `derivedRanges(Object)`）。
- **`TaintBridge` 记录 capture 来源 scope 的 id**（`Scope.parentId`、`SnapshotData.sourceIds`），
  新增 `inheritedScopeId()`（同时暴露为 `Taint.inheritedScopeId()`）：`currentScopeId()` 回答的是
  恢复后的 worker scope 自己的 id，产品问"这个 worker 在服务哪个请求"时用不上；parent id 才是
  提交线程 capture 时的请求 id（多跳手递时永远指向上一个帧）。回归：`InheritedScopeIdTest` 四例
  （正常作用域 / 恢复后 / 链式两跳 / 无作用域）。
- 版本管理：发布脚本里写死的 `-1.1.0.jar` 全部改为从根 `pom.xml` 读版本，`docker-compose.yml`
  同步，`api.baseline.version` 指向 `v1.1.0`（上一版），这样本次发布是对 `v1.1.0` 契约的 MINOR 增量。
- **`check-docs-links.py` 改成只看 git 跟踪的文件。** 2026-05…07 的计划草稿放在 `docs/superpowers/`
  且被 `.gitignore` 排除，`docs/index.md` 却仍列着那 12 篇——开发机上文件都在所以本地一直绿，
  tag 的干净检出里没有它们，`release.yml` 的文档门禁和主 CI 的 Quality Gate 都因此红（实测干净
  克隆 12 个 FAIL）。现在覆盖率与链接解析都以 `git ls-files` 为集合：索引只要求链发布集里的文档，
  指向被忽略文件的链接按"缺失"处理（那正是 CI 看到的样子）。`docs/index.md` 删掉 12 条死链并改成
  一句说明；两处 `.gitignore` 也挡在 `docs/superpowers/`，避免"忘了加进索引"与"链接指向不存在"
  反复互相矛盾。新读数为 `50/50 documents、124 条相对链接`。

---

## Unreleased — 插件证据从 10 铺到 18：三个"注册成功却不生效"的真实缺陷（2026-12-28）

把 `PluginTestHarness` 的真实织入断言从 10 个内置插件扩到 18 个（19 个测试类 / 41 例 / 0 失败），
换真实库的弹药是 reactor-core 3.4.18、RxJava 3.1.6、OkHttp 3.12.12、lettuce-core 6.1.8、
Jedis 3.8.0、vertx-core 4.4.9、grpc-stub 1.60.0、kafka-clients 3.6.1，全部离线可用、测试 fixture
只绑 `127.0.0.1`（loopback HTTP 与假 socket 对）。这 8 个新用例没有一个是"照着写就能绿"的——每个
都先红，红的原因都是底座或插件的真实缺陷：

- **`MethodWeaver` 组合协议丢了整段退出路径。** 当一个方法上既有 `REWRITE_ARGUMENTS`（插件把参数
  重写成带上下文的包装）又有 `CARRY` 等标准协议（计时插件要 enter/exit 各一次）时，
  `SelfWeavePlanner` 把后者挂到前者的 `then` 上，但 `visitInsn` 的 return/exit 分支、`visitMaxs`
  的异常 handler、`emitCatchHandler` / `emitCarryExitAndReturn` / `emitCarryThrowable` 读的仍是**外层
  rewrite 计划**的 `mode()` 和占位钩子名（`unusedExit` / `unusedThrowable`）。织出来的字节码是
  "有 enter、没有 exit、异常路径调用一个并不存在的方法"，并且那个 try/catch 包住整个方法体，
  **任何 Throwable 都会被吞掉**。这就是 Reactor 插件 `subscribe` 计时事件一直缺失的真正根因。
  改为统一走 `active()`（`composed != null ? composed : plan`），enter 路径保持读外层计划。
  回归：`MethodWeaverTest` 两条新用例（组合后 exit 必须跑、组合后 throwable 必须收到）先红后绿。
- **`TimingInterceptor` 的计时槽被同一次调用的内层 hop 覆盖。** 它用单个
  `ThreadLocal<Long>` 存开始时间；一次真实调用命中两条同名定义（lettuce 的
  `StatefulRedisConnectionImpl.dispatch` 内部 `invokespecial` 到基类 `RedisChannelHandler.dispatch`）
  时，内层的 `before` 覆盖外层的开始时间、内层 `after` 又把它 `remove()` 掉，于是**外层——真正承载
  工作的那一层——静默无事件**。30+ 个插件共用这个拦截器。改为每线程 `ArrayDeque` 栈，
  `onException` 同样弹栈。回归：`TimingInterceptorTest` 两条新用例先红后绿；lettuce 端到端
  现在同时断言内外两条 hop 都发事件（"not instead of"）。
- **插件激活探测写死了单一版本 FQN，插件在另一版本上从不激活。** `OkHttpPlugin.instrumentedLibrary()`
  只探测 4.x 的 `okhttp3.internal.connection.RealCall`，3.x 应用（`okhttp3.RealCall`）上插件
  **inactive → 零定义 → 什么也不织**；`RxJavaPlugin` 只探测 RxJava 2 的 `io.reactivex.Observable`，
  RxJava 3 应用上同样 inactive。两者都改为 `instrumentedLibraries()` 返回全部可得名字，任一存在即激活
  （与 `VertxPlugin` 同一写法）。另外 OkHttp 3.x 的 `RealCall` 是包私有类，
  `getClass().getMethod("request")` 会因 `IllegalAccessException` 被吞掉，url/method 属性全部变 null——
  属性提取改为经公开接口 `okhttp3.Call.request()` 反射，跨 3.x/4.x 稳定。

顺带修正的三处插件真值：`VertxPlugin` 织的是实现类 `HttpClientRequestImpl` 自己**声明**的
`sendHead`/`end`（接口上的 `send` 是 default 方法，本织入器不改写接口 default 体，原先按接口名选
`send` 从未命中）；`JedisPlugin` 与 `VertxPlugin`/`GrpcPlugin` 的注释把"bySuperClass 会跳过被命名
的那个类本身"这一盲区写成注释并注册了精确类名定义；`LettucePlugin` 的 `instrumentedLibrary` 名曾
误写为 `io.lettuce.core.protocol.RedisChannelHandler`（真实类型在 `io.lettuce.core`）。

门禁与文档：`scripts/check-plugin-harness.py` 的 `EXPECTED` 10 类 / 22 例 → 19 类 / 41 例，
`WATCHED_MODULES` +8；新增 `scripts/check-plugin-harness.sh` 包装（`validate` 命令此前指向一个不存在的
脚本）；`docs/compatibility-matrix.md` 的 harness 表新增 8 行（每行写真实库版本、断言内容、已知限制：
vertx 无 vertx-web / 接口 default 不可织、kafka 无 broker、reactor 单元素 publisher 之外是 `FluxArray`）。
`scripts/release-check.sh` 的 JDK 17 前置检查改为优先读 `JAVA_HOME`：本机默认 `java` 是 21，此前
`bash scripts/release-check.sh` 在真正构建前就被自己的版本检查判死，而 `mvnw` 本来就用 `JAVA_HOME`。

---

## Unreleased — 父优先/隔离边界漏了一个包，热路径每次调用重扫整张注册表（2026-12-28）

隔离 loader 的父优先/子优先边界有一条不变量（`ParentFirstClosureTest` 守）：**父优先类只能引用父优先类**。
此前这个门禁只遍历前缀包，精确类（含最关键的 `InterceptorHolder`）从不被扫描。把扫描补上后一次暴出
三条既有违规，其中两条是真实运行缺陷：

- **`ed10fc37` 把 `PointcutPreviewService` 放进父优先的 `core.management` 包，而它引用了隔离引擎
  （`SelfWeavePlanner` / `MethodWeaver` / `DefaultInterceptorRegistry`）。** main 的 CI 自该提交起一直红
  （run 52102093433，JDK 17 + 21 两矩阵同一报错）。修法：`core.management` 由整包前缀收窄为四个精确类
  （`AgentMonitor` / `AgentMXBean` / `StartupMetrics` / `AgentSelfMonitor` 这个 InterceptorHolder 的指标闭集），
  其余（API server、切点预演）恢复隔离。
- **`InterceptorHolder -> DefaultInterceptorRegistry` 与 `-> SelfTransformer`：同一 jar 的两份 Class 副本。**
  父优先的 `InterceptorHolder` 在系统加载器上解析到 `DefaultInterceptorRegistry` / `SelfTransformer` 的**第二份**，
  而隔离加载器里的引擎往自己的那份写注册表和 woven 记录。实测（打包 agent jar + 真 `-javaagent`）：
  `reg instanceof DefaultInterceptorRegistry == false`，于是每次被拦截调用都绕过按代 dispatch 缓存，
  **重新做整张注册表的匹配扫描 + 反射**；`SelfTransformer.wovenClass` 指向的 `WOVEN_CLASSES` 永远是空的。
  行为上 `bySuperClass` 仍能触发（不是功能静默失效），但代价是每调用一次全量扫描。修法：把两个已用字节码
  验证为闭集的包提升父优先 —— `com.github.cc11001100.weavergirl.weave.`（只引用 api / annotation / ASM）
  与 `com.github.cc11001100.weavergirl.core.registry.`（只反向引用 `InterceptorHolder` / `PluginCallStackTracker`），
  外加精确类 `core.FieldAdvice`。复验：同一探针 `instanceof == true`，`ParentFirstClosureTest` 与
  `AgentClassLoaderTest` 全绿。
- `ParentFirstClosureTest` 扩展为也扫描精确类（此前 `InterceptorHolder` 这种最重要的桥类从未被检查），
  能抓出这一类"父优先类引用隔离类"的违规；`AgentClassLoaderTest` 补了对应断言（registry/weave 包父优先、
  `core.WeaverGirl` / `core.InterceptAdvice` 仍子优先、`core.FieldAdvice` 精确父优先）。

---

## Unreleased — 业务异常被当成钩子失败，自适应降级把采样率抬到 1/50（2026-12-25）

`agent-smoke.yml` 的 Jetty/H2 job 60 次全红，而 `ci.yml` 一直绿。不是抖动，是确定性缺陷：

- 断言 `weavergirl_operation_duration_ms_count{plugin="servlet"}` 有样本值，实测只有 HELP/TYPE。
- 逐层探针确认 servlet 类**确实被织入**、`HttpServlet.service` **确实被 hook**、
  `dispatch` 拿到 2 条定义（`hasStandardDefs=true`、`pushed=2`），但 `before` 从未执行。
- 最后一层探针打出 `sampled=false rate=50`：**采样率被抬到了 1/50**，3 次请求全被丢弃。

根因在 `InterceptAdvice` 的 exit 路径：`if (throwable != null) incrementInterceptorErrorCount()`。
这里的 `throwable` 是**目标方法自己抛出**，不是钩子抛出——但两者写进了同一个全局计数器。
sample 的 `TargetService.riskyOperation()` 是演示用的故意抛异常，启动阶段 11 次异常 / 76 次调用
= 14% > 10% 阈值，`AgentStatus.getPressureFactor()` 返回 0.9，
`GracefulDegradationManager.updateSamplingPressure(0.9)` 把采样率从 1 抬到 `maxRate/2 = 50`。

修复（两层，语义归位而非打补丁）：

- **`InterceptAdvice` 不再在 exit 增错误计数。** 目标方法抛异常是普通业务行为
  （校验失败、演示异常），健康部署里本来就会占一定比例，不能算钩子健康度。
- **`AgentStatus.recordInterceptorInvocation(name, success, duration)` 成为错误计数的唯一写入点。**
  它是每个钩子回调的唯一汇聚处，`success=false` 就是「钩子抛了」，语义准确；而且
  telemetry 关闭时 `HookTelemetry.record` 也走这条路径，不会漏记。
  这同时让 `weavergirl_agent_interceptor_errors_total`（文档写作「拦截器抛异常次数」）名副其实。

实测同一个 smoke 脚本（本机原端口被 docker 占用，换 28080/29400-29402 跑同一套断言）：
`weavergirl_operation_duration_ms_count{plugin="servlet"} 3`、`interceptorErrorCount=0`（原 11）、
`High load detected` 0 次、`Sampling rate changed` 0 次；`/ready`、`/stats` 的
`byteBuddyClassLoader`、三种 hook 模式（`[LOG]/[YAML]/[ANNOTATION] Before greet`）全部 PASS。

回归新增：`AgentStatusTest.aFailedHookCallbackCountsAsAnInterceptorError`。
`InterceptAdviceTest`（47 项，含 `onMethodExit_withThrowable_*`）、`HookTelemetryTest`、
`InterceptorMetricsTest`、`GracefulDegradationManagerTest`、`SamplingIntegrationTest` 共 106 项 0 失败。

smoke 流程本身也补了三处——历史 12 次红运行里，除了上面这条确定性缺陷，还有两类问题让红运行既难查也白挂：

- **断言失败没有任何诊断输出。** 所有断言都是 `set -e` 下的裸 `grep -q`，红了只留一句
  `Process completed with exit code 1`，导致「根本没织入」与「织入了但被采样丢光」在日志里长得一模一样。
  现在每条断言带自己的失败信息，失败时先 dump app 日志尾部、`/metrics` 的 weavergirl 行与 `/stats` 再退出。
- **把被修掉的量补成断言。** 新增 `weavergirl_agent_interceptor_errors_total 0`（正是本次修复动了的那条指标）
  与「不得出现 `High load detected` / `Sampling rate changed`」两条，让这类降级再发生时不至于把第一断言的样本悄悄吃掉。
- **`./mvnw` 冷启动下载 Maven 偶发失败。** 12 次红里有 7 次死在 `wget: Failed to fetch .../apache-maven-3.10.3-bin.zip`，
  还没跑任何构建步骤，全部 job 在同一秒一起红。新增 composite action `.github/actions/warm-maven-wrapper`（5 次重试，
  实测前两次失败第三次成功、连续失败则退出 1），并把 `~/.m2/wrapper` 纳入 Maven 缓存，冷缓存之外每次运行都是空操作。

---

## Unreleased — 长变形链的污点存储：`setRanges` 绕过了 marks 上限，30k append 钉住 446 MB（2026-12-23）

一次「同一个字符串被反复操作」是 IAST 最典型的形态。实测发现底座的 per-scope marks 表在两步之间
**只堵了一半**：

- 3 万次 `acc = acc + "x"`（每步 `String.repeat`/concat 织入写一个中间值）在完整 GC 后仍保留
  **446 MB**；同样循环的干净字符串保留 0 MB。中间 String 被 marks 表的强身份键全部钉住。
- `MAX_MARKS_PER_SCOPE`（产品按 15% 堆预算折算填入，约 400 B/值）只作用于 `tag`；
  **`setRanges`（每个传播 advice 的出口）完全绕过上限**，实测 marks 表停在 30021 条（cap=2000）。
  也就是说产品设了上限，长链一点都没被限住。
- 反过来的问题同样存在：`underCap` 一旦满了就**直接拒收新值**，于是 3 万步之后链尾的值完全干净，
  sink 不报——真实漏报。

修复是把「上限」变成「可回收的上限」：

- `Scope` 增加 `evictable`：按来源标签登记**单源**候选（一个标签最多留 8 个见证）。
  多源值永不登记——它是若干标签共存的唯一见证，删掉就丢源。
- `setRanges` 到 cap 时先 `reclaimMarkSpace`（同源候选留最新、删旧），仍不够再 `evictOneRedundantMark`；
  两步都只删「另一个条目仍携带该标签」的值，所以**任何来源标签都不会因裁剪丢失**。
  `setRanges` 本身永不拒绝写入：链尾的值必须能到 sink。
- `underCap` 在拒收前先 reclaim，拒收提示改为「nothing could be merged」。

实测（`-Xmx2g`，30k append，cap=2000，完整 GC 后）：保留 **446 MB → 7 MB**，marks 表 30021 → 2000 条；
链尾值 `hasAnyMark=true`、切片 `[0,8)` 指向 `http.parameter:q`、SQL 汇 `REPORT`；
双源链 `[0,1) a / [1,2) b` 两个标签都保住。

**两个踩过的坑**（都在本文件留下注释）：

1. 边遍历 `IdentityHashMap.entrySet()` 边 `remove` → `ConcurrentModificationException`，被 advice 的
   catch 吞掉，reclaim 从未真正执行而提示语却在报「已回收」。
2. 首次改法仍在织入期遍历 `entrySet`，触发 **`ClassCircularityError: java/util/IdentityHashMap$EntrySet`**
   —— bootstrap 附加类清单（`TaintBridgeClasses.RESOURCES`）里没有这个 JDK 类。所以 reclaim 只能读
   自己登记在 `Scope` 里的 `HashMap`/`ArrayList`，不能遍历底座的任何 JDK 集合。

回归：`CapDeformationChainTest` 5/5（链尾保污点且到 sink、cap 以下切片不变、表停在 cap、干净链不误报、
多源标签不丢）；`api` 全量 1194 项 0 失败。

> **另注**：`~/.m2` 里那份旧的 `weaver-girl-agent-1.1.0.jar` 会让字符串链完全失传（同一探针
> `ranges=0`），用源码树 `weaver-girl-agent/target/` 那份才正常。联调一律用源码树的 jar。

## Unreleased — 插件可见的传播事件 `TaintBridge.PropagationObserver`（2026-12-23）

污点存储开放给插件（`TaintStore`）之后，插件能替换「存到哪」，但看不到「每一步传播是什么形状」。
新增一个只读的观察槽：每个传播 advice 在写切片的同时，用 `firePropagation(OpKind, from, result, a, b)`
告诉已注册的观察者一步编辑发生了。零观察者时热路径只有一次 `PROPS == null` 字段读。

- **`TaintBridge.OpKind`**（`@since 1.2.0`）：封闭的小词汇而非「每个 advice 一种」——
  `SUBSET`（substring/subSequence 保留 `[a,b)` 并归零）、`TRIM`（左右各裁 `a`/`b`）、`APPEND`（在 `a`
  处追加）、`INSERT`（`a` 处插入长 `b` 的文本）、`DELETE`（删 `[a,b)`）、`KEEP`（原样手递，几何不变，
  如拷贝/恒等 mapper）、`FORMAT`/`SPLIT`/`REPEAT` 等。新的 advice 只要做的是既有形状，就无需改观察者。
- **`PropagationObserver`** 接口：`onPropagation(op, from, result, a, b)`；`addPropagationObserver/
  removePropagationObserver` 以启动期注册为主（手写 copy-on-write 的 `ArrayList`，不为一次读付
  `CopyOnWriteArrayList` 的成本）。
- `setRanges`/`setRangesBounded`/`addRanges` 新增带 `OpKind` 的重载，各传播 helper（concat/substring/
  trim/replace/append/insert/split/repeat/format 等）改走它们，形状随写切片一并上报。
- **bootstrap 清单补齐**：`TaintBridgeClasses.RESOURCES` 加入 `TaintBridge$PropagationObserver` 与
  `TaintBridge$OpKind` —— `firePropagation` 内联进 JDK 方法，从 bootstrap 加载器解析这两个类型，漏列
  会在首请求的桥静态初始化里抛 `NoClassDefFoundError`；`TaintBridgeClassesTest` 的 require-reads
  闸门当场抓到。

## Unreleased — Hook 底座能力复核：修三处「注册成功却不生效」，并补齐覆盖率闸门（2026-12-23）

对 `main`（含工作区在途改动）逐项复核切点词汇/拦截形态/运行期诊断面，重跑可复现实验，修掉三处
**静默失败**（每处都带回滚即红的回归测试），并在同一次复核里把此前一直红的 `weaver-girl-core`
覆盖率地板一并补过：

- **`args(T)`/`target(T)`/`this(T)` 单用不织入**：定义路径不产出计划，且
  `execution(...) && args(...)` 的 AND 组合里第二个操作数的方法匹配器恒 false。修法：
  `PointcutExpression.toPointcut` 让运行期设计符与 `cflow` 一致；`SelfWeavePlanner.hasRuntimeConditionOnly()`
  为纯运行期定义产出 wildcard 计划。`RuntimeOnlyPointcutWeavingTest` 钉住。
- **`args(int)`（原语类型名）永不匹配**：`Class.forName("int")` 抛异常后回退比较
  `"java.lang.Integer".equals("int")`，恒 false。修法：`matchArgSequence` 新增原语→包装类映射。
- **去重帧泄漏**：同一线程第二次起定义静默不触发——`enterOutOfLineDeduped` 压入帧后，若
  `enterWithView` 返回 `NOTHING`（只有 before 回调等），`exitOutOfLine` 早退不释放帧，该定义从此被
  当成「内层调用」永久跳过。修法：`NOTHING` 立即 `exitCallDepth()`。`CallFrameReleaseTest` 钉住。
- **`ClassFileMetadata` 扩展**：新增 `fieldsOf` / `superTypesOf` / `isSubtypeOf` / 参数注解读取
  （`appendAt`），给未来的切点预演/规则扫描提供不加载类的判定原语；`SelfTransformer` 记录定义期
  原始字节，注销最后一个定义后可按原始字节还原（`restore`）。
- **覆盖率闸门**：`weaver-girl-core` 此前 instructions 0.75 / branches 0.59（地板 0.80/0.70），
  `publishing.md` 记录为「唯一剩余红闸」。本次补齐后 **instructions 0.81 / branches 0.70**，
  `-Pquality-gate clean verify` 全量绿。新增/补强的测试：`TaintAdviceSurfaceTest`（92 个 advice
  的 guard/exit 全组合）、`TaintFoldTransformerTest`（每个 raw 改写点）、`InstructionTransformerTest`
  （派生算术与数组元素写）、`ClassFileMetadataTest`/`SelfTransformerTest` 的字段/层级/还原用例。
- **self 引擎把整个 `weavergirl.` 命名空间当"agent 自己的"排除了**（ByteBuddy 路径早已按子包收窄，
  self 引擎漏了这一步）：`WeaverTransformer.PROTECTED_AGENT_PACKAGES` 现在同时喂给 self 引擎的
  never-rewrite 集与 `excluded` 列表，`…weavergirl.sample.app.`（以及产品自己的同名子树）保持可织入。
  修前 `run-sample.sh` 的三种 hook 模式**全部静默不生效**，修复后打包 agent 上 `[LOG]/[YAML]/[ANNOTATION]
  Before greet` 各触发 11 次；`AgentNamespaceAllowedTest` 钉住"整个命名空间不被保护"。
- 顺带修掉三处**重复 javadoc 块**（`PluginContext`、`TaintBridge` 等），清理 `spotbugs-exclude.xml`
  的 4 条高优先级告警（均为有意的 `IdentityProbe` 双向 compare 与强制类加载的编码无关构造）。
- **两个 load-sensitive 的测试断言**（CI 全量时偶发、单独跑必过，非代码缺陷）：`PluginTestHarness.weave()`
  改用注册表判定「无匹配」（引擎的 woven-class 记录是 JVM 级静态状态，同 fork 内前一个测试织过的同名类
  会泄漏），不再依赖它；`AgentJvmEndpointTest` 的堆读数容差改为按 JVM 最大堆（四分之一、下限 256 MB），
  `PluginTestHarnessTest#disabledPluginRegistersNothing` 不再在 CI 上偶发。

未修但已确认的缺口（详见 `docs/hook-capability-gap-review-2026-12-22.md`）：`if()` 未知条件当 true、
`planCache` 以 `internalName` 为键在多产品隔离下共享计划、`within("com.x")` 不含子包、
`alertRules` 死键、虚拟线程专项评估为零。

## Unreleased — I/O / NIO / 序列化传播补齐：读、写、编解码、对象流、DOM 解析（2026-12-23）

字符串与数组之外，攻击者数据还会走「字节」与「流」：`StringReader`→读、`StringWriter`→写、
`CharsetEncoder/Decoder`→buffer、`ObjectOutputStream`→`ObjectInputStream`、`DocumentBuilder.parse`
→`getTextContent`、`Scanner`/`Properties`/`ByteArrayOutputStream`。逐条用真实 agent 探针确认后补齐，
全部是「出口把源链到结果」的直线改写（不新增分支目标，帧合法），helper 均已有专项测试：

- **流与 reader/writer**：`Reader.read(char[])` / `Reader.read()`（`StringReader`/`BufferedReader`/
  `InputStreamReader`/`DataInputStream`）、`Writer.write`/`Writer.toString`（`StringWriter`/
  `OutputStreamWriter`/`BufferedWriter`/`DataOutputStream`）、`PipedInputStream` 与写端的连接、
  `WrapStreamConstructor`（`BufferedInputStream` 等过滤流经 `setVia` 再导出）、`ByteArrayOutputStream`
  的 `write`/`toByteArray`/`toString`。读端整值继承 reader 的源（reader 自带解码，无字符窗口可映射）。
- **NIO**：`ByteBuffer.wrap(byte[])` / `CharBuffer.wrap(CharSequence)`、`CharsetEncoder.encode`/
  `CharsetDecoder.decode`、`Buffer.get(char[]/byte[]/char/byte)`、`CharBuffer.toString`。buffer 与
  codec 都走 `setVia`（codec 决定字符数，无法按切片投影），干净值上零误报。
- **序列化**：`ObjectOutputStream.writeObject/writeUnshared` 把流链到值并顺带把值标到流背后的
  sink（`ByteArrayOutputStream`/socket），`ObjectInputStream.readObject` 反向继承——且**按元素/字段
  对齐**：读回的 `List`/`Object[]` 按索引、`Set` 按值、bean 按字段名，污染元素保留源、干净元素保持
  干净，而不是整容器一刀切（`propagateDeserialized` 的 `copyElements`/`copyFields`）。
- **解析与表**：`DocumentBuilderImpl.parse(InputSource)` → `ParentNode/NodeImpl.getTextContent()`
  （DOM 由 xerces 的 `com.sun.*` 实现，主织入策略本排除它们，这里走 raw transformer）；`Scanner`
  的 token、`Properties.load`/`getProperty`。
- **正则与字符**：`Pattern.matcher(CharSequence)` 记录输入、`Matcher.replaceAll/replaceFirst` 由此
  归因；`Character.toChars(int)` 走数字注册表回填数组。

验证：`IoPropagationTest` 45/45（含每类 helper 的 null/self 短路与干净对照组）、
`TaintFoldTransformerTest` 17/17（每个改写点断言调用了正确的 helper，跳过规则与真实 JDK 类改写后
仍可解析）；`TaintBridgeClasses` 清单同步（`$PerThreadCounter`/`$ExecFrames`/`$WeakKey`/`$WeakValue`/
`$TaintStore`/`$1`/`$2`，漏一个首请求即 `NoClassDefFoundError`）。

## Unreleased — 字符串操作覆盖审计：补齐 `repeat` 与 `lines()` 两处真实传播缺口（2026-12-22）

用真实 agent（`taint=true`）对 40+ 个常用字符串 API 逐个探针（标记输入 → 检查结果是否仍带污点
→ 再交给 SQL 汇观察是否 REPORT），并对照干净输入排除假阳性。结论：

- **已有的针对性优化确认有效**（全部走精确切片而非整值涂抹）：`substring`/`subSequence` 窗口、
  `trim`/`strip*` 去掉的空白不计、`replace(char,char)`/`replace(CharSequence,CharSequence)` 重建映射、
  `split` 字面量分隔符逐片定位、`StringBuilder` 增删改查平移切片、`+`/`concat` 模板对齐、
  `format`/`join` 整值继承、`toCharArray`/`getBytes`/`chars()`/`codePoints()`、`charAt` 数字注册、
  `intern` 调用点改写、`Matcher.replaceAll`、URL/Base64 编解码、`length` 派生。干净值上均已零分配早退。
- **两处真实缺口（本案修复）**：
  1. **`String.repeat(int)` 完全没织入**：重复后的文本在汇点变干净（是传播漏报，不只是精度问题）。
     修复：`StringRepeatAdvice` + `propagateRepeat`，按「每个副本把原切片平移 `copy*len`」重建，
     精确而不是整值涂抹——干净前缀在每个副本里仍干净；`[0,0)` 整值标记退化为覆盖整个结果。
  2. **`String.lines()` 的元素全干净**：JDK 内部切分，任何 advice 都看不到片段。
     修复：`lines()`/`splitAsStream()` 出口把流对象链到 receiver（`setVia`），
     `ReferencePipeline` 的 `toArray`/`findFirst`/`findAny`/`reduce`/`collect` 出口把链投影到元素
     （`propagateStreamElement`，窗口整体继承；干净来源解析为空、零误报）。
- **记录但不修的取舍**（`exists`-型或数值会变）：`startsWith`/`endsWith`/`contains`/`equals`/`matches`/
  `isBlank`/`isEmpty`/`indexOf`/`lastIndexOf`/`compareTo`/`hashCode` 返回 boolean/int，JS/Go 那边也
  不把它们当传播点：字符串值本身不能携带标记，仅 `length` 与 `charAt`/`codePointAt` 进数字注册表。
  若某产品要 `"len=" + s.length()` 这种形态，需要的是 `propagateLength` 式的派生注册（已有）。
  `translateEscapes` 按正则整体判定（`StringBody` 不在切片模型内）；`stripIndent`/`indent`
  走通用 `propagateTransform` 整值继承，能报但丢精度——非漏报。

验证：`RepeatAndStreamPropagationTest` 7/7（含切片级断言与干净对照组）；`api` 全量 1147 项 0 失败；
真实 agent 探针下 `repeat`/`lines()` 均改为 `sink=REPORT`，其余 12 类汇点保持 REPORT；
`StringCutpointBenchmark`（Java 21，2×预热 3×测量）各档与改动前同噪声内（substring marked
260 vs 260、concat marked 596 vs 688、trim clean 577 vs 682）。

> **并行会话**：本条编辑期间仓库工作区同时有另一会话的 `TaintStore`/AI/weave 改动，本条的编辑
> 严格限定在 `taint` 包。合并后 `RuntimeOnlyPointcutWeavingTest` 已纳入同一棵树并通过。


## Unreleased — `lookup` 的单 scope 命中不再重查 + 复制（2026-12-22）

`TaintBridge.lookup` 的单 scope 快速路径原本只为「干净值」走到早退：一旦 `marks` 里真有 mark，
它 fall through 到完整循环，**把同一个 `found` 再查一次、`addAll` 进一个新列表**，再 `resolveVia`。

修法：单 scope 且 `interned`/`vias` 都为空时**直接返回存储里的那份列表**（`lookup` 的契约是只读，
调用方只迭代/复制，从不就地写）。两处保持不变：`interned`/`vias` 非空（流载体这类罕见形态）
仍走合并；跨线程 link 仍走 `sharedCarrierOf`。

实测（单 scope，命中/未命中各一）：

| 路径 | 改前 | 改后 |
|---|---:|---:|
| `lookup(marked)` | 64.6 ns | **7.9 ns** |
| `lookup(clean)` | 9.9 ns | **9.9 ns**（不变） |
| `propagateSubstring(marked)` | 82.1 ns | **49.1 ns** |
| `propagateSubstring(clean)` | 11.7 ns | **11.0 ns** |

新增 `LookupFastPathTest`（5 项）：标记值回答其切片、重复查询稳定、**复制后再改不会污染存储**、
未标记值返回 null、两个 scope 时仍走跨 scope 合并（快速路径必须拒绝）。

回归：`api` 1135 + `core`/`weave` 1884，0 失败。

> **提交状态**：`TaintBridge.java` 的工作副本同时含并行会话的 `TaintStore` 抽象层
> （`STORE` 字段与 `store()` 分派），本条的改动依赖它。两者交织在同一文件里，无法只提交本条而
> 不带上那份在途工作，因此与它一并提交。

## Unreleased — 飞书通知升级：卡片信息补全 + 仓库事件（Issue/PR/Star/Fork/Release）（2026-12-18）

- **`.github/workflows/notify-feishu.yml`（可复用工作流）**：`ci.yml`、`agent-smoke.yml`
  失败时推送，`release.yml` 每次发布都推送（dry run 除外）。飞书自定义机器人开启「签名校验」，
  按官方算法 `base64(HMAC-SHA256(ts+"\n"+secret, ""))` 计算 `sign` 并随请求发送。
- **`scripts/notify-feishu.py`**：仅用标准库（无需 `pip install`）。卡片含状态色标题、
  仓库/分支/触发方式/发起人、短 SHA + 提交标题、失败作业清单、运行与提交两个按钮。
  webhook 与密钥只从 `FEISHU_WEBHOOK_URL` / `FEISHU_SIGN_SECRET` 两个仓库 secret 读取，
  日志只打印指纹（公开仓库，绝不写进文件）。
- **不影响构建结论**：未配置 secret（如 fork PR）时只发 `::notice::` 跳过；网络失败重试 3 次
  后退避，仍失败只发 `::warning::` 且退出码 0。
- 文档 `docs/notifications.md`：覆盖范围、secret 配置、新工作流接入模板（`if: always()`
  与 `needs-json: ${{ toJSON(needs) }}` 两个必踩点）、本地验证命令。
- **卡片信息补全**：构建卡新增作业表（每作业结果 + 实际耗时，失败作业列出失败步骤）、本次
  运行的产物与大小、仓库 Star/Fork/Watch/开放 Issue 计数；作业耗时来自 run-jobs API（`jobs`
  上下文在可复用工作流的 `with:` 里不可用，actionlint 会报 `undefined variable`）。事件卡新增
  对象编号/状态/标签、PR 的 `head → base` 与 `+N/−M` 行、评论正文、评审结论、新 fork 去向。
- **仓库事件通知**：新增 `notify-feishu-events.yml`，覆盖 Issues 11 种动作、Issue 评论、
  Pull Request 15 种动作、PR 评审、评审评论、`watch/started`（Star）、Fork、Release 6 种动作、
  Discussion；Star/Fork/Issue/PR/Release/评论六种均可由 `notify-feishu-events.yml` 的
  `simulate` 手动发样例卡。不使用 `pull_request_target`，不检出 PR 代码。
- **通道自检**：`notify-feishu-test.yml`（手动触发）一次发失败卡 + 成功卡 + 事件样例卡，
  `mode: skip-check` 还会断言两条跳过路径不投递。飞书限流约 5 条/分钟，短时批量会出现
  `code 11232`，脚本告警但不重试。

## Unreleased — `ThreadStacks` 迭代二：修三处基准失真，定位到 walker 固定开销（2026-12-19）

- **修掉三处 JMH 测量伪影**（这三处让上一轮的结论整体不成立）：
  ① `isInfrastructure` 传字面量 → JIT 常量折叠，报 0.26 ns；
  ② 改用 `AtomicInteger` 游标后仍被提出循环，报 0.0 ns；
  ③ `@Setup(Level.Invocation)` 本身约 20 ns，把规则成本报成 21/26 ns。
  修对后 **`isInfrastructure` = 2.7 ns（JDK 帧）/ 4.7 ns（应用帧）**，上一轮「每帧规则是瓶颈」的
  结论撤回。runner 新增 `-Djmh.prof=gc|lprof`。
- **把 walker 成本拆到单层**（独立探针）：空 `walk()` **685 ns**（safepoint + 建 stream，Java 9+
  绕不开）、读到首帧名字 +136 ns、建首个 `StackTraceElement` +214 ns、其后每元素 ~40 ns。
  这解释了有界搜索的 1.1 KB/read 分配与「做不到几百 ns」的下限。
- **两处实现优化**：① `firstExternal` 的 filter 每帧只读一次 `getClassName()`（原先读两次，
  且 `getClassName` 要解析声明类）；② `isInfrastructure` 前缀判定收窄（`java.` 先判，
  `javax.`/`jdk.` 用第 3 字符分流；`org.` 先判共享前缀）。期间测试抓到 `charAt(3)` 应为
  `charAt(2)` 的索引错误。
- **明确不做的三件事**（各有理由，写在 `docs/benchmarks/baseline-v1.md`）：不给 `TaintFindings`
  按站点缓存 caller（observer 接口不带站点信息，会串号）；不给 `firstMatching` 加「只要名字」
  重载（两个调用方都要行号）；不为捕获 lambda 改 API（实测差 ~5%，在 walker 固定开销噪声内）。
- `ThreadStacksTest` 15/15。

## Unreleased — 最底层组件微基准：匹配器签名、每实例状态、上下文传播三处瓶颈（2026-12-18）

给底座的每个最底层组件补了 JMH 基准，量出并修掉三处「每次调用重复做同一份工作」：

- **`MethodMatcher` 签名路径（5.7×）**：`SIGNATURE`/`CONSTRUCTOR` 匹配每次调用都 `indexOf('(')` +
  两次 `substring` + `split` + 每参数 `Class.getName()`。签名改为构造期解析一次。
  实测 `signatureMatch` 67.2 → **11.7 ns**，`signatureMiss` 65.7 → **10.4 ns**，
  `constructorMatch` 28.1 → **7.6 ns**。`MatcherBenchmark` 已扩展这三条。
- **`PerInstanceStore.getOrCreate`（−28%）**：每次调用都分配一个 `IdentityWeakKey`。改为复用
  一个只查找、不存储的探针键（且**不**做每线程缓存——ThreadLocal 读 + identityHashCode 与分配
  弱键等价，局部探针可被逃逸分析消掉）。实测 4.58 → **3.31 ns**（两次 8 轮复跑一致）。
  新增 `PerInstanceStoreTest` 两项语义测试。
- **上下文传播（registry 视图 −90%）**：`ContextPropagatorRegistry.getAll()` 每次复制列表并重新
  包装，每个线程池任务调用两次。改为缓存不可变视图、注册时失效。`TaintBridge.restore` 不再对
  快照 ranges 做第二次深拷贝（`Range` 不可变）。实测 `registrySize` 8.4 → **0.8 ns**，
  `capture` 68.8 → 60.8 ns，`capture withScope` 932.5 → 806.8 ns，`activateOnly` 3957 → 3573 ns。
  新增 `aRestoredScopeIsIsolatedFromTheCapturingThread` 钉住跨线程隔离。
- **量化但保留的边界**：32 个标记值的 taint 快照 capture 仍需 732 ns（跨线程隔离的语义要求），
  与 open-iast `KNOWN-ISSUES.md` 第 8 条同一问题，本轮给出 32 值粒度的单次数字。
- 新基准：`ContextPropagationBenchmark`、`PerInstanceStoreBenchmark`、`TaintHelperBenchmark`
  （taint 底层 helper 全量：`hasScope` 1.7 ns、`hasAnyMark` 1.7/7.4 ns、`lookup` 3.2/9.5 ns、
  `tryEnterLeave` 3.4 ns，均属正常量级、未发现瓶颈）。数据与复跑命令见
  `docs/benchmarks/baseline-v1.md`。

## Unreleased — `ThreadStacks` 性能优化：全帧读取改回 `Throwable`，有界读取才走 walker（2026-12-18）

- **修复一个真实的性能回归**：`capture()` 与 `depth()` 原本在 Java 9+ 上走 `StackWalker` 全帧
  遍历，而全帧遍历比 `Throwable` **慢 1.8–2 倍**（forked JMH，ns/read：depth 8 时 8.4 µs vs 4.6 µs，
  depth 200 时 56 µs vs 28 µs）。walker 的价值在"有界停止"，全帧读取没有边界可用，因此现在：
  ① `capture(int n)`（n>0）走 walker，8→600 帧恒为 ~1.9 µs；② `capture()` / `depth()` /
  `capture(n<=0)` 在所有运行时走 `Throwable`。优化后 `capture()` 回到与裸 `rawThrowable` 同价
  （depth 8: 4.9 µs vs 8.4 µs 前值；depth 200: 35.7 µs vs 56.2 µs 前值）。
- **顺带修掉一个正确性隐患**：`StackWalker` 省略 `Hidden` 帧（JDK 反射胶水）而 `Throwable` 不省略，
  同一栈上混用两条路径会交出不同帧序列（既有测试以 83 vs 79 抓出）。现在同一形态只有一条路径。
- **基准修正**：`firstExternalAnswerAtBottom` 实际从未走到栈底（链自身的类就是应用类，搜索在
  第 0 帧就返回），已改用 `firstMatchingShallowAnswer`（答案在浅处，真实 finding 的形态）；新增
  `threadStacksBoundedCapture`（`capture(5)` 的平坦性）与非捕获 filter 对照（实测差 ~5%，在 walker
  固定开销噪声内，不值得改 API）。
- 数据与复跑命令见 `docs/benchmarks/baseline-v1.md` 的 ThreadStacks 一节。

## Unreleased — 新增公开线程栈工具 `ThreadStacks`，并把预热搬到启动路径最后（2026-12-17）

- **`api/util/ThreadStacks`（新公开工具）**：底座过去把栈读取散落在 `InterceptorHolder`、
  `TaintFindings`、`PluginCallStackTracker` 三处私有实现里，且跳过规则各不相同；上层产品
  （IAST collector 等）只能自己重写一遍，还常常写漏。现在收敛为唯一入口：
  `capture()` / `capture(maxDepth)` / `depth()` / `firstExternal(target[, budget])` /
  `firstMatching(filter, budget)` / `externalCaller(...)` / `isInfrastructure(name)`。
  `TaintFindings` 与 `InterceptorHolder` 已改用它，跳过规则不再漂移；`ThreadStacksTest` 15/15 通过。
- **`ThreadStacks` 高深度性能（2026-12-18 修订）**：上一版结论"提前终止没有收益"是从一次
  `skip(5).limit(5)` 的浅栈测量得出的，那测到的是 walker 入口成本。按真实深度（链式不同类调用、
  单核 `taskset`、交错三轮）复测：`new Throwable()` 在 8/40/200/600 帧约 2.2/7.4/33.6/94 µs，
  `ThreadStacks.firstExternal` 约 1.9/2.3/3.4/5.9 µs，带默认预算时 1.4/1.8/2.3/4.2 µs——
  600 帧时比全量 `Throwable` 便宜约 16×，浅栈（8 帧）两者持平。
  Java 9+ 因此走 `StackWalker` 有界捕获（`src/main/java9/.../ThreadStacksWalkerStrategy`，
  多版本打包，根类仍是 Java 8 字节码），Java 8 保留 `Throwable`；两条路径帧序列对齐
  （frame 0 都是 `ThreadStacks` 入口），调用方无需感知运行时。
  walker 入口 ~650–700 ns 是地板，有界买到的是"地板保持是地板"。
  另把 `isInfrastructure` 改为按首字符分派（JDK 帧 ~0.3 ns、应用帧 ~3 ns），
  并给 `firstExternal` 加了 256 帧默认预算，封顶"答案在栈底"的形态。
  新增 `ThreadStacksBenchmark` / `ThreadStacksBenchmarkRunner`（fork 版 JMH，按深度矩阵量）。
- **JIT 第①类时序修复**：`TaintInstrumentation.warmForTraffic()` 在 agent 完成插件加载后
  再跑一次 taint 预热。此前预热在 taint 安装末尾跑，随后的插件扫描流量会把内联进
  `String.substring` 的 `ArrayDeque.isEmpty` 重新折叠成恒真，首请求翻转（`-XX:+LogCompilation`
  实测 `unstable_if`）。修复后首请求窗口内 substring 作废 **2/2/2/2 → 0/0/0/0**（4 次复跑）。
- **更正第 28 轮归因**：`String.substring` 稳态 26–29 ns 不是"被 reload 反复重织、卡在 C1"，
  而是 advice 破坏了逃逸分析（未织入时可完全标量化到 0.04 ns）；作废本身是第①类
  `unstable_if`。详见 `docs/jit-regression.md` 第二十九轮。

## Unreleased — 预热补"嵌套 scope"：第二个 scope 的请求不再在首条请求链上回退（2026-12-16）

真实 `TaintBridge` + 真实 `TaintWarmup` 按应用形态复测（静默 → 第一个请求一个 scope → 嵌套请求
filter+servlet 两个 scope）：旧预热下第一个请求窗口是 0，但**第一个嵌套请求**稳定作废
`TaintBridge.hasAnyMark`（bci 30，`size()==1` 快路径）和 `ArrayDeque` 一个方法（5/5 次一致）；
"询问一个从未被标记的值"的 miss 请求再多一条遍历末尾 `hasNext`（bci 131）。

- **修复**：`TaintWarmup` 每第 8 个 scope 再开一个嵌套 scope（`withNestedScope`），收尾也跑一次；
  嵌套 scope 内同时喂"外 scope 命中"和"从未被标记"两种答案。修复后 miss/hit/none × 3 次 +
  应用形态 3 次全部 **0**。
- **测试**：`TaintWarmupTest.aWarmupFeedsTheNestedScopeShapeARequestChainReaches` 钉住嵌套形态
  确实被喂过（旧预热下该测试必红）。`api` + `core` 全量 2716 项 0 失败。
- **文档**：新增 `docs/hook-framework-classic-problems.md`（Hook 框架经典问题 × 本底座解决程度，
  含本轮 4 个新实测）；`docs/examples/SentinelStack.java`（哨兵栈消不掉 `isEmpty` 翻转的 A/B）；
  `docs/jit-deopt-explained.md` §9.2、`docs/jit-regression.md` 第二类补充与
  `docs/jit-deopt-attach-scenario.md`（空改动 retransform 的原生复核）。

## Unreleased — JMH 重测字符串切点：`String.substring` 40 ns 的根因是插件加载反复重织（2026-12-16）

用 JMH 1.37（fork + warmup + Compiler Blackhole）重测，替换掉上一轮有缺陷的手写探针：

| 操作 | 无 agent | agent 无 scope | 有 scope(clean) | 有 scope(marked) |
|---|---:|---:|---:|---:|
| substring | 1.06 | **40.45** | 117.90 | 322.74 |
| indexOf | 2.08 | **16.16** | 26.91 | 111.00 |
| replaceAll | 240.23 | **597.31** | 814.24 | 1417.04 |
| split | 45.59 | **181.20** | 324.44 | 558.17 |
| `+` 拼接 | 16.52 | **108.50** | 308.53 | 718.00 |
| replace | 16.76 | **89.42** | 193.54 | 476.27 |
| trim | 33.83 | **191.90** | 551.69 | 1043.62 |
| toCharArray | 6.25 | **25.62** | 66.63 | 643.79 |

**关键发现**：`substring` 在**没有 scope** 时也要 40 ns。拆解后 helper 只占 ~6 ns
（`hasScope` 1、`tryEnter` 1、`propagateSubstring` 4），**~34 ns 在 `String.substring` 自身**：

- agent + `taint=false`（不织 String）：substring **0 ns**（完全内联）
- agent + `taint=true`：substring **39 ns**
- 手写薄壳再调 `S.substring`：46 ns（证明外层壳不是成本）

**根因**：`-XX:+PrintInlining` 显示 `String::substring (163 bytes) callee is too large`；
`-XX:+PrintCompilation` 显示同一个方法在启动+插件加载期 **9 次 `made not entrant`**，
时间点全部落在 `PluginJarScanner` 扫 jar 的那几秒（`-Xlog:deoptimization` 一条都没有——
retransform 引发的作废只出现在 `PrintCompilation`）。即 **taint 的 JDK 织入被插件加载期间的
reload 反复重织，`substring` 永远停在 C1、无法内联**。

这条把三轮线索连成一条链：① retransform 调用本身就作废整类；② 切点编辑靠计划指纹不重织；
③ **taint 的 JDK 织入不在指纹体系里**，每次插件 reload 都会波及。

- 基准入库：`StringCutpointBenchmark` + `StringCutpointRunner`，可用
  `-Pbench -Djmh.include=StringCutpointBenchmark` 复跑。
- 基准自身的修正：`marked` 模式下每次操作产生新 String、scope 的 IdentityHashMap 无界增长，
  误差一度 ±3081 ns；改为每 4096 次重开 scope（真实部署是一个请求一个 scope）后落回 ±36–140。
- 构建坑：core 测试若不在 reactor 里带 `weaver-girl-weave-native`，会取到 `~/.m2` 的旧 `.so`
  （固定路径版），并行 JVM 互相覆盖导致 native SIGSEGV。`-pl api,core,weave,weave-native`
  之后 0 崩溃。

## Unreleased — 高频字符串/正则切点提速，调用点捕获惰性化（2026-12-16）

- **`lookup` 单 scope 快速路径**：主流形态（一个请求线程、无嵌套 scope）先只查 `marks`，
  未命中且 `interned`/`vias` 为空时直接返回 null，不再分配合并表。
- **`propagateSubstring` 对 clean 值零分配**：先 `hasAnyMark` 再建结果表（`trim`/`replace`
  早已如此，`substring` 漏了）。
- **`rememberMatcherInput` 修复（上一轮引入的性能杀手）**：JFR 显示 scoped 模式下 70 个样本
  有 69 个耗在它的 `IdentityHashMap.put/resize`。只在输入带污点时记录，每 scope 上限 256 条。
  修复后 `replaceAll` 1231 → 725 ns（−41%）、`+` 226 → 156（−31%）、`indexOf` 34 → 22（−35%）。
- **调用点捕获惰性化**：`withCallSiteTracking(true)` 的定义不再每次 `new Throwable().getStackTrace()`
  （实测 777 ns；`StackWalker.getCallerClass()` 455 ns，且提前终止反而更慢）。改为首次读
  `getCallerClass()`/`getName()`/`getLineNumber()`/`hasCaller()` 时捕一次、结果缓存。
  实测"声明调用点但不读"与"不声明"同价。resolver 在 `InterceptorHolder` 静态初始化注册，
  不依赖 `WeaverGirl.bootstrap`。
- 修两个惰性化引入的缺陷：`hasCaller()` 未先解析（`CallSiteTrackingIntegrationTest` 4/4 红）、
  agent 帧判定改用"命名空间前缀 AND loader"（平铺 classpath 下 loader 单独判会把每一帧都当 agent 帧）。
- 新增 `InterceptBuilder.withCallSiteTracking(boolean)`（之前只有 `InterceptorDefinition` 有）。
- 回归：`api` 1103 + `core` 1613 + `weave` 267，0 失败。

## Unreleased — 非 Java JVM 语言形态：Kotlin/Scala 靶场 case、regex Matcher 传播、跨方法去重、native 崩溃修复（2026-12-15）

- **传播缺口**：`java.util.regex.Matcher.replaceAll/replaceFirst` 未被 taint 覆盖，而 Scala 的
  `Regex.replaceAllIn` 就是这句调用。新增 `PatternTransformer`（记录 `matcher(CharSequence)` 的输入
  到当前 scope）+ `MatcherTransformer`/`MatcherReplaceAdvice`（出口把输入传播到结果）。
  `Matcher.input()` 是 Java 9+，织进 JDK 的 advice 不能依赖它，因此在创建时记录。
- **跨方法双计数**：语言会把一次逻辑调用转发过多层（Clojure `invoke→invokeStatic`、Scala
  伴生静态转发→`MODULE$`）。`SelfWeaveHooks` 路径新增同线程帧去重
  （`InterceptorHolder.pushCallFrames/popCallFrames`）：已活跃的定义在内层不再触发；
  `anyMethod()` 下 3 次调用从 6 次命中回到 3 次；`-Dweavergirl.interceptor.dedup=false` 可关闭。
  只放在引擎织入路径（enter/exit 必然成对），不放共享 advice。
- **必现崩溃**：native 分派器未检查 `GetEnv` 返回值。VM 内部调用的 native（构造栈帧
  `StackTraceElement.initStackTraceElements`、类加载器解析）没有 JNIEnv，分派器用 NULL env 调 JNI，
  `SIGSEGV si_addr≈0x10a0`。修复：`GetEnv` 失败时直接调原始实现。
  **修复前靶场每轮第一个 polyglot case 必崩；修复后 3 轮 × 11 case 0 崩溃。**
- **靶场**：新增 `PolyglotCases`（11 个：Kotlin 属性/伴生转发/Companion/data class/stdlib 链，
  Scala 伴生转发/`mkString`/Regex/case class copy，2 个控制组），全部 COVERED；靶场 pom 加
  Kotlin 1.9.25 与 Scala 2.13.14 编译（jvm target 1.8）。
- 形态矩阵实测：Kotlin 12 形态、Scala 9、Groovy 5、Clojure 2 全部可织入且命中数 == 调用数。
- 测试：新增 `ForwardingDedupWeavingTest`；全量 `api` 1103 + `core` 1613 + `weave` 267，0 失败。

## Unreleased — ASM Hook 形态兼容：lambda 体、接口静态方法可被切点选中（2026-12-15）

用 14 项形态矩阵（`ShapeMatrixProbe`）实测"注册 + 连调 3 次 + 命中数必须等于调用数"，修复两处
静默不织：

- **lambda 体**（`lambda$…`）：原先被 synthetic 过滤一并跳过，但它是应用自己的代码（`@Bean` 工厂、
  `CompletableFuture` 回调）。按 `javac` 的命名前缀豁免，其余 synthetic（访问器）与桥方法仍跳过。
  修复前 0/3，修复后 3/3。
- **接口静态方法**（Java 8+）：原先 `plansForLoaded` 对接口整类返回 null，把有方法体的 static/
  private 方法一起排除。改为按方法决定——只给有方法体的方法生成 plan，抽象/默认声明自然不贡献。
  修复前 0/3，修复后 3/3；另加负向测试确认对抽象接口方法注册切点不破坏引擎。
- 其余 12 个形态（桥方法、默认方法、枚举/`valueOf`、record 访问器与 `toString`、同步实例/静态方法、
  内部类、构造器链、泛型静态方法、代理背后的真实实现）本已全部正确，纳入回归。
- **顺带修稳定性**：`NativeBridge` 抽取 native 库的路径改为按内容寻址（SHA-256），并用
  "私有临时文件 + rename"发布。固定 `/tmp/weaver-girl-native-<name>.so` 在并行 JVM 之间会被互相
  覆盖，导致 VM 在下一次 native 调用时 SIGSEGV（本轮两次打断全量测试）。4 轮 × 2 JVM 并发 8/8 正常。
- 测试：新增 `ShapeSelectionWeavingTest`（3 项）；全量 `api` 1103 + `core` 1611 + `weave` 267，0 失败。

## Unreleased — 注销最后一个 Hook 后把类还原成原始字节码（2026-12-15）

之前 `registry.unregister()` 不会重织任何类，`retransformNewlyMatching` 又跳过"无定义匹配"的类，
所以插件禁用/卸载后，它织过的类仍保留 `methodEnter → dispatch → NOTHING` 的空跑壳——钩子不再
触发，但每次调用永久多付（实测 +49 ns/call）。

- `SelfTransformer` 记录定义时的原始字节（`ORIGINAL_BYTES`，上限 4096 类），新增
  `restore(Class[])`：无 plan 且有快照的类按原始字节还原；还原后从 `WOVEN_CLASSES` 移除并计数，
  避免下一次扫描重复提交。
- `WeaverTransformer.retransformNewlyMatching` 增加独立的 `toRestore` 批次
  （日志 `Un-weaved N classes no definition selects any more`）；"计划缩小但仍有 plan"的类不进
  这一批，保持"加/换 hook 不重织"的语义。
- `WeaverGirl` 的 registry reload hook 接通重织（`applyPendingRendererChange`），并在 `unweave()`
  期间抑制——否则清空 registry 会再触发一次，`WeaverGirlBootstrapTest` 抓到了第二次
  `unweave()` 返回 1 的问题。
- 实测：注销后稳态 279/302 → 239–264（baseline 232–269），还原后编译的是 41 bytes 原始字节码，
  每次注销 1 次还原。原注释里"丢失全部定义时保持字节以免一次作废"的取舍被反转：用注销时**一次**
  整类作废，换掉每次调用**永久**多付。
- 回归：新增 `WeaverTransformerUnweaveTest.removingTheLastDefinitionRestoresTheClass`；
  三模块 1103 + 1607 + 267 项 0 失败。

## Unreleased — builder 回调改走绑定 MethodHandle：换 hook 实现的作废 5 → 0–1（2026-12-15）

- `BuilderInterceptors` 的 before/after/onException/finally 回调字段改为 `CallbackDispatch`（一个共享
  具体类），构造时 `MethodHandles.lookup().findVirtual(Consumer,"accept").bindTo(callback)`，调用
  `handle.invoke(...)`，绑定失败回退直接 `accept`。
- 实测（`SwapCostProbe`，基线 237–292 ns/call）：换实现（edit3）我们的作废 **5 → 0–1**，首个
  200k 窗口 578–772 → **457–602**；加第二个 hook（edit2）剩 4 个，全是 `InterceptorHolder` 冷
  路径（站点缓存失效后的 `cacheFor/plan/dispatchFor/publishSiteCache`），不在请求热路径上；稳态
  439–548，与改动前同量级。
- 一个反直觉的实测结论：把回调改成 **static 方法引用并不能消除**这个作废（方法引用与 lambda 是
  不同的 lambda 类）；必须把变化的类型从调用点移走（绑定句柄/单共享类 id 表）。
- 踩坑：字段静态类型是 `MethodInvocation` 而句柄签名是 `Object` 时，`invokeExact` 退化为通用
  调用器，稳态 447–493 → **1050–1232 ns/call**；必须用 `invoke`（自动适配）。Java 8 无
  `privateLookupIn`，`Consumer.accept` 公开，普通 `lookup()` 即可。
- 回归：`BuilderInterceptorsTest` 通过。`InterceptAdviceTest` 有 2 项失败，**已用 stash 验证与本改动
  无关**（无改动时同样失败，来自工作区其它 WIP）。

## Unreleased — 更正：「换 Hook 逻辑零回退」只对目标方法成立，分派壳有一次性重编（2026-12-15）

- 判据 A/B 的 0 次作废统计的是**被织入的方法本身**；把口径放大到"编辑窗口内所有方法"后实测：
  edit2（加第二个 hook）/ edit3（换实现）**目标方法 0 作废**，但
  `BuilderInterceptors$BeforeCallbackInterceptor.before`（×4–5）、`InterceptorHolder.cacheFor`（×1）
  被 `class_check` 作废并重编——`def.getInterceptor().before(invocation)` 这个 `invokeinterface`
  从单态变多态。
- 最小复现（无 agent，只换一个 lambda 字段）同样出现 `class_check ×4`，所以这是 JIT 的通用行为，
  不是引擎缺陷；代价实测（`SwapCostProbe`，基线 236 ns/call）：edit2 install 26 ms、分派路径 5 个
  作废、第一个 200k 窗口 844 ns/call、第二个回到 524；edit3 同量级。
- 结论更正：**"同一方法加/换 hook 不重织"仍然成立（0 次 retransform），"零回退"应改为"目标方法
  零回退 + 分派壳一次性方法级重编"。** 改进方向（未实施）：callback 索引化为 static 方法引用、
  换实现只换版本号不重建 DispatchView。

## Unreleased — 运行期「首次插入 Hook」的代价上限（实测，2026-12-15）

回答"运行期首次插 Hook 的 JIT 回退是否已解决"，以及两处旧结论的更正：

- **更正**：作废的开关是 `retransformClasses`/`redefineClasses` 调用本身，不是"字节变没变"。
  原生复现：transformer 只改 `other()`，未改动的 `business()` C2 版照样 `made not entrant`；
  transformer 返回 `null` 也一样。旧文档开头与 `jit-deopt-attach-scenario.md` 第 8.1 节的
  说法互相矛盾，已统一。
- **首次插 Hook 的实测代价**：一次 `install()` 67–99 ms（含 retransform），随后第 1 个 10 万
  调用 1.1–1.3 µs/call，第 2 个起 0.4–0.6 µs，稳态 400–505 ns/call；冷方法与此相同（作废单位
  是类）。这是"不能消除"的部分。
- **重测被否决的"全方法织入"**：2026-12-09 否决时未命中方法 +39 ns/call，但那是在 `ldc Class`
  （`dba06818`，无命中 772→3–5 ns）之前测的。本轮同法重测为 **+4–8 ns/call**；它只消掉"同类
  新增方法"这一种编辑，新类第一次命中仍要 retransform。是否切换是产品取舍，不是技术不可能。
- 记录：`-Xlog:deoptimization=debug` 看不到 retransform 引发的作废，只有
  `-XX:+PrintCompilation` 的 `made not entrant` 可见；复测中三次 SIGSEGV 来自
  `/tmp/weaver-girl-native-*.so` 被并发构建覆盖，与本问题无关。

验证：`FirstHookCost` / `RetransformSibling` / `UnhookedCost2` 三个探针的原生输出记入
`docs/jit-regression.md` 第二十一轮与 `docs/jit-deopt-attach-scenario.md` 第 10 节；现有
单测/api 1103 + core 1607 + weave 267 不变。

## Unreleased — JIT 回退复核：派生值 helper 重新打开的第二类投机，与 bootstrap 清单再漂移 (2026-12-15)

第十七轮把"JIT 回退"分三类，第二类（请求路径上我们自己代码的 deopt）当时为 0。`494471d6`（follow
derived values）之后它重新出现，本轮修复并逐项复测：

- **预热补全**：`TaintWarmup` 覆盖新增 helper 的全部形态——装箱类型逐种（Integer / Character /
  Boolean / Double / Float / 非装箱 String）、`Math.rint` 判断的真/假两种答案、`String.format`
  渲染浮点数、`collectSources` 的数组/Iterable/普通值三条臂、`propagateArrayCopy` 的 char[]/byte[]
  窗口。`ScopeLateProbe` 请求窗口内 deopt **7/7/7 → 0/0/0/0/0**，`FirstRequestLatencyProbe`
  **10–13 → 0**（8 次里 7 次为 0），关预热对照组仍为 7–13。
- **不再给 C2 可折叠的可空返回值**：`DEPTH`/`RENDER_DEPTH`/`DISPATCH_DEPTH` 改具名
  `PerThreadCounter`（`initialValue()` 分配，`get()` 永不 null），`EXEC_FRAMES` 改具名
  `ExecFrames`（永不 null 的 deque）。此前新线程第一次 advice 调用踩 `tryEnter` 的 `null_check`。
- **修复一个会让污点引擎整体失效的 bug**：新增的 `VIA_DEPTH` 是匿名 `ThreadLocal`，产物
  `TaintBridge$1` 不在 bootstrap 清单里；`resolveVia` 第一次运行抛 `NoClassDefFoundError`，
  `TaintBridge.<clinit>` 变成 `Could not initialize`（`Taint instrumentation failed`）。四个
  ThreadLocal 全部改为具名嵌套类并入清单；`TaintBridgeClassesTest` 抓住遗漏。
- 残留的 install 期 deopt 只来自预热循环自身；`ArrayDeque.isEmpty` 在第一个 scope 打开时的那一次
  是 JDK 方法内部的投机，结构性无法消除（最小复现 `docs/examples/DequeFlip.java`），已记录。
- 复核第 ②类（attach 到热 JVM 后加 hook / 换 hook 实现）：`audit-pointcut-deopt.sh` 仍为
  `edit1=2 edit2=0 edit3=0`，判据 A/B/C 全部成立。

验证：`api` 1103、`core` 1607、`weave` 267，0 失败。文档：`docs/jit-regression.md` 第二十轮、
`docs/jit-deopt-explained.md` 第 9.1 节、`docs/jit-deopt-attach-scenario.md` 第 9 节。

## Unreleased — AI 底座：全局调用的可靠性、运行期开关、归属计量 (2026-12-15)

把「全局任何地方静态调用」从「结构上成立」补到「可靠、可运维、可计量」：

- **异步判定不再丢 trace**：`AiServices.submit` 在调用线程 `ContextSnapshot.capture()`、worker 上 `activate()`，`ai-decision` 事件现在带 `traceId/spanId`（新增 `aiPropagateContext` 开关，默认开）。
- **AI 工作线程对切面免疫**：新增 `api.ai.AiThreads` 线程标记；`InterceptorHolder.shouldSkip()` 统一了 8 处切面的回调守卫，AI worker 上的 woven 调用不再被拦截，断开「模型调用碰到被 hook 的类 → 再触发 AI」的反馈环。
- **运行期总开关**：`AiServices.setEnabled/isEnabled`；`GET /ai/state` / `POST /ai/state {"enabled":false}` 不停插件即可止血，关掉后 `chat` 拒绝、判定降级、`POST /ai/command` 返回 503。
- **卸载语义修正**：`AiServices.uninstall()` 不再清掉别的插件贡献的引擎/规则；`CachingDecisionEngine` 默认套在默认流水线（`aiDecisionCacheMs`，0 关闭）。
- **大模型半边归属计量**：`chatAs`、`chatAsync(requester,…)`、`AiSupport.askAs`，`GET /status` 的 `ai` 段新增 `enabled/queued/dropped/propagateContext/modelCalls`。
- **收口**：`aiTokenBudget` 改按 `long` 读（原 `int` 溢出成「不限」）；`ConfigValidator` 认识全部 `ai*` 键并做类型校验（拼错的限流值不再静默变成不限）；删除 runtime-ai 里无调用者的第二份 HTTP 客户端，`AiControlServiceImpl` 改用已安装的共享 client；`HookPrompt` 改用 API 的 JSON 读取器（不再从散文里挑字段）；治理插件真正注册 `ai-governance-triage` 流水线并在 `destroy` 撤回；`LlmDecisionEngine` 对 description/signals 也做截断（新增 `MAX_FIELD_CHARS`/`MAX_PROMPT_CHARS`）。

验证：`AiWorkerThreadIsNotWovenTest`（真实 woven 目标 + worker 标记）；`AiServicesTest` 新增开关降级、trace 传播、requester 计量的用例；`ConfigValidatorTest` 新增 ai 键合法/非法两组；`AiGovernancePluginTest` 新增按名取流水线并在 destroy 撤回；`AgentAiCommandEndpointTest` 新增 `/ai/state` 读写。文档同步 `yaml-config-reference.md` 的 AI 段（新键、调用规则、运行期开关）。

## Unreleased — AI 底座：用量计量、限流熔断、声明式规则集、判定审计 (2026-12-14)

在「两块底座 + 全局门面」之上继续补真实部署需要的能力：

- **模型调用的用量与计量**：`LlmUsage`（prompt/completion/total，缺块时 `NONE`）、`LlmCall`
  （模型名、耗时、尝试次数、用量、失败）；`OpenAiCompatibleLlmClient` 解析 `usage` 块
  （兼容 `input_tokens/output_tokens` 别名），成功后带用量、失败时带原因回调给
  `CallListener`，并且**监听器抛异常不会影响本次调用**。runtime-ai 默认把每次调用记成
  `ai.llm.duration.ms` / `ai.llm.prompt.tokens` / `ai.llm.completion.tokens` /
  `ai.llm.call.failed` 四个 `MetricRegistry` 指标，Prometheus 部署直接看到成本与延迟。
- **本地 + 进程级限流、熔断与 token 预算**：`LlmRateLimiter`（每窗口调用数 + 连续失败熔断 +
  每窗口 token 预算），`LlmRateLimits` 进程级共享槽位。超限时**本地直接拒绝**（不消耗 provider
  额度），返回不可重试的 `LlmException`。token 预算按字符数估 prompt（约 4 字符/token）在调用前
  预留、调用后按 provider 上报的 usage 结算，一次超长 prompt 花不掉整个窗口。配置：
  `aiRateLimit`/`aiRateWindowMs`、`aiTokenBudget`、`aiBreakerFailures`/`aiBreakerCooldownMs`。
- **声明式规则集（JEV 规则不再只能写代码）**：`RuleSet.parse(json)` 把一份 JSON 规则包
  （`equals/notEquals/contains/in/numericAtLeast/numericAtMost/present` 谓词）变成
  `SignalRuleEngine`。配置 `aiRuleSet` 即用规则包替换通用地板；`aiTriageRules` 让治理插件
  在调用模型**之前**先跑规则（无凭据也能判）。格式错误在**加载时**被拒绝，不会在每次判定时静默失效。
- **判定审计环**：`AiServices` 维护一个有界环形（默认 200 条），记录请求者、流水线/规则包、subject
  id/category（**不含 payload**）、verdict、confidence、engine、rationale。新增
  `GET /ai/decisions` 端点；`/status` 的 `ai` 段增加 `recentDecisions`。
  `AiSupport.judge(requester, ruleSet, subject)` 也会入环。
- **配置校验与生命周期**：`LlmConfig.hasUsableEndpoint()` 在启动时判出「端点像配了但没配好」；
  runtime-ai 销毁时同时撤回限流槽位与指标。

验证：`weaver-girl-api` 1096 测试全绿、覆盖率 80/70 达标（新增 `LlmUsageAndLimitsTest` 14、
`RuleSetTest` 8、审计环 5）；`weaver-girl-runtime-ai` 22、`runtime-ai-governance` 14
（新增规则包 triage 3、配置/指标 8）；`weaver-girl-core` `AgentAiCommandEndpointTest` 6
（新增 `/ai/decisions`）；`weaver-girl-agent` verify 通过。真机（Corretto 21 + 打包 agent +
本地 fake LLM）：规则包 triage 产出 `engine=triage-pack` 的 `ai-decision` 且入 `/ai/decisions`；
`aiRateLimit=3` 时第 4 次调用被本地拒绝、LLM 只收到 3 次；`/metrics` 出现 `ai.llm.*` 三项。

## Unreleased — AI 能力分两块封装成底座 + 新增治理插件 (2026-12-14)

把 AI 能力明确拆成两块、各自做成**全局可直接调用**的底座，并让「切面 / 链路 / 健康 / 告警」各处
不用自己造模型客户端、也不依赖 AI 插件类就能用上：

- **两块底座**（都在 `weaver-girl-api` 的 `api.ai` 包，parent-first，全进程一份）：
  - **大语言模型层 `api.ai.llm`**：`LlmClient`（provider-neutral 一次 chat）、
    `OpenAiCompatibleLlmClient`（零依赖、只走 `Authorization` 头、失败只报 host+状态）、
    `LlmConfig`（新增 `hasUsableEndpoint()`：启动时就能判出「端点像配了但没配好」，不必等到第一次调用）、
    `LlmException`（`isRetryable()` 区分「再试」与「改配置」）。
  - **JEV 式决策层 `api.ai.decision`**：`Subject` / `Decision` / `Verdict`、确定性
    `SignalRuleEngine`（可审计的规则打分）、`LlmDecisionEngine`、`CachingDecisionEngine`、
    `DecisionPipeline`（模型在前、确定性地板在后）。
- **全局门面 `AiServices`**：进程级静态入口，AI 插件 `install` 客户端与流水线，任何能力
  （拦截器、span 处理器、采样策略、告警通道、管理端点）直接 `AiServices.*` 调用；未安装时全部降级为
  null/false，绝不抛异常。新增：`canDecide()`、`modelName()`、`chat()`/`chatAsync()`（带 `ChatCallback`）、
  `evaluateOrNull(name, subject)`。
- **便利层 `AiSupport`**（新增）：一句话式调用——`isConfirmed(subject)` 一个布尔、
  `verdictOf(subject)` 一个结论、`judgeAndPublish(plugin, subject)` 一次异步判定并发布一条
  **`ai-decision` 事件**（供审计/告警流水），全部走有界守护线程池，永不阻塞应用线程。
- **`/status` 暴露 AI 状态**：`AiServices.snapshot()` 的有无、模型名、流水线、贡献引擎数写进
  `GET /status` 的 `ai` 段（只报模型名，绝不报凭据）。
- **新模块 `weaver-girl-runtime-ai-governance`**（随 agent 的 `plugins/` 分发，两个开关各自默认关）：
  - `aiReviewHooks=true`：模型提议的 Hook 在**注册前**经确定性审计规则判定，命中「织 agent 自身
    /织 JDK 核心/无差别全量」即拒绝（拒绝原因随 `POST /ai/command` 的 400 返回）。审计槽位
    `core.ai.AiHookReviewerHolder` 进 `AgentClassLoader` 与 `PluginClassLoader` 的 parent-first 精确类
    集合，保证 runtime-ai 的 applier 与治理插件看到同一份。
  - `aiTriage=true`：把 `iast-finding`/`slow-query`/`http-request`（以及任何 `*-error`）事件异步判为
    一条 `ai-decision` 事件，模型在前、确定性地板在后；triage 从不判定自己发出的结论。
- **PluginContext 增补**：`registerAiDecisionEngine(String name, engine)`（命名引擎，多域共用一个
  模型客户端）；默认实现两版 `registerAiDecisionEngine` 都是 no-op。
- **`LlmDecisionEngine` 名称语义澄清**：构造参数是 system prompt，`engineName` 才是判定署名；
  之前 runtime-ai 用它建 hook 客户端时传的位置参数错位（已修 `AiControlServiceImpl` 的
  `client.complete` → `client.chat`）。
- **runtime-ai 覆盖率闸门豁免**：该插件的生命周期由 agent 调、日志型拦截器无可断言行为，改由打包
  agent 冒烟覆盖；引擎模块仍保持 80/70 地板。

验证：`weaver-girl-api` 1068 测试（含 `AiServicesTest` 33、`AiSupportTest` 20、`JsonTest` 12、
`OpenAiCompatibleLlmClientTest` 14、`DecisionModelTest` 20），覆盖率 80/70 达标；
`weaver-girl-runtime-ai` 14 测试（新增 2 条 reviewer 拒绝/放行端到端）、`runtime-ai-governance`
11 测试；`weaver-girl-core` `PluginClassLoaderTest` 12（含 AI 槽位 parent-first 断言）、
`AgentApiServerTest` 与新增 `/status` ai 段通过；checkstyle / spotbugs / japicmp 通过。
`InstructionProbeWiringTest#theTraceGradeCallFamily…` 在 JaCoCo 代理下（`verify`）是 HEAD 上既有的
不稳定用例（`test` 阶段为绿），与本轮无关。

## Unreleased — 污点影子有硬上限：`TaintBridge.setMaxMarksPerScope`（2026-12-19）

底座的每请求 marks 表此前无条目上限（实测 ~163 B/值，100 万个 tag 在 96 MB 堆上直接 OOM）。
调用方（IAST 产品）按 JVM 实际堆算出预算后设上限：

- `TaintBridge.setMaxMarksPerScope(n)` / `maxMarksPerScope()`：超限后**新值不标记**（每个 scope
  一行 stderr），已标记值继续更新；默认 0 = 不启用，未接入产品时语义不变。
- 检查发生在 `tag` 热路径上（默认 0 时只多一次 volatile 读）。

实测：96 MB 堆、100 万个不同值——不设上限 OOM；cap=40000 时 100 万个 tag 照常返回、堆 63 MB。

## Unreleased — 污点存储开放给插件：`TaintStore` SPI（2026-12-18）

`TaintBridge` 的每个公开入口（`Taint.*`、JDK advice 的 `propagate*`、`capture/restore`、
`TaintSummaries`）此前都直连桥自己的每线程 scope 栈，插件无法替换存储。

- 新 `TaintBridge.TaintStore` 接口：`openScope/closeScope/hasScope/currentScopeId/tag/
  isTainted/hasAnyMark/lookup/clear/capture/restore/collectLabels`，契约即“每线程 scope 栈”。
- `TaintBridge.installStore(store)` / `store()`：进程级安装与读取；`null` 还原默认。默认后端
  是桥自己的实现（匿名类 `TaintBridge$1`）。
- `TaintBridge.range(start,end,source)`：别的包实现 `lookup` 时造切片用（`Range` 构造器包内可见）。
- `PluginContext.registerTaintStore(store)` 开放给插件；`DefaultPluginContext` 实现为**单所有者**
  （第二个插件再注册拒绝并 WARN）。
- `TaintBridgeClasses` 清单补 `TaintBridge$TaintStore`、`TaintBridge$1`（静态初始化引用，
  漏了会在 bootstrap 加载时报 `NoClassDefFoundError`）。

验证：`api` 模块 1134 测试全绿（含 `TaintBridgeClassesTest`）。

## Unreleased — 追踪级调用事件 `Event.CALL` 接到插件 (2026-12-13)

`CallWeaver`（callee 身份 + 每次调用耗时 nanoseconds + 抛出物）此前只能经引擎内部
`setCallSitePlanner` 使用，插件面没有路径；而 `CALL_ARGS`/`CALL_RETURN`/`CALL_THROW` 只给值、不给耗时。
慢调用归因、RPC/DB span 需要的正是「这次调用花了多久」。

- 新 `InstructionProbe.Event.CALL`，走 `CallWeaver.FULL`：`callBefore(owner,name,desc)V`、
  `callAfter(owner,name,desc,nanos)V`、`callThrew(owner,name,desc,t)V` 三个 landing 点，探针用
  `opcode` 作为相位标签（0=before，1=after 带 elapsed，2=throw）。
- 经 `calleeNarrowing()` 收窄（与其余调用点族一致），默认任意被调方。
- 回归 `InstructionProbeWiringTest#theTraceGradeCallFamilyReportsBeforeAndAfterWithTiming`：
  `Integer.parseInt` 收到 before(op 0)/after(op 1)，同方法的 `String.length` 因收窄不报。

验证：`weaver-girl-api` 975 / `weaver-girl-weave` 267 / `weaver-girl-core` 1599 测试全绿；
checkstyle / spotbugs / japicmp 通过。

## Unreleased — AI-native control (`weaver-girl-runtime-ai`) (2026-12-13)

新增一个可选的 AI 原生能力：配置一个 OpenAI 兼容的模型凭证后，用**自然语言**下达指令，
底座把模型答案变成一条 Hook 规则（或一个管理操作）并真正应用到自己的注册表。

- **新模块 `weaver-girl-runtime-ai`**（随 agent 的 `plugins/` 分发，只在 `aiEnabled=true` 时加载）。
  - `OpenAiCompatibleClient`：用 `java.net.HttpURLConnection` 说 `/chat/completions`，零外部依赖；
    适配 OpenAI / Azure 网关 / Ollama / vLLM。**API key 只进 Authorization 头**，从不进日志、异常或响应，
    失败只报端点 host + HTTP 状态。
  - `HookPrompt`：给模型一份固定的动作词汇表（`ADD_HOOK`/`ADD_FIELD_HOOK`/`ADD_CATCH_HOOK`/
    `REMOVE_HOOK`/`LIST_HOOKS`/`STATUS`），要求只回一个严格 JSON；解析是位置扫描，不 eval。
  - `HookRuleApplier`：模型输出视为不可信输入——pointcut 用底座 `PointcutParser` 解析（解析不了就拒），
    字段/异常类型经底座 matcher 校验，最终落成一个普通 `InterceptorDefinition`，与插件/YAML 注册的
    Hook **生命周期、熔断、隔离、unregister 完全一致**；应用后 invalidate 快照并触发重织。
    AI 创建的 hook 只发布结构化事件，不改应用行为（要它“做事”由产品自己的 advice 承担）。
- **管理端点 `POST /ai/command`**（`AiControlService` 契约进 `api.ai`，核心按接口从 `PluginServices`
  取实现，不依赖插件类，避免模块环）。无能力→503，动作被拒→400 带原因，成功→200 带结果。
- **安全边界**：固定动作词汇、底座自带解析/匹配校验、不加载不执行模型给的代码；`apiPort` 与
  `endpointAuthToken` 沿用管理端点的绑定与鉴权。

验证：`weaver-girl-runtime-ai` 12 测试（`HookPromptTest` 7 + 真实 fake-LLM 端到端
`AiControlServiceEndToEndTest` 5，含 ADD→注册、REMOVE→注销、未知动作被拒、坏 pointcut 被拒）；
`weaver-girl-core` 新增 `AgentAiCommandEndpointTest` 5 测试（503/400/200/405 与 body 解析）。
真实进程（Corretto 21，打包 agent + `aiEnabled=true` + 本地 fake LLM）：`POST /ai/command`
用自然语言 `"watch all methods in demo.App"` 注册 `ai-watch-main`
（pointcut 正确解析为 `class=EXACT_NAME: demo.App`），`/status` 正常，无异常。

## Unreleased — the whole instruction vocabulary reaches a plugin (2026-12-11)

引擎有 19 个指令级 weaver，但插件层只能触达 12 个。其余 8 个（行号、回边、类型检查、类/数值/动态常量、
调用点参数/返回值）此前只能由引擎内部使用，所以产品能看到一个分支，却看不到它跑在第几行；
能看到一次调用，却看不到它的参数。本轮把这条链路打通，并补上了 jvm-sandbox 的 `CALL_THROWS`：

- **8 个新 `Event` 常量**（`LINE`/`LOOP`/`TYPE_CHECK`/`CLASS_CONSTANT`/`NUMERIC_CONSTANT`/
  `DYNAMIC_CONSTANT`/`CALL_ARGS`/`CALL_RETURN`）+ **`CALL_THROW`**，全部经同一个
  `SelfTransformer.addExtraWeaver` 织入，标注 `@since 1.1.0`。`LineWeaver` 增加 `(String,int)`
  钩子形态，让行号带上方法名（单一个行号只说在哪个类，不说在哪个方法）。
- **`CALL_THROW` 的边界是"逃逸调用方自己的 handler"**。异常表按声明顺序探查，调用方编译期写下的
  `catch` 必然先于我们追加的条目，除非把我们的条目前移 —— 那会让调用方自己的 `catch` 变成死代码。
  所以报告止步于该边界；调用方自己处理的 throw 已经通过它自己的 `CATCH` 事件可见。
- **引擎自身注入的调用不再算应用调用点**。指令级 weaver 为上报值而发射的装箱（`Integer.valueOf`）
  以及任何 owner 属于 agent 命名空间的调用都被排除；否则一个 wildcard 调用点计划会把每条被织入的
  指令报成三次"应用调用"（真实进程实测确认）。
- **三个真实缺陷**（都由真实进程端到端验证暴露）：
  1. `InstructionProbeHooks`/`SinkSensorHooks`/`ClassDependencyHooks`/`FieldAccessHooks` 不在
     `AgentClassLoader` 的 parent-first 清单里 —— 插件在隔离 loader 里注册，woven 调用按应用
     loader 解析到第二份副本，探针**永远收不到任何事件**。已列入 parent-first 精确类集合，
     并新增 `AdviceBridgeClosureTest` 守卫。
  2. `DefaultPluginContext.publishProbes()` 只替换数组、不触发重装，引擎启动后注册的探针
     静默失效（与 sensor 的 R4 同类）。已接上重织回调；`InstructionProbeHooks.revision()` 纳入
     `isStale()`。
  3. `installInstructionProbes` 只读**最后一个**探针的 `events()`，多个探针各要不同 family 时只有
     最后一个生效。已改为取所有已注册探针的 family 并集，类接受判定也改为"任一探针接受"。

顺带修掉两个既存缺陷（`verify` 在 HEAD 上本来就红）：
`sinkPlansFor` 把 `int[]` 直接拼进去重 key（数组 `toString` 是身份哈希，去重永不生效）改为
`Arrays.toString`；`TaintAdvice$StringInternAdvice` 的 `self == result` 是有意的身份比较，加 spotbugs
排除并写明理由。

验证：`weaver-girl-weave` 262 测试、`weaver-girl-core` 1582 测试、`weaver-girl-agent` 49 测试全绿；
`mvn verify`（含 checkstyle/spotbugs/japicmp）通过。真实进程（Corretto 21，打包后的
`weaver-girl-agent-1.1.0.jar` + 第三方探针插件）确认 10 个 family 全部到达插件，`CALL_THROW`
只报逃逸的那次调用，方法内自 catch 的不报，事件流无引擎噪声。

## Unreleased — 多插件隔离与字段观察 (2026-12-12)

上一轮把指令词汇全部接到插件，但**多插件同时注册时彼此覆盖**，且最后一个未暴露的
`FieldAccessWeaver` 仍没有插件路径。本轮修掉这两类问题：

- **多插件全局注册表互相覆盖（严重）。** `InstructionProbeHooks` / `SinkSensorHooks` /
  `ClassDependencyHooks` 是进程级注册表（织入的 `invokestatic` 只能落在一处），但每个插件的
  `DefaultPluginContext` 只发布**自己的列表**并整体替换全局数组。于是第二个插件一注册，第一个
  插件的探针/传感器/监听器就被抹掉；任意插件卸载，其余插件的条目也一并消失，且无日志。
  改为**按 owner 归属的增量注册/注销**：`register(owner, probe)` / `unregisterAll(owner)`
  等，`setProbes/setSensors/setListeners` 保留为「宿主独占整套」的兼容入口（测试与嵌入方）。
  `MultiPluginProbeRegistryTest`（6 测试）钉住：两插件并存、卸载其一不影响其余、`events()`
  抛异常在注册时被容纳、快照可刷新。
- **探针派发热路径每事件调用一次 `events()`。** `events()` 约定返回新数组，等于每条事件分配
  一个数组；且异常不在 try 内，会逃逸进应用帧。改为**注册时快照事件族**（`Entry.events`），
  派发只读快照、零分配；`WeaverTransformer.isStale()` 读同一份快照（`eventsOf`）。探针要换
  事件族时重新注册即可刷新快照。
- **`FieldAccessWeaver` 接上最后一个插件族 `Event.FIELD_ACCESS`。** 直接 `getfield`/`putfield`
  （含静态形式）现在能到一个只读探针，报告字段身份、opcode 和值，且**永不替换**（替换仍是字段
  拦截器的职责）。`FieldAccessWeaver` 新增可选 `observeHook` 与「owner/字段名皆可空」的选择，
  一个 weave 可观察任意字段。读路径以「读两次」而非 DUP 处理 category-2 值。

验证：`weaver-girl-weave` 267 测试、`weaver-girl-core` 1590 测试全绿（`-Djacoco/checkstyle/spotbugs.skip`）。

## Unreleased — `handler(E)` 切点真正织入 catch (2026-12-12)

切点表达式 `handler(exceptionType)` 一直是**占位**：`toPointcut()` 返回
`Pointcut(any, byName("handler"))`，只匹配名为 `handler` 的方法，永远匹配不到真正的 catch 块——而这在
能力矩阵里只是「文档差异」，对使用者是**静默错误**。底座本身早有完整的 `CatchInterceptor` /
`CatchAdvice` / `AdviceMode.CATCH`，只是 YAML 表达式路径没接上。

本轮接通：

- `PointcutExpression.handler(E)` 的 `toPointcut()/toPointcutWithClassScope()` 改为 `(any, any)`
  静态匹配——异常类型才是唯一选择性（AspectJ 语义：catch 可以发生在任何方法里）。
- `YamlConfigLoader` 在表达式类型为 `HANDLER` 时改走 `registerHandlerExpression`：构造一个同时实现
  `Interceptor` 与 `CatchInterceptor` 的 `HandlerInterceptor`，其 `CatchPointcut` 携带异常类型，定义
  为 `AdviceMode.CATCH`。织入的 `CatchAdvice` 在方法异常退出时按 `CatchPointcut.matches` 命中，
  把捕获的 throwable 经 `onException` 交给配置的 advice 类（before/around/after 声明的类都收到）。
- 无异常类型的 `handler()` 明确跳过并告警（没有选择性）；类型名无法加载时回退 `Throwable`
  （只会放宽匹配、绝不漏报）。

**语义边界**：`handler(E)` 在**方法异常退出**时触发（JVM 没有逐 catch 块的钩子），所以方法内
自行 `catch` 掉的 throw 不会报——这需要 `CATCH` 指令探针（逐 handler 入口）才能看到。已在
`docs/pointcut-capability-matrix.md` 写明。

验证：`weaver-girl-api` 970、`weaver-girl-weave` 267、`weaver-girl-core` 1593 测试全绿；checkstyle /
spotbugs / japicmp 通过。真实进程（Corretto 21，YAML `handler(java.lang.IllegalStateException)`）确认
advice 收到 `IllegalStateException: boom-from-app`，且应用自身的 `catch` 仍正常运行（异常未被吞）。

## Unreleased — 调用点族与字段族的成本收窄 (2026-12-12)

`InstructionProbe` 的 javadoc 警告过调用点族（`CALL_ARGS`/`CALL_RETURN`/`CALL_THROW`）与
`FIELD_ACCESS` 无法按目标收窄：一个 wildcard 类上一开探针，就会把类内**每一次调用 / 每一次字段访问**
都包一层，成本只由 `wants` 兜底。这就是真实应用的「成本悬崖」。

新增两个**可选收窄提示**（默认 null = 历史行为「任意」，已有探针零变化）：

- `InstructionProbe#calleeNarrowing()` —— 返回一个或多个 `Callee(owner, name, descriptor)`，把
  调用点族只织入这些被调方。引擎在安装期（非热路径）把每个探针的收窄展成若干 `CallArgsWeaver.Plan`
  / `CallReturnWeaver.Plan`，所以只想看一个 JDK 调用参数的探针不再让整类每个调用都被包裹。
- `InstructionProbe#fieldNarrowing()` —— 返回 `FieldSelector(owner, name)`，把 `FIELD_ACCESS`
  只织入这些字段（空数组 = 什么也不织，null = 任意字段）。

`CallReturnWeaver.Plan` 补了 `calleeOwner/calleeName/calleeDescriptor` 访问器（只读收窄路径要重建
throw-only plan）。回归：`InstructionProbeWiringTest#aCalleeNarrowingBoundsTheCallSiteFamilyToOneCallee`
断言 `Integer.parseInt` 被报、同方法的 `String.length` 既不被织也不被报。

验证：`weaver-girl-weave` 267、`weaver-girl-core` 1592 测试全绿；checkstyle/spotbugs/japicmp 通过；
真实进程（Corretto 21，打包 agent + 第三方插件，`Callee(java.lang.Integer, parseInt, …)` 收窄）确认
只报 `Integer.parseInt`，`String.length` 未被织入，结果值正确。

## 1.1.0 — the IAST integration gaps closed (2026-12-10)

open-iast（产品侧 IAST）接入本底座时提交了六条缺口（`open-iast-java-agent/docs/weaver-girl-requirements.md`），
三条阻断级（R1/R2/R3）。本次全部修掉，并用真实场景钉住：

- **R1 — 定义路径的 `byNamePattern` 不织入。** 根因有两个：(a) `LiteralEdges` 的快速预筛把
  `execute|executeQuery|...` 的公共前后缀算成整串，误拒了每一个真正的名字；(b) 定义路径只拿类头、
  没有方法表，正则/签名/注解匹配建不出 plan。修法：`LiteralEdges` 按顶层 `|` 拆分支取字面量边的
  交集；新增 `ClassFileMetadata.methodsOf()` 从 `.class` 读方法表（不定义类），planner 据此逐方法建 plan；
  `MethodMatcher.matchesSignature(name, String[])` 让签名匹配也能在定义路径按名字比较。
- **R2 — `CallSiteSensor` 织入产生 `VerifyError`。** 所有 weaver 的 `getCommonSuperClass` 恒返回
  `Object`，把 `Throwable` 及其子类这类**相关类型**汇成 `Object`，后续对窄类型方法的 invoke 触发
  `Bad type on operand stack`。修法：`ClassFileMetadata.commonSuperType()` 读类文件头算精确公共父类
  （读不到才回退 `Object`），26 个 weaver 全部改路由。H2 `DbException.<clinit>` 复现后通过。
- **R3 — JDBC 插件对 H2 接口汇不命中。** 是 R1 的同一链条：修 R1 后 `JdbcPluginTest` 22/22 通过；新增
  `JdbcPluginH2EndToEndTest` 用真实 H2 驱动、install 后才加载，`executeQuery`/`prepareStatement` 都出
  SQL finding。
- **R4 — 注册后 sensor 对已加载类不织入。** `SinkSensorHooks` 加 revision 计数，`isStale()` 纳入它；
  `DefaultPluginContext` 发布 sensor 后走已发布的 reload 回调重织。
- **R5 — 观测在异常/`<clinit>` 路径上的重入。** `TaintBridge.emitValue` 派发 observer 时加
  `DISPATCH_DEPTH` 线程级重入闸：observer 内部触及 sink 的嵌套观测被丢弃，顺序 finding 不受影响。
- **R6 — self 引擎未记录 `getWovenClasses()`。** `SelfTransformer.wovenClasses()` 暴露，
  `WeaverTransformer.getWovenClasses()` 合并两引擎。

顺带修掉同一族的字段钩子缺陷：`SelfWeaveHooks.fieldEnter/fieldExit` 在 `dispatchExit` 已归还并
`clear()` 之后才读替换值，导致 getter 的 onGet、setter 的 setWriteValue/skipWrite 全部被静默丢弃
（`SelfWeaveFieldHooksTest` 钉住）。`SelfTransformer` 的 catch-all 也改为把真实 planner 失败
上报给 failure listener，而不是静默吞掉。

覆盖率：`weaver-girl-weave` 从 0.625 补到 0.71（新增 `IntroductionWeaver`/`NativeHookRegistry`/
`MethodWeaver.Plan`/`ClassFileMetadata` 等测试），quality-gate 的 branch floor 恢复通过。

## Unreleased — the first request no longer recompiles the taint helpers (2026-12-08)

Measured on a live JVM (`-Xlog:deoptimization=debug`, first request three seconds after a
scope-free startup): `TaintBridge.setRanges`, `lookup`, `top` and `lookupNumber` were all made
not entrant in the same millisecond, and that request paid for the recompilation. The cause was
not the weave model: every helper starts with `STACK.get()` and `stack == null`, which startup
compiled with "always null", leaving a `speculate_null_assert` guard the first real scope broke.

- **The scope stack is never null.** `TaintBridge.STACK` now uses a named `EmptyScopeStack`
  whose initial value is an empty deque, and every `stack == null` check is `isEmpty()`. A named
  subclass, not an anonymous one: bootstrap bridge resources are listed by name, and an unlisted
  `TaintBridge$1` failed `TaintBridge`'s static init with `NoClassDefFoundError`.
- **Install warms both profiles.** `TaintWarmup` calls the helpers with no scope and with one
  marked scope, including an append of a clean value and a repeated append to one builder, so
  the compiler has seen both outcomes before the first request.

| the second the first scope opens | taint deoptimizations |
|---|---:|
| before | 13–14 |
| stack fix only | ~5 (`unstable_if`) |
| stack fix + warm-up | **0** (3/3 runs) |

Steady-state per-call cost is unchanged; this removes a one-request spike. `TaintScopeStackTest`
pins the non-null invariant. `-Dweavergirl.taint.noWarmup=true` disables only the warm-up.

## Unreleased — timed refresh no longer causes JIT regression (2026-12-03)

A refresh used to retransform every matching loaded class even when the interceptor set had not
changed. Verified on a live JVM with `-XX:+PrintCompilation` (`JitRegressionProbe`): each refresh
dropped the target's C1 and C2 code (`made not entrant`) and cost ~77 ms; with a timer it ran
`refreshIntervalSeconds` often. Now:

- **No definition change → no retransform.** `reinstallAndRetransform` sees `isStale() == false`
  and returns 0. A timed tick costs nothing (0 ms in the probe) and invalidates nothing.
- **A definition added → only the newly matching classes are retransformed.** A class the
  transformer already wove needs no new bytes: the inlined advice dispatches through the registry
  at call time, so it already sees the addition. Classes whose matching set did not grow are left
  compiled.
- The one case still requiring a full pass is removing *all* matching definitions for a class,
  which is rare; it is left alone too (its advice simply fires nothing, so nothing is deoptimized).

`JitRegressionProbe` stays as the reproducible measurement; `WeaverGirlBootstrapTest` pins
"refresh with no change retransforms nothing".

---

## Unreleased — dynamic-attach limits made practical (2026-12-03)

Three "hard limits" of the `agentmain` path were either not real or fixable, verified on a live
JVM (JDK 21.0.12, a target started without `-javaagent`) before and after each change:

- **JDK 21's dynamic-loading flag was believed to be a hard gate; it is not.** With the current
  JDK, a dynamic attach succeeds without `-XX:+EnableDynamicAgentLoading` and the flag only
  silences a one-line warning (it was already a no-op on JDK 9-20). The runbook now documents the
  flag, the `JAVA_TOOL_OPTIONS` injection alternative for orchestrated deployments that cannot
  edit the command line, and the fact that launch-time `-javaagent` is the future-proof path.
- **Repeated attach is now idempotent.** A second `loadAgent` (or an attach onto a
  `-javaagent`-started process) used to install a second transformer and load every plugin again.
  `WeaverGirlAgent` claims a single-instance slot on parent-first `InterceptorHolder` — not a
  static on the agent class, because `premain`/`agentmain` run on the system loader while teardown
  runs on the isolated copy — and ignores the repeat with an "already attached" line.
- **Detach without a restart.** `POST /agent/uninstall` (same `diagnosticsPort` endpoint and auth
  token as `/agent/interception`) calls `WeaverGirl.uninstall()`: unweave, release the
  transformer, restore woven classes to their original bytecode, then `shutdown()`. Verified on a
  live JVM: interception stops line-for-line after the call, the process stays up, and a later
  attach is accepted again (the uninstall releases the single-instance slot).

Automated net: `DynamicAttachE2ETest` compiles a target at runtime, launches it agent-free,
attaches the packaged jar, and asserts exactly one dynamic bootstrap + a second attach ignored.

Operator experience:

- **`attach-cli.jar` in the distribution.** `java -jar attach-cli.jar attach <pid>` and
  `detach <pid> diagnosticsPort=<port>` replace hand-written attach-API code. It finds the
  versioned agent jar beside it, prints plain-language errors for a nonexistent pid, a non-agent
  jar, an unreachable endpoint, and an old agent build without `/agent/uninstall`. The agent
  fat jar deliberately carries no `Main-Class`; CI and `release-check.sh` assert both manifests.
- **A missing `plugins/` directory is now a loud warning**, not a silent "attached, instruments
  nothing": the agent carries no built-in plugin classes, and that failure mode is named with
  the fix.

---

## Unreleased — class-loader isolation audit and stress range (2026-12-03)

Audited the loader model against the case it exists for: many APM/IAST products built on the
same hook base in one JVM, with colliding class names and libraries. Built a real-JVM range
in the separate `weaver-girl-isolation-goat` repository that runs colliding products and asserts
the contract.

Fixed, each reproduced on a real JVM before and after:

- **A plugin's own resources were shadowed by the application's.** `URLClassLoader.getResource`
  asks the parent first, so a plugin's `i18n/*.properties` or rule file lost to the app's copy of
  the same path — the one place per-jar isolation did not hold. `PluginClassLoader` now looks its
  own resources up child-first; resources in the parent-first packages (the API) stay parent-first.
- **An explicit `plugins=<dir>` directory was also preloaded onto the agent loader**, loading each
  plugin twice (two `init()` calls, duplicate interceptors). `WeaverGirlAgent` no longer preloads
  anything; `loadPluginsFromDirectory` is the only path for every directory.
- **A plugin bundling `weavergirl.core` / `api` / ByteBuddy / ASM classes ran on a split second
  copy.** `PluginVerifier` now refuses such a jar before any class loads, naming what to remove.
- **A missing third-party dependency failed with a bare `NoClassDefFoundError`.** The load failure
  now names the missing class and points at `lib/` or bundling/relocation.

Added:

- **`lib/<plugin-name>/` and `lib/` dependency jars** for a plugin's compiled-in dependencies, so a
  product ships its library inside its plugin's class loader instead of the application's class
  path. A jar duplicated between the plugin and `lib/` is logged by FQN.
- **`weaver-girl-isolation-goat` (own repository)** — seven scenarios over a real JVM (two products shipping the
  same class name, twenty products vendoring the same FQN, a non-exporting product's vendor copy,
  a core-bundling jar refused, a missing dependency named, an explicit directory loaded once, and
  `lib/` resolving the dependency). `docs/classloader-architecture.md` documents it; the range lives
  in `weaver-girl/weaver-girl-isolation-goat`, not this repository.

---

## Unreleased — code-quality pass (2026-11-29)

Structural cleanups, plus three `@DeclarePrecedence` defects surfaced while chasing a full-suite
failure that had been mistaken for test-order flakiness.

- **`AnnotationPluginLoader.loadFromAnnotatedClass` split.** The method carried forty parallel
  advice maps, forty annotation `if`-branches, forty lookups and forty wrapper layers, each
  dimension touched in four places. Collection now fills one `AdviceMethods` table keyed by
  `AdviceDimension`; the wrapper chain, target-method set and per-target retrieval read that table.
  The method body went from 703 to 369 lines.
- **Nine plugins use `TimingInterceptor` instead of copied timers.** Caffeine, Druid, Dubbo,
  Feign, Mongo, Redisson, RocketMQ, Redis, Spring each reproduced the same ThreadLocal clock,
  threshold and event shape. `TimingInterceptor` gained an optional `slowLog`/`errorLog` hook so
  the plugin keeps its own log lines at the same moment without a second event.
- **One test harness for every plugin test.** `weaver-girl-testkit` now provides
  `RecordingInterceptorRegistry` and a map-backed `context(name, map)`; ~5,000 lines of copied
  anonymous registries/contexts across 127 plugin test files are gone.
- **Endpoint executor really bounded.** `EndpointBinding.boundedExecutor` used an unbounded queue,
  so past the thread ceiling tasks piled up instead of being rejected; the queue is now two per
  worker and a test saturates it.
- **`@DeclarePrecedence` fixes.** The loader refactor briefly dropped the registration of a
  precedence-only class (restored); nested classes written with dots now resolve (the old walk
  rewrote only the last dot); and resolution no longer depends solely on the thread context class
  loader (a leaked or restricted TCCL silently fell back to registration order). A regression test
  pins the restricted-TCCL case.

Checkstyle and SpotBugs stay clean on every touched module; the full core suite (1,519 tests) and
every plugin module pass.

---

## Unreleased — the Dependabot queue, and two failures behind it (2026-11-25)

Ten Dependabot pull requests had been open since 2026-11-24, which made the repository look
unmaintained. Every bump was applied directly on `main` and verified once against a full reactor
rather than ten times in parallel. Nothing in them was wrong; four of the ten had simply been
red for reasons that had nothing to do with the dependency:

- **Two were Maven Central rate limiting.** `maven-jar-plugin` and `build-helper-maven-plugin`
  failed with `status code: 429, Too Many Requests` while resolving a plugin that the change
  never touched. Both pass on the upgraded reactor.
- **Two were test-owned failures, not dependency failures.** The `logback-classic` and
  `maven-dependency-plugin` runs died as
  `There was an error in the forked process: java.lang.OutOfMemoryError: span unavailable`
  while reporting `Tests run: 1022, Failures: 0, Errors: 0`. The OOME was a *test stand-in* — the
  suites install a `ThreadLocal` whose `get()` throws to exercise "a lifecycle event cannot be
  published" — and it escaped a plugin-loader thread, where surefire treats any uncaught `Error`
  as a crashed fork no matter what the test results say.

The fixes behind those two:

- **`PluginLoader` released its latch from `finally`.** A parallel plugin load counted down only
  after `loadPluginSync` returned, so anything that escaped the loader thread left `latch.await()`
  on the calling thread waiting forever. Agent startup would hang instead of reporting the plugin
  as failed; the test stand-in turned that into a crashed fork.
- **`AdaptiveRateLimiterTest.tokensRefillAfterTheyAreSpent` no longer races the clock.** At
  1,000 permits/s the bucket refills one token per millisecond, so the immediate second
  `tryAcquire` sometimes found one. The rate is now 10/s — a token takes 100 ms, and the wait
  after it is 150 ms, so both the "still empty" and "refilled" halves are certain.

Dependency versions: Byte Buddy 1.18.17, Micrometer 1.18.0, JaCoCo 0.8.16, logback 1.6.8,
maven-jar 3.5.1, maven-dependency 3.11.0, maven-assembly 3.8.0, exec 3.7.0,
build-helper 3.8.0, Maven wrapper 3.10.0 to 3.10.2. The wrapper move is required, not cosmetic:
`exec-maven-plugin` 3.7.0 refuses to run below Maven 3.9, so a bare `mvn` on 3.8 fails the
agent's relocate step.

Verified on the wrapper's 3.10.2: `clean test` green (3,819 tests), `-Pquality-gate verify`
green across the reactor (checkstyle 0 violations), agent packaged with 140 plugin jars, and the
packaged agent attached on JDK 8, 17 and 21 with `/health` UP, `/ready` READY, Byte Buddy still
loaded by `AgentClassLoader`, and metrics served.

---

## Unreleased — CI green again: the test-state leaks behind the red suite (2026-11-24)

`main` had been red since 2026-11-22, and the failure set changed on every run: fourteen weaving
tests, then twenty-six, then thirty-seven, then three — all "before() should have been called:
expected true but was false" on JDK 17 and 21, all passing when the class ran alone. The engine
was fine; the module's tests were sharing process-wide state and surefire's ordering is not
stable, so each leaking test poisoned whatever ran after it.

Four leaks, each of them enough on its own:

- **A config test left emergency mode on.** `WeaverGirlBootstrapTest` and `CoreConfigWiringTest`
  apply a real config map through `WeaverGirl.applyCoreConfig`, including
  `weavergirl.emergency.disable=true`. That is process-wide: emergency mode switches the
  interception kill-switch off and caps the sampling rate.
- **The same path left the per-call switches off.** A config with `returnSnapshot=false` /
  `telemetry=false` left them in effect for the whole fork, so a later hook that reads the
  called method's return value got `null` (`InterceptAdviceTest`'s durable-registry snapshot test).
- **A bootstrap test never shut its agent down.** `dynamicConfigChangesReachTheSamplingController`
  was the one bootstrap test in its class without a `shutdown()`, so its `SamplingMonitor` thread
  outlived the test and kept raising the shared sampling rate from `AgentStatus` counters other
  tests left behind — which is what sampled `SignatureMatchingIntegrationTest`'s `before()` callbacks away.
- **Breaker state and threshold leaked too.** `HookTelemetryTest` retunes the global breaker to
  threshold 2 and then 1 without restoring it, and breaker states are keyed by hook name, so a
  tripped hook disabled anything reusing its name.

**The fix is ambient rather than per-class.** `ProcessWideStateExtension` runs
`ProcessWideState.restore()` before and after every core test, auto-detected through
`META-INF/services` with `junit.jupiter.extensions.autodetection.enabled=true` in the module's
`junit-platform.properties`. It resets emergency mode, the kill-switch, the five per-call
switches, the breaker (state and threshold), the sampling rate, and stops any leftover
`SamplingMonitor` (`SamplingMonitor.stopAllForTest()`). Patching one leaking test at a time was
tried first and did not hold — the leak simply moved to the next test in the next run.

**Verified on CI, not only locally:** `ci.yml` at `8f68bfbc` and `88fed789` are green on JDK 17,
JDK 21 and the quality gate, and `agent-smoke.yml` is green on all six jobs (JDK 8/11/17/21 plus
Spring Boot 3.3 and the Jetty/H2 sample). A local run on a different order cannot reproduce this
class of failure, which is why the CI result is the one that counts.

## Unreleased — per-call overhead and the ASM question (2026-11-24)

Measured the cost of a woven call end to end, found that it was observation work rather than
dispatch, and cut the biggest terms.

- **Method advice allocates instead of pooling.** `MethodInvocationPool.acquire` + `release` measured
  39 ns on the reference machine; a fresh `MethodInvocation` measured 7 ns. The pool spent two
  ThreadLocal operations and two full-field resets to save a TLAB allocation. `InterceptAdvice`
  now allocates one invocation per call. The pool remains for the constructor/static-init/field/catch
  advices.
- **Latent pertarget leak fixed.** `MethodInvocation.reset()` and `clear()` did not null
  `perInstance`, so a pooled invocation could hand the previous target's perthis/pertarget state to
  the next call on the same thread (and pinned that target in an idle thread pool). Both now clear
  it; a regression test covers it.
- **Exit reuses the entry's dispatch view.** Enter stamps its registry generation onto the carrier
  object; exit re-dispatches only when the generation changed during the call. Removes a hash lookup
  per successful invocation.
- **No-op exits.** Kill-switch-off and null-registry now return the `NOTHING` marker instead of
  `null`, so the exit advice returns immediately instead of taking the defensive path that acquired
  and released an invocation for nothing. A registry whose every match is an `ARGUMENT_REWRITE`
  hook does the same.
- **Allocation-free MDC bridge.** The common case (no trace context on the thread) returns a shared
  empty snapshot instead of building one. When a bridge key does change, only the changed keys are
  written and only those are restored, so the tracing case costs one or two `MDC.put`s instead of
  three put-or-remove pairs each way.
- **Coarse clock for plugin "last invocation" timestamps.** `PluginPerformanceTracker` read
  `System.currentTimeMillis()` twice per callback (~20 ns each) for fields a health check reads every
  30 s. `CoarseClock` refreshes a `volatile` timestamp every 10 ms on a daemon thread; readers pay
  one volatile read.
- **`get` before `computeIfAbsent`** in the per-hook metrics map, so the steady state does not call
  the lambda.
- **All costly per-call work is now a configurable switch.** `PerformanceSwitches` (in the API
  module, so both the engine and `ReturnVersion` read it) holds five switches, all defaulting on:
  `telemetry`, `returnSnapshot`, `mdc`, `pluginMetrics`, `circuitBreaker`. Each is settable by
  system property (`-Dweavergirl.<name>.enabled=false`), by agent argument / YAML key of the same
  name, or at runtime through the dynamic-config listener — the system property wins. The hot path
  pays one `volatile` read per switch. All six advices (method, constructor, static-init, field,
  catch, argument-rewrite) now record through `HookTelemetry.record`, so switching telemetry off
  stops the cost everywhere rather than only on the method path.
- **Measured cost per switch** (one matching hook, medians of repeated runs): all on ~335 ns/call;
  telemetry off ~197; mdc off ~291; returnSnapshot off ~307; pluginMetrics off ~344 (noise);
  telemetry+returnSnapshot+mdc+pluginMetrics off **~88 ns/call (-74%)**. Interception is
  unaffected in every case; with the breaker on, throwing hooks still trip it (failure paths report
  an unknown duration, `-1`) — turning the breaker off means failing hooks are never skipped.
- **Switches are real, not advisory.** The MDC switch is checked inside `MdcInjector.inject()` too,
  not only in `isMdcAvailable()`, so direct callers of the public API cannot bridge while it is
  off; `InterceptorHolder.shouldInvoke` returns true unconditionally when the breaker is off.
  Behaviour tests pin each switch (`MdcSwitchTest`, `PluginMetricsSwitchTest`,
  `HookTelemetryTest`, `CoreConfigWiringTest`, `PerformanceSwitchesTest`).
- **Tests.** `HookPathBenchmark` (per-callback attribution), `InstrumentationOverheadBenchmark`
  (end-to-end woven calls), `HookTelemetryTest` (switch removes timing without changing breaker
  behaviour), `CoarseClockTest`, and a pooled-invocation pertarget regression test.
- **Regression guard** now covers `DispatchBenchmark.preResolvedView` and every end-to-end
  scenario of `InstrumentationOverheadBenchmark` (30 checks, all within budget).
- **Measured effect** (one hook, in-process, shared host so ±20-30%): 625 ns before this pass →
  290-450 ns default → 140-200 ns with telemetry off. 5,000 registered pointcuts: 601 → 297-319 →
  101-152 ns. Dispatch itself is 6.5-7.7 ns of that total.

### The ASM-generated-dispatch question

Would replacing the runtime dispatcher with ASM-generated code help? The measurements say no by
more than a rounding error. `preResolvedView` (a static field read — the floor for any
weave-time-resolved dispatch) is 2.2 ns; today's `dispatch_hotPath` is 6.5–7.6 ns. The entire
saving available is ~5 ns per call: 1-2% of the default one-hook cost and 2.5-3.5% of the
telemetry-off cost. The remaining cost is per-callback observation (timing, metrics, snapshot),
which an ASM rewrite of the dispatcher would not change. See
`docs/benchmarks/baseline-v1.md` for the full tables.

## Unreleased — dispatch scaling (2026-11-23)

Instrumentation cost no longer grows with the number of registered pointcuts.

- **Per-class/per-method dispatch cache.** `InterceptorHolder` now answers the inlined advice from
  a cache keyed by registry generation, class name and method name (`DispatchCache` → `ClassPlan` →
  `DispatchView`). Every intercepted call used to rescan the registry — including reflective
  `Class.forName` matching for interface/superclass/annotation matchers — three times per call
  (enter, exit, plus the call-site flag check). A call now costs two hash lookups and iterates only
  the definitions that can apply to that method. Exact names, name patterns, signatures, constructor
  and accessor matchers are pre-filtered by method name; composed pointcuts are deliberately not
  filtered because their combined method matcher is only an approximation.
- **Measured effect** (JMH, in-process): `dispatch_hotPath` is ~8 ns/op at 100, 1,000 and 5,000
  registered pointcuts — flat. The previous per-call registry lookup is 10.9 µs / 15.1 µs /
  33.9 µs at the same sizes. See `docs/benchmarks/baseline-v1.md`.
- **Linear bulk registration.** `@DeclarePrecedence` resolution is cached per aspect class and the
  precedence map is rebuilt lazily on first lookup instead of once per registration, removing the
  quadratic `Class.forName` cost of loading thousands of pointcuts. Dispatch order is unchanged
  (priority, then `@DeclarePrecedence`).
- **Cheaper field/catch dispatch.** `FieldAdvice` and `CatchAdvice` no longer scan the whole registry
  per event; the definitions whose interceptor is a `FieldInterceptor` / `CatchInterceptor` are
  selected once per registry generation.
- **cflow costs nothing when unused.** The thread-local cflow stack is only maintained when a cflow
  expression has ever been constructed, frames are stored as two parallel deques instead of
  concatenated strings, and a pop only happens when the exiting frame is the top one. `resetCflow()`
  clears the stack for tests.
- **Transform-time precomputation.** The weaver builds one union method matcher and one `Advice`
  instance per weave group instead of per definition, and the group key now includes the advice
  class (constructor/static-init/field/catch definitions no longer share a group with method
  advice).
- **Guard rails.** `DispatchScaleTest` asserts that repeated dispatches never rescan the registry or
  resolve classes reflectively, that per-method filtering is exact, that a registration invalidates
  the cache, and that bulk registration stays linear; `DispatchBenchmark` is part of the `bench`
  profile.

## Unreleased — taint / IAST hardening (2026-11-23)

- **`Taint.ranges()` no longer throws `IllegalAccessError`** when the taint plugin appends the
  bridge to the bootstrap loader. `TaintBridge.Range` and `lookup` are public so the
  application-loader `Taint` class can read them across the loader boundary.
- **Sanitiser primitive.** `Taint.untaint(value)` / `Taint.untaint(value, source)` remove marks in
  every scope of the current thread, so a product's encoder / whitelist interceptor can clear a
  propagated mark.
- **Prepared statements reach the SQL sink.** The JDBC plugin observes SQL text at
  `prepareStatement` / `prepareCall` time. `PreparedStatement.executeQuery()` has no SQL argument,
  so the execute-only hook was blind to the most common JDBC pattern.
- **Java 9+ concatenation keeps taint.** `a + b` compiles to
  `StringConcatFactory.makeConcatWithConstants` and never touched `StringBuilder`, so the dominant
  string-building idiom lost the mark. `TaintConcatTransformer` rewrites each concat call site
  (arguments spilled to fresh locals, original indy preserved, template resolved at transform time)
  and calls bootstrap-loaded `TaintConcat.propagate`, keeping exact argument offsets. Idempotent,
  skips bootstrap/JDK/agent classes, and leaves a class untouched if the rewrite fails.
- **Wider propagation.** `String.trim`, `strip*`, case conversion, `replace`, `replaceAll`,
  `replaceFirst` and `String.join` now propagate the whole result; `StringBuilder.delete`,
  `deleteCharAt`, `insert`, `replace`, `setLength`, `reverse` and `append(CharSequence, int, int)`
  move ranges with the text instead of leaving stale slices that caused false positives.
- **Generic engine APIs.** `Taint.propagate(source, target)` copies labels for flows the string
  advice cannot see; `Taint.sink(kind, values...)` reports a finding for any sink, flattens arrays /
  iterables / map values, and returns whether a value was tainted. Non-string values are rendered
  into the finding, and findings now carry `callerClass` / `callerMethod` / `callerLine` for the
  application frame that reached the sink.
- **Broader HTTP sources.** `HttpSourceCapture` also tags cookies (`http.cookie:name`) and the URL
  envelope (`http.uri`, `http.path`, `http.query`), not just parameters and headers.
- **Thread hand-off carries the scope.** The agent now instruments `ThreadPoolExecutor.execute`,
  `ForkJoinPool.execute` and the `ForkJoinPool.submit` overloads, wrapping each submitted
  `Runnable`/`Callable` with a submission-time snapshot. The worker sees the submitting request's
  tags and its previous scopes are restored afterwards, so a pooled thread never keeps a stale
  request. `CompletableFuture` stages inherit through the same hook. `Taint.wrap`,
  `Taint.captureContext` / `restoreContext` and `Taint.hasScope` cover boundaries the agent does
  not wrap (`new Thread`, third-party callbacks).
- **Sanitiser framework.** `Taint.untaintAll(Object...)` cleans a parameter group and reports how
  many values carried marks; `TaintSanitizerInterceptor.returnValue()` / `.argument(int)` /
  `.returnValueAndArgument(int)` turn a sanitiser into a drop-in `Interceptor`.
- **Array and rendering parity.** `toCharArray`, `getChars`, `getBytes`, `new String(char[])`,
  `new String(char[],int,int)`, `new String(byte[])`, `append(Object)`, `append(char[])`,
  `append(char[],int,int)`, `insert(int,Object)`, `insert(int,char[])`, `insert(int,char[],int,int)`,
  `setCharAt`, `String.valueOf` and `new StringBuilder/StringBuffer(CharSequence)` all propagate.
  `getChars` and `insert(int,char[],int,int)` map only the window they touch, keeping the rest of
  the destination untouched. Every builder advice takes `CharSequence`, so `StringBuffer` is
  covered alongside `StringBuilder`.
- **One-shot scheduled tasks carry context.** `ScheduledThreadPoolExecutor` overrides `execute`
  and queues the task itself, so its `schedule(Runnable/Callable, long, TimeUnit)` overloads are
  wrapped at submission. Periodic scheduling is deliberately left alone so a request scope cannot
  be pinned for the lifetime of the process.
- **Re-entrancy guard never strands.** Every advice that takes the guard now releases it on all
  exit paths — null results, unmatched arguments and, new in this pass, the throwable path
  (`onThrowable` + `@Advice.Thrown`). An exception from `substring`, `append` or `getBytes` no
  longer silences propagation for the rest of the request. Constructor advice probes and releases
  on entry because ByteBuddy cannot attach throwable exit advice to a constructor.
- **Capability audit.** `docs/taint-iast-capability-audit.md` records the verified propagation
  matrix, source/sink coverage, async carry, cost, and the remaining IAST gaps (rule layer,
  source/sink breadth, raw-thread hand-off).

## Unreleased — seeded issues and ecosystem fixes (2026-11-20)

Work driven by the open issues and by running the agent against a real Spring Boot application.

- **Log-to-trace correlation (issue #45).** The `logging` plugin now writes `traceId`/`spanId` (plus
  any `mdcKeys`/`baggageKeys`) into the SLF4J MDC **and** Log4j2 `ThreadContext` for the duration of
  every intercepted call, and restores the previous values on exit. Backends are resolved
  reflectively, so neither is a dependency and the plugin is inert when both are absent.
  `scripts/run-log-correlation-demo.sh` shows the same log line with and without the agent.
- **Grafana dashboard pack (issue #44).** `deploy/grafana/` gains an operations dashboard
  (request rate, slow-call and error ratios, p95/p99 interception latency, plugin health, lifecycle
  state, circuit-breaker state) plus a README, a loader fix and a datasource variable on all three
  dashboards. `weaver-girl-jvm.json` queried Micrometer-style names the exporter never emits; it now
  uses the real `weavergirl_jvm_*` series.
- **Circuit-breaker metrics.** The Prometheus exporter now emits
  `weavergirl_circuit_breaker_{open,consecutive_failures,consecutive_slow,trips_total}`, fed from the
  engine's breaker through a new API-level `CircuitBreakerRegistry`, so an OPEN breaker — a hook that
  has stopped running — is visible instead of silent.
- **Compatibility matrix (issue #43).** `docs/compatibility-matrix.md` records, per plugin and per
  JDK, what CI actually proves, and marks everything else best-effort rather than implying support.
- **Spring Boot examples project (issue #46).** `weaver-girl-examples/spring-boot-jdbc/` is a
  standalone Spring Boot 3.3 + H2 application depending only on released artifacts, with a script
  that downloads the agent distribution, attaches it and proves interception.

Running that example surfaced four defects, all fixed here:

- **Plugin activation in a Spring Boot fat jar.** `PluginContext.classPresent` only asked the class
  loaders, which cannot see `BOOT-INF/classes/` or `BOOT-INF/lib/*.jar` before Spring Boot's loader
  exists. Servlet, Spring MVC and Tomcat plugins therefore deactivated themselves in the most common
  deployment shape. `ApplicationClasspath` now indexes the launch class path, including nested jars.
- **`servlet` declared only the `javax` namespace**, so every Spring Boot 3 (`jakarta`) application
  deactivated it; it now declares both.
- **Multi-release entries of relocated packages kept their original paths.** The agent jar is
  appended to the bootstrap search path, so a host asking for `org.yaml.snakeyaml.internal.Logger`
  was handed the shaded-bytecode entry and the JVM rejected it
  (`NoClassDefFoundError: ... (wrong name: shaded/...)`), breaking Spring Boot's YAML path.
  `scripts/relocate-multi-release.py` rewrites those entry paths at build time.
- **Micrometer and aopalliance were bundled unrelocated.** `-javaagent` puts the agent jar on the
  application class path, so Spring Boot's actuator resolved `io.micrometer...LogbackMetrics` to the
  agent's copy and died on `NoClassDefFoundError: ch/qos/logback/classic/spi/LoggerContextListener`.
  Both are now excluded from the shaded jar.

Dependency versions were also brought up to the point releases Dependabot proposed (surefire 3.6.1,
antrun 3.2.0, mockito 5.24.0, spotbugs 4.10.5.0, central-publishing 0.12.0, exec-maven 3.6.4,
shade 3.6.2, logback 1.6.6, Maven wrapper 3.10.0).

## Unreleased — release-readiness fixes (2026-11-19)

Findings from the capability assessment in
[`docs/release-assessment-2026-11-19.md`](docs/release-assessment-2026-11-19.md), and the fixes
landed with them:

- **Interception overhead.** Call-site capture (`getCallerClass()` and friends) is now opt-in per
  definition (`InterceptorDefinition.withCallSiteTracking`, `AbstractPlugin`'s
  `trackCallSite(boolean)`); it used to run a stack walk on every intercepted invocation.
  `MdcInjector.isMdcAvailable()` caches its probe. Measured end-to-end on JDK 21: 2.1 µs → 0.67 µs
  per intercepted call with one empty `before` hook.
- **Runtime registration.** `WeaverTransformer` rebuilds its matcher chain when the registry
  generation changes, so a definition registered after startup reaches already-loaded classes
  (`WeaverGirl.reloadAndRetransform()`; config-watch, plugin-directory reload and dynamic refresh
  all use it). Regression test: `PluginTestHarnessLateDefinitionTest`.
- **Instrumentation escape hatch.** `PluginContext.getInstrumentation()` and
  `registerTransformer(ClassFileTransformer)` give a product access to bytecode the declarative
  registry cannot reach; the agent guards agent-owned classes and withdraws the transformer with
  the plugin (`InstrumentationHandle`, `InstrumentationHandleImpl`).
- **Nested spans.** `Tracer.endSpan` restores the parent span instead of clearing the thread's
  span, so spans opened by different plugins nest correctly.
- **Endpoint defaults.** Metrics/health/diagnostics/management endpoints bind `127.0.0.1` by
  default (`endpointBindAddress` opts out), use a bounded daemon executor, and the management API
  can require `endpointAuthToken`.
- **Plugin contract.** `plugin.minimumAgentVersion` is enforced even when `plugin.apiVersion` is
  absent; `@since` tags were aligned to `1.0.0`.
- **Release chain.** Central publishing auto-publishes after validation; the workflow rejects
  SNAPSHOT/mis-tagged versions, signs both the distribution archive and the bare agent jar, marks
  propagations as pre-releases; `weaver-girl-sample` and the cross-plugin tests no longer deploy.
- **Delivery artifacts.** Grafana dashboards use the metric names the exporter actually emits;
  the Docker image enables the endpoints, runs non-root and has a health check; the Helm chart
  renders `config.*` into an agent-argument string that the init container consumes.
- **Config that was documented but inert.** `circuitBreakerThreshold` /
  `circuitBreakerCooldownMs` now retune the live breaker (including at runtime), the
  adaptive-sampling monitor is started (and `adaptiveSampling=false` turns it off), and
  `stateFile` enables periodic state snapshots with a final one on shutdown
  (`CoreConfigWiringTest`).
- **Plugin unload.** `PluginClassLoader.close()` plus the four strong references around it are
  cleared, so a hot-swapped plugin's loader, classes and jar handle become collectable.
- **Docs.** README snippets and `run-sample.sh` are runnable again; `method: "*"` and the four
  dead agent-level YAML keys are documented correctly; the plugin guide covers the escape hatch
  and call-site tracking.

---

## 1.0.0 — First release (published 2026-11-24)

The first published release of Weaver-Girl. The 2026-11-11 date this section used to
carry was the day the packaging chain was proven ready; the tag, the GitHub Release and
its six signed assets went out on 2026-11-24. Highlights:

- **126 built-in instrumentation plugins** (Servlet, Spring, JDBC, Redis, Kafka, gRPC, MongoDB,
  HttpClient, HikariCP, OkHttp, RabbitMQ, Elasticsearch, Dubbo, MyBatis, RocketMQ, Druid, Feign,
  Caffeine, Netty, Tomcat/Jetty/Undertow, Quartz/XXL-Job, and more), one jar per capability, plus
  **14 runtime capability jars** (Prometheus, health, OTLP, JSON events, JMX, config watch,
  diagnostics, update check, taint, …). Only enabled jars are loaded.
- **Distribution archive** (`weaver-girl-agent-<version>-dist.zip`) now ships the agent jar and its
  `plugins/` directory together. The agent has no built-in plugin classes, so a jar-only download
  would instrument nothing; `scripts/release-check.sh` and `release.yml` both verify the archive
  contains the agent and the servlet/jdbc plugins before a release is published.
- **Release gate is green**: `clean verify -Pquality-gate` passes on JDK 17 for all 153 modules —
  unit tests, SpotBugs (High), and Checkstyle everywhere, plus JaCoCo instruction ≥ 80% / branch
  ≥ 70% on the engine and runtime modules. The sample demo, the launcher-only agent module and
  the thin instrumentation-plugin adapters are exempt from the coverage ratio: the agent is
  attached for real by the cross-JDK smoke, and plugin behavior is covered by the cross-plugin
  integration tests instead of per-jar line ratios.
- **Java 8 compatibility** verified by the packaged-bytecode scanner and the bare-attach smoke on
  JDK 8/11/17/21; agent ByteBuddy resolves in the isolated child-first `AgentClassLoader`.
- **Observability**: W3C trace context propagation, OTLP span/log export, Prometheus metrics,
  health/readiness endpoints, JMX, topology, alerting, metric governance, and tracer
  self-telemetry.
- **Production safety**: global emergency kill-switch, circuit breaker with slow-call tripping,
  adaptive sampling, graceful degradation, plugin health, and dynamic config with rollback/audit.
- **Project layout**: the website moved to `weaver-girl/weaver-girl.github.io` (served from the
  organization root), third-party plugins start from the
  `weaver-girl/weaver-girl-plugin-template` template repository, and release metadata now points
  at the `weaver-girl` organization. Code of Conduct, security policy, issue forms, a PR
  template, a public roadmap and a versioning/compatibility policy are in place.
  Published coordinates use `io.github.cc11001100`, the namespace Maven Central provisions
  automatically for the maintainer's GitHub account; Java packages keep the historical
  `com.github.cc11001100.weavergirl` prefix.

See `RELEASE_READINESS.md` for the verified gate evidence and `RELEASE_PROCEDURE.md` for the
publishing steps.

---

## P80 — Agent Self-Update Mechanism (2026-09-06)

### P80: Version check + staged update, wired into bootstrap

**New capability**: the agent can now poll a remote JSON version endpoint and
alert when a newer release exists, and optionally stage the new artifact
(download + SHA-256 verify) for an operator-driven swap + restart:
- `VersionInfo` (release package, `@since 1.10.0`): remote descriptor
  (`version` / `downloadUrl` / `sha256` / `mandatory` / `releaseNotes`) with a
  dependency-free JSON parser and semver comparison (release outranks
  pre-release)
- `UpdateChecker` (`@since 1.10.0`): daemon-scheduler polling, listener
  notification on newer versions, check/failed counters; failures never throw
- `AgentUpdater` (`@since 1.10.0`): IDLE → DOWNLOADING → VERIFYING → READY
  staging state machine; checksum mismatch deletes the artifact and fails;
  check-only descriptors (no downloadUrl) report manual-upgrade guidance
- `WeaverGirl.initUpdateCheck/stopUpdateCheck`: opt-in via
  `updateCheckEndpoint` (zero overhead when unset); `updateCheckIntervalMs`
  (default 24h), `updateAutoStage`, `updateStagingDir`, `updateHeaders`;
  `ConfigValidator` recognizes the 5 new keys

**Design note**: a loaded agent JAR cannot replace itself (JVM memory-maps the
file), so fully automatic in-place upgrade is impossible without an external
supervisor — staging + restart instructions is the safe subset.

**New tests**: `VersionInfoTest` (12) + `UpdateCheckerTest` (14: live
HttpServer endpoint, periodic schedule, failure counting, staging
download/verify/mismatch/check-only) + `WeaverGirlUpdateCheckTest` (7:
bootstrap wiring end-to-end) + 2 `ConfigValidatorTest` cases.

---

## P79 — SpanExporter Bootstrap Wiring (2026-09-06)

### P79: Span batch export auto-wires from agent config

**Previous gap**: `SpanExporter` / `OtlpHttpExporter` / `TracerSpanExporterBridge`
existed with passing unit tests, but no production code ever created them —
configuring an OTLP endpoint had zero effect because the agent startup path never
assembled the export pipeline.

**Change** (opt-in, zero overhead when disabled):
- `WeaverGirl.initSpanExport(config)`: `otlpEndpoint=http://collector:4318/v1/traces`
  builds an `OtlpHttpExporter` (with optional `otlpHeaders` `K=V;K2=V2`); bare
  `spanExport=true` enables log-only export. Tuning keys: `spanExportBatchSize`
  (100), `spanExportIntervalMs` (5000), `spanExportBufferSize` (10000)
- Bridge registers via `Tracer.addCompletionListener` (additive — coexists with the
  topology bridge instead of replacing it); `shutdown()` detaches + stops
- `ConfigValidator` recognizes the 6 new keys; `getSpanExporter()` accessor for
  tests/diagnostics

**New tests**: `WeaverGirlSpanExportTest` (8 tests: disabled-by-default,
log-only running, end-to-end span delivery via flush, OTLP construction with
headers, tuning defaults/fallbacks, stop detaches) + 2 `ConfigValidatorTest`
cases for the new keys.

---

## P0-12 — ARGUMENT_REWRITE Supports Any Argument Index (2026-09-06)

### P0-12: AsyncArgumentAdvice binds the first 8 parameter slots writably

**Previous limit**: `AsyncArgumentAdvice` bound only `@Advice.Argument(0)`, so
`setArgument(i, ...)` for i &gt; 0 silently never reached the method body — any
hook needing to rewrite a non-first argument (e.g. an Executor passed as the
second parameter of a factory method) was impossible.

**Change**: the advice now binds the first 8 parameter slots with
`@Advice.Argument(i, readOnly=false, optional=true)` plus `@Advice.AllArguments`
for dispatch. Indices beyond the method's actual arity bind as absent optionals
(writes silently ignored — verified by spike, then removed); the invocation
carries the full argument list and each rewritten slot is assigned back before
the method body executes. `InterceptorDefinition.AdviceMode` javadoc updated.

**New tests**: `ArgumentRewriteIntegrationTest` (end-to-end writeback for
indexes 0/1/2 through real ByteBuddy weaving) + 2 new cases in
`AsyncArgumentAdviceTest` (full argument visibility, non-first rewrite dispatch);
existing async executor integration tests (8 tests) pass unchanged.

---

## P0-9 — CompletableFuture Context Propagation (2026-09-06)

### P0-9: Context-propagating CompletableFuture factories + capability placeholder plugin

**Why API, not weaving**: `java.util.concurrent.CompletableFuture` lives on the bootstrap
classloader, where `ARGUMENT_REWRITE` advice is skipped (`WeaverTransformer.install`) and inlined
advice cannot resolve the agent's own classes; the no-executor overloads use
`ForkJoinPool.commonPool()` internally (also bootstrap). Transparent weaving of the
`supplyAsync`/`runAsync` factory methods is therefore not possible — propagation is provided
by explicit API factories instead:

- `ContextCompletableFuture` (weaver-girl-api, `@since 1.9.0`): static factories
  `supplyAsync(Supplier)` / `supplyAsync(Supplier, Executor)` /
  `runAsync(Runnable)` / `runAsync(Runnable, Executor)` that wrap the target executor
  with `ContextExecutor` at submission time. Null executor falls back to the common
  ForkJoinPool; already-wrapped executors are reused (idempotent)
- `CompletableFuturePropagationPlugin` (weaver-girl-plugins): capability placeholder —
  registers no interceptor definitions and logs a pointer to the API, so the feature is
  discoverable via ServiceLoader without pretending to weave. Factory-method hooks belong
  here if the transformer ever gains bootstrap `ARGUMENT_REWRITE` support

**New tests**: 11 tests in `ContextCompletableFutureTest` (explicit/null/commonPool executors,
chained stages, Tracer/Tenant end-to-end, no-leak) + 5 tests in
`CompletableFuturePropagationTest` (placeholder registration semantics + API propagation)

---

## P0-7 — ContextPropagator Priority & MDC/Tenant Bridges (2026-07-19)

### P0-7 Task 1: ContextPropagator priority support for ordered propagation
- `ContextPropagator.priority()`: lower value restores first, so ThreadContext (-200) and
  Tracer (-100) bridges land before dependents read them; cleanup unwinds in reverse

### P0-7 Task 2: TenantContextPropagator — cross-thread tenant propagation with ThreadContext bridge
- Propagates `TenantContext` across threads and bridges `tenantId` into ThreadContext
  during `restore()`, so downstream plugins read it without code changes

### P0-7 Task 3: MdcPropagator — SLF4J MDC cross-thread propagation via reflection
- Zero-compile-dependency MDC propagation (reflection over `org.slf4j.MDC`); mirrors
  bridged `traceId`/`spanId`/`tenantId` from ThreadContext into MDC on the worker thread,
  so log statements automatically include trace and tenant information

---

## P0-6 — ContextPropagator SPI & Span Bridge (2026-07-14)

### P0-6: End-to-end Tracer + ThreadContext propagation

**Core bug fixed**: Worker threads in async executors saw `Tracer.getCurrentSpan() == null` and `ThreadContext.get("spanId") == null` because `AsyncContextPropagationPlugin` only propagated ThreadContext, never the Tracer span; and nobody bridged spanId into ThreadContext.

**ContextPropagator SPI** — pluggable context-propagation lifecycle:
- `ContextPropagator` interface: `name()`, `capture()`, `restore(Snapshot)`, `cleanup(Snapshot previous)`
- `ContextPropagatorRegistry`: static registry with registration-order preservation (CopyOnWriteArrayList + ConcurrentHashMap)
- `ContextPropagators`: static facade (renamed from old `ContextPropagator` class) — `capture()`, `wrap(Runnable/Callable)`, `wrapCallables()`, `scope()`

**Built-in propagators**:
- `ThreadContextPropagator` — propagates `ThreadContext` map; cleanup restores worker's prior ThreadContext symmetrically
- `TracerPropagator` — propagates Tracer span; **bridges `traceId`/`spanId` into `ThreadContext`** during `restore()` so OkHttp/RabbitMQ/Elasticsearch/Logging plugins read them without code changes; cleanup explicitly restores or clears the worker's prior span (avoids `Tracer.restore(null)` no-op pitfall)

**Snapshot/Scope extended**:
- `ContextSnapshot` now holds entries from all registered propagators; `empty()` clears all propagatable state
- `ContextScope` performs symmetric cleanup in reverse registration order (LIFO unwind)
- `ContextExecutor`/`ContextExecutorService`/`ContextScheduledExecutorService` updated to delegate to `ContextPropagators`

**Deprecations**:
- `TraceRunnable`, `TraceCallable`, `TraceExecutorService` → use `ContextPropagators.wrap()` or `ContextExecutorService.wrap()`

**New tests**: 12 tests in `ContextPropagatorTest` covering span propagation, spanId bridge, cleanup semantics, registry, and combined multi-propagator propagation

---

## P0-5 — Global Context Bus (2026-07-03)

### P0-5: Process-wide GlobalContext
- `GlobalContext`: process-wide, all-threads-visible key/value blackboard — the missing fourth layer of the data-propagation model
  - Backed by `ConcurrentHashMap`; static-class API matching `ThreadContext`/`MetricRegistry`/`TopologyGraph`
  - Basic read/write: `put` / `get` / `get(key, default)` / `remove` / `clear` / `containsKey`
  - Atomic operations replacing ad-hoc `static AtomicLong` fields: `computeIfAbsent` / `putIfAbsent` / `replace` / `replace(CAS)`
  - Key-prefix namespace convention (`"<pluginName>.<key>"`, e.g. `"trace.counter"`)
  - Does NOT support null keys/values (CHM limitation, differs from `ThreadContext`)
  - No TTL/eviction — callers remove explicitly; javadoc documents try-finally idiom
  - Completes the four-layer propagation model:
    | Layer | Scope |
    |---|---|
    | `MethodInvocation.setAttachment` | single call (before→after) |
    | `ThreadContext` | single thread (ThreadLocal) |
    | **`GlobalContext`** | whole process, all threads |
    | `Tracer.inject/extract` | cross-process |
- Dogfood: migrated `TraceCorrelationPlugin`'s `static AtomicLong traceCounter` to `GlobalContext.computeIfAbsent("trace.counter", …)` — first consumer of the global bus
- 18 tests (`GlobalContextTest`) covering basic API, atomic semantics, and the defining cross-thread visibility property

---

## P78 — Adaptive Rate Limiter (2026-06-04)

### P78: Adaptive Rate Limiter
- `AdaptiveRateLimiter`: token bucket rate limiter with adaptive load-based adjustment
  - Token bucket algorithm: `tryAcquire()` for single/multi-permit acquisition
  - `tryAcquire(timeoutMs)`: blocking acquisition with timeout
  - Adaptive rate: `updateLoad(systemLoad)` reduces rate when load exceeds threshold (max 50% reduction)
  - Automatic restoration to base rate when load drops below threshold
  - Configurable burst capacity and load threshold (0.0-1.0)
  - Statistics: allowed/rejected/total counts, rejection rate, total wait time
  - Thread-safe: AtomicLong/AtomicInteger CAS operations
  - `setBaseRate()`: runtime rate adjustment
- 31 tests

---

## P77 — Metric Reporter (2026-06-04)

### P77: Periodic Metric Reporter
- `MetricReporter`: periodic metric collection and reporting
  - Named metric suppliers registered via `registerMetric(name, supplier)`
  - Pluggable formatters via `MetricFormatter` SPI
  - Built-in formatters: `JsonFormatter` (structured JSON to SLF4J), `LogFormatter` (human-readable lines)
  - Configurable collection interval and history retention size
  - Scheduled daemon thread execution with graceful start/stop
  - Bounded history (CopyOnWriteArrayList)
  - Exception-safe: supplier failures recorded as `error:` prefix
- `MetricSnapshot`: immutable timestamped snapshot of metric values
  - `toJson()` for endpoint rendering
  - Unmodifiable values map
- `MetricFormatter`: functional interface for pluggable output formats
- 30 tests

---

## P76 — Health Check Subsystem (2026-06-04)

### P76: Advanced Health Check Subsystem
- `HealthIndicator`: functional interface for component health checks
- `HealthStatus`: component health result with builder pattern
  - Status values: UP, DEGRADED, DOWN, UNKNOWN
  - Immutable detail map with arbitrary key-value pairs
  - `isUp()`/`isDown()` convenience methods
  - `toJson()` for HTTP endpoint rendering
- `HealthReport`: composite health report
  - Overall status: DOWN if any component DOWN, DEGRADED if any DEGRADED
  - Per-component health details
  - Check duration tracking
  - `upCount()`/`downCount()`/`componentCount()`
  - `toJson()` for full JSON output
- `CompositeHealthIndicator`: singleton health indicator registry
  - Dynamic register/unregister
  - `check()` runs all indicators, exception-safe (→ DOWN with error detail)
  - `checkComponent(name)` for single component
- 30 tests

---

## P75 — Release Preparation (2026-06-04)

### P75: Release Info & Integrity Verification
- `ReleaseInfo`: release metadata singleton loaded from `META-INF/weaver-girl-release.properties`
  - Version (semantic versioning), build timestamp, git commit hash, build number
  - SHA-256 checksum for agent JAR integrity verification
  - `verifyIntegrity()`: compare expected vs actual checksum
  - `getSummary()`: human-readable release summary
  - `toMap()`: structured output for APIs
  - `sha256()`: utility for computing SHA-256 hashes
  - Dev mode fallback when properties file absent (1.0.0-SNAPSHOT)
- 15 tests

---

## P74 — Documentation Update (2026-06-04)

### P74: Documentation Improvements
- Updated `ARCHITECTURE.md`:
  - Module structure: 12 → 16 built-in plugins
  - Module details table: added OkHttp, RabbitMQ, Elasticsearch plugins
  - New "Enterprise Features (P46-P73)" section with 12 subsections:
    Dynamic Config Center, Plugin Hot Management, Multi-Tenant Isolation,
    Distributed Tracing, Data Exporter SPI, Alerting Engine, Service Topology,
    Metric Aggregation, Agent REST API, Agent State Persistence,
    Plugin Compatibility Checker, Lock-Free Object Pool, Internationalization
  - Thread Safety Model: added 10 new components
- `README.md` already updated (16 plugins table + State Persistence feature)
- `CHANGELOG.md` complete records for P66-P73

---

## P73 — Internationalization (2026-06-04)

### P73: i18n Support
- `AgentMessages`: lightweight internationalization framework
  - ResourceBundle-based message externalization with UTF-8 encoding
  - Parameterized messages with {0}, {1}, {2}... positional arguments
  - Multi-locale caching (ConcurrentHashMap), auto-fallback to English
  - System property auto-detection: `weaver-girl.messages` or `user.language`
  - `parseLocale()`: locale string parser (zh_CN, en-US, ja_JP)
  - `formatMessage()`: simple placeholder formatter
  - `hasKey()`, `getKeys()`: key existence and enumeration
- Message files:
  - `META-INF/agent-messages.properties` (English — 50+ messages)
  - `META-INF/agent-messages_zh_CN.properties` (Chinese Simplified — complete translation)
- Coverage: Bootstrap, Plugin, Interceptor, Config, Diagnostics, Security, Export, Alert, Persistence, Compatibility, Errors
- 32 tests

---

## P71-P72 — Maturity & Performance (2026-06-04)

### P71: Plugin Version Compatibility Checker
- `PluginCompatibilityChecker`: runtime plugin compatibility validation
  - Agent version check: plugins declaring `minimumAgentVersion` are validated
  - Duplicate detection: same-name same-version or older-version plugins rejected
  - Newer version warning: same-name newer-version plugins supersede with warning
  - Dependency presence: all declared plugin `depends` verified against available plugins
  - Version format validation: semver-like format checked (X.Y.Z with optional -prerelease +build)
  - Auto-disable: incompatible plugins automatically disabled (configurable)
  - `CompatibilityReport`: structured result with warnings, errors, autoDisabled flag
  - `compareVersions()`: semver comparison utility (handles SNAPSHOT, pre-release suffixes)
  - Report collection: getReports(), getIncompatibleReports(), getCheckedCount(), getCompatibleCount()
- 40 tests

### P72: Lock-Free Object Pool
- `LockFreeObjectPool<T>`: high-performance lock-free object pool for hot-path allocation reduction
  - `ConcurrentLinkedQueue`-based: no locks on borrow/release
  - Bounded pool size: prevents memory leaks by evicting excess objects
  - Statistics: borrowCount, returnCount, hitCount, missCount, evictionCount, hitRate
  - `PoolStats`: immutable statistics snapshot
  - Thread-safe: verified with 20-thread × 500-operation stress test
  - Capacity enforcement: pool stays within maxSize under contention
- 19 tests

---

## P66-P70 — Breadth Expansion (2026-06-04)

### P66: OkHttp Plugin
- `OkHttpPlugin`: dedicated OkHttp instrumentation beyond generic HttpClientPlugin
- Call lifecycle tracking: `execute()` and `enqueue()` with timing
- Connection pool metrics: idle/total connection count monitoring
- Request/Response detail extraction: URL, method, status code, body size, protocol
- Trace propagation via OkHttp Request builder (X-Trace-Id, X-Span-Id)
- Compatible with OkHttp 3.x and 4.x (RealCall path variants)
- 28 tests

### P67: RabbitMQ Plugin
- `RabbitMQPlugin`: AMQP producer/consumer instrumentation
- Producer: `basicPublish` timing, exchange/routingKey extraction, message body size
- Consumer: `basicAck`/`basicNack`/`basicReject` deliveryTag tracking
- Connection: `newConnection` timing with host/port extraction
- AMQP message header trace propagation (X-Trace-Id, X-Span-Id)
- 28 tests

### P68: End-to-End Integration Tests
- `FullAgentLifecycleTest`: 10-phase comprehensive lifecycle test
  - Bootstrap & Registration, Interception & Events
  - Circuit Breaker (trip, cooldown, reset)
  - Sampling Controller (rate verification)
  - Dynamic Config (listener, snapshot, rollback)
  - State Persistence (snapshot/restore roundtrip)
  - Multi-Plugin Coordination (shared registry)
  - Concurrent Stress (registration, lookup thread safety)
  - Error Recovery (isolated plugin failures)
  - Graceful Shutdown (state capture)
  - Unregistration & Registry Lookup
- 16 tests

### P69: Agent State Persistence
- `AgentStateSnapshot`: Properties-format state persistence
  - Interceptor/class/invocation/error counts
  - Agent uptime, sampling rate, circuit breaker threshold
  - Per-plugin state, configuration snapshot, custom metrics, health status
  - Chained builder API, thread-safe (ConcurrentHashMap)
  - Save/load/delete/exists file operations
- `AgentStatePersister`: periodic snapshot scheduler
  - Configurable interval and directory
  - Scheduled snapshots + graceful shutdown final snapshot
  - SnapshotListener callbacks (onSnapshot, onRestore)
  - StateProvider SPI for plugging in state capture logic
- 32 + 19 = 51 tests

### P70: Elasticsearch Plugin
- `ElasticsearchPlugin`: multi-client ES instrumentation
- RestHighLevelClient: search, index, bulk, delete, update, get, msearch, scroll, reindex, count, exists
- ES 8.x Java Client: co.elastic.clients.elasticsearch.ElasticsearchClient
- RestClient low-level: performRequest with endpoint and status code
- Index name extraction (getIndex/index/indices)
- Search result extraction (hitCount via getHits/total/value)
- Server-side took time extraction
- Bulk operation size tracking
- Trace header injection (setHeader/putHeader)
- 28 tests

---

## P46-P65 — Enterprise & Ecosystem (2026-06-04)

### P46: Dynamic Configuration Center
- `ConfigChangeEvent` / `ConfigChangeListener` API for runtime config observation
- `DynamicConfigManager` interface with get/set/remove/listener/snapshot/rollback
- `DefaultDynamicConfigManager`: thread-safe with audit trail (1000 entries)
- `ConfigSnapshot` for versioned rollback support (max 50 snapshots)
- Integrated into `WeaverGirl.bootstrap()` with `DynamicCoreConfigListener`
- 31 tests including concurrency stress tests

### P47: Plugin Hot Management
- `PluginState` enum with valid transition rules (LOADED→ACTIVE→DISABLED→UNLOADED)
- `PluginManager` interface for runtime plugin lifecycle management
- `PluginInfo` metadata (state, version, interceptor count, timestamps)
- `DefaultPluginManager`: disable/enable/unload with interceptor coordination
- 11 tests covering state transitions, lifecycle, edge cases

### P48: Multi-tenant Isolation
- `TenantContext`: ThreadLocal-based tenant ID/group propagation
- `TenantSnapshot`: immutable capture/restore for cross-thread propagation
- `TenantConfig`: per-tenant sampling rate, max rate, threshold, custom props
- `TenantConfigRegistry`: thread-safe tenant config lookup by ID or current context
- 18 tests covering context, config, registry, cross-thread propagation

### P49: Agent Self-diagnostics
- `AgentDiagnostics`: memory snapshot history, interceptor hotspot analysis
- Memory tracking: heap/non-heap usage, trend calculation, auto pressure detection
- Interceptor hotspots: per-interceptor invocation count, avg/max/total time, top-N ranking
- Fault detection: recorded faults with type/message, recent faults query
- `generateReport()` comprehensive text report with uptime, memory, hotspots, faults
- 11 tests

### P50: Runtime Compatibility
- `RuntimeCompatibility`: Java version, Virtual Threads, GraalVM Native Image detection
- Framework detection: Spring Boot, Quarkus, Micronaut, Reactor, gRPC, Kafka, Redis, MongoDB
- `SpringBootAutoConfiguration`: recommended exclusions, reactive stack adaptations
- 12 tests

### P51: Plugin Marketplace Infrastructure
- `PluginMetadata`: structured descriptor from `META-INF/weaver-girl-plugin.properties`
- `PluginVerifier`: JAR integrity verification (SPI presence, SHA-256 checksum)
- 11 tests

### P52: Advanced Sampling Strategies
- `SamplingStrategy` SPI interface: shouldSample, updateMetrics, reset
- `SamplingStrategyRegistry`: register/activate strategies by name
- `FixedSamplingStrategy`: counter-based every-Nth-invocation
- `ProbabilisticSamplingStrategy`: random percentage-based with actual rate tracking
- 16 tests

### P53: Distributed Tracing
- `SpanContext`: trace/span/parent IDs, sampled flag, immutable baggage map
- `Tracer`: ThreadLocal span management, span creation, child spans
- Cross-thread propagation via `TracingSnapshot` (capture/restore)
- Cross-process HTTP header injection/extraction (X-Trace-Id, X-Span-Id, X-Baggage-*)
- Baggage propagation: setBaggage/getBaggage
- 16 tests

### P54: Performance Optimizations
- `CachedInterceptorRegistry`: LRU cache layer with hit/miss tracking, bounded size
- `AsyncEventPublisher`: async event delivery via daemon thread pool
- 11 tests

### P55: Security Audit
- `SecurityPolicy`: allow/deny pattern matching with precedence (deny > allow)
- `SecurityAuditLog`: thread-safe bounded audit log (500 entries)
- `AuditRecord`: structured audit entries with operation, principal, target, result
- 16 tests

### P56: Data Exporter SPI
- `DataExporter` SPI interface: export, flush, init, shutdown, health check
- `ExporterRegistry`: register/activate/deactivate, multi-exporter fan-out
- `LoggingExporter`: structured JSON output to SLF4J
- `InMemoryExporter`: bounded ring buffer with type/recent filtering
- 19 tests

### P57: Alerting Engine
- `AlertRule`: configurable rule with metric, operator, threshold, severity
- `AlertEngine`: centralized evaluation, multi-rule fan-out, channel notification
- `AlertEvent` / `AlertChannel`: structured alert with notification interface
- 19 tests

### P58: Service Topology
- `ServiceNode` / `ServiceEdge`: service and call edge models
- `TopologyGraph`: thread-safe graph builder with call recording, edge aggregation
- Query APIs: outgoing/incoming edges, text export
- 15 tests

### P59: Grafana Dashboards
- JVM Metrics dashboard: heap/non-heap memory, threads, GC, memory trend
- Interceptor Performance dashboard: rate, p50/p95/p99 latency, circuit breaker
- `load-dashboards.sh` automated provisioning script

### P60: HikariCP Plugin
- Connection pool monitoring for HikariCP (13th built-in plugin)
- Tracks acquisition time, slow threshold alerting, connection lifecycle

### P61: Metric Aggregator
- `TimeWindowAggregator`: sliding window with count/sum/min/max/avg/p50/p90/p95/p99
- `MetricSnapshot`: immutable snapshot with rate-per-second calculation
- `MetricRegistry`: named aggregator registry with convenience methods
- 17 tests

### P62: Agent REST API
- `AgentApiServer`: lightweight HTTP server with 7 endpoints
- GET /status, /plugins, /topology, /alerts, /metrics, /diagnostics
- 7 integration tests

### P63: Config Schema Validation
- `ConfigValidator`: validates config keys against known schema (BOOLEAN/INT/LONG/PORT)
- `ConfigValidationResult`: errors (blocking) + warnings (non-blocking)
- 12 tests

### P64: Plugin Health Monitoring
- `PluginHealth`: status (HEALTHY/DEGRADED/UNHEALTHY) with message
- `PluginHealthRegistry`: thread-safe health tracking and query
- 10 tests

---

## P40-P45 — Depth Polishing (2026-06-04)

### P40: Security Hardening
- Sensitive information masking in logs (`SecurityUtils.maskIfSensitive`)
- Configuration sanitization for safe logging
- Agent JAR integrity verification (SHA-256 in release workflow)

### P41: CI Quality Gate
- JaCoCo coverage check in CI quality job
- SpotBugs analysis in CI quality job
- Test + coverage report upload to GitHub Actions

### P42: Plugin Examples
- `AuditLogPlugin.java`: minimal plugin example using WeaverPlugin interface
- `CustomMetricPlugin.java`: advanced plugin with event publishing and conditional activation

### P43: Error Recovery
- Plugin loading failure degradation
- Transformer installation fallback
- Configuration corruption safe defaults

### P44: Structured Logging
- Unified log prefix format
- JSON event format support (`jsonEvents=true`)
- Log level configurable via agent args

### P45: API Stability
- `ApiStabilityTest`: verifies all public API method signatures
- Regression safeguard against accidental API breakage

---

## P30-P39 — Production Maturity (2026-06-04)

### P30: Code Quality Gate
- JaCoCo test coverage plugin with 80% minimum instruction coverage
- SpotBugs static analysis (High threshold, fail on error)
- CheckStyle code style checking (Google style, 200 max violations)
- Quality-gate Maven profile for CI enforcement
- Fixed SpotBugs exclude path for multi-module projects

### P31: Input Validation & Null Safety
- `ValidationUtils` utility class with 6 validation methods (`requireNonNull`, `requireNonEmpty`, `requireNonBlank`, `requirePositive`, `requireNonNegative`, `requireInRange`)
- Parameter validation added to all public API entry points: `WeaverGirl.bootstrap()`, `intercept()`, `withInstrumentation()`, `DefaultInterceptorRegistry`, `DefaultPluginContext`, `ClassMatcher`, `MethodMatcher`
- 16 unit tests for ValidationUtils

### P32: Error Handling
- Fixed 3 empty catch blocks (SampleApplication, MethodTimingPluginTest)
- Added error logging to InterceptAdvice pool release
- `WeaverGirlException` with 13 error codes across 5 categories (Bootstrap, Plugin, Transformer, Interceptor, Configuration)

### P33: Public API Documentation
- Completed Javadoc for `InterceptorEvent` (7 getters + Builder with 8 methods)
- Completed Javadoc for `InterceptorEventPublisher` (getInstance method)
- Overall API Javadoc coverage now ~99%

### P34: Integration Tests
- `MultiPluginCoordinationTest` — 5 tests for multi-plugin scenarios (shared registry, priority ordering, re-registration, event delivery, unregistration)
- `CircuitBreakerSamplingJointTest` — 6 tests for circuit breaker + sampling joint behavior
- `ConcurrencyStressTest` — 4 tests for concurrent register/unregister, read/write consistency, InterceptorHolder thread safety, unmodifiable view

### P35: Configuration Externalization
- `applyCoreConfig()` in `WeaverGirl.bootstrap()` — propagates agent args to SamplingController and CircuitBreaker
- Config keys: `samplingRate`, `samplingMaxRate`, `samplingThreshold`, `circuitBreakerThreshold`, `circuitBreakerCooldownMs`

### P36: Performance Benchmarks
- `CoreComponentBenchmark` — 5 JMH benchmarks for SamplingController, CircuitBreaker, MethodInvocationPool
- Updated `InterceptorBenchmarkRunner` to include all benchmark suites (16 total)

### P37: Advanced Plugin Capabilities
- `WeaverPlugin.isEnabled(PluginContext)` — conditional plugin activation with default implementation (backward compatible)
- `PluginLoader` checks `isEnabled()` after `init()`, before `registerInterceptors()`

### P38: OpenTelemetry Integration
- `OpenTelemetrySpanBridge` — converts InterceptorEvents to OTel-compatible spans (zero OTel SDK dependency)
  - Bounded buffer, OTel JSON export format, status mapping
  - 7 tests covering conversion, buffering, JSON rendering
- `W3CTraceContext` — full W3C Trace Context propagation
  - Parse/inject `traceparent` and `tracestate` headers
  - ThreadContext propagation, child span generation
  - 12 tests covering extraction, injection, propagation, edge cases
- OTel Collector config example (`docs/otel-collector-example.yaml`)

### P39: Deployment & Operations
- Health check endpoint: `healthPort` parameter, `/health` (liveness) and `/ready` (readiness) paths
- Enhanced shutdown hook with structured logging and health server cleanup
- Kubernetes Helm Chart (`deploy/helm/weaver-girl/`)
  - Chart.yaml, values.yaml, ConfigMap, Service, ServiceMonitor templates
  - Init container injection examples
- Operations Runbook (`docs/runbook.md`) — 10 chapters covering install, config, monitoring, troubleshooting, tuning, upgrade, rollback

### Statistics
- Total: ~540+ tests passing across 6 modules
- ~99% API Javadoc coverage
- 16 JMH performance benchmarks
- 40 files added, ~2860 lines of production code + tests + docs

---

## P28 -- Agent Self-Monitoring (JMX)

### Added
- `AgentMXBean` interface exposing runtime metrics via JMX: `TotalInterceptCount`, `TotalInterceptTimeMs`, `AverageInterceptTimeUs`, `TransformedClassCount`, `InterceptorDefinitionCount`, `PluginCount`, `AgentVersion`, `PluginNames`, `ExcludedClassCount`
- `AgentMonitor` implementation with `AtomicLong`/`AtomicInteger` counters, registered at MBean name `com.github.cc11001100.weavergirl:type=Agent`
- `AgentMonitorTest` unit tests for counter accuracy and JMX registration lifecycle
- `WeaverGirlMBean` legacy MBean interface exposing `AgentStatus` data (transformation count, error count, interceptor invocation/error counts, active plugin count, uptime, status report)
- `JmxRegistrar` for MBean registration/unregistration during agent lifecycle
- `JmxRegistrarTest` verifying registration idempotency and unregistration

---

## P27 -- Plugin Config Validation

### Added
- `YamlConfigLoader.validate()` -- structural validation of YAML interceptor configs before registration
  - Rejects entries missing both `className` and `classPattern`
  - Rejects entries missing all of `before`, `after`, and `around` advice classes
  - Validates regex patterns in `classPattern` and `methodPattern` via `Pattern.compile()`
  - Invalid entries are removed with warning logs; valid entries proceed normally
- `PluginContext` typed config access methods: `getConfigLong()`, `getConfigInt()`, `getConfigBoolean()`, `getConfigEnum()` -- all log warnings and return defaults on invalid input
- `PluginContextValidationTest` covering all typed access methods and edge cases

---

## P26 -- Prometheus Metrics Export

### Added
- `PrometheusExporter` -- built-in `InterceptorEventListener` that exposes metrics at `/metrics` via `com.sun.net.httpserver.HttpServer`
  - Counter: `weavergirl_slow_operations_total{plugin, type}` -- slow operations detected
  - Counter: `weavergirl_error_operations_total{plugin}` -- errors detected
  - Counter: `weavergirl_operation_duration_ms_sum{plugin}` -- cumulative duration
  - Counter: `weavergirl_operation_duration_ms_count{plugin}` -- operation count
- Enable via agent argument: `metricsPort=9400`
- Prometheus exporter automatically registered as event listener when `metricsPort` is specified
- `PrometheusExporterTest` covering metric accumulation and Prometheus text format output
- Zero external dependencies (uses JDK built-in HTTP server, manual JSON/metrics rendering)

---

## P25 -- Real-World Sample (Jetty + H2)

### Added
- `SampleApplication` with embedded Jetty HTTP server and H2 in-memory database
  - `/health` endpoint -- health check
  - `/users` endpoint -- list users, insert users (`?name=X`), trigger slow query (`?slow=true`)
  - Auto-demo mode that exercises JDBC and Servlet interception without manual `curl`
- Real Servlet and JDBC plugin interception in action (not just unit tests)
- `run-sample.sh` convenience script for building and running the sample with the agent
- `SampleApplicationTest` verifying startup and endpoint behavior

---

## P24 -- All 12 Plugins Wired to Events, MatchType Regression Tests

### Added
- All 12 built-in plugins now publish `InterceptorEvent` instances via `InterceptorEventPublisher`:
  - `JdbcPlugin` -- `slow-query`, `jdbc-error` events with SQL attribute
  - `ServletPlugin` -- `request`, `slow-request`, `request-error` events with HTTP method and URI
  - `SpringPlugin`, `RedisPlugin`, `KafkaPlugin`, `GrpcPlugin`, `MongoPlugin`, `HttpClientPlugin` -- domain-specific events
  - `MethodTimingPlugin` -- `slow-method` events with duration
  - `ExceptionMonitorPlugin` -- `exception` events with error details
  - `LoggingPlugin` -- logging-level events
  - `TraceCorrelationPlugin` -- trace propagation events
- `PluginMatchTypeRegressionTest` -- verifies that each plugin uses the correct `ClassMatcher.MatchType` for its interceptor definitions:
  - Interface types (`java.sql.Statement`, `javax.servlet.Filter`, etc.) must use `byInterface()`, not `byName()`
  - Abstract base classes (`HttpServlet`) must use `bySuperClass()`, not `byName()`
  - This prevents the regression where `byName()` would match only the abstract class itself, not real implementations

---

## P21-P23 -- Structured Events, Release Workflow

### Added
- `InterceptorEvent` -- immutable structured event with builder pattern: `type`, `plugin`, `className`, `methodName`, `timestamp`, `durationMs`, `attributes`
- `InterceptorEventPublisher` -- singleton publisher with `CopyOnWriteArrayList` listener management
- `InterceptorEventListener` -- functional interface for event consumers
- `JsonEventListener` -- built-in listener that outputs events as structured JSON to SLF4J (enable: `jsonEvents=true`)
- `InterceptorEventPublisherTest` and `JsonEventListenerTest`
- GitHub Actions release workflow (`.github/workflows/release.yml`) -- triggered by `v*` tags, builds with version from tag, publishes agent JAR with SHA-256 checksum as GitHub Release

---

## P16-P20 -- Security, Documentation, MatchType Fixes

### Added
- `YamlConfigLoader` advice class validation -- advice classes must implement `Interceptor` interface; arbitrary class instantiation is rejected
- `PluginClassLoader` security -- parent-first loading for `weavergirl-api` packages to prevent class shadowing
- Plugin developer guide (`docs/plugin-developer-guide.md`)
- YAML config reference (`docs/yaml-config-reference.md`)
- Troubleshooting guide (`docs/troubleshooting.md`)
- Architecture documentation (`docs/architecture.md`)

### Fixed
- **MatchType regression** -- plugins that target interfaces (`java.sql.Statement`, `javax.servlet.Filter`, `java.sql.Connection`) were using `ClassMatcher.byName()` which only matches the interface class itself, not concrete implementations. Fixed to use `ClassMatcher.byInterface()` and `ClassMatcher.bySuperClass()` respectively
  - `JdbcPlugin`: Statement/PreparedStatement/Connection changed from `byName()` to `byInterface()`
  - `ServletPlugin`: HttpServlet changed from `byName()` to `bySuperClass()`; Filter changed from `byName()` to `byInterface()`
  - Similar fixes across Redis, Kafka, gRPC, MongoDB, HttpClient, Spring plugins
- `PluginMatchTypeRegressionTest` added to prevent future regressions

---

## P11-P15 -- Production Safety

### Added
- `InterceptorCircuitBreaker` -- per-interceptor fault isolation
  - CLOSED -> OPEN transition after N consecutive failures (default: 5)
  - OPEN -> CLOSED transition after cooldown period (default: 60,000ms)
  - Thread-safe with per-interceptor synchronization
  - `CircuitBreakerIntegrationTest` verifying full lifecycle
- `SamplingController` -- adaptive sampling under high load
  - Counter-based sampling: rate of N means 1 in N invocations is intercepted
  - Automatic rate adaptation by `SamplingMonitor` background thread
  - Configurable threshold and max rate
  - `SamplingControllerTest` and `SamplingIntegrationTest`
- `ThreadContext` -- thread-local context for cross-callback state
  - `put()`/`get()`/`remove()`/`clear()` for per-thread key-value storage
  - `capture()`/`restore()` for cross-thread context propagation
  - `ContextRunnable` and `ContextCallable` for automatic context propagation with executor services
  - `ThreadContextTest` covering all operations and leak prevention
- `ConfigWatcher` -- YAML configuration hot-reload
  - Uses `java.nio.file.WatchService` on a daemon thread
  - Unregisters all `yaml-*` interceptors before reload
  - 2-second debounce for file change events
  - Optional `afterReloadCallback` for retransformation
  - `ConfigWatcherTest` covering file change detection and reload
- `AgentStatus` -- centralized agent state tracking (transformation count, error count, interceptor invocation counts, plugin statuses)

---

## P0-P10 -- Core Engine, 12 Plugins, CI, Docker

### Added
- **Core engine:**
  - `WeaverGirl` -- main entry point with fluent programmatic API and bootstrap logic
  - `InterceptAdvice` -- ByteBuddy `@Advice` class inlined into target methods
  - `WeaverTransformer` -- registers type transformers based on interceptor definitions
  - `DefaultInterceptorRegistry` -- thread-safe registry with `ConcurrentHashMap` index and atomic index rebuild
  - `InterceptorHolder` -- global holder for registry reference (needed because ByteBuddy Advice classes are static)
  - `MethodInvocationPool` -- thread-local object pool for `MethodInvocation` instances
  - `BootstrapInjection` -- injects helper classes into Bootstrap ClassLoader for `java.*`/`javax.*` instrumentation
  - `TypeExistenceChecker` -- skips EXACT_NAME interceptors when target class is not on classpath
- **Plugin SDK (`weaver-girl-api`):**
  - `WeaverPlugin` interface with lifecycle: `name()`, `init()`, `registerInterceptors()`, `destroy()`, `depends()`
  - `AbstractPlugin` with fluent builder API (`intercept()`, `interceptClassPattern()`, `interceptAnnotated()`, `interceptSubclassOf()`, `interceptImplementing()`)
  - `Interceptor` interface with `before()`, `after()`, `onException()` callbacks (all default no-op)
  - `MethodInvocation` context object with `skipMethod()`, `setReturnValue()`, `suppressException()`, argument access, return value override
  - `ClassMatcher` with 5 match types: `EXACT_NAME`, `NAME_PATTERN`, `ANNOTATION`, `SUPER_CLASS`, `INTERFACE`
  - `MethodMatcher` with 3 match types: `EXACT_NAME`, `NAME_PATTERN`, `ANY`
  - `Pointcut` binding a `ClassMatcher` and `MethodMatcher`
  - `InterceptorDefinition` binding a `Pointcut` and `Interceptor` with priority
  - `InterceptorRegistry` interface with `register()`, `unregister()`, `getInterceptorsForClass()`, `getAllDefinitions()`
  - `PluginContext` interface with typed config access
- **Annotation module (`weaver-girl-annotation`):**
  - `@WeaveClass` -- declarative class matching
  - `@Before`, `@After`, `@Around` -- declarative method interception
- **12 built-in plugins (`weaver-girl-plugins`):**
  - `ServletPlugin` -- HttpServlet and Filter interception (javax + jakarta)
  - `JdbcPlugin` -- Statement/PreparedStatement/Connection interception with slow-query detection
  - `SpringPlugin` -- Spring Controller and Component interception
  - `RedisPlugin` -- Jedis/Lettuce command interception
  - `KafkaPlugin` -- Kafka Producer/Consumer interception
  - `GrpcPlugin` -- gRPC stub interception
  - `MongoPlugin` -- MongoDB client interception
  - `HttpClientPlugin` -- Apache HttpClient interception
  - `MethodTimingPlugin` -- generic method execution timing
  - `TraceCorrelationPlugin` -- cross-service trace ID propagation
  - `ExceptionMonitorPlugin` -- exception tracking and reporting
  - `LoggingPlugin` -- log level and message interception
- **Agent module (`weaver-girl-agent`):**
  - `WeaverGirlAgent` with `premain()` and `agentmain()` entry points
  - Agent argument parsing in `key=value` format
  - Dynamic attach support with `retransformLoadedClasses()`
  - YAML config loading via `YamlConfigLoader`
  - Plugin directory loading via `PluginLoader.loadPluginsFromDirectory()`
  - Shutdown hook for clean plugin destruction
- **Plugin loading infrastructure:**
  - `PluginLoader` -- SPI-based discovery via `ServiceLoader`, lifecycle management
  - `PluginDependencyResolver` -- topological sort based on `depends()`
  - `PluginClassLoader` -- child-first class loading with parent-first for API packages
  - `PluginJarScanner` -- JAR file scanning from plugin directories
- **YAML configuration:**
  - `YamlConfigLoader` -- parses `weaver.yml`, registers interceptor definitions
  - `WeaverConfig` -- data model with `InterceptorConfig`, agent-level settings
- **CI pipeline (`.github/workflows/ci.yml`):**
  - Build matrix: JDK 8, 11, 17, 21 on Ubuntu
  - Full build + test on every push/PR to main
  - Agent JAR packaging and verification step
  - Test report upload on failure
- **Docker support:**
  - `Dockerfile` for containerized deployment
  - `docker-compose.yml` for local development
- **Sample application (`weaver-girl-sample`):**
  - `SampleApplication` demonstrating programmatic, annotation, and YAML hook modes
  - `TargetService` for interception target
  - Sample plugins (`LoggingPlugin`, `MethodTimingPlugin`) demonstrating plugin authoring
  - `SampleYamlInterceptor` and `AnnotationInterceptor` for YAML and annotation modes

### Fixed
- `InterceptAdvice` `skipMethod` / return value override mechanism
- `YamlConfigLoader` advice caching (was per-invocation reflection, now uses `ConcurrentHashMap` cache)
- `DefaultInterceptorRegistry` atomic index rebuild (volatile swap prevents read-write contention)
- `ThreadLocal` leak in `ThreadContext` (calls `ThreadLocal.remove()` in `clear()`)
- `ConfigWatcher` debounce for file change events (2-second minimum between reloads)
- Agent SLF4J packaging and shade relocation
- `MethodInvocation` Method object exposure for reflective parameter/return type access
- `suppressException()` mechanism for circuit-breaker fallback patterns
- `PluginClassLoader` security (parent-first for API packages to prevent class shadowing)
