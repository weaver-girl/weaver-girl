# weaver-girl-weave：Hook 底座引擎

这是整个切面框架的**核心**。所有插件、所有 advice、所有 trace/MDC/指标能力，最终都落在这个
模块生成的字节码上。它不依赖 Byte Buddy，直接读写 ASM。

## 为什么独立成模块

早期这个能力是散在引擎里的 `MethodWeaver` + 一堆 advice 类，和业务引擎（注册表、插件加载、
配置）混在一个模块里。结果是：

- 没人能说清"切面底座本身"是哪一块代码；
- 任何对织入的改动都会牵连业务模块的依赖图；
- 织入层的坑（下面每一条）没有地方记录，反复踩。

现在它是 `weaver-girl-weave`，只依赖 `org.ow2.asm:asm` 和 `slf4j-api`。业务引擎依赖它，而不是反过来。

## 模块边界

```
weaver-girl-weave          引擎：改写字节码、插入 hook 调用、决定哪个方法被织
    ↑
weaver-girl-core           业务：拦截器注册表、插件加载、配置、trace 上下文
    ↑
weaver-girl-agent          进程入口：classloader 隔离、config 装载
```

`weave` 不认识"拦截器"、"切点"、"插件"。它只知道三件事：**这个方法的什么位置插入什么调用**。
这个边界是刻意的：引擎的每次改动都可以只用本模块的测试验证，不用起整个 agent。

## 生成的字节码形状

```java
// 原方法
long work(long v) { ... return x; }

// 织入后
long work(long v) {
    try {
        hookEnter();                    // visitCode 处，方法体第一条
        ... 原方法体 ...
        long tmp = x; hookExit(); return tmp;   // 每个 RETURN 处
    } catch (Throwable t) {
        hookThrowable(t);               // 记录后原样抛出
        throw t;
    }
}
```

## 踩过的坑（每条都对应一个测试）

### 1. enter 必须插在 `visitCode`，不能懒插在第一条指令

第一版在"遇到第一条真正的指令时"插入 enter。看起来等价，实际**不等价**：一条指令可能已经在
`if` 分支里（条件已被消费），于是 hook 只落在一条路径上。

实测症状：一个有两个返回路径的方法被调用两次，`hookEnter` 只执行了 **1 次**。对应
`MethodWeaverTest.everyReturnPathOfABranchingMethodRunsTheExitHook`。

### 2. 返回值必须先出栈

`RETURN` 指令到达时返回值已经在操作数栈上。直接插入无参 `invokestatic` 会往已占用的栈上压，
验证器报 `Operand stack underflow`。必须先 `store` 到新局部变量、调用、再 `load`。
每种返回类型对应不同的 store/load 指令（ISTORE/LSTORE/FSTORE/DSTORE/ASTORE）。

### 3. catch handler 必须重新加载 Throwable

异常处理器入口栈上有 Throwable。若 hook 消费了它，后面的 `ATHROW` 就无值可抛。正确顺序是
`store → load → 调用 hook → 再 load → athrow`。

### 4. 栈帧重算不能加载被织入的类

`ClassWriter.COMPUTE_FRAMES` 默认会尝试解析类的继承层次来计算公共父类。织入时这些类可能
还没加载、或加载会触发初始化。

**初版**覆写 `getCommonSuperClass` 恒返回 `java/lang/Object`，理由是"粗但永远合法"。这个理由
错了一半：只有当两个类型**确实无关**时 `Object` 才是它们的最小公共父类；当它们**有关**（一个
`Throwable` 和它的子类、一个 `String` 和它的 `CharSequence` 接口），汇成 `Object` 会让后续
对窄类型方法的 `invoke` 触发 `Bad type on operand stack`——正是 H2 的 `DbException.<clinit>`
在 `CallSiteSensor` 织入后报的 `VerifyError`。

现在统一走 `ClassFileMetadata.commonSuperType`：从 class 文件头（loader 解析 `.class`，绝不
`Class.forName`）读继承链，得到精确的公共父类；读不到的类才回退 `Object`（永远合法）。所有
`*Weaver`（26 个）的 `getCommonSuperClass` 都指向它，`ClassFileMetadataTest` 钉住了"相关类型
保持窄、无关类型回退 Object"。

### 5. 绝不能改写 JDK 和自身

`SelfTransformer.mustNotRewrite` 是一道硬闸：`java/`、`javax/`、`jdk/`、`sun/`、
以及 `com/github/cc11001100/weavergirl/` 自身包全部拒绝。改写 `java.lang` 或框架自身会导致
递归、类加载失败或 JVM 崩溃。对应 `SelfTransformerTest.theFrameworkAndJdkAreNeverRewritten`。

**注意**：因为自身包被拒绝，测试必须用框架包之外的类（`src/test/java/appfixture/`）来验证
真实织入路径，否则 transformer 直接返回 null。

### 6. transformer 不能抛异常

`ClassFileTransformer` 抛出的异常会被 JVM 当作该类加载的致命错误。引擎里所有路径都 `catch Throwable`
并返回 `null`（= 未修改），宁可这一个类没织上，也不能让应用的类加载失败。
对应 `SelfTransformerTest.aTransformerThatFailsAnswersNullInsteadOfThrowing`。

### 7. plan 必须索引，不能每个方法扫全表

每织一个类就遍历全部 plan，在几千个切点下退化成 O(方法数 × 切点数)。改为构造时按方法名建索引
（外加"任意方法名"的 plan 单列）：41 个 plan 织一个类 **108µs → 80µs**。
这与早期 `getInterceptorsForClass` 全表扫描是同一类问题。

## 与 ByteBuddy 的对比（为什么自研）

ByteBuddy 把 advice **内联**进被织入方法。HotSpot 在内联调用者超预算后停止优化：实测整段
advice 内联后目标方法膨胀到 1495 字节，其中 `InterceptorDefinition.getName()` 这类平凡 getter
**反而不再被内联**——字节码里出现 13 次真实调用。

自研引擎生成的目标方法只有 **56 字节**，hook 逻辑留在独立方法里由 JIT 正常编译。

| 形态 | 每次调用 | 织入后方法字节码 |
|---|---:|---:|
| ByteBuddy 全内联 + 完整功能 | ~60 ns | 1495 字节 |
| **自研引擎 + 同一完整功能** | **~25–32 ns** | **56 字节** |
| 自研引擎空脚手架 | +0.5 ns | — |

## 用法

```java
SelfTransformer transformer = new SelfTransformer(
    (internalName, loader) -> {
      // 决定这个类要织哪些方法；返回 null 表示不织
      return List.of(MethodWeaver.Plan.forMethod("process", HookOwner.class));
    },
    instrumentation);
transformer.install();
transformer.retransform(new Class<?>[]{ Target.class });
```

或被 AgentBuilder 之外的任意 `ClassFileTransformer` 宿主直接使用。

## 尚未完成

