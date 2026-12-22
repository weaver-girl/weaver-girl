# Hook 底座能力缺口审查（2026-12-22）

> 问题：**当前 Hook 底座还差哪些能力？** 审查对象为 `weaver-girl` 仓库 `main`
> （含工作区未提交改动，HEAD = `6ee5ae24`）。方法：通读引擎/API/运行时插件源码与
> `docs/` 下已有审计，对每条"疑似缺口"用代码位置或可复跑实验确认，**不重复已关闭的
> 旧结论**（`hook-framework-classic-problems.md` 里的条目按现状复核后才列入）。
>
> 本次审查顺带修掉了 3 个真实缺陷（均带回滚验证的回归测试），见第 4 节。

## 1. 结论

底座在**"能力数量"上仍然领先**（`weaver-girl-weave` 共 28 个 weaver、`InstructionProbe` 23 个
事件族、native 方法接管、污点引擎、隔离语义都已到位，`hook-capability-vs-jvm-sandbox.md` 与 `pointcut-capability-matrix.md`
的清单基本属实）。真正欠的**不是"再加一个事件"**，而是三类：

1. **"注册成功 ≠ 生效"的静默失败面**——本次实测又抓到两个（`args()/target()/this()`
   单用不织入；只有 before 回调的钩子在同一线程第二次起不再触发）。
   底座没有任何机器化的"这条定义到底织进了哪些类 / 命中了几次"的问答能力，
   现有 `/stats` 只给全局计数。
2. **纯运行期切点根本无法表达**——`cflow`/`if` 的语义止步于 `evaluateIf` 的一个
   `args.length`/`null` 小表；真正的"只有满足运行时条件才 hook"需要 `if()` 有
   条件语言，或干脆落到 `InstructionProbe` + 产品自定义过滤。
3. **产品侧证据缺口**——126 个内置插件里只有 2 个有框架级 CI 断言；这不是引擎缺陷，
   却是"第三方敢不敢押产品"的门槛。

## 2. 能力面逐项复核

### 2.1 切点词汇（`pointcut-capability-matrix.md` 复核后修正）

| 项 | 现状 | 证据 | 缺口 |
|---|---|---|---|
| `execution`（返回类型/参数签名/通配） | 支持 | `PointcutExpression.buildClassMatcher/buildMethodMatcher`；`ReturnTypeWeavingTest` | 无 |
| `within(pkg..)` | 支持，但 **`within("com.x")` 不含子包** | `convertToRegex`：`..` → `.*`（子包），单个 `*` → `[^.]*`，其余字符按字面拼进正则——`within("com.x")` 得到 `com\.x`，只匹配一个类 | 与 AspectJ 的 `within(com.x)`（含子包）不一致；矩阵 `pointcut-capability-matrix.md` 未标注这一点。建议 `WITHIN` 分支在无 `..` 时自动补 `..`，或文档明确写成"必须写 `..`" |
| `args(T)` / `target(T)` / `this(T)` | **本次修好**；修前：定义路径零计划 + 复合表达式的 AND 侧方法匹配器恒 false | `RuntimeOnlyPointcutWeavingTest`（回滚即红） | 无（但 `@args`/`@target`/`@this` 仍只能运行期判定，需重新织入才生效） |
| `@args` | 运行期 | `PointcutExpression.matchesArgAnnotation`；`canDecideFromTable` 明确不做 `ARGS` | 晚加载类首次定义路径不可判，只能靠安装期重织；`@args` 在 `execution(...) && @args(...)` 上是"两个 ANY 组合仍靠方法匹配器"，行为与 `args` 一致——本次已确认可用 |
| `cflow` / `cflowbelow` | 有实现，但 `cflow` 与 `cflowbelow` 同一语义 | `PointcutExpression.evaluateCflow` 固定"排除顶层帧" | 与 AspectJ 的 `cflow`（含本帧）不同，已在矩阵文档标注 |
| `if(condition)` | **极简条件表** | `evaluateIf`：只有 `args.length >/>= N`、`args != null`、`args[i] != null`、`result != null`、`exception != null`；**未知条件一律 true** | ①表达式语法小到近乎不可用；②未知条件"当 true"是**静默放大**：写错条件的 hook 对所有调用触发。建议改为"无法解析→拒绝注册 + WARN" |
| `get(field)` / `set(field)` | 走 `MethodMatcher.CFIELD_GET/SET`（**读/写字段的访问器方法**），不是直接指令 | `PointcutExpression.toPointcut` 的 `GET_FIELD` 分支；矩阵已注明 "accessor-method weaving" | 直接 `getfield/putfield` 需 `FieldPointcut`/`-Dweavergirl.weave.fieldAccess=true`；两条路径语义不同且**默认未开**，插件作者容易误判 |
| `handler(E)` | 方法退出时派发异常 | `AdviceMode.CATCH`；`CatchWeaver` 另有真 catch 入口 | 矩阵已注明；但 `CATCH` 模式在**晚加载类**上要等一次 `retransform`（说明见 2.4） |
| `call(...)` | 别名 `execution` | `toPointcut` 的 `CALL` 分支 | 与 AspectJ 的调用点语义不同，已文档化 |
| `withincode(Class.method)` | 支持 | `evaluateWithinCode` | 与 `cflow` 同一调用栈跟踪 |

