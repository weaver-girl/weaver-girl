# Hook 框架的经典问题清单，以及本底座各自解决到什么程度

> 本文回答两个问题：**① 一个 Java 切面 / Hook 底座（agent 类）绕不开哪些经典坑？② 我们
> （weaver-girl）每一个都做到哪一步了？**
> 写法：每个问题先给"现象 → 根因"，再给"我们的状态 + 证据在哪"，最后给"还差什么"。
> 所有"已解决"都指可以复跑验证；没有证据的一律标"未验证"。
> 最后更新：2026-12-16。JIT 回退那一类单独展开在 `docs/jit-deopt-explained.md` /
> `docs/jit-deopt-attach-scenario.md` / `docs/jit-regression.md`，本文只引用结论、不重复数字。

---

## 0. 一句话结论

- **引擎能力面**：在"能力数量"和"指令级覆盖"上已经超过常见参考实现（jvm-sandbox 没有的字段级、
  指令级、调用点参数/返回值、native 方法等都在；见 `docs/hook-capability-vs-jvm-sandbox.md`）。
- **经典问题的"解法"**：绝大多数都有结构性的处理（类加载器隔离、永不抛出的 transformer、
  重入守卫、熔断、批量重织、按计划指纹跳过重织……），而且每一条都有测试或实测钉住。
- **真正的欠账集中在这几处**：① **虚拟线程 / 平台线程之间的上下文传递**（ThreadLocal 模型
  没有为虚拟线程的规模做过验证）；② **插件"证据型"覆盖**（126 个插件里只有少数有框架级 CI
  断言）；③ **全方法织入这个结构性选项**的价值随 `ldc Class` 优化变化后没有重新做产品取舍；
  ④ 分派壳在"换 Hook 实现"时仍有一次性的方法级重编（已从 5 降到 0–1，但不是 0）。

---

## 1. 织入正确性（改字节码那一层）

这一层的坑一旦踩中就表现为"钩子静默不触发"或"JVM 直接崩"，而且大多数在重跑一次就消失，
极难定位。我们逐条处理如下。

### 1.1 enter 钩子插在哪

- **现象**：方法有两三个出口，钩子只在一个分支上触发；或者带 label 的方法第一次调用就 `VerifyError`。
- **根因**：把 enter 插在"第一条指令之前"而不是 `visitCode()`，第一条指令可能已经在某个
  `if` 分支内部。
- **我们的状态**：`MethodWeaver` 一律在 `visitCode()` 插（见 `docs/jit-regression.md` 自研引擎
  一节与 `weaver-girl-weave/README.md` 的七条坑）。`MethodWeaverTest` 钉住"分支方法每个出口都
  走钩子"。
- **还差**：无。

### 1.2 返回值与异常路径的栈平衡

- **现象**：`RETURN` 前直接 `invokestatic` → 栈下溢；catch handler 里 hook 吞掉 Throwable 后
  `athrow` 无值可抛。
- **根因**：返回值已在操作数栈上；handler 入口的 Throwable 同样在栈上，消费后必须再压回。
- **我们的状态**：返回值先 store 进新局部变量、调用后再 load；handler 里 store → load → 调用 →
  再 load → `athrow`。`MethodWeaverTest` 6 项覆盖 void / 引用返回 / 异常路径。
- **还差**：无。

### 1.3 重织时的帧合并不能加载目标类

- **现象**：`retransformClasses` 正在定义的类，`getCommonSuperClass` 里 `Class.forName` 抛出
  `attempted duplicate class definition`，或触发不该发生的类初始化。
- **根因**：ASM 的 `ClassWriter` 默认用反射求公共父类，这条路径会加载类。
- **我们的状态**：`MethodWeaver.getCommonSuperClass` 全部路由到 `ClassFileMetadata`
  (`commonSuperType`)，只读 `.class` 资源的头部，读不到就安全地合并成 `Object`。
  **注意**：早期版本一律合并成 Object，这在"Throwable 与其子类"这种窄类型上会导致
  `Bad type on operand stack`——所以"合并成 Object"并不是安全的通用答案，读文件头才是。
  `hooks-capability-vs-jvm-sandbox.md` 的"Frame recovery"行与 `ClassFileMetadataTest` 钉住。
- **还差**：无。

### 1.4 transformer 绝不能抛出

- **现象**：某个类织入失败，JVM 把该类标记为"转换失败"，后续所有 retransform 都跳过它；
  更糟的是异常从 transformer 逃出去会让 `retransformClasses` 整批失败。
- **根因**：`ClassFileTransformer` 契约要求"宁可不改，也不能抛"。
- **我们的状态**：`SelfTransformer.transform` 整个包在 `catch (Throwable)` 里，返回 null；
  失败通过 listener 上报（不是静默吞掉）。批量重织里若整批被拒，逐类重试，单类失败只记一条 WARN。
  `SelfTransformerTest` / `TransformIsolationTest` 钉住。
- **还差**：无。

### 1.5 不该织的类

- **现象**：把 `java.lang.*`、CGLIB 代理、`$$Lambda$`、测试框架自己的类织了，轻则性能崩，重则
  JVM 起不来（`ClassCircularityError` 在 `java.lang.invoke` 初始化期间）。
- **根因**：通配切面（ANY / `@args` / cflow）会选中一切；lambda 类由 VM 自己分派。
- **我们的状态**：`NEVER_REWRITE`（JDK 核心包、自身命名空间、构建/测试框架）+ `NEVER_WILDCARD`
  （lambda、CGLIB、Spring CGLIB）两层。**显式点名**的 plan 仍可选中这些类——这是故意的，
  操作者明确知道自己在做什么。
- **已知代价**：`java.lang.*` 被排除意味着 `String` 的污点 advise 只能走 taint 自己的
  AgentBuilder（另一条管线），不是问题，但两套织入管线同时存在（见 5.3）。
- **还差**：无。

### 1.6 同名类跨类加载器