`weaver-girl-core` 的 `WeaverTransformer` 仍在用 `AgentBuilder`。要接管它，需要把 6 种 advice
形态（method / constructor / field / catch / static-init / argument-rewrite）逐个迁到本引擎：
`MethodWeaver` 已覆盖普通方法，其余五种各有不同的方法体形态（构造器无返回值、`<clinit>` 无参数、
field advice 在 getter/setter 上、catch advice 本身就在 handler 里）。

## 织入模式（Mode）

不同的方法形态有不同的 JVM 约束，所以 plan 带一个 mode：

| Mode | 生成内容 | 用于 |
|---|---|---|
| `STANDARD` | enter + 每个 RETURN 的 exit + try/catch 调 throwable hook | 普通方法 |
| `NO_THROWABLE` | enter + 每个 RETURN 的 exit，**无 try/catch** | 构造器、`<clinit>` |
| `ENTER_ONLY` | 只有 enter | 只观测调用的 hook |
| `EXIT_ONLY` | 只有 exit（返回/异常） | 只观测结果的 hook |

`NO_THROWABLE` 存在的原因是 JVM 的硬约束：`<init>` 的 `super()` 调用不能放进 try 块内；
`<clinit>` 抛出的是 `ExceptionInInitializerError`，既不可跳过也不可恢复。早期用 ByteBuddy 时
这两点表现为 `.make()` 抛 `IllegalStateException` 后**整次织入被静默丢弃**——那是另一种形态的失败。

对应测试：`aConstructorIsWovenWithoutATryCatch`、`aClassInitializerIsWovenWithoutATryCatchOrBeingSkippable`、
`anEnterOnlyPlanEmitsTheEnterCallAndNoExitCall`。

### `FIELD_ACCESSOR`
读/写拦截：enter 钩子收到可写的 `Object[]`（写值可替换），exit 钩子收到返回值并可替换（读值可替换）。
getter 无参数只走 exit，setter 无返回值只走 enter，同一个模式覆盖访问器对。

### `REWRITE_ARGUMENTS`
钩子收到全部参数的 `Object[]`，改写后**写回参数槽位**再执行方法体。按参数类型逐个 box/unbox
（long/double 占两槽、引用类型直接 cast），混合宽度参数的槽位算术有测试覆盖。

### `CATCH`
异常出口协议：钩子收到 Throwable，返回 `null` 则吞掉异常、方法返回默认值（void/int/long/float/
double/引用各有对应返回指令），返回一个 Throwable 则用它替换原异常。

**注意**：CATCH 模式不生成 enter/exit 调用——它只观测异常出口。早期版本误插了 enter，测试
（`catchModeCanReplaceTheThrownException`）抓出。

### 六种形态与 ByteBuddy advice 的对应

| Mode | 原 advice | 状态 |
|---|---|---|
| `STANDARD` | `InterceptAdvice` | ✅ |
| `NO_THROWABLE` | `ConstructorAdvice` / `StaticInitAdvice` | ✅ |
| `REWRITE_ARGUMENTS` | `AsyncArgumentAdvice` | ✅ |
| `CATCH` | `CatchAdvice` | ✅ |
| `FIELD_ACCESSOR` | `FieldAdvice` | ✅ |
| `ENTER_ONLY` / `EXIT_ONLY` | — | ✅ 补充 |

## 生产接管（`SelfWeavePlanner` + `SelfWeaveHooks`）

引擎接进 `WeaverTransformer`：planner 把切点译成计划，hooks 是引擎生成的调用落点。

**当前状态：默认开启。** `-Dweavergirl.weave.engine=agent` 可回退到旧的 AgentBuilder 链。

两条路径的测试都是 **1521/1521 全绿**。引擎接管后的收益是实测的：织入后的目标方法 56 字节
（AgentBuilder 内联版 1495 字节），一次命中调用的成本从 ~60 ns 降到 ~25–32 ns。

### 接管后暴露并修掉的织入缺陷（每条都有测试或探针验证）

| # | 缺陷 | 后果 |
|---|---|---|
| 1 | try 范围从 `visitCode` 开始（在 enter 调用之前） | handler 的帧继承了一个还没有 carry 的 locals 表，`VerifyError` |
| 2 | 引擎局部变量按「参数占用」分配 | 撞上方法自己的宽局部变量（一个 long 占两格），`Bad local variable type` |
| 3 | 构造器在 `visitCode` 发 enter（`this` 尚未初始化） | 构造器织入 `VerifyError` |
| 4 | CARRY 的异常出口没有跑 exit 回调 | `@Synchronized` 的 `ReentrantLock` 永不释放，方法失去串行化 |
| 5 | 引擎生成的 hook 名与 holder 的实际方法名不一致 | 首次织入时 `NoSuchMethodError` |
| 6 | 在 transformer 里 `Class.forName` 目标类 | 触发不该发生的类初始化，snakeyaml 等库初始化失败 |
| 7 | 通配 matcher 选中测试框架/接口 | `loader 'app' attempted duplicate interface definition`，surefire 崩溃 |

修复后：`weaver-girl-weave` 22 项测试全绿；core 在默认路径下 1521 项全绿；引擎路径的剩余差距
集中在 class matcher 的反射形态与签名匹配（见上表「默认关闭」一段）。

### 定义路径的方法表（R1：`byNamePattern` / 签名 / 注解也织入"晚加载"类）

`SelfTransformer` 在定义路径只把类文件头（super/interface）交给 planner，没有方法表。结果：一个
在 install **之后**才加载的类，遇到 `MethodMatcher.byNamePattern("execute.*")` 时 planner 建不出
计划（只有 `byName` 精确名能建），于是方法体从不织入——产品的 `methodPattern` 规则、底座 JDBC
插件的 `execute|executeQuery|...` 全部静默失效，且无日志。

修法：`ClassFileMetadata.methodsOf(internalName, loader)` 从 `.class` **读方法表**（名字、描述符、
访问位、方法注解），不定义类。planner 的 `computePlansFromHeader` 只要至少一个定义需要方法表
（`NAME_PATTERN`/`SIGNATURE`/`ANNOTATION`）就读一次，按真实方法逐个建 plan，而不是整类通配。
`MethodMatcher.matchesSignature(name, String[])` 让签名匹配也能在定义路径上按名字比较（不加载
参数类型）。`LateLoadedNamePatternWeavingTest` 钉住：晚加载类的两个 `work.*` 方法有 hook，
`idle()` 字节不变。

同一轮还有一个**更隐蔽**的根因：`LiteralEdges`（`byNamePattern` 的快速预筛）把
`execute|executeQuery|...` 的"公共前缀/后缀"算成了整串，于是每个真正的名字都被 `startsWith`
误拒。修法是按顶层 `|` 拆分支、逐分支取字面量边、再取交集；量词（`*`/`?`/`+`）按语义处理。
`MethodMatcherTest.theLiteralEdgeFilterNeverRejectsANameTheRegexAccepts` 用 46×57 的交叉表钉住
"预筛绝不改变正则结论"。这一条同时修好了 `JdbcPluginTest` 与 H2 真实驱动上的 SQL 汇。