**切点层净结论**：词汇面算齐，但 `if()` 的语言、`within()` 的包边界语义、`get/set`
的"访问器 vs 指令"区分是三处真实的语义缺口；`args/target/this` 的织入是靠本次修复
补上的，接口一直"看起来支持"。

### 2.2 拦截形态（方法与事件）

| 目标 | 现有表达 | 缺口 |
|---|---|---|
| 方法 before/after/around/skip/改返回 | `AdviceMode.STANDARD`/`CARRY`，`MethodInvocation.proceed` | 无 |
| 改参数 | `ARGUMENT_REWRITE`（前 8 个参数），**bootstrap 类自动跳过** | 超过 8 个参数的方法只能截断；bootstrap 类（`CompletableFuture` 等 JDK 静态工厂）不可用——`CompletableFuturePropagationPlugin` 目前是空壳，原因就在此 |
| 字段读写 | ①访问器模式（默认）②`fieldAccess=true` 指令级 | `fieldAccess=true` 与 `CATCH` 同类的竞争说明：一个方法只能带一个计划，**字段+catch 同时声明时后者可能被吞**（`composeSameMethodPlans` 只为 REWRITE 组合） |
| catch | `CATCH` 模式 / `CatchWeaver` | 晚加载类上 `CATCH` 走 wildcard plan + 全类 NO_THROWABLE 包裹，**构造器/静态块不参与**（文档已注明） |
| 构造器 / `<clinit>` | `CONSTRUCTOR` matcher / `forConstructors` | 不能 skip、不能吞异常 |
| 指令级事件 | `weaver-girl-weave` 28 个 weaver；`InstructionProbe` 23 个 `Event`（19 个指令事件 + 4 个调用点/字段事件） | ①**没有"栈/操作数栈快照"事件**（本审查新增项）：所有指令事件都是单点值，产品要做"表达式求值"级的分析只能自己再织；②`FIELD_ACCESS` 只读，无法"观察并拒绝"（设计选择，已有文档） |
| native 方法 | JVMTI `NativeMethodBind` + libffi | 只覆盖"桥加载之后 bind 的、已注册的"native；JDK 启动期 native 不可达（JVM 事实）。另有一个已知运维坑（OLD `.so` 残留、并行 JVM 见 `hook-framework-classic-problems.md` 8.3） |
| 跨线程上下文 | `ContextPropagatorRegistry` + executor 织入 + `Taint.wrap` | **虚拟线程专项仍是零数据**（`hook-framework-classic-problems.md` 6.2；`ContextExecutor.startVirtualThread` 有 API，但没有百万虚拟线程下的 metaspace/ThreadLocal 测量） |
| 协程（Kotlin） | `kotlin` 插件只计时 `CoroutineDispatcher.dispatch`/`Flow.collect` | **依赖注入/ThreadLocal 型上下文在协程 seam 上不传播**（`suspend` 函数恢复点没有 hook；`Taint` 在协程里会断）——这是 Kotlin/Reactor 产品的真实缺口 |
| Reactor / RxJava | `reactor`/`rxjava` 插件存在 | 同上：`onNext` 链路有 hook，但 `ThreadLocal` 上下文跨 `publishOn` 不自动传播（协议层面需要 `contextualize`，底座未提供） |