- **现象**：同一个 FQN 在多个插件/多个保护域里各有一份字节码；一个"织入了"的记录按名字只有一条。
- **根因**：任何以 `类名` 为键的程序级记录（`WOVEN_CLASSES`、方法计划指纹、`ReturnVersion`、
  `MethodDescriptors` 缓存、`PARAMETER_TYPES`）在同名类并存时只有一个值。
- **我们的状态**：**这是一个已确认的设计张力，不是 bug**。插件层用 per-jar `PluginClassLoader`
  做到了"同名类互不干扰"（`PluginClassLoaderTest` 与 `docs/classloader-architecture.md` 的
  clash 用例），归因也按"实际运行的那个 Class"而不是名字来区分（`PluginCallStackTracker`）。
  但织入层对"同一个 internal name 被两个加载器定义"是**后者覆盖前者**：
  `WOVEN_CLASSES.put(className, classBeingRedefined)` 保留最后一次。
- **影响**：catch 形态与 field 形态需要反射回"真实类"，同名时可能拿到另一个加载器的副本；
  主 CARRY 形态不受影响（它直接 `ldc` 自己）。
- **还差**：把 `WOVEN_CLASSES` 与计划指纹改成 `(ClassLoader, name)` 键（或 `ClassValue`），
  这是可以在不加载任何类的前提下做到的。

### 1.7 `ACC_SYNCHRONIZED` 与 monitor 的语义

- **现象**：织入一个 `synchronized` 方法后，锁不再生效，或 hook 在持有锁/不持有锁的不确定状态下执行。
- **根因**：JVM 在方法入口"之前"就持锁了，没有任何指令可插；且 `ACC_SYNCHRONIZED` 是方法
  修饰符，retransform 不允许改。
- **我们的状态**：`MonitorWeaver` 只在**定义路径**把 `ACC_SYNCHRONIZED` 展开成显式的
  `monitorenter/monitorexit`（含异常出口）并按需观测；retransform 路径只观测已有的
  monitorenter，不展开。这是正确的取舍：展开在 retransform 上会被 JVM 拒绝。
- **还差**：无；文档里写清了"定义路径才有"。

### 1.8 异步方法的栈迹

- **现象**：`@Async` 方法被织入后异常栈里出现自己的类，或 hook 在另一线程里看不到调用者。
- **根因**：两种完全不同的"异步"：同线程内动态生成的类（`@Async` 的代理）vs 真正跨线程
  （executor）。前者无法从字节码名字辨认；后者需要上下文传递。
- **我们的状态**：同线程的生成类由 `isGeneratedType` + 显式 plan 规则处理；
  跨线程的上下文传递见第 6 节。`CompletableFuture` 的 `supplyAsync/runAsync` **不支持**透明织入，
  必须用 `ContextCompletableFuture` —— 这一条写进了 `troubleshooting.md`，因为"注册成功但
  永不触发"是最容易误判的形态。
- **还差**：`troubleshooting.md` 里的承诺是"文档我不做支持"，但它同时也是最常被投诉的问题；
  真正的解法（在 JDK 的 `CompletableFuture` 静态工厂上做 taint/context 包装）被 bootstrap
  边界挡住（见 6.4），需要一次专门的可行性评估。

---

## 2. 类加载器与隔离

### 2.1 子优先 / 父优先混用

- **现象**：app 里凡有同名 ByteBuddy / slf4j，行为漂移；插件之间 `Logger` 互不兼容（`ClassCastException`）。
- **根因**：agent jar 的定义与宿主自带的库撞车；每个插件各 shade 一份 slf4j。
- **我们的状态**：`AgentClassLoader` child-first（agent body、shaded ByteBuddy），parent-first
  一批"advice bridge"（`InterceptorHolder`、`core.status.*`、`core.sampling.*`、`api.*`、
  relocated slf4j）；`PluginClassLoader` per-jar 且 parent-first 只有 `api/annotation/JDK`。
  卫星：`docs/classloader-architecture.md`、`docs/isolation-lessons-from-reference-agents.md`
  （对照 SkyWalking / OTel / Arthas 逐条）。
- **还差**：
  - **advice-bridge 父优先不变量没有机器检查**。目前靠注释与人工评审；加一个测试断言
    `InterceptorHolder.getClassLoader()` 在所有 woven 类里是同一个，成本很低。
  - `Module.isNamed` / 平台加载器（JDK 9+ `Module`）场景没有独立测试（API 的 `module-info`
    只 `requires java.base`，却在公开签名里用了 `java.instrument`/`jdk.httpserver`，
    见 `docs/maturity-assessment-2026-12-02.md` 的 API 维度）。

### 2.2 并行类加载与死锁

- **现象**：两线程同时加载不同类却串行；父/子加载器链互相等待。
- **根因**：`synchronized (this)` 包整个 `loadClass`。
- **我们的状态**：两个 loader 都 `registerAsParallelCapable()` + `getClassLoadingLock(name)`；
  有 `PluginClassLoaderTest`（并在卸载测试里允许 `System.gc` 落空）。来源：
  `docs/isolation-lessons-from-reference-agents.md` 第 1 条（SkyWalking #2016 / OTel 同款）。
- **还差**：无；但**卸载后 metaspace 回收**是独立问题（见 8.5）。

### 2.3 agent 类被应用看到

- **现象**：应用 `Class.forName` 拿到 agent 的 `WeaverPlugin`/`slf4j`，两边不防。
- **根因**：`-javaagent` 的 jar 本来就在 system classpath 上。
- **我们的状态**：静态 `Class.forName` 不用；动态按 `PluginServices` 接口共享（父优先到 `api.*`）。
  `MULTI_AGENT` / ByteBuddy 自身检测有条件（`TransformIsolationTest`）。

### 2.4 类加载器泄漏（agent 或插件卸载后残留）