### 引擎路径的第二轮（76 → 29 项失败）

| 修复 | 影响 |
|---|---|
| 用 `matchForClass(className, clazz)` 而不是只用名字 | byInterface/bySuperClass/byAnnotation 的切点能找到目标类（Field class matcher 5 项转绿） |
| 构造器在 `super()` 之后才发 enter（`visitMethodInsn` 收尾） | 构造器不再 `VerifyError`，`before()`/`after()` 都能跑（ConstructorHook 5 项转绿） |
| `constructorExit` 接收类名 | `after()` 能看到构造完成的实例 |
| 异常出口跑完整 exit 回调（`methodThrowable` → `exitOutOfLine`） | `onException` 真正触发（AgentIntegration 8 项转绿） |
| SIGNATURE 不按方法名建 plan | 重载方法不再互相误织（SignatureMatching 4 项转绿） |

仍在默认关闭状态。剩余 29 项集中在：**`skipMethod()`（`@CacheResult`/`@DenyAll` 需要跳过方法体）** 尚未实现——
引擎当前只有 enter/exit，没有 ByteBuddy `skipOn` 的等价物。这是最后一块较大的能力。

### `skipOn` 的引擎等价物

ByteBuddy 用 `@Advice.OnMethodEnter(skipOn = MethodInvocation.class)` 表达"钩子决定跳过方法体"。引擎没有注解，改为**让 holder 自己分类 enter 的返回值**：

```java
hookSkipCheck(Object carried) -> boolean
```

引擎在 enter 之后插入：`if (hookSkipCheck(carry)) goto skipTail`。`skipTail` 位于 `tryEnd` **之后**（守卫范围外），执行 exit 协议后返回钩子给的值或类型默认值。

**为什么不能简单地判 null**：正常的 enter 返回 `EnterState`（每次调用都非 null），判 null 会把**所有调用**都跳过——这是实现过程中真实踩到的坑，`AgentIntegrationTest` 的 8 项一起变红，原因是返回值全变成 null。

**为什么 skip 尾块必须在 try 外**：尾块若落在守卫范围内，handler 会捕获它自己发出的 exit 调用。

两个测试钉住语义：`aSkipSignalJumpsPastTheBodyAndReturnsTheHooksValue`（body 副作用计数为 0）、`aFalseSkipCheckLetsTheBodyRunNormally`。

### 重载与构造器的精确匹配（76 → 15 项失败）

| 修复 | 根因 |
|---|---|
| plan 携带方法 **descriptor** | 只按方法名建 plan 会选中所有重载（`process(String)` 与 `process(int)` 互相误织） |
| `byConstructor(签名)` 走 loaded 路径 | 构造器不在 `getDeclaredMethods()` 里，签名 matcher 会静默匹配不到；改遍历 `getDeclaredConstructors()` |
| 构造器的 `matchRuntime` 传参数类型 | 传 null 时无参构造器也匹配 `byConstructor(String,int)` |
| `constructorExit` 接受 `EnterState` | 之前只认 `MethodInvocation`，而 `methodEnter` 返回的是 `EnterState`，`after()` 从不执行 |

core 在引擎路径下从 76 项失败降到 15 项；默认路径 1521 项全绿。

### 多实例生命周期（15 → 12 项）

两个泄漏让越来越多次 `bootstrap` 叠加 transformer：

| 缺陷 | 后果 | 修复 |
|---|---|---|
| `WeaverGirl.shutdown()` 从不调 `unweave()` | transformer 永不移除；第二次 bootstrap 后每次调用命中两次 hook（实测 2 次 invoke → 4 次命中） | `shutdown` 里 unweave |
| `reinstallAndRetransform` 只 reset ByteBuddy 链 | 引擎的 `selfTransformer` 留着，`install` 又装一个 → 同一方法被两个 transformer 各织一次 | 先 `engine.uninstall()` 再 install |

探针记录了 transform 实例 id：修复前同一类被 **两个不同 tx** 各织一次，修复后每轮只有一个。

### 同一方法上的多种协议

`@RewriteArg("greet")` 和 `@Before("greet")` 会为同一个方法产生**两个 plan**。引擎原先只取第一个，
另一个的钩子被静默丢弃。

`Plan` 现在可以携带一个 `then` 组合计划：rewrite 协议先执行（改写入参），随后组合计划的
enter/exit/throwable 钩子拿到**改写后的参数**。`SelfWeavePlanner.composeSameMethodPlans` 负责折叠
同一方法的计划——rewrite 必须排在链首。

### 异常出口的返回值（12 → 10 项）

`methodThrowable` 之前是 `void`：它跑完 onException 链后，引擎**无条件 `ATHROW` 原来的 Throwable**。于是
`@RetryOnException` 无法把"第 3 次尝试的失败"传给调用方（调用方看到的总是第 1 次的异常），
`@SuppressException` 也无法抑制。

改为 `Throwable methodThrowable(...)`：引擎把返回值存回 throwable 槽，非 null 则抛它、null 则以类型
默认值正常返回。修好后 Retry 的 3 项里 2 项转绿。

### 失败注入与织入计数

`SelfTransformer` 现在用**实际写入的类**计数，而不是"提交了多少个"：一个 transform 失败的类保持原字节，
把它算作已织入会让调用方以为发生了它并不知道的变化。

失败注入只对**命名真实**的类名计数；它另接受一张"按内部名注入失败"的表，让隔离性测试能在引擎路径下
复现"一个类失败、兄弟类照常织入"。

### suppress 的值通道与 `<clinit>` 模式（10 → 8 项）

| 修复 | 说明 |
|---|---|
| `hookSuppressedValue()` | 抑制时链上存的值（retry 成功的结果、`@FallbackValue` 的静态值）通过一个线程槽回传，handler 读一次并清空，null 则用类型默认值 |
| `STATIC_INIT` 映射到 `NO_THROWABLE` | `<clinit>` 不能被 try/catch 包裹也没有 receiver；此前错误地映射到 CARRY，导致 `duplicate class definition` |

顺带修了 `retransform` 的计数：只统计 `WOVEN_CLASSES` 里存在的类，失败类不再被算作已织入。

### 组合协议后的帧对称性（8 → 4 项）

`visitMaxs` 曾用**原始 plan** 判断是否需要 handler，而 `enterOnce` 已经切换到 `active()`（组合后的协议）。
两者不一致时，`tryStart` 被标记但 `visitTryCatchBlock` 没注册，ASM 的帧计算在这个无入边的 label 上
`NullPointerException: dstFrame is null`，整次织入被丢弃。

改为全部用 `active()`：handler、skip 尾块、catch 处理都从同一个协议决策。
`RewriteArgWeavingIntegrationTest` 从失败转为 **2/2 全绿**。

另修两处安装层面的问题：

