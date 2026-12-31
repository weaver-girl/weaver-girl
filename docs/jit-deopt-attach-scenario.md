# 问题定义：热 JVM 上 attach 插切点 / 换切点逻辑导致的 JIT 回退

> **这份文档是问题本身的定义，不是解决方案。**
> 目的：会话切换后仍能准确复述"要解决的是什么"，避免把目标错认成启动期 deopt 或别的形态。
> 最后更新：2026-12-15（第 ②类"切点编辑重织"的验收复核见第 9 节）

---

## 1. 一句话

> 一个已经跑了很久、业务方法早已被 C2 编译成机器码并常驻的 JVM，在运行期通过 attach
> 插入一个新切点、或者把某个切点的逻辑换掉时，**被织入的那个方法的机器码会被作废**，
> 下一次调用退回解释器重新编译，造成一段可感知的延迟尖峰。

## 2. 场景的精确坐标

| 维度 | 本问题中的取值 | 不是什么 |
|---|---|---|
| 时间点 | JVM **已运行很久**（数小时 / 数天） | 不是启动期、不是第一个请求 |
| 方法状态 | 目标方法**早已达到 C2**，机器码常驻、稳定 | 不是 C1、不是还没编译 |
| 触发方式 | **运行期 attach**（`agentmain`）后注册定义，或运行期改已有定义的逻辑 | 不是 `premain` 启动时织入 |
| 触发内容 | ① 插入新切点 ② 换切点逻辑（拦截器实现/优先级变了） | 不是"新增一个类"、"新增一个完全没被织过的方法" |
| 可观测后果 | `PrintCompilation` 里目标方法 `made not entrant`；之后一段调用的耗时尖峰 | 不是"整机变慢"、不是 GC、不是锁竞争 |

### 2.1 必须区分开的三种"回退"

业界常把三件事都叫 "JIT 回退"，但它们成因不同、解决程度不同。**本问题只关心第 ②类**
（另两类在本仓库的 `docs/jit-regression.md` 里有各自记录）：

1. **启动期 profile 投机失败**——启动期只有一种形态（无请求/无 scope），C2 据此折叠分支；
   第一个请求翻转形态。*成因是"编译器没见过另一种形态"，与切点编辑无关。*
2. **← 本问题：热 JVM 上切点编辑引发的重织**——方法已编译好；编辑导致字节码变化，
   JVM 合约强制作废。*成因是"字节码变了"，不是"profile 单一"。*
3. **JVM 自身的常态重编译**——不挂 agent 也有；属 JVM 正常行为，工具侧不负责消除。

## 3. 为什么这件事"看起来"不该发生

这是问题的技术基础，也是方案之所以可能的理由：

1. 织入的 advice 是**固定的一小段代码**：进入时查一次 registry、把匹配的拦截器挨个回调、退出。
2. **拦截器列表是调用时从 registry 读的**，不是编译进字节码的。
3. 因此对**同一个方法**：新增一个拦截器、替换它的逻辑、改它的优先级 —— **字节码完全不需要变**。

也就是说，"切点变更必须重织"在绝大多数情况下是**假需求**。真正必须新字节码的只有：

- 该类**从未**被织入；
- 命中的是**另一个方法**（原方法织过，新方法没织）；
- 需要的是**另一种 advice 形态**（方法 → 构造器 → field → catch → static-init）。

## 4. 验收标准（"解决了"的判据）

**必须同时满足下面三条，缺一不可：**

| # | 判据 | 怎么测 |
|---|---|---|
| A | 在**已 C2 编译**的方法上，**加第二个 hook** 后，目标方法的 `made not entrant` 次数为 **0** | `PrintCompilation` 里按编辑时间窗切分，数目标方法 |
| B | 在同一个方法上**换掉 hook 的实现**（同名定义原地替换）后，同样为 **0** | 同上 |
| C | 上面两条之后，**新 hook 必须真的被调用**（不能靠"不织"让 hook 失效来骗过 A/B） | 每次编辑后跑固定次数调用，计拦截器命中数 == 调用数 |