- **现象**：热卸载插件后 metaspace 涨、类不释放；或插件对象的引用被 agent 静态表钉住。
- **根因**：任何静态 `Map<Class, …>` / `Map<loader, …>` / 强引用 target。
- **我们的状态**：已经逐个处理：
  - `PerInstanceStore` 用身份弱引用 key（`PerInstanceStoreTest`，无弱引用版本必红）；
  - `PluginLoaded` 的 exports 卸载时 `removeExportsFrom`；`PluginCallStackTracker` 的 loader 键
    有卸载路径；
  - **但**`SelfTransformer.WOVEN_CLASSES` 与 `InterceptorHolder.byInterceptorType`、
    `MethodDelegation.DELEGATION_CAPABLE` 是**强引用 `Class<?>` 的静态表**。
    实测（本机，`/tmp/wg-jit-claude`，2026-12-16）：一个 `URLClassLoader` 定义的类放进
    `CHM<Class<?>, Boolean>` 或 `CHM<String, Class<?>>` 后，`System.gc()` 十轮后类仍存活；
    不放表则立刻释放。**所以这三处会钉住所有被织入类的加载器**。
- **还差**：把这三张表改成 `ClassValue` 或弱引用键（不需要加载类）。这是一个真缺陷，且有
  现成证据。

---

## 3. 切点与运行时匹配

### 3.1 定义期 vs 运行期的判据分裂

- **现象**：`execution(String Foo.bar(..))` 误织 `int count()`；`byAnnotation` 误织非注解方法；
  `bySuperClass` 在 attach 后才加载的 servlet 上永不命中。
- **根因**：定义期只能拿名字（类还没加载），运行期能拿 `Class`；两套判据容易不一致。
- **我们的状态**：定义期读 `.class` 头 + 方法表（`ClassFileMetadata`），运行期 `matchRuntime`
  传描述符解析出的参数类型、声明返回类型、注解（`docs/jit-deopt-attach-scenario.md` 8.4 节）。
  `ReturnTypeWeavingTest` / `WeaverTransformerAnnotationTest` 钉住。**JIT 文档也写了代价**：
  这些判据只要搬到一个"每调用都会跑"的位置就会变成热路径成本，所以只在 matcher 要求时才解析并缓存。
- **还差**：**"注册成功 ≠ 织入成功"** 这个诊断信号还主要靠文档（`docs/jit-regression.md` 第十七轮
  的坑、第 24 轮的 `interceptClassPattern` vs `intercept`）。`/stats` 与 `/plugins` 已能看到
  hook 数，但没有"这个定义一条也没织上"的显式告警。建议：定义注册 N 秒后若无任何匹配类，
  打一条 WARN 并计入指标。

### 3.2 精确名 vs 模式

- **现象**：用户写 `com.example.*Service`（glob）得到静默失配；`intercept("Bulk*")` 里的 `*`
  是正则字符，不是通配符。
- **根因**：不同 API 混用了 glob 与 regex 语义。
- **我们的状态**：`intercept` 精确名、`interceptClassPattern` 正则。文档（`troubleshooting.md`、
  `docs/jit-regression.md` 第 24 轮）都点明了。**但**这个坑在本轮复测里仍然骗过一次作者自己。
- **还差**：给 `intercept` 传入含 `*`/`?` 的名字时，打一条"你想用的可能是 `interceptClassPattern`"的
  WARN。这是零成本、一定有人会中的坑。

### 3.3 1 万 + 切点时的查找与注册

- **现象**：每调用把全表扫一遍（375 µs/次）；注册 1 万条 O(N²)（691 ms）；`CopyOnWriteArrayList` 的
  `add` 每次复制。
- **我们的状态**：`looseDefinitions` 索引 + `definitionsByName` + `ArrayList`+写锁 + 发布只读视图 +
  `registerAll()` + dispatch 缓存增量吸收。1 万 / 5 万切点时热路径 124 → 82 ns，注册 6 → 31 ms。
  数字与代码位置见 `docs/jit-regression.md` 的 "规模" 一节。
- **还差**：`registerAll` 是"建议"，没有被 API 强制执行；`ConfigWatcher`/`reloadPluginDirectory`
  已合并成一次重织。无其他欠账。

---

## 4. 重入与递归

### 4.1 hook 里调用被 hook 的方法

- **现象**：任意 hook 碰到同一 agent 织入的类 → 无限递归 → `StackOverflowError`。
- **根因**：回调里的代码本身也在被观测。
- **我们的状态**：两道闸：① `InterceptorHolder` 的回调深度（enter/exit 成对，只在回调窗口里），
  ② taint 自己的 `tryEnter/leave` 深度。回调窗口"只覆盖回调本身"是**语义要求**：
  第一版想把它扩到整个方法（少一次查找），结果 service 里调 repository 的 hook 被当成重入
  全静默跳过——测试当场抓出，已回退（`docs/jit-regression.md` 第八轮）。
  此外 `AiThreads` 把 AI 工作者线程标为 agent 内部线程，避免"模型调用 → 被观测 → 再次 AI"的反馈环。
- **还差**：
  - `AiThreads` 已经接通：`InterceptorHolder.shouldSkip()` 读了两次守卫（回调深度 + AI 线程标记），
    `AiServices` 的每个 worker 任务都包在 `enterInternalThread()` 里，
    `AiWorkerThreadIsNotWovenTest` 钉住"AI 线程上的被织入方法不进入 hook"。
    但**代价是每个被织方法的 enter/exit 多一次 ThreadLocal 读**；在虚拟线程部署里这是每个虚拟线程
    多一份 `ThreadLocal` 分配（见 6.2）。这条要并入虚拟线程评估一起算。
  - taint 的 `tryEnter` 是非计数的二值守卫：`leave()` 无条件置 0，所以**嵌套的 taint advice**
    （String 方法里调用另一个被织的 String 方法）不会恢复外层的 1，而是归零。这是有意为之
    （"内层看到 1 → 跳过"），但必须把嵌套窗口写进骨架代码的注释，否则以后有人把它改成计数器
    会改变行为。

### 4.2 `cflow` / `withincode` 的单独使用

- **现象**：只写 `cflowbelow` 或 `withincode` 恒不命中。
- **根因**：`cflowTrackingRequired` 只在 `Type.CFLOW` 构造时置位。
- **我们的状态**：已修（三者都置位），`WildcardRuntimePointcutTest.cflowBelowAndWithinCodeRequireCallStackTracking`
  回归。来源：`docs/maturity-assessment-2026-12-02.md`。