- `install()` 现在会先卸载上一个已注册的引擎实例（同一 JVM 上重装常见于测试与热部署），
  否则两个 transformer 会重写同一个类并触发 `duplicate class definition`
- `excludedClassPatterns` 总是被复制成可变列表——配置值可能是 `Collections.emptyList()`

引擎路径 8 → **4 项失败**。

### execution 表达式的返回类型约束（4 → 3 项）

`execution(String Foo.bar(..))` 除名字与参数外还约束**返回类型**。planner 只按方法名与签名匹配，
于是 int 返回值的同名方法也被织入（测试里表现为 1 → 2 次命中）。

`matchesDeclaredReturnType` 读取 pointcut 表达式声明的返回类型（支持 `*` 通配），不匹配就不建 plan。

### exit 阶段也能"抛出"（3 → 2 项）

正常返回路径的 exit 只读钩子答案的 `[1]`（返回值），忽略了 `[0]`（throwable）。但 `@Timeout` 正是在
**没有抛异常的调用**上设 throwable 来阻止调用方看到超时的旧返回值。

现在正常 exit 先检查 `[0]`：非 null 则抛出，否则按原路径返回。`TimeoutRealWeavingTest` 转绿。

## Introduction（mixin）：给类加接口并委托

ByteBuddy 的 `define`/`implement` 能力对应 `IntroductionWeaver`：把接口加进目标类的接口表，并为该接口声明的
每个方法生成一个转发体。

```java
byte[] introduced = IntroductionWeaver.introduce(classFile, List.of(new Plan(Greeter.class)));
```

生成的方法体统一是：

```
intercept(this, interfaceName, methodName, descriptor, args) -> Object
```

运行时 `IntroductionDelegate` 按实例从 `IntroductionStore` 取委托对象并反射调用——这条路径与
`Transformer` 的已有 advice 链共用同一个 store，所以两种模式可以混用。

三条约束，每条都有测试：

| 约束 | 原因 |
|---|---|
| 只作用于**定义期** | JVM 的类型层次在定义时固定，已加载类不能加接口 |
| 类已有的同名方法**不覆盖** | 该实现本就满足接口，委托会遮蔽它 |
| 二次执行**幂等** | 接口已在表中就不再重复加 |

接口和抽象类直接跳过：前者无法通过委托实现另一个接口，后者没有方法体。

引擎路径现在同时接管 interceptor 织入和 introduction，`-Dweavergirl.weave.engine=agent` 仍是逃生口。

## 字段指令级织入（`getfield` / `putfield`）

方法 advice 只能看见**方法调用**。一个方法体里直接读写字段（`value = 1`、`return value`）不经过任何方法，
只能改写那条指令本身——这正是 ByteBuddy 的 member substitution 做的事，现在是 `FieldAccessWeaver`：

```java
FieldAccessWeaver.weave(classFile, List.of(
    new Plan(FieldHost.class, "value", hookOwner, "readHook", "writeHook")));
```

| 指令 | 改写为 |
|---|---|
| `getfield` | `readHook(target) -> 值`，原字段访问被丢弃 |
| `putfield` | `值 = writeHook(target, 值)`，**随后真正的 `putfield` 仍然执行** |
| `getstatic` / `putstatic` | 同上，target 传 `null` |

三个实现细节都是踩出来的，每个都有测试：

1. **`getfield` 的栈要清干净**：`[object]` → 暂存 object → 调 hook → 只留 hook 的返回值。第一版用 `DUP/SWAP/POP` 把 int 和 object 弄反了，`VerifyError`。
2. **`putfield` 不能丢弃 store**：第一版只调 hook 不写字段，字段始终是 0。正确做法是把 store 指令留在 hook 之后，值的来源换成 hook 的返回值。
3. **hook 消费 receiver 后要重放**：`putfield` 需要 `[receiver, value]`，而 hook 把两个都吃了、只吐一个值，所以要按类型重新压入 receiver（静态字段压 `null`）。

引擎测试 24 → 28 项，core 1525 项全绿。

## 方法体替换（`FixedValue` / `FieldAccessor` 的引擎版）

`BodySubstitution` 把方法体整体换成几种固定实现，对应 ByteBuddy 的实现型 API：

| 工厂方法 | 生成的 body |
|---|---|
| `returning(name, value)` | 返回常量（含 int→long 的宽度转换） |
| `returningDefault(name)` | 返回类型默认值（null / 0 / false） |
| `returningThis(name)` | 返回 `this` |
| `noOp(name)` | 空 body |
| `readingField(name, field)` | `return this.field` |
| `writingField(name, field)` | `this.field = arg0` |

**一个必须注意的 ASM 约束**：`visitMethod` 返回 `null` 不等于"丢弃方法体"——`ClassWriter` 已经登记了
这个方法的头，返回 null 会留下**没有 Code 属性**的方法，JVM 报
`ClassFormatError: Absent Code attribute`。正确做法是返回一个**吞掉原 body 的 visitor**，
再在 `visitEnd` 里把替换后的 body 写进同一个 writer 句柄。

引擎测试 28 → 33 项。

## 新增成员（`defineField` / `defineMethod` 的引擎版）

`MemberAddition` 给类加字段或方法：

```java
MemberAddition.add(classFile,
    List.of(new FieldPlan("added", String.class, /*isStatic=*/true, "initial")),
    List.of(new MethodPlan("answer", int.class, null, /*isStatic=*/true, 42)));
```

两条边界（都是 JVM/class-file 层面的硬约束，不是实现取舍）：

| 边界 | 原因 |
|---|---|
| 只能作用于**定义期** | 类加载后形状固定，retransform 加不了成员 |
| 只有**静态**字段能带初值 | `ConstantValue` 属性只对静态字段生效；实例字段的初值要改构造器，是另一类侵入性大得多的改写 |

类已有的同名成员不覆盖——重新定义是语义变更而非新增。

### 类级依赖扫描（`ClassDependencyWeaver`）

前 18 个 weaver 都是"插入 hook、运行期上报"；这一个不同：它**不织入任何东西**，只在类定义/重转换
时读一遍 class file，把引用的类报出去，字节原样返回。原因有两个——类级依赖没有哪条指令可挂
hook，而加一个合成初始化器会在 retransform 期改变类形状，JVM 不允许。

上报形式覆盖 class header（父类/接口）、字段与方法描述符、`new`/`checkcast`/`instanceof`、
字段与调用 owner、`ldc` 的类/方法句柄常量、`invokedynamic` 的 bootstrap 与参数、catch 类型
（throws 子句与异常表）、多维数组描述符。数组解到元素类型（`[Ljava/lang/String;` 报
`java/lang/String`，基本类型数组不报），内部名保持 slash 形式。这是"哪些类能到达
`java.lang.Runtime`"这类可达性分析的原语，且**不用加载任何应用类**。

### toString 作为 sink 切点