### 2.3 运行期/诊断面

| 能力 | 现状 | 缺口 |
|---|---|---|
| 单个定义的"织入哪些类 / 命中几次" | `InterceptorHolder` 有 per-definition 计数（`HookTelemetry`） | **只有全局 `topHooks`**；没有"这条定义匹配 0 个类"的显式告警，`docs/hook-framework-classic-problems.md` 3.1 提过一次仍未落地（本次实测的 `args` 缺陷正是这类缺陷带来的产品级后果） |
| 切点预演（dry-run） | **没有** | 我本来准备实现一个"不加载类、扫 jar 判匹配"的工具，但 `SelfWeavePlanner` 只有 package-private 的 `computePlans`/`plansFor` 入口，扫描器需要复制它的 900 行逻辑或读私有方法；**建议底座自己开一个 `PluginContext.previewPointcut(表达式, ClassLoader)` / `/pointcuts/preview` 端点**（纯 API 层 `PointcutExpression.toPointcut().matches(header)` 已能判名字/头/方法表，但 `getInterceptorsForClass` 会因 ANY 类匹配在 boot 类上误判——见 4.3） |
| 织入失败上报 | `SelfTransformer.FailureListener` + `WeaverTransformer` 安装期重扫 | 只上报"失败"，不上报"定义零命中" |
| 配置死键 | `alertRules` 只在 `YamlConfigLoader.AGENT_KEYS` 里，core 不读；`samplingThreshold` 实际有消费（已确认） | `alertRules` 是死键 |
| 管理端点鉴权 | health/prometheus/diagnostics 已接 `endpointAuthToken`（与 12-02 评估相比已修好） | 无 |
| AI 控制面 | `HookPrompt` 只允许 6 个动作，`HookRuleApplier` 用 `InterceptorDefinition` 落地 | **AI 无法创建 `instruction probe`/`sink sensor`/`fieldAccess` 规则**，也无法表达"条件 hook"——所谓"让 AI 写 Hook"目前只能写最简单的 before/after |

### 2.4 晚加载类（定义路径）的边界，逐条复核后仍成立

- `bySuperClass`/`byInterface`：读 class file 头即可判定（已修，`LateLoadedInterfaceMatcherWeavingTest`）。
- `ANNOTATION`：头里没有注解，**仍要等一次 `retransform`**；`SelfWeavePlanner` 的注释明确记录。
- `SIGNATURE`：定义路径**故意不织**（`emitPlans` 末尾注释），只走 retransform。
- `CATCH`/`FIELD`：定义路径走 wildcard plan（含构造器跳过）——本次 `args` 修复沿用了同一
  形状；`CATCH` 在**已加载类**上会被 `retransform` 补织，但**定义后从未重织的类**（如
  测试里用独立 `URLClassLoader` 初次定义、且无人调用 `retransform`）只有 wildcard 那一条。
- **计数/行为不一致的根因**：`SelfWeavePlanner.planCache` 以 `internalName` 为键，**不区分类加载器**；
  同名类被两个加载器定义时（多产品隔离场景），后定义的类会命中前一个类的缓存计划。
  `docs/hook-framework-classic-problems.md` 1.6 记录的是 `WOVEN_CLASSES`，**这里是同一个
  设计张力在第一层（planCache）的第二次实例**，建议一起改成 `(loader, name)` 键。

## 3. 本次修复（含回滚验证）

| # | 缺陷 | 现象 | 修复 | 回归测试（去掉修复必红） |
|---|---|---|---|---|
| 1 | `args(T)`/`target(T)`/`this(T)` 单用不织入 | 定义路径不产出计划；`execution(...) && args(...)` 的 AND 组合里第二个操作数**方法匹配器恒 false**（`args()` 在 `toPointcut` 里是 `MethodMatcher.any()`，但 `matches(...)` 路径会走 `MethodMatcher` 的默认分支） | `PointcutExpression.toPointcut` 让运行期设计符与 `cflow` 一致（ANY+ANY）；`SelfWeavePlanner` 新增 `hasRuntimeConditionOnly()` 为纯运行期定义产出 wildcard 计划 | `RuntimeOnlyPointcutWeavingTest` |
| 2 | `args(int)`（原语类型名）永不匹配 | `Class.forName("int")` 抛异常，回退成 `value.getClass().getName().equals("int")`，而装箱值是 `java.lang.Integer` | `PointcutExpression.matchArgSequence` 新增原语→包装类映射（`ARGUMENT_PRIMITIVES`） | 同上 |
| 3 | **去重帧泄漏**：同一线程第二次起静默不触发 | `enterOutOfLineDeduped` 压入帧后，若 `enterWithView` 返回 `NOTHING`（只有 before 回调 / 无退出回调 / MDC 无写入），`exitOutOfLine` 早退**不释放帧**；该定义名从此被当成"内层调用"，永久跳过 | `enterOutOfLine` 对 `NOTHING` 立即 `exitCallDepth()` | `CallFrameReleaseTest`（回滚后 `expected: 2 but was: 1`） |