### 4.3 回调里的异常

- **现象**：hook 抛异常 → 业务方法莫名其妙失败，或者 hook 失败后永远不再触发。
- **我们的状态**：每个 callback 都有 `try/catch(Throwable)`，记日志 + 熔断计数；熔断器打开后该
  definition 被跳过（`InterceptorCircuitBreaker`，未熔断时 `shouldInvoke` 只是一次 volatile 读）。
  `HookTelemetry.record` 在失败路径也计。
- **还差**：熔断器是 per-definition 的**状态机**，冷启动/测试顺序会跨测试泄漏（见
  `docs/maturity-assessment-2026-12-02.md` 里 CI 红的同类问题）；现在用 `ProcessWideState.restore()`
  兜住，但新增单例需要主动登记。

---

## 5. 生命周期

### 5.1 安装顺序（transformers → 预热 → 返回）

- **现象**：预热建立的 profile 被安装自身的大量重织冲掉。
- **我们的状态**：`TaintBridgeBootstrap.install` 末尾才预热（`docs/jit-regression.md` 第十五轮）。
- **还差**：无。

### 5.2 卸载 / detach

- **现象**：插件卸载或 agent detach 后类还带着织入壳（每调用永久多付 ~50 ns）；native 方法的
  closure 无法解绑。
- **我们的状态**：
  - **类**：保存定义时原始字节（`ORIGINAL_BYTES`，上限 4096），注销最后一个定义时按定义路径字节
    `restore`（一次整类作废换掉永久开销）。实测修复后 279 → 239–264（baseline 232–269）。
  - **native**：`NativeHookRegistry` 删除规则；closure 保留但直通。
  - **detach 语义**：`WeaverGirl.uninstall()` 后不能 re-attach（bootstrap 追加不可撤销）——文档
    （`docs/jit-deopt-attach-scenario.md`）与 `WeaverGirl.detach` 注释都写明了。
- **还差**：
  - `ORIGINAL_BYTES` 上限 4096 的主 4096 类之外，"超出后无法 restore"的**告警**只在内部注释里；
    应当计入诊断指标（否则大应用里就是静默不回退）。
  - `unweave()` 与 registry 的 reload hook 的交互曾导致"第二次 unweave 返回 1"（`WeaverGirlBootstrapTest` 抓到）——
    已用 `unweaving` 抑制，但这是"钩子重入生命周期"的典型陷阱，值得一条回归。

### 5.3 两套织入管线

- **现象**：taint 走 ByteBuddy AgentBuilder（`String`、`StringBuilder`、`ProcessBuilder`…），产品级
  pointcut 走自研 `SelfTransformer`。两者互不知情。
- **我们的状态**：已成型且都可靠；**但**`docs/hook-capability-vs-jvm-sandbox.md` 的"三目标"结论
  把 `java.lang.*` 的 15 ns 说成 ByteBuddy 下限，这仍然成立；而字符串 advice 的 enter/exit
  两段结构无法在自研引擎里合成一次调用（要迁 bootstrap 类到自研引擎，风险大于收益）。
- **还差**：这是一条**有意不合并**的分界，但在部署侧必须显式告诉操作者（`taint=true` 之外的支持度）。
  `docs/jit-regression.md` 第十三轮已有取舍说明，产品侧文档还没同步。

---

## 6. 上下文与并发

### 6.1 ThreadLocal 传播与线程池

- **现象**：请求在 A 线程开 scope，任务在 B 线程跑，B 里 `hasScope()` 为 false。
- **我们的状态**：`ContextSnapshot`/`ContextScope`/`ContextPropagator` 七件套：
  `ThreadContextPropagator`、`TracerPropagator`、`TenantContextPropagator`、`MdcPropagator`、
  `TaintContextPropagator`（含 `capture/restore` 的 scopes 深拷贝）。
  executor 侧：`ThreadPoolExecutor`/`ForkJoinPool` 的 `execute`/`submit` 包装、
  `ScheduledThreadPoolExecutor.schedule`（只包一次性，**不包周期任务**——否则 scope 会钉住进程余下生命周期）。
  `Thread` 构造器包装。
- **还差**：`Thread` 构造器的包装在 `new Thread(task, name)` 与继承 `Thread` 重写 `run()` 的子类上
  行为不同，这是 JDK 结构决定的，需要文档。

### 6.2 虚拟线程（**最大的结构性欠账**）

- **现象**：虚拟线程的数量级是 10⁵–10⁶；任何 `ThreadLocal` 都会在**每个**虚拟线程上分配一份
  （`ThreadLocal` 在虚拟线程里也是每个虚拟线程一个 slot）。当前每个被织入的类都会在热路径读
  1–7 个 ThreadLocal（taint 4 个 + InterceptorHolder 5 个 + MdcSnapshot + ……）。
- **根因**：这套底座的所有 per-thread 状态都是 ThreadLocal；虚拟线程不是"更轻的线程"，
  而是"用 ThreadLocal 的代价模型完全不同"的线程。
- **我们的状态**：
  - `RuntimeCompatibility.hasVirtualThreads()` 能检测 JDK 21+；
  - `ContextExecutor.startVirtualThread()` 会**把上下文传进去**（`ContextExecutorTest`
    覆盖：`Tracer` span 能传、pre-21 回退到平台线程）；
  - 但**没有一处织入或 hook 路径针对虚拟线程做过验证**；`ThreadLocal` 在虚拟线程回收后是否被清理、
    `Taint.openScope` 在虚拟线程上开 scope 的行为、thread-local 分配在百万虚拟线程下的 metaspace
    都未测量。
