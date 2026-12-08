# 问题定义：热 JVM 上 attach 插切点 / 换切点逻辑导致的 JIT 回退

> **这份文档是问题本身的定义，不是解决方案。**
> 目的：会话切换后仍能准确复述"要解决的是什么"，避免把目标错认成启动期 deopt 或别的形态。
> 最后更新：2026-12-08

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

### 8.3 解法：一次把类里所有方法都织上

每个被任何定义选中的类，在**第一次织入**时就把它**所有**非 synthetic / 非 bridge 的方法
都织上标准 hook 协议。织入的代码是：

```java
methodEnter(className, methodName, descriptor, target, arguments)   // 运行时查 registry
```

拦截器列表是**运行时**从 registry 读的。所以：

> 新切点命中这个类里的任何方法 -> 那条 hook 调用**早就在字节码里** ->
> 只需要在 registry 里多一条记录 -> **不调 retransformClasses -> 零作废**

只有"该类第一次被任何切点选中"才需要一次重织，那是必须付的。

### 8.4 代价：选择判据必须搬到运行时

"全方法织入"的副作用是：原来靠**织入时筛选**排除的方法，现在需要在**运行时**排除。
运行时 `matchRuntime` 原本只拿 `(类名, 方法名)`，判定不了三件事，本轮全部补上：

| 判据 | 补法 |
|---|---|
| 参数类型（签名匹配、`@args`） | `InterceptAdvice` 把描述符解析出的参数类型传给 `matchRuntime`（此前只有构造函数传，普通方法传 null） |
| 声明返回类型（`execution(String Foo.bar(..))`） | `Pointcut.matchRuntime` 新增重载，比对 `PointcutExpression.getReturnType()` |
| 方法注解（`byAnnotation`） | `MethodMatcher.matches(name, params, annotations)`，注解由描述符解析出 `Method` 后读 |

这三处都由既有测试抓出，缺一条就有测试失败：

- `ReturnTypeWeavingTest`：`execution(String ...)` 误织 `int count()`
- `WeaverTransformerAnnotationTest`：`byAnnotation` 误织非注解方法

三处解析（参数类型 / 返回类型 / 方法注解）都按 `class|descriptor` 缓存，
热路径是一次 `ConcurrentHashMap` 读，且只有真正需要它的 matcher 才会走到。

### 8.5 实测

`TwoEdits` 探针：12 秒预热到 C2，插第一个切点，等 C2 恢复充分，
再插一个**命中另一个方法**（`other()`，此前未织入）的切点。3/3 一致：

```
before-e2: 40401 39757 40803     <- 第二次编辑前的基线（ns/100k 调用）
after-e2:  41392 39878 40207 ... <- 第二次编辑后
Retransformed = 1                <- 只有第一次，第二次贡献 0
```

对比修复前（同一场景）：`business()` 作废 6 次，首段 101-162ms。
全量测试 `weave + core + api`：**2749 项、0 失败**。

### 8.6 仍然存在的边界

1. **类第一次被选中**：必须重织一次，JVM 合约，不可消除。
2. **未命中方法的调用开销**：每个方法都织了 hook 调用，未命中时多一次 dispatch 判断，
   实测 1-2ns 量级（站点缓存命中路径）。
3. **字节码体积**：每个方法多约 200 字节，首次织入时 metaspace 占用相应增加。
4. **调用方仍可能被重编**：首次织入后，调用方因内联假设变化会被 JVM 重新编译；
   判据看 `Retransformed` 计数与被织入方法自身的事件，不是任意相关方法的 deopt。
5. **长时间运行（小时级）未测**：方法已被 nmethod 老化后编辑的行为。