补充说明：

- **"第一次在该方法上插切点"必然要付一次 deopt**——计划增长了、字节码必须变，这是
  `retransformClasses` 的 JVM 合约，任何方案都消除不了。它**不算未达标**，但必须
  在实测中单独标注，不能混进 A/B 的统计。
- 判据里"目标方法"指**被织入的那个类的方法本身**，不含 JVM 内部（`String`、`HashMap` 等）
  自身产生的无关 deopt。

## 5. 反面清单：这些"解决"不算解决

会话切换后最容易理解错的地方，先列清楚：

- ❌ **改成"不 attach、重启再织"** —— 回避问题，不是解决。
- ❌ **用 `agent.batch()` 把多次编辑合并成一次** —— 只减少次数，A/B 里单次编辑的 deopt 仍在。
- ❌ **只在 reload 路径加 `planWouldGrow`** —— 若 attach 首轮仍全量重织，A 场景里
  "插一个新 hook 到已织入方法"依然 deopt。
- ❌ **让 hook 不生效来换性能** —— A/B 数字好看，但判据 C 失败。
- ❌ **把"启动期第一个请求的尖峰"当成这个问题** —— 那是第 2.1 节里的 ①类，不同成因。
- ❌ **用 segment 耗时推断代替日志计数** —— 负载一抖动就误判，必须看 JVM 自己的
  `made not entrant`。

## 6. 当前仓库里已落地的部分（截至 2026-12-08）

> 这一节只记录**已经做了什么**，供后续会话判断"还差什么"，不当作问题已解决的证据。

- 自研引擎的 reload 路径原本**无条件重织**，已于提交 `51a0dbdd` 改为按"计划指纹"判定：
  `MethodWeaver.Plan` 的 `(methodName, descriptor, hookOwner, mode, hookNames)` 不变则不重织。
- 计划指纹记录放在 `SelfWeavePlanner.PLAN_SIGNATURES`（进程级，跨 install 存活）。
- 指令级 weaver（extra weaver）的产物是黑盒，不能进指纹 → 指纹里额外记"上次是否有
  extra weaver 生效"，有则一律重织。
- 审计工具：`scripts/audit-pointcut-deopt.sh` + `PointcutEditAuditProbe`
  （按 `MARK editN-begin/end`（JVM uptime）切分 `-XX:+PrintCompilation` 的时间窗，
  按窗口统计目标方法的 `made not entrant`，并打印每次编辑后的 hook 命中数）。

## 7. 验收结果（2026-12-08，3 次运行完全一致）

命令（12 秒预热，确保目标方法已达 C2；每次编辑后跑 20 万次调用）：

```bash
scripts/audit-pointcut-deopt.sh 12000
```

三次输出均为：

```
deopts per window: edit1=2  edit2=0  edit3=0  outside=2

edit1 first-pointcut   : deopts +0, hookA calls = 200000
edit2 second-hook      : deopts +0, hookB calls = 200000
edit3 logic-swap       : deopts +0, hookA calls = 200000
```

（探针内部打印的 `deopts +0` 是进程内读 `-Xlog` 文件的结果，而 `-Xlog` 由 VM 线程异步写盘，
读的时候可能还没落盘；**权威数字是外部脚本按 uptime 时间窗归因的 `deopts per window` 那一行**，
上面表格与第 4 节判据都以它为准。）

逐条对照判据：

| 判据 | 要求 | 实测 | 结论 |
|---|---|---|---|
| A | 已 C2 的方法上**加第二个 hook** → 0 deopt | `edit2=0` | ✅ |
| B | **换 hook 实现** → 0 deopt | `edit3=0` | ✅ |
| C | 编辑后 **hook 真的被调用** | 200000／200000／200000 | ✅ |
| — | 首次插切点（必须付的代价） | `edit1=2`，字节码 41→201 | 符合预期，非未达标 |