`toString` 是 JVM 里最常被调用的方法，也是载荷离开应用的常见途径（日志、错误消息、模板输出）。
把它声明成 sink 不需要新 API：`SinkSite` 的方法名写 `"toString"`、目标用 `Target.receiver()`
即可——`this` 就是被渲染的对象。

代价与风险各一条：

- **热路径不分配**。`Taint.isTainted` 只用一次 `IdentityHashMap` 探测（不构造合并后的切片
  列表），实测 75 → 9 ns；`Taint.tag` 先做一次字符预扫描，非数字值不做 `toString`/`parseLong`
  ，同一 `(值, 源)` 只记一段切片，实测 818 → 26 ns。
- **每个请求每条流只报一次**：`TaintBridge` 按 `(值身份, 源, sink 类型)` 去重，且去重检查发生在
  **渲染之前**。这是 `toString` 作为切点的关键优化——实测一个污点对象在循环里渲染 20 万次：

  | | 修复前 | 修复后 |
  |---|---|---|
  | 每次渲染 | 4030 ns | 300 ns |
  | finding 数 | 200000 | 1 |

  没有这一步，日志里打印一个污点对象就会灌满报告管道并拖垮请求。
- **每次调用固定成本**只有一次 `TaintBridge.tryEnter()`（无 taint scope 时立刻返回）；值没被污染时
  不做任何渲染或切片遍历。
- **递归**：`Taint.sink` 会把值 `String.valueOf`，这会调对象自己的 `toString`，如果它也是 sink，
  就会无限递归（实测无防护时 1269 次后栈溢出）。`TaintBridge` 用独立的渲染深度计数器挡住：
  渲染过程中再次进入的 emit 直接不报告，外层照常报。

### 方法体内 sink 探测（`SinkSensorWeaver`）

IAST 的汇点在**方法体之内**：响应写入器落盘、URL 连接、模板求值——调用方钩子只能包在方法外，拿不到
"方法体跑之前把第 N 个实参交给污点引擎"。产品往往为此手写一个 `ClassFileTransformer`。

`SinkSensorWeaver` 把它做到底座原生能力：按声明在方法入口把第 N 个实参（装箱后）、或返回前把返回值，
交给 `Taint.sink(kind, value)`——与其它所有汇点同一条 finding 管线；织入的字节码只调底座 public 的
`Taint`，绝不调产品类。无分支、返回的 `boolean` 直接丢弃，方法自身控制流与 StackMap 不变，retransform
安全；`<clinit>` 跳过；返回值先存进 `maxLocals` 之后的槽再重新加载（category-2 值不能 `DUP`）。

一个 sink 声明既可以精确到类名，也可以用 `SinkSite.matching(ClassMatcher, ...)` 选一组类——声明在
框架基类上的 sink 因此能像 `bySuperClass` 拦截器一样到达应用的每个子类（真实 Servlet 的形状）。

**RASP 阻断的两种收尾**（适用于产品声明的 `SinkSensor`）：`Taint.setBlockThrows(true)` 时，被拒绝的
sink 抛 `TaintBlockedException`（带 sinkKind），交由应用自己的错误路径渲染 403/500；默认（false）则
返回该类型的零值、请求继续。前者适合"带着空数据成功比报错更危险"的场景（写操作、鉴权判定），后者
适合返回空值无害的查询。

底座内置的 JDK sink（`Runtime.exec` / `ProcessBuilder.start`）走 `blockThrows()` 时是 **`skipOn`
跳过方法**（`exec` 返回 `null`、`start` 返回 `null` 的 `Process`），不抛异常——这是 advice 的
`skipOn` 语义，与产品声明的 sink 不同。需要异常收尾的 JDK sink，用 `CallSiteSensor` 在调用方声明。

给任一目标加 `.rejectingOnHit()` 即变成阻断决策——命中时 finding 照常发出，方法体
不再执行，返回该类型的零值（`void` 直接返回）。干净值正常执行，所以阻断是按污点判定的，不是全拦。
返回值检查处的阻断同样有效。

三个可检查的位置：**参数**（`SinkSite.Target.argument(n)`）、**返回值**
（`Target.returnValue()`）、**接收者本身**（`Target.receiver()`，即 IAST 策略里的 `O` 位置——
一个只处理自身状态的 sink 没有任何参数能命名载荷；静态方法上自动跳过）。

插件侧入口是 `PluginContext#registerSinkSensor(SinkSensor)`（`api.probe.SinkSensor` + `SinkSite`）：

```java
context.registerSinkSensor(new SinkSensor() {
  public boolean wants(String className) { return className.startsWith("com.example."); }
  public List<SinkSite> sites() {
    return List.of(new SinkSite("com.example.Writer", "flush", "xss",
        List.of(SinkSite.Target.argument(0))));
  }
});
```

### 调用点 sink 探测（`CallSiteSinkWeaver`）

`SinkSensorWeaver` 只能检查**底座能织的**方法；产品关心的方法可能在 `java.*`（`Runtime.exec`、
`Statement.execute`）或产品不改的库里，永远织不上。但实参仍在调用方的操作数栈上——该 weaver 在
选中调用点前把实参存槽、按声明位置装箱重建 `Object[]`、调 `Taint.sink(kind, values...)`、再装回
并执行原 `invoke`；callee 的类一行字节码都不碰。

调用点同样支持阻断（`CallSite` 的 `blockOnHit`）：命中时**不执行 callee**，直接给调用方该返回类型的
零值（`void` 继续执行）。这是调用点能阻断的唯一时机——callee 一旦跑了，副作用已经产生。

插件入口 `PluginContext#registerCallSiteSensor(CallSiteSensor)`：声明 callee（owner/name/descriptor）、
要检查的实参位置，以及可选的**返回值检查**（`R` 位置——反序列化结果、`Math.abs` 这类"结果才是载荷"
的调用；`void` 调用自动跳过）。`invokespecial <init>` 跳过（接收者未初始化）。

## 插件层入口：`InstructionProbe`

以上能力原本只存在于引擎内部。`weaver-girl-api` 新增
`com.github.cc11001100.weavergirl.api.probe.InstructionProbe`，插件通过
`PluginContext.registerInstructionProbe(...)` 注册；`WeaverTransformer` 把它映射到对应 weaver，
hook 落在 `InstructionProbeHooks`（按事件类型分入口，签名与 weaver 发出的描述符逐字一致——描述符
不匹配就是首次织入时的 `NoSuchMethodError`）。

```java
context.registerInstructionProbe(new InstructionProbe() {
  public boolean wants(String className) { return className.startsWith("com.example."); }
  public Event[] events() { return new Event[] { Event.ARITHMETIC, Event.CONVERSION }; }
  public void onEvent(Event e, String cls, String method, int opcode, Object a, Object b) { ... }
});
```

三条边界：

- **只织入请求的事件族**：`events()` 返回什么就只装对应 weaver，别的指令族完全不碰。
- **`wants()` 必须窄**：探针是往选中类的每条事件旁插 `invokestatic`，通配类选择器会让热路径为
  每条事件付钱。