- **还差**：这是真正需要一次专门评估的项：
  - 用 `Thread.ofVirtual` 起 10⁵ 个短生命周期任务、每个任务开/关一次 scope，测 metaspace 与
    `ThreadLocalMap` 的清理。注意一个已知的**版本事实**：JDK 21 的虚拟线程把 thread-local 存在
    carrier 的 `ThreadLocalMap` 里（`ThreadLocal` 在虚拟线程上编译为无字段对象），HO 版本
    （JDK 24+）改为 per-thread 的 `ThreadLocalMap` 并带清理。两个版本的成本模型不同，**必须分别在
    两个 JVM 上测**，不能用一个数字代表"虚拟线程"。
    → **JDK 21 这一半已做**（2026-12-27）：[`benchmarks/virtual-threads.md`](benchmarks/virtual-threads.md)，
    探针 `VirtualThreadProbe` + 闸门 `scripts/verify-virtual-threads.sh`；JDK 24+ 那一半仍是空缺，
    但闸门可复跑，换一台 JVM 跑同一条命令即可补上。
  - 决定要不要把 taint 的 per-thread 状态从 `ThreadLocal` 换成**显式传参**（scope 作为参数穿过
    `String` 方法不可行）或 `ScopedValue`（JDK 20/21 preview、JDK 25 才 final；JDK 8 目标下不可能）。
    已有测量说明当前 ThreadLocal 的成本在短命虚拟线程上不是瓶颈（~4–5 µs/任务，其中 hook 只占 ns 级），
    因此这个换法目前**没有数字支撑的收益**，暂不做。
  - 在 JDK 8/11/17 上虚拟线程不支持，所以"要么维持 ThreadLocal、要么做版本分支"是产品选择。

### 6.3 MDC 残留

- **现象**：线程复用时上一条请求的 `traceId` 留在 MDC，新请求日志串号。
- **我们的状态**：`MdcInjector.inject` 的快速路径同时检查"上下文里有没有"和"MDC 里有没有残留"，两者都空才跳过；
  `MdcInjectorTest.aStaleBridgeKeyIsRemoved` 钉住。它是**唯一不能优化掉的一次真实探测**。
- **还差**：无。

### 6.4 bootstrap 边界

- **现象**：`CompletableFuture.supplyAsync` 在 JDK bootstrap 类上，做 `ARGUMENT_REWRITE` 会被跳过
  （`classLoader == null`），表现为"注册成功、永不触发"。
- **我们的状态**：文档化了（`troubleshooting.md`），并且给了替代 API（`ContextCompletableFuture`）。
  `TaintBridge` 与 `TaintPropagation` 分别进 bootstrap / 应用加载器，跨边界只用 public，
  新 helper 必须加进 `TaintBridgeClasses`。清单漂移曾三次导致 `NoClassDefFoundError: $1`
  （第十六轮、第二十轮），现在由 `TaintBridgeClassesTest` 读常量池断言。
- **还差**：清单检查只覆盖"常量池引用的桥类"，不覆盖"桥类里 **new** 出来的嵌套类"（匿名 `ThreadLocal` 的
  实例化在 `<clinit>` 里，常量池里能看到，但 `$1` 命名漂移是设计问题）——现有做法是"全部具名"，这
  是正确的纪律，但需要写进插件开发者指南。

---

## 7. 性能与 JIT

### 7.1 稳态开销

- 已测并优化到下面这个量级（`docs/benchmarks/baseline-v1.md` + `docs/jit-regression.md`）：
  未命中 ~3–5 ns，一个 `before` hook 命中 ~67 ns（`ldc Class` 后）、`before/after` ~107 ns，
  5000 切点对单次开销平坦。
- 每一项优化都有"删掉的是一次确定的操作"而不是"调参"的记录：`getName` 每调用两次反射拷贝、
  `@Advice.Origin Method` 的 `$60 ns`、return snapshot 的按需记录、MDC 的 `getKeys()`、重入守卫
  与采样共用的 `int[2]`、单条分代站点缓存。
- **还差**：`docs/benchmarks/baseline-v1.md` 的绝对数字是 **forks=0 的进程内测量**，文档自己
  写明了"不能当绝对数对外引用"。若要对第三方宣称性能，需要在安静机器上跑 fork 版。

### 7.1.1 线程栈读取：唯一入口 `api/util/ThreadStacks`（2026-12-17，2026-12-18 修订）

- **现象**：上层产品（IAST collector、APM presenter、另一套框架）反复反馈"底座没有高性能线程栈
  工具类"，只能各自 `new Throwable().getStackTrace()` 再手写一套跳过规则。
- **根因**：栈读取散落在 `InterceptorHolder`（延迟调用点）、`TaintFindings`（sink 调用点）、
  `PluginCallStackTracker`（插件归属）三处私有实现里，跳过规则各不相同——既有重复，也会漂移。
  而且关键那部分是未提交的工作树改动，**已发布的 jar 里根本没有**（版本引出结论：JitPack
  `v1.1.0` 不含 `MethodInvocation.setCallerResolver`，见 open-iast `KNOWN-ISSUES.md` 第 9 条）。
- **我们的状态（已修）**：公开工具 `com.github.cc11001100.weavergirl.api.util.ThreadStacks`：
  `capture()` / `capture(maxDepth)` / `depth()` / `firstExternal(target)` / `firstExternal(target, budget)` /
  `firstMatching(filter, budget)` / `externalCaller(frames, target)` / `isInfrastructure(name)`。
  `TaintFindings` 与 `InterceptorHolder`（`resolveCaller`、`captureCaller`、`firstExternalFrame`）
  已改用它；`PluginCallStackTracker` 需要的是帧的 **Class 对象**（同名类跨加载器区分），语义不同，
  仍走 `CallStack`/`ClassContext`。