`outside=2` 的两条是：warmup 期 C1→C2 的正常作废（`538`），以及织入后 C1 被 C2 替换
（`12852`）——都不在任何编辑窗口内，也不属于本问题。

### 这证明了什么

**证明了**：在"方法已 C2 编译"的前提下，往已织入的方法上加 hook、换 hook 实现，
或在**同一个类里**把切点加到一个此前没被选中的方法，都不再调用 `retransformClasses`，
因此不再作废任何已编译方法，而新 hook 立即生效。

## 8. 方案：让字节码一次成型（2026-12-09）

### 8.1 先纠正一条错误的旧结论

`docs/jit-regression.md` 开头写的是"transformer 返回 null（字节码不变）不 deopt"。**这是错的**，
本轮实测推翻：

| 实验 | 结果 |
|---|---|
| `retransformClasses(X)`，transformer 返回 `null`（`canRetransform=true`） | **2 次 `made not entrant`** |
| `retransformClasses(X)`，transformer 返回 `null`（`canRetransform=false`） | **2 次** |
| `redefineClasses` 传入**完全相同**的原始字节 | **2 次** |

结论：**作废的开关是"调没调 retransform/redefine 这个 API"，不是"字节变没变"。**
所以唯一的解法是**根本不调它**。

### 8.2 为什么单靠"计划指纹"不够

上一轮实现的 `plansUnchangedFor` 只在"计划不变"时跳过提交，能覆盖同一方法加 hook、换实现。
但**覆盖不了**"新切点命中一个此前没织入过的方法"——那时计划确实变了，字节码必须改，
必须调 `retransformClasses`，于是该类**所有**已编译方法一起作废（JVM 的作废单位是类）。

实测：只命中 `other()` 的新切点，让**没被改写的** `business()` 作废 6 次，
首段 100k 调用从 24ms 涨到 **101-162ms**。

### 8.3 被否决的方案：一次把类里所有方法都织上（已回退）

我试过、并且已经回退。理由不是设计不好，而是代价是灾难性的：

> 一个有 1000 个方法的类，只 hook 1 个方法，却让另外 999 个方法全部变慢。

实测（`WideTarget`，5 个同形状方法、只 hook 其中一个，2 亿次调用取最优）：

| 形态 | 无 agent | 全方法织入 |
|---|---:|---:|
| 被 hook 的 `hot()` | 16 ns/call | **194 ns/call**（12 倍） |
| **未被选中的 5 个方法合计** | 83 ns/call | **258 ns/call**（3.3 倍） |
| 未命中方法的字节码 | 43 bytes | **203 bytes** |

未命中的方法每次调用多付约 39 ns，即便它根本不该被拦截。放大到真实应用，这等于
"给每个类里的每个方法都加一层开销"，正好是 APM/IAST 最不能做的事。

它换来的收益（一个类里新增切点不再重织）远小于代价（未命中方法永久变慢）。

回退后实测：`cold1` 回到 43 bytes，未命中方法 79 ns/call（= 无 agent 基线），
被 hook 的 `hot()` 111 ns/call。

**教训**：JIT 回退是一次性的尖峰，用它去换永久的稳态开销，这个交换不成立。

> **2026-12-15 复核**：上表与"39 ns/call"测于 2026-12-09。12-10 的 `ldc Class` 优化（`dba06818`，
> 无命中调用 772 → 3–5 ns）之后同法重测，未命中方法只多付 **+4–8 ns/call**（见第 10.3 节）。旧代价
> 的主要来源已经被那次优化去掉了，**"这个交换不成立"的结论应当改成"这个交换的价码变了"**，
> 是否切换由产品取舍决定。

### 8.4 附带成果：运行时判据补全（保留）

回退全方法织入时，一并补了三处运行时判据。它们**保留**，因为修正的是真实的判定缺口：
运行时 `matchRuntime` 原本只拿 `(类名, 方法名)`，判不了：