另外扩展了 `ClassFileMetadata`：新增 `fieldsOf`、`superTypesOf`、`isSubtypeOf`、参数注解读取（`appendAt`），
为未来的"切点预演 / 规则扫描"提供不加载类的判定原语。
（`Byte Buddy` 引擎路径下的 `@args` 运行期行为另有一处不对称，本次未动，见 4.3。）

全量验证：`weaver-girl-api` + `weaver-girl-weave` + `weaver-girl-core` 共 **1620 tests**，0 失败（5 skipped）。

## 4. 未修但已确认的缺口（按"会不会伤到产品"排序）

1. **虚拟线程专项评估**（零数据；`hook-framework-classic-problems.md` 6.2 仍是最大结构性欠账）。
2. **`if()` 语言与"未知条件当 true"**：写错的 `if` 会静默放大到全量调用；本审查认为应改为
   "解析不了就拒绝 + WARN"，但这会破坏已发布的宽松语义，需要产品侧确认。
3. **`planCache` 以 `internalName` 为键**（2.4）：多产品隔离下同名类共享计划；与
   `WOVEN_CLASSES` 的同名问题（1.6）应一并改 `(loader, name)` 键。
4. **"定义零命中"告警**：`InterceptorMetrics` 已有按定义计数，缺一条"N 秒后命中 0 → WARN + 指标"。
5. **协程/响应式 seam 上的上下文传播**：Kotlin coroutine、Reactor `publishOn` 需要各自的
   context 协议（`contextualize`/`ThreadLocal` 搬运），底座只给了 `ContextExecutor` 这类"入口包装"。
6. **`alertRules` 死键**；`CompletableFuture` bootstrap 工厂织入仍是空壳插件。
7. **AI 控制面表达能力**（2.3）：只覆盖 6 个动作，无法生成 probe/sensor/条件 hook。

## 5. 与 SKILLS 仓库（第二个问题）的关系

本次审查的**核心事实**是：底座现在缺的不是"能力清单"，而是**"AI 写 hook 的闭环"**。

| 环节 | 现状 | 对 SKILLS 仓库的输入 |
|---|---|---|
| 写 hook（选切点/选 advice 形态/选事件族） | 文档齐全（`plugin-developer-guide.md`、模板 `docs/`、`pointcut-capability-matrix.md`），但**语义边界分散在 6 份文档 + 若干个坑清单里** | SKILL 必须把这些"陷阱表"固化：`args` 单用、`if` 未知当 true、`get/set` 是访问器、`.*` 匹配构造器、晚加载类只到 retransform |
| 验证 hook | 只有"跑测试"这一种；**没有 dry-run** | SKILL 的"验证步骤"只能退化为 `PluginTestHarness` 模板 + 手动 `-javaagent` 跑 |
| 交付 hook | 模板仓库 + registry | 模板的 39 tests 已是最好的"AI 可读参考" |

结论：**需要一个专门仓库**，但定位应是 **"AI 可执行的 Hook 编写规范 + 可运行样板 + 切点预演工具"**，
而不是再造一份文档副本。其中"切点预演"要么放在底座（推荐，见 2.3 的 `previewPointcut`），
要么放在 SKILLS 仓库里用 `ClassFileMetadata` + `PointcutExpression` 的公开面单独实现。
详见同目录下的 [`hook-skills-repository-proposal.md`](hook-skills-repository-proposal.md)（与本文一并提交；
第一版仓库 `weaver-girl-skills` 已落地，含可运行的切点预演工具）。