- **2026-12-18 修订（此前结论是错的）**：上一版写"提前终止没有收益、换 API 省不了时间"，
  依据是一次 `skip(5).limit(5)` 的浅栈测量——那测到的是 walker 的**入口成本**，不是走栈成本。
  本机（Corretto 21，真实深度、链式接口调用、`taskset` 单核）复测：

  | 深度 | `new Throwable()` | `firstExternal` | `firstExternal(预算)` | `capture()` |
  |---:|---:|---:|---:|---:|
  | 8 | ~2.15 µs | ~1.9 µs | ~1.4 µs | ~4.6 µs |
  | 40 | ~7.4 µs | ~2.3 µs | ~1.8 µs | ~13.9 µs |
  | 200 | ~33.6 µs | ~3.4 µs | ~2.3 µs | ~59.7 µs |
  | 600 | ~94 µs | ~5.9 µs | ~4.2 µs | ~171 µs |

  - walker 的**入口成本 ~650–700 ns 是地板**，有界 walk 不能免掉它；它买到的是"地板保持是地板"——
    深度增长时 `Throwable`/全量捕获线性增长，有界 walk 只按实际访问的帧增长。600 帧时相对
    `new Throwable()` 便宜 ~16×（浅栈 ~8 帧时两者持平）。
  - "答案在栈底"（sink 在被织入的 `java.lang.String` 里，上方每帧都是基础设施）是唯一不受限的形态，
    成本随深度增长；`DEFAULT_SEARCH_BUDGET` 就是给它封顶（上表 `firstExternal(预算)` 列）。
  - 量法：链式不同类调用构建真实深度（同方法递归会被 JIT 内联，量到的是 1 帧），
    单核 `taskset`、交错三轮取均值。共享主机负载 9+，绝对值以比例读。
  - 因此 Java 9+ 走 `StackWalker` 有界捕获（`src/main/java9/.../ThreadStacksWalkerStrategy`，
    多版本打包），Java 8 保留 `Throwable`；两条路径**帧序列对齐**（策略类跳过自身一帧，
    frame 0 都是 `ThreadStacks` 入口），调用方无需感知运行时。
  - `isInfrastructure` 已改为按首字符分派：JDK 帧 ~0.3–0.4 ns（实测 JMH），应用帧 ~3–4 ns。
- **还差**：`firstExternal` 默认预算 256 帧；合成递归探针（栈 >256）需要显式传 budget。
  跨包名用 `InterceptorHolder.isAgentFrame` 的 loader 判定与 `ThreadStacks` 的前缀判定并存，
  两者刻意不同（前者要区分同名类副本），需要在插件开发者指南里写清"什么时候用哪个"。

### 7.2 deopt（三类，见专门文档）

按 `docs/jit-deopt-attach-scenario.md` 的分类：

| 类 | 状态 | 数字 |
|---|---|---|
| ① 启动期 profile 投机（第一个请求） | **已消除**（结构 + 预热） | 请求窗口 7 → 0（多次复跑） |
| ② 切点编辑重织 | **同方法加/换 hook 为 0**；类内新增方法/新类必须重织一次 | A/B/C 判据全绿；`edit1=2` 是 JVM 合约 |
| ③ JVM 自身重编译 | 不可消除，也不负责 | 不挂 agent 也会有（6 次 vs 5 次，统计上无差异） |

这一轮（2026-12-15）复核还发现两件事：

- `docs/jit-regression.md` 开头"transformer 返回 null 不 deopt"是**错的**：作废开关是
  `retransformClasses`/`redefineClasses` 这次调用本身。**本轮用原生 agent 再次复测**：transformer 返回 `null`、
  目标类两个方法都已 C2，`retransformClasses` 后 4 条 `made not entrant`（C1/C2 + OSR 各两条）。
  这条更正应当成为后续所有讨论的前提。
- **一个 BCI 的失败预算有限**：HotSpot 的 `PerBytecodeTrapLimit` 默认是 **4**（本机 `PrintFlagsFinal`
  实测），即同一个分支位置失败若干次后不再为它生成投机版本。实测（`/tmp/wg-jit-claude`，2026-12-16）
  一个单分支方法翻转 10 次：只有第 1 次翻转产生 `unstable_if` 作废，第 2–9 次**没有再作废**，最后
  方法仍以 level 4 运行。所以"反复换形态"的代价是**有界的**，不是无限累积；但"连续 N 次重织"的
  round-22 现象是另一条机制（每次 `retransform` 都让整类作废，C2 接不上手），不能拿预算上限去解释。
  `agent.batch()` 合并变更对后者仍然是必需的缓解。

### 7.3 首次插 Hook 的代价

见 `docs/jit-deopt-attach-scenario.md` 第 10 节：一次 `retransform` 整类作废 + 一次 ~80 ms 同步部署 +
第一个 10 万调用窗口 1.1–1.3 µs/call，之后回到稳态 400–505 ns。**全方法织入**是唯一的结构性缓解，
代价已从 39 ns 降到 +4–8 ns/call（仍未切换，属产品取舍）。

---

## 8. 数据 / 运行时正确性

### 8.1 污点传播的范围模型

- **现象**：字符串很多，每一次传递都带一个 `ArrayList<Range>` 会让热路径分配爆炸；把整个值当一个
  span 又丢失"攻击者 payload 只落在第 3–7 字符"的精度。
- **我们的状态**：按 (值, 窗口) 建模；`propagateTrim` 干净值不分配 `ArrayList`；`hasAnyMark` 不建合并列表；
  `tag` 的重复相同 source 不重复添加（循环里重复标记不会长出无界列表）；合并是"同一 source 的相邻/重叠
  ranges 折叠成一个 span"（`TaintBridge` 1076/1164 行的 `fold` 注释）。
- **还差**：范围合并是**线性**的（每次 `containsSourceRange` 扫已有范围）。当前每个 scope 下每个值
  ranges 很少，但一个值被循环里 10⁵ 次不同 source 地标记时，`capture()` 的深拷贝与 `fold` 都是 O(R)。这是
  一个有界但非"常量"的成本，需要文档化而不是"已知没爆炸"。

### 8.2 数值/字符派生

- 第十四～十六轮的"派生值"被 494471d6 打了个口子，已在 2026-12-15 修复（`TaintWarmup` 覆盖每种装箱类型、
  `Math.rint` 真假两答案、`String.format("%.1f")`）。**这个教训值得写进纪律**：
  任何时候新增一个"每请求必调"的 helper，都必须同时补 `TaintWarmup` 的对应形态，否则第二类 deopt
  会悄悄重新打开。`docs/jit-deopt-explained.md` 9.1 节已写了这一段，但缺少一个**机械性的检查**：
  可以给 `TaintPropagation` 的公开静态方法加一个测试，断言 TaintWarmup 的 `exercise` 覆盖了每个新
  方法（类似 `TaintBridgeClassesTest` 的常量池扫描）。这是本轮可以立刻做、防止下一轮再次发生的
  结构性改进。