| 判据 | 补法 |
|---|---|
| 参数类型（签名匹配、`@args`） | `InterceptAdvice` 把描述符解析出的参数类型传给 `matchRuntime`（此前只有构造函数传，普通方法传 null） |
| 声明返回类型（`execution(String Foo.bar(..))`） | `Pointcut.matchRuntime` 新增重载，比对 `PointcutExpression.getReturnType()` |
| 方法注解（`byAnnotation`） | `MethodMatcher.matches(name, params, annotations)`，注解由描述符解析出 `Method` 后读 |

这些缺口只要有任何判据搬到运行时就会暴露，由既有测试抓出：

- `ReturnTypeWeavingTest`：`execution(String ...)` 误织 `int count()`
- `WeaverTransformerAnnotationTest`：`byAnnotation` 误织非注解方法

三处解析都按 `class|descriptor` 缓存，热路径是一次 `ConcurrentHashMap` 读，
且只有真正需要它的 matcher 才会走到。全量测试 2749 项全过。

### 8.5 当前状态：哪些做对了，哪些仍是未解

**已解决**（判据 A/B/C，见第 7 节）：同一个方法上加 hook、换 hook 实现，
不调 `retransformClasses`，零作废，hook 立即生效。

**未解**：一个类里**新增一个此前未织入的方法**的切点，仍须重织一次该类的全部方法，
兄弟方法被连累（实测 `business()` 作废 6 次，首段 101-162 ms）。

这是 JVM 合约与"不能全方法织入"之间的真实矛盾：

- 要让新增切点不重织，类里所有方法必须预先织好 → 未命中方法永久付开销（8.3 否决）
- 要未命中方法零开销，就只能按需织入 → 新增切点必须重织（本行）

**当前选择：不牺牲稳态。** 即接受新增方法切点时的一次性重织，保住未命中方法 0 开销。

可行的缓解方向（都未实施，需单独评估）：

1. **重织后不改兄弟方法的字节码，但 JVM 仍会作废整类** —— 这条路已被实测堵死
   （8.1：作废开关是 API 调用本身）。
2. **把新切点的生效推迟到一个离峰时刻**，或由调用方用 `agent.batch()` 合并。
   只减少次数，不消除单次代价。
3. **用另一种调用点模型（indy）**，让"调用哪个拦截器"在调用点绑定，换掉内联模型。
   代价是每个调用点多一次间接跳转，与现有织入模型冲突，收益不抵。

---

## 9. 复核（2026-12-15）：判据 A/B/C 仍然成立

用同一脚本、同一场景重跑（12 s 预热，每次编辑后 20 万次调用）：

```bash
scripts/audit-pointcut-deopt.sh 12000
```

```
deopts per window: edit1=2  edit2=0  edit3=0  outside=2

edit1 first-pointcut   : deopts +0, hookA calls = 200000
edit2 second-hook      : deopts +0, hookB calls = 200000
edit3 logic-swap       : deopts +0, hookA calls = 200000
```

与 2026-12-08 的记录逐字一致：判据 A（已 C2 方法上加第二个 hook）0 次作废、判据 B（原地换 hook
实现）0 次作废、判据 C（新 hook 真的被调用）200000/200000，首次插切点仍付一次（`edit1=2`，符合
第 4 节的约定）。

同日复核还发现，**第 ②类（切点编辑重织）之外的第 ①类（请求路径上的 profile 投机）** 在
`494471d6`（新增派生值 helper）之后一度重新出现，已由补全预热与去除可空返回值修复；细节见
`docs/jit-regression.md` 第二十轮与 `docs/jit-deopt-explained.md` 第 9.1 节。

## 10. 2026-12-15 复核：首次插 Hook 的精确上限（回答"运行期首次插 Hook 能不能解决"）