- **探针抛异常被吞掉**：与拦截器回调一致，坏探针不能改变应用行为。

1.0.0 接通全部 12 族（各有端到端测试）：`ARITHMETIC`、`CONVERSION`、`BRANCH`、`SWITCH`、
`ALLOCATION`、`ARRAY_ACCESS`、`MONITOR`、`CONSTANT`、`LOCAL`、`CATCH`、`THROW`、`INVOKEDYNAMIC`。
`MONITOR` 只有同步**块**（有 `monitorenter`）；同步**方法**只有 `ACC_SYNCHRONIZED` 标志，需要用
`MonitorWeaver` 的结构改写，且只能在定义期做。

插件还可以注册 `ClassDependencyListener`（`PluginContext#registerClassDependencyListener`）：每个
被转换的类扫描一次，把 `kind:类名` 形式的引用集合交给监听器——这就是类级可达性分析在插件层的
入口，不需要加载类，也不需要执行任何代码。

## 把结构改写接进 transformer

`SelfTransformer` 新增 `ShapeRewriter` 扩展点：在**定义期**（`classBeingRedefined == null`）依次执行，
用于 `MemberAddition`、`FieldAccessWeaver` 这类改变类形状的改写。

- 只跑定义期：已加载类的形状不可改（JVM 约束，不是开关）
- 任一 rewriter 抛异常时，保留已产出的字节并把它作为一个 transform failure 上报——**绝不让一个坏
  rewriter 阻止类加载**
- introduction 也走同一条路径（`IntroductionPlanner` 在它之前执行）

`FieldAccessWeaver` 实际走的是更合适的 `addExtraWeaver`：它只在 `getfield`/`putfield` 旁加一条
`invokestatic`，不改类形状，所以定义期和 retransform 期都生效。接线在
`WeaverTransformer.installFieldAccessRewriter`，**必须在 `retransformNewlyMatching()` 之前注册**——
后者对已加载类只扫一次，之后再加的 extra weaver 会整轮扫不到（这一条踩过）。

静态字段（`getstatic`/`putstatic`）与实例字段走同一对 hook：静态读的 target 传 `null`，静态写
不带接收者——这正是最容易写坏的一条（曾多压一个 `null`，验证器直接报错，实例字段的测试却全绿），
现在有静态字段的用例钉住。

开关是 `-Dweavergirl.weave.fieldAccess=true`（默认关）：它改写选中字段的每一次直接读写，只用
accessor 的部署不该为此付钱。协议与 `FieldAccessHooks` 对齐，hook 收到字段身份
`(target, owner, name, descriptor)`；`byName` 与 `byType` 的字段匹配器能转成计划，`ANNOTATION`
需要字段注解、`GET`/`SET` 需要指令操作码，这两类仍留在 accessor 路径，不做半截改写。

## native 方法插桩

之前在 `visitMethod` 里对 `ACC_NATIVE` 直接跳过——这是能力缺口。`NativeMethodWeaver` 补上了，
用的是 jvm-sandbox 的办法：

```
修改前：  public native long nativeAdd(long a, long b);
修改后：  public long nativeAdd(long a, long b) {
            enter(...);            // hook
            long r = wg$native$nativeAdd(a, b);
            exit();                // hook
            return r;
          }
          private native long wg$native$nativeAdd(long a, long b);   // 原实现
```

**这个能力有明确的边界，必须说清楚**：JVM 靠 `RegisterNatives` 或 `Java_类_方法` 符号约定找 native 实现。
改名后的 `wg$native$xxx` 只有在**库自己按新名字注册**时才找得到实现。

- ✅ 适用：库自己的 native 方法（JNI 符号/注册跟着名字走）
- ❌ 形状改写**不适用：JDK 内建 native 方法**（如 `System.currentTimeMillis`）。它们的实现绑定在 VM
  内部，改名后找不到。但这类 native 由 `weaver-girl-weave-native` 的 **JVMTI 入口替换**层覆盖
  （见下文"native 方法的两条路径"）——不是这个形状改写能做的，也不是"本引擎做不到"的。

`NativeHost` 的 `ordinary` 方法验证了选择性：不是 native 的方法不被改写。

引擎测试 40 → 44 项。

## 行级事件（借鉴 jvm-sandbox 的 `LINE` 事件）

`LineWeaver` 在方法体内**每个源码行**执行时回调一次 hook。这是代码覆盖率、死代码检测、
"到底走了哪个分支"的基础原语，我们之前完全没有。

```java
LineWeaver.weave(classFile, List.of(new Plan("branch", null, hookOwner, "line")));
```

两条设计决定：

| 决定 | 理由 |
|---|---|
| 依赖 `LineNumberTable` | 没有调试信息就没有行号，此时**不产生任何事件**——编造一个假行号会让所有消费者以同样的方式出错 |
| 同一行只报一次（记录 `lastReportedLine`） | 编译器会把一个源码行映射到多个字节码偏移（循环、三元表达式）；逐个偏移上报会让"行事件"失去意义 |

循环体的行会**每次迭代都上报**——这是正确的，因为每次控制真的到达了那一行。

引擎测试 44 → 48 项。

## 调用点事件（`CallWeaver`）

`CallWeaver` 在方法体内**每个被选中的 `invoke*` 指令**两侧插入 before / after 钩子。这是
jvm-sandbox 的 `CALL_BEFORE` / `CALL_RETURN` / `CALL_THROWS` 事件族（源自 Greys），是 RPC/DB
链路追踪的基础。

两种钩子协议：

| Style | 钩子签名 |
|---|---|
| `THIN` | `before(owner, desc)` / `after()` / `throw(t)` |
| `FULL` | `before(owner, name, desc)` / `after(owner, name, desc, elapsedNanos)` / `throw(owner, name, desc, t)` |

`FULL` 是追踪需要的：被调方的精确身份、耗时、真正抛出的异常。返回值和捕获的 Throwable
都先存到方法局部变量之外的空槽，钩子跑完再恢复——否则栈平衡会被破坏。

## 抛点事件（`ThrowWeaver`）

`ThrowWeaver` 在方法体内**每个 `ATHROW`** 之前插入钩子，拿到异常对象和源码行号。这是
jvm-sandbox 的 `THROWS` 事件。

它和 entry/exit 的异常路径**不是一回事**：后者只在异常**离开方法**时触发，所以被方法自己
catch 掉的异常对它是不可见的。`ThrowWeaver` 抓的是每一次 throw，包括被同方法 catch 的。

## 指令级黑科技：纯 ASM 才能看到的点

以下能力都建立在 `SelfTransformer.addExtraWeaver`（指令级扩展点，定义期与 retransform 期都生效）
之上。它们共同的特征是：**没有可 Hook 的方法调用**，信息只存在于一条字节码指令里。

### 常量（`ConstantWeaver`）