### 8.3 native hook 的可达性

- **状态**：`NativeBridge` 只对"桥加载之后 bind 的 native"和"已注册规则"生效；JDK 启动期就
  bind 的 native (`System.currentTimeMillis` 等) 不可达（JVM 事实）。
- **还有**：`/tmp/weaver-girl-native-*.so` 固定路径曾导致并行 JVM 互相覆盖 → `SIGSEGV`，
  已按内容哈希命名（4 轮 × 2 个并发 8/8 正常）。**但**旧版固定路径文件如果还在 `/tmp`，
  仍然会被旧构建的 agent 读到；部署文档里应写"清理旧 `.so`"。

### 8.4 RASP 的拒绝语义

- **状态**：`Taint.setBlockThrows(true)` 让拒绝的 sink 抛 `TaintBlockedException`，应用自己的错误路径
  可以渲染 403/500；默认是"继续并返回零值"。`SinkSite.Target.rejectingOnHit()` 有织入形态的拒绝。
- **还差**：默认"返回零值"对命令执行是危险语义（`Runtime.exec` 返回零值 = 什么都没执行，但调用方可能
  当成功）。既然已经有 `setBlockThrows`，建议产品默认值 carry 一个"高风险 sink 默认拒绝"的
  白名单策略；至少文档里应当把"默认零值"标注为**必须显式选择**的安全语义。

### 8.5 事件缓冲与丢弃

- **状态**：`OpenTelemetrySpanBridge` 有界缓冲（超出丢最旧）；`SamplingStrategyRegistry` 计数 dropped；
  `HookTelemetry` 的 1/64 采样不改计数。
- **还差**：没有"全局事件丢弃率"指标的统一暴露（各源各自计数）。这在生产上等于"丢了多少看不见"。

---

## 9. 运维 / 诊断

- **状态**：`/health`、`/ready`、`/stats`、`/metrics`、JMX、OTLP、JSON 事件、`endpointAuthToken`（只覆盖管理 API）、
  `Docker HEALTHCHECK` 已修（bash 版）。
- **还差**（按 `docs/maturity-assessment-2026-12-02.md` 未完成项）：
  - `health/prometheus/diagnostics` 三个端点不受 `endpointAuthToken` 保护——**运营硬伤**，尤其是绑非 loopback 时。
  - `runbook.md` 的"被织入但看不到"诊断还是靠人读日志；应把 `/stats` 的 `topHooks` 与
    "定义数 > 0 但命中数 0"的组合做成 `/ready` 之外的轻量告警。
  - 配置死键（`samplingThreshold` 等）已被 `troubleshooting.md` 特殊标注，但 YAML 参考文档里的
    `alertRules` 等仍未接。

---

## 10. 插件生态

- **状态**：126 个插件、13 个分组、每 jar 独立 loader、热插拔与卸载可回收；`PluginTestHarness`
  能真织入。
- **还差（这是最大的"证据"缺口）**：只有 servlet / springmvc 有框架级 CI 断言；约 116 个是 best-effort。
  `docs/compatibility-matrix.md` 诚实标注了这一点，但"支持 X"这句话在产品页上没有对应证据。
  建议的最小动作：TOP 20 各一个 smoke 应用 + 断言 plugin-specific counter；把
  `*PluginTest` 从"断言注册"升到 `PluginTestHarness.weave()` + 回调断言。

---

## 11. 本轮新增实测（2026-12-16）

以下三个实验都是本机（Corretto 21）跑出来的，代码在 `/tmp/wg-jit-claude`（非仓库产物），
结论可以直接引用：

### 11.1 哨兵栈消不掉 `ArrayDeque.isEmpty` 的翻转

`SentinelStack.java`（`-Dmode=plain|sentinel`、`-Dwarm=true|false`，3 s 静默后开 scope）：

| 形态 | 预热 | 开 scope 时的 deopt |
|---|---|---|
| plain（现状） | 无 | `ArrayDeque.isEmpty` `unstable_if` |
| plain | 交错预热 | **无**（`isEmpty` 不再被单独优化） |
| sentinel（栈底占位） | 无 | `SentinelStack.sentinel` `unstable_if`（自己方法被折叠） |
| sentinel | 交错预热 | **无**（>2 复制自 `-Dmode=sentinel -Dwarm=true`） |

**结论**：哨兵结构只能把陷阱从 JDK 的 `isEmpty` 移到自己的 `size()<=1`，**不能结构性消除**；
现有"交错预热"已经把它压掉。真正唯一的结构修复是"栈永不为空"——但那要求无请求时也压一个
哨兵 scope，会改变所有「无 scope」判定的语义（等于把 `hasScope()` 变成恒真）。因此
**"空栈哨兵"方案不能采纳，现有预热是正确终点**。

### 11.2 静态 `Class<?>` 表钉住类加载器（确认缺陷）

`PinProbe.java`（`URLClassLoader` + 独立目录里的 `Toy.class`，弱引用 + `System.gc()`）：

| 形态 | 类是否存活 |
|---|---|
| 不放进任何表（对照） | **false**（可回收） |
| `CHM<Class<?>, Boolean>` | **true** |
| `CHM<String, Class<?>>` | **true** |

**结论**：`SelfTransformer.WOVEN_CLASSES`、`InterceptorHolder.byInterceptorType`、
`MethodDelegation.DELEGATION_CAPABLE` 三处会钉住所有被织入类所属的加载器。对"一次 install 全生命周期、
类不卸载"的场景无感；对插件热卸载 / 动态生成类 / 多租户隔离的部署，是实打实的 metaspace 泄漏。
修复方向：`ClassValue`（不随表增长、不加载类；JDK 7+，与 JDK 8 目标兼容）或弱引用键。

### 11.3 单个 BCI 的失败预算（结论要收窄）