先给判据：第 4 节的 A/B/C 只管"已织入方法上的后续编辑"。**"首次"插 Hook 是另一件事**，本轮把它单列实测。

### 10.1 作废是整类、且由 API 调用本身触发

原生复现（无 agent）：transformer 只改 `Pair.other()`，`business()` 字节原样不动。
`retransformClasses(Pair.class)` 之后 `-XX:+PrintCompilation`：

```
Pair::business (41 bytes)   4   ...    made not entrant      ← 字节一个都没改
```

transformer 返回 `null`（`-Dnoop=true`）也一样。**所以"首次"的作废不是"改了哪个方法"，而是一次
retransform 作废整个类**——这一条修正了本文档第 8.1 节和旧版 `docs/jit-regression.md` 开头
"字节不变就不 deopt"的说法。

### 10.2 真实引擎首次插 Hook 的实测（`FirstHookCost`，同进程 3 次）

基线 238–283 ns/call（已 C2）→ `install()` → 连续 10 万次窗口：

| 项 | 实测 |
|---|---:|
| install（含 retransform） | **67–99 ms** |
| 第 1 个 10 万调用 | 1065–1320 ns/call |
| 第 2 个 | 431–559 |
| 第 3 个 | 409–545 |
| 第 4 个 | 335–423 |
| 稳态（钩子命中后） | **400–505** |

冷方法（`-DwarmMs=0`）同样 90–92 ms、同样首窗 1.1 µs/call——因为作废单位是类，与方法热不热无关。

### 10.3 "不付这次 retransform"的唯一结构性办法：全方法织入（第 8.3 节否决，本轮重测）

否决依据是"未命中方法每调用多付 ~39 ns"，测于 2026-12-09；而 2026-12-10 的 `ldc Class` 优化把
无命中路径从 772 ns 压到 3–5 ns——否决所依赖的那一半成本已经变了。本轮同法重测（`UnhookedCost2`）：

| 形态 | 被 hook 的 `hot()` | 未命中的兄弟方法（每个） |
|---|---:|---:|
| 无 agent，Wide | 18 | 18 |
| 只织 `hot`（现状） | 23 | 19 |
| 全方法织入，Wide | 26 | **26**（+7 vs 现状） |
| 无 agent，Fat(61 方法) | 16 | 20 |
| 只织 `hot` | 22 | 23 |
| 全方法织入，Fat | 26 | **27**（+4 vs 现状） |

**代价是 +4–8 ns/call，不再是 39 ns。** 但它只消掉"同一类里新增方法"这一种编辑；命中一个**此前
没被选中的类**仍要 retransform 整类。所以第 8.5 节那组矛盾变成：

| 想要 | 路径 | 代价 |
|---|---|---|
| 新增方法不重织 | 该类第一次被选中时全方法织入 | 未命中方法永久 +4–8 ns/call |
| 未命中方法零成本 | 按需织入（现状） | 新增方法要 retransform 一次（~80 ms + 一个首窗） |

**现状选择的是后者**。是否切换到前者，取决于部署能否接受"未命中方法永久慢 25%–40%"；这不是
"JIT 回退不能解决"，而是"解决它要拿稳态成本换一次性尖峰"的取舍。

### 10.5 更正：判据 A/B 的统计口径只覆盖目标方法

第 4 节判据 A/B 的"0 次作废"数的是**被织入的那个方法本身**。2026-12-15 把统计放大到"编辑窗口里
所有方法"后，实测发现：换 hook 实现（edit2/edit3）**目标方法 0 作废，但我们自己的分派路径被
作废 5 个方法**（`BuilderInterceptors$BeforeCallbackInterceptor.before` ×4–5、
`InterceptorHolder.cacheFor` ×1），原因为 `class_check`。

机制：`InterceptAdvice` 里 `def.getInterceptor().before(invocation)` 是一次 `invokeinterface`，
C2 对"该接口字段只见过一种实现"做了投机；换实现后同一调用点看到第二种类型。最小复现
（无 agent、只换一个 lambda 字段）：