`ldc "literal"` → 先调 `hook(owner, method, descriptor, literal) -> String`，再把返回值作为常量继续。
只改写 `String` 常量；`int`/`Class` 等非字符串 LDC 原样保留。

### 类常量（`ClassConstantWeaver`）

`ConstantWeaver` 故意不碰的 `Class` 常量（`Foo.class`、`int[].class`、`MethodType` 常量）由它
只读上报：在原 `ldc` 之前报告方法名与常量的 JVM 描述符（`Ljava/lang/String;`、`[I`、`()V`），
常量照常入栈，调用方拿到的仍是同一个 `Class` 对象。这是"这个方法引用了哪些类"的信号，
反射、注解值、bootstrap 参数都从这里过。

### 方法句柄与动态常量（`DynamicConstantWeaver`）

`ldc` 家族的另外两员：`MethodHandle` 常量和 `ConstantDynamic`（condy，JDK 11+ 的懒常量）。
两者都没有方法调用可 Hook，也不是字符串或 `Class` 常量。该 weaver 在原 `ldc` 之前只读上报：
方法句柄报告目标 owner/name/descriptor 与 reference-kind tag；condy 报告常量自身的
name/descriptor 以及 bootstrap 的 owner/name/参数个数。常量照常解析并入栈。
测试用 ASM 现场生成带 `ldc Handle` 与 `ldc condy` 的类，验证值仍能解析；condy 用例在
JDK 11 以下自动跳过（class-file version 55 是 JVM 约束，不是 weaver 的）。

### 数值常量（`NumericConstantWeaver`）

`iconst_*`/`lconst_*`/`fconst_*`/`dconst_*`/`bipush`/`sipush`/`ldc` 是一条条把字面量压栈的指令，
没有任何调用可 Hook。该 weaver 在原指令之前压一份同样的值、装箱、上报（方法名、JVM opcode、
值），原指令照常执行——只读，不替换。opcode 保留下来是因为同一个值可能有很多编码
（0 是 `iconst_0`，100000 是 `ldc`），只报值会丢掉这个信息。这是"硬编码端口、超时、加密常量"
一类审计的原始信号。

### 算术指令（`ArithmeticWeaver`）

其他 weaver 报的都是"跨过某个边界"的值（字段写、局部变量、数组元素、调用实参）；算术指令才是
值**被算出来**的地方——校验和、哈希、偏移、长度，最终送进 sink 的那个数。操作数和结果都只存在于
操作数栈上，方法钩子和调用点钩子都看不到。

每个被选中的算术指令先照常执行，再把结果上报（方法名、opcode、值）：category-1 的结果（int 族、
float）先存进该站点自己的 scratch 槽、压入 `[method, opcode]` 再 load、装箱、上报、重新 load；
category-2 的结果（long、double）同样用槽——`DUP` 不能复制 wide 值。**每个站点独占一个槽**而不是
共用一个：同一方法里 int 站点与 long 站点共用槽会让验证器把两种局部类型合并，报
`Bad local variable type`（这一条踩过）。`<clinit>` 跳过。

### 数值转换（`ConversionWeaver`）

`i2l`/`l2i`/`d2i`/`i2b`… 是计算静默丢信息的地方：字节数从 `long` 窄化成 `int` 长度、金额经
`double`→`int` 截断、`char` 塞进 `byte`。**源值和结果都上报**（方法名、opcode、源值、转换值）——
光有结果看不出"这次转换到底丢没丢信息"，而源值在指令执行后就没了。源值先存槽（指令会消耗它），
转换后再存结果槽，两个值都按各自类型装箱后一并上报；每个转换站点独占自己的两个槽，不同数值类别
的站点不会共用局部类型。`<clinit>` 跳过。

### 同步块（`MonitorWeaver`）

`monitorenter` 前上报（dup 一份对象给 hook），`monitorexit` 后上报。`ACC_SYNCHRONIZED` 方法没有
`monitorenter` 字节码，可选地把它"解包"成显式 monitor 序列（只在定义期；retransform 不允许改方法
修饰符）。解包后的退出钩子在 monitor 释放**之后**执行——否则钩子在自己持有的锁上重入会死锁，有测试钉住。

### 分配（`AllocationWeaver`）

`new` / `newarray` / `anewarray` / `multianewarray` 之后上报对象、类型、长度。`new` 的上报在指令之前，
因为未初始化的引用不能被传给任何方法——这是验证器的硬约束。

可选的第二个 hook 在构造完成后上报**实例身份**：识别 javac 的 `NEW; DUP; …args…;
INVOKESPECIAL <init>` 形状，`<init>` 返回时把 DUP 留下的那份引用交给 hook——这是不织入被分配类
（比如 JDK 类）时唯一能看到"到底 new 出来的是哪个对象"的位置。嵌套分配按 LIFO 配对
（`new A(new B())` 先报 B 再报 A），同一类型递归构造也不会错配；没有看到 `DUP` 的 `NEW` 不上报，
不会凭空复制调用方没有的值。

### invokedynamic（`IndifiedCallWeaver`）

lambda（`LambdaMetafactory`）、字符串拼接（`StringConcatFactory`，JDK 9+）、record 的
`hashCode/equals/toString` 都走 `invokedynamic`，没有 `invokevirtual` 可 Hook。该 weaver 在每个
调用点链接完成后上报 bootstrap 的 owner/name 与调用点自身的 name/descriptor。有返回值的点先把结果
存到方法局部变量之外的空槽，再上报并恢复。

可选的第二个 hook 逐个上报 bootstrap 参数（`Plan` 的五参构造器）：lambda 的实现方法就在参数里，
而且是一个 `Handle`——调用点钩子只能看到 `LambdaMetafactory`，只有看参数才能知道 lambda 体到底
分派到哪个方法。参数按 kind 分类：`H` 方法句柄（owner/name/descriptor）、`T` 类型
（`Type`/`MethodType` 的描述符）、`S` 字符串、`N` 数值，写进类的常量表上报，运行期零分配。

### 调用点实参（`CallArgsWeaver`）

JDK 方法（`Integer.parseInt`、`Runtime.exec`、`String.length`…）在 `java.*` 里，永远无法被织入，
所以"在方法入口 Hook 它"不可能。但实参就在**调用方的操作数栈**上：该 weaver 把每个实参存进方法
局部变量之外的空槽，按声明类型装箱重建 `Object[]`，上报 owner/name/descriptor 与实参，再把原值
逐个装回、执行原 `invoke`。这是"不改 sink 类也能看见 sink 入参"的原语，也是 JDK sink 上做
调用点污点的基础。内部用 `emitting` 标志防止 wildcard plan 把 hook 调用本身再织一遍（否则递归）。

构造器调用点同样可以上报，但需要 plan 显式点名 `<init>`（wildcard plan 不会突然把每次分配都报
一遍）：`new File(userInput)`、`new ProcessBuilder(command)` 这类 sink 的构造参数因此可见，而
不用织入 JDK 类。接收者在构造完成前是未初始化对象，不能存进局部变量，所以它原样留在栈上，实参
在它上面被 park/上报/装回——"未初始化值压在调用实参下面"是验证器允许的形状，javac 的
`new A(new B())` 就是这么发的。