`TrapBudget2.java`（一个方法、一个分支 BCI、每轮翻转一次形态，`-Xlog:deoptimization` + `PrintCompilation`）：

- 第 1 次翻转：`unstable_if reinterpret`，随后 C1 → C2 重编；
- 第 2–9 次翻转：**没有再出现 deopt**；
- 结束时方法仍以 **level 4** 运行（`143 4` 出现在最后的调用段），**没有**"永久降级到低层"。

参数（本机 `PrintFlagsFinal`）：`PerBytecodeTrapLimit=4`、`PerMethodTrapLimit=100`、
`PerMethodRecompilationCutoff=400`、`Tier4CompileThreshold=15000`。
**结论**：一个投机位置的失败预算确实是 4 次，用完之后 JVM 不再生成投机版本，而不是无限重编；
因此"反复换形态"的代价是有界的。**这个实验不能**用来解释 round-22 的"10 次 retransform → 28 次作废"
——那条现象来自**每次 retransform 让整类作废**（见 11.4），两个机制不同。所以
`agent.batch()` 的必要性仍然成立，但理由应写"避免每次整类作废打断 C2 恢复窗口"，不要写成
"否则用尽 trap 预算"。

### 11.4 预热只覆盖了空/单 scope 两种形态，嵌套请求仍然回退（已修）

真实 `TaintBridge.hasAnyMark` + 真实 `TaintWarmup.warmScopeBranches()`，按应用形态跑
"静默（只查 `hasScope`）→ 第一个请求（一个 scope 且标记已注入）→ 嵌套请求（filter → servlet 两个
scope）"：

| 预热 | 第一请求窗口 | **第一个嵌套请求** |
|---|---|---|
| 关 | `hasAnyMark` bci 30 一次 | —（被第一步吃掉） |
| 开（旧预热） | **0** | `hasAnyMark` bci 30 每次运行都出现（3/3）+ `ArrayDeque.inc` 1–2 条（3 次里 2 次） |

**根因**：每个 helper 都有单 scope 快路径（`stack.size() == 1`）和一条只有嵌套 scope 才走的遍历；
旧预热只喂了"空"和"一个 scope"，遍历在**第一个嵌套请求里**才第一次被编译。
"按 miss 请求"（标记一个无关值、询问干净值）时还有第二处：遍历走到末尾的那条 `hasNext` 分支
（bci 131），只在"没有任何 scope 持有该值的标记"时才出现。

**修复**（`TaintWarmup`）：每次预热循环里每第 8 次 scope 再开一个嵌套 scope（`withNestedScope`），
并在收尾处也跑一次；嵌套 scope 里同时喂"命中"（外 scope 的标记）和"未命中"（一个从没被标记的值）
两种答案。`TaintWarmupTest.aWarmupFeedsTheNestedScopeShapeARequestChainReaches` 钉住嵌套形态确实被喂过。

**修复后实测**（同一探针，3 变体 miss/hit/none × 3 次运行 + 应用形态 3 次）：**全部 0**。
修复前同一探针 1–2 条/次。

> 这条的意义：`docs/jit-regression.md` 第十七轮"第二类 0"的结论只对"预热覆盖到的形态"成立。
> 新增一类请求形态（嵌套 filter→servlet、多租户嵌套、异步 scope 恢复）都应当同时补进预热。

### 11.5 原生复核：`retransformClasses` 空改动也作废

`HotAgent` + `HotTarget`（无 agent，`PrintCompilation`）：3 s 已 C2 之后调用
`retransformClasses`，transformer 返回 `null`（一个字节都不改），`HotTarget::a` 与 `HotTarget::b`
的 C1/C2/OSR 共 4 条全部 `made not entrant`。与 `docs/jit-deopt-attach-scenario.md` 第 10.1 节一致。
前台热循环（`Main` 主线程热、agent 另起线程 retransform）同样 4 条，行为与后台热线程一致。

---

## 12. 优先级建议（按"会不会伤到产品"排序）

| # | 项 | 类型 | 为什么现在做 |
|---|---|---|---|
| 1 | `WOVEN_CLASSES` / `byInterceptorType` / `DELEGATION_CAPABLE` 改 `ClassValue` 或弱键 | 缺陷 | 插件热卸载 = metaspace 泄漏；已有可复现实验 |
| 2 | `health/prometheus/diagnostics` 纳入 `endpointAuthToken` | 安全 | 绑非 loopback 时是暴露面 |
| 3 | `intercept` 含 glob 字符时的 WARN；定义 N 秒无匹配类的 WARN | 可用性 | 两个"静默失配"的经典坑，改动小 |
| 4 | 虚拟线程专项评估（10⁵ 任务、scope 开/关、metaspace） | ~~未知风险~~ 已测 | `benchmarks/virtual-threads.md`（2026-12-27，JDK 21）：10 万短命虚拟线程 ×2 轮、每任务一 scope + 一上下文值 + 一次真实织入回调；第二轮 settled 堆增长 ~0.1–0.3 MB、metaspace 一次性 ~1.2 MB、carrier 峰值 ~41。尚未覆盖 JDK 24+ 的 ThreadLocal 模型与长命虚拟线程 |
| 4b | ~~公开线程栈工具类~~ | 已做 | `api/util/ThreadStacks` 落地，`TaintFindings`/`InterceptorHolder` 已收敛；2026-12-18 补 Java 9 有界 walker 后端（深栈 600 帧时比全量 `Throwable` 便宜 ~30×） |
| 5 | 补 `TaintWarmup` 覆盖检查（常量池/反射扫描"每个公开 helper 都有预热） | 回归 | 494471d6 已经证明这类回归会发生第二次 |
| 6 | TOP 20 插件的 smoke + 断言 | 证据 | "支持 X" 的产品承诺需要机器执行 |
| 7 | 全方法织入切换与否的产品取舍（+4–8 ns/call vs 一次性重织） | 取舍 | 前提数字已变，旧否决不再成立 |
| 8 | `ORIGINAL_BYTES` 上限外的 restore 失败计数进诊断 | 运维 | 大应用里"卸载不回退"是静默的 |