```java
Holder h = new Holder(x -> x + 1);   // 热 3 秒，Holder.run 里的 applyAsLong 单态
h.op = x -> x + 2;                   // → Holder.run  trap_bci=5  class_check ×4
```

**所以"换 Hook 逻辑零回退"的正确表述是：目标方法零回退；分派壳有一次性的方法级重编。**
代价实测（`SwapCostProbe`）：edit2 install 26 ms、目标方法 0 作废、分派路径 5 个作废、
第一个 200k 调用 844 ns/call（基线 236）、第二个 200k 回到 524；edit3 同量级。

**2026-12-15 已修（第 23 轮）**：builder 回调改为绑定 `MethodHandle` 分发之后，换实现那一窗我们的
作废从 5 个降到 **0–1 个**，首个 200k 从 578–772 降到 457–602，稳态 439–548 与之前同量级。
edit2 仍剩 4 个，是 `InterceptorHolder` 的冷路径（注册使站点缓存失效，下次调用才走一次
`cacheFor/plan/dispatchFor/publishSiteCache`），不在每请求热路径上。注意：**改成 static 方法引用
并不能解决**（方法引用与 lambda 是不同的 lambda 类，同样触发 `class_check`）；有效的是绑定句柄。

### 10.4 结论（一句话）

**运行期首次插 Hook 不可能做到零 JIT 回退（JVM 合约），但现在做到了"代价确定且可预估"：
一次 ~80 ms 同步部署 + 第一段 10 万调用最多 1.3 µs/call，之后回到稳态 400–505 ns/call；
同一类里后续加 Hook / 换实现仍是 0 次作废（第 7 节判据 A/B/C 本轮仍成立）。**

### 10.6 边界：注销最后一个 Hook 后类不还原（已修，2026-12-15）

第 4 节判据只覆盖"加 hook / 换实现"，没有覆盖"**移除**"。实测：`registry.unregister()` 之后
钩子不再触发（命中 0），但类保留织入形态，每次调用仍多付 ~49 ns/call，且进程余下生命周期都如此。
三个原因叠加：注销没有触发重织、`retransformNewlyMatching` 跳过无匹配定义的类、retransform 交给
transform 的是已织入字节（"返回原字节"还原不出来）。

修复：引擎保存定义时原始字节并新增 `restore`，注销时把"上次织过、这次无定义匹配"的类按原始字节
还回给 JVM（一次整类作废，换掉永久开销）。修复后稳态回到 baseline（239–264 vs 232–269 ns/call），
还原后编译的是 41 bytes 原始字节码。细节与取舍见 `docs/jit-regression.md` 第 24 轮。

### 10.7 2026-12-16：一个 BCI 的失败预算与"嵌套 scope"那类残留

- **原生复核 10.1**：前台/后台热线程都复现——3 s 已 C2 后 `retransformClasses`，transformer 返回
  `null`（一字节不改），目标类 C1/C2/OSR 共 4 条 `made not entrant`。这与本文第 10.1 节一致。
- **单个 BCI 的失败预算**：`PerBytecodeTrapLimit` 默认 4（本机 `PrintFlagsFinal`）。一个单分支方法
  第 1 次翻转作废、第 2–9 次翻转不再作废，最后仍以 level 4 运行。所以"反复换形态"的代价**有界**；
  这与 round 22 的"10 次 retransform → 28 次作废"不是同一机制（后者是每次整类作废）。
- **第 ①类（请求路径 profile）也有新的覆盖缺口**：预热只喂了"空/单 scope"，一次请求开两个 scope
  （filter → servlet）是第三种形态，旧预热的第一个嵌套请求会作废 `hasAnyMark`（5/5 次一致）。
  已修复并补测试；见 `docs/jit-deopt-explained.md` §9.2 与 `docs/jit-regression.md` 第二类补充。