`invokedynamic` 调用点也按同一协议上报：bootstrap owner 当 callee owner、调用点 name/descriptor
当 callee 名与描述符，上报的是**动态实参**——lambda 的捕获变量、字符串拼接的操作数。这与
`IndifiedCallWeaver` 的 bootstrap 参数上报互补：后者是链接期写死的配方（recipe、实现方法句柄），
前者是运行期的真实值。

### 调用点返回值（`CallReturnWeaver`）

`CallArgsWeaver` 的镜像：JDK 调用返回的值同样只能从调用方的栈上看到。该 weaver 在 `invoke` 之后把
返回值存进方法局部变量之外的空槽，按声明类型装箱上报，再装回原值。`void` 调用上报 `null`。
与 `CallArgsWeaver` 合用，就是"不改 sink 类，也能看见 sink 的入参与返回"的数据流原语。

### catch 站点（`CatchWeaver`）

**这是 ByteBuddy 明确做不到的事**：ByteBuddy 的 `OnMethodExit(onThrowable=…)` 只能看见离开方法的
异常，方法内部自己 catch 掉的异常对它不可见（core 的 `CatchAdvice` 源码里就写着这条限制）。
`CatchWeaver` 在异常表每个非 null 类型的 handler 入口插桩：handler 入口栈上恰好是刚被捕获的异常，
`DUP` 一份上报、原引用留给 handler 体。多 catch 共用的 handler 只插一次；`finally`（null 类型）不动，
因为它的标签也可能从正常路径进入、栈上没有异常。

### 数组访问（`ArrayAccessWeaver`）

`xALOAD` / `xASTORE` / `arraylength` 上报（数组、下标、元素值）。元素按种类装箱成 `Object`，对象数组
直接传引用。这是污点引擎跟踪"数据经过数组"的基础原语。

### 类型检查（`TypeCheckWeaver`）

`instanceof` / `checkcast` 也是单条指令，没有方法调用可 Hook。该 weaver 在检查执行后上报值、目标
类型；`instanceof` 还上报 JVM 算出的结果（1/0）。这是"这段代码在探测哪些类型"的原始信号，也是
定位 `ClassCastException` 路径时最先想看的东西。

### 循环回边（`LoopWeaver`）

字节码里没有"循环"这种结构，循环就是**跳到一个已经走过的 label**。该 weaver 记录访问过的 label，
在每个回边跳转前上报方法名与站点序号（栈中性，不改变分支）。`for`/`while`/`do-while`/带标签
`continue` 一视同仁。没有回边的方法不可能循环——这是死循环诊断最便宜的信号。

### switch 分派（`SwitchWeaver`）

`tableswitch` / `lookupswitch` 是一条指令、多个后继：枚举分派、字符串哈希 switch、状态机都在这里
做决定，方法钩子和调用点钩子都看不见。该 weaver 在指令前存下 key、上报（方法名、站点序号、key）、
再装回 key 让原 switch 照常执行。一个方法里多个 switch 用站点序号区分。

可选的第二个 hook 上报**实际命中的分支**：把每个 case 和 default 改写成跳到本地 trampoline，
trampoline 上报分支在跳转表中的下标（default 为 -1）后再 `GOTO` 回原目标。trampoline 栈中性、
switch 本身没有 fall-through，控制流不变。这是 `BranchWeaver` 两路结果的 n 路版本——
分支覆盖、状态机迁移、字符串 switch 到底命中了哪个哈希桶，都从这里看。

### 条件分支结果（`BranchWeaver`）

方法钩子只知道方法进了又出了，不知道某个 `if` 到底走了哪一边。该 weaver 把每个条件跳转改写成
两路上报：原跳转先跳到本地 trampoline，**未跳**的 fall-through 上报 `taken=0`，trampoline 上报
`taken=1` 后再 `GOTO` 回原目标。原操作数已被改写后的跳转弹出，两条路的栈与原目标完全一致，控制流
语义不变。上报内容是（方法名、站点序号、JVM opcode、是否跳转），`GOTO` 不插桩（没有两种结果）。
这是分支覆盖、"为什么走了这条路径"和决策轨迹的原语；jvm-sandbox 与 ByteBuddy 都没有对应能力。

### 局部变量读写（`LocalWeaver`）

方法的中间状态都在局部变量槽里：循环计数器、累加器、临时结果。该 weaver 上报每个
`ILOAD`/`LLOAD`/`FLOAD`/`DLOAD`、对应的 store，以及 `IINC`（方法名、槽号、opcode、值，按 opcode
装箱）。读是"先压上报参数、再 load、装箱、调 hook、最后再 load 一次"，原指令序列不变；写是"先
存进方法体局部变量之外的槽、上报、再装回并执行原 store"，变量在 hook 跑完之后才被赋值。

`ALOAD`/`ASTORE` 也上报（引用本身作为 `Object` 传参，不装箱），但有一个验证器硬约束：
`NEW` 与 `<init>` 之间是未初始化引用，传给 hook 会被拒绝。该 weaver 不加载类、也不做完整的类型
分析，而是用一条可证明的规则保持 sound：未初始化值只可能来自**本方法内的 `NEW`** 或构造器里的
`uninitializedThis`，所以"方法里没有 `NEW` 且不是 `<init>`"时，引用槽必定已初始化，可以安全上报；
含 `NEW` 的方法只报数值槽。对 javac 产物损失很小——javac 在构造器返回前不会把引用存进局部变量。
`<clinit>` 跳过，避免静态初始化期的 hook 异常变成 `ExceptionInInitializerError`。

引擎测试共计 **209 项**（含上述 21 个指令级 weaver、类级依赖扫描与 probe 接线），全部为零失败。

## native 方法的两条路径

native 方法没有字节码，所以分两层处理：

1. **库自己的 native（形状改写）** —— `NativeMethodWeaver` 把 `native` 声明换成"Java wrapper
   + 私有 native proxy"，再用 `setNativeMethodPrefix` 让 VM 在解析失败时去掉前缀重试。
2. **任意已绑定的 native（入口替换）** —— `weaver-girl-weave-native` 的 JVMTI 桥。它接收
   `NativeMethodBind` 事件、拿到该方法将要执行的地址、用 libffi closure 替换该地址，闭包回调
   Java 侧的 `NativeHookRegistry` 走同一套拦截器协议。**JDK 内建 native 也能拦**——一个纯
   bytecode 织入器做不到的事。

两条路径的边界都是**JVM 事实**，不是开关：
- 形状改写只对"实现跟着名字走"的库 native有效；
- 入口替换只对 bridge 加载**之后**才 bind 的 native 有效（JDK 自己的多数在 VM 启动时已绑定）。
