> 读这篇之前不需要懂 JIT。每一节都从"为什么"开始，先给现象，再给原因，最后给改动。
> 反过来，如果你只想要结论，直接看第 9 节。

---

# JIT 回退是怎么被消除的：一份从零开始的解释

## 1. 先说"JIT 回退"到底发生了什么

Java 程序刚启动时，字节码是**解释执行**的：每个方法调用都像查字典，慢，但稳。

跑了一段时间后，JIT 编译器（HotSpot）发现"这个方法被调了这么多次，值得为它生成机器码"，于是把它编译成机器码。之后调用走机器码，快几十倍。

**问题**：机器码是**基于观察生成的**，不是照搬字节码。

> 编译器的观察 = "这个方法过去被调用时，某个 `if` 走的是哪一边"

如果过去几千次里某个 `if` **永远走真**，编译器就认定"假的那边不可能发生"，**把假分支整段删掉**，在原位置埋一个**陷阱（trap）**。将来真走到了假分支，就踩中陷阱：

1. 这段机器码立刻作废（日志叫 `make not entrant`，"不再可进入"）
2. 下次调用退回解释器
3. 等解释器再跑够次数，重新编译一次

**这就是"JIT 回退"**——不是"程序变慢了"，而是**编译好的快代码被扔掉了，要重新攒一遍**。

代价有多大？实测：一次回退之后，方法的第一段约 150–400 ns/call（解释执行 + 正在编译），稳定后回落到约 10 ns，**大约要 100 万次调用**才重新回到 C2（最高等级的编译）稳态。

---

## 2. 为什么代理（agent）特别容易踩这个坑

一个 Java 应用启动后的头几秒，通常在做什么？

- 健康检查
- Spring/框架扫描
- 配置解析
- 建立连接池

**这些工作一个 HTTP 请求都没有，一个污点标记都不会打。**

而 IAST/APM 代理在启动时就把自己的追踪代码织入（weave）进了 `java.lang.String` 这些热方法里，追踪代码每次调用都要问同一个问题：

```
"这个线程现在有请求上下文（scope）吗？"
```

启动期这个答案**永远是"没有"**。C2 就把追踪代码编译成"永远没有请求"，把"有请求"那一支全部删掉。

**第一个真请求一到达**——正是用户感知延迟最敏感的时刻——所有投机同时失败，一批方法集体作废、集体重编译。

这就是我们测量的场景：启动 3 秒纯业务、无请求，然后开一个 scope（模拟第一个请求到达）。

---

## 3. 实测：修复前，一次运行 7 条回退

用 `-Xlog:deoptimization=debug` 跑真实代理，`docs/jit-regression.md` 记录的场景，修复前每次运行都是这 7 条（3/3 次一致）：

```
TaintBridge.setRanges                 trap_bci=3   null_assert_or_unreached0  make_not_entrant     ← 1 条
TaintPropagation.propagateFromArray   trap_bci=19  class_check                maybe_recompile       ← 4 条
TaintPropagation.numberRanges         trap_bci=62  unstable_if                reinterpret           ← 2 条
```

逐条读：

| 日志里的词 | 它在说什么 |
|---|---|
| `trap_bci=3` | 陷阱埋在方法字节码的第 3 条指令 |
| `null_assert_or_unreached0` | 编译器"坚信"这里不该被走到（空指针或不可达） |
| `class_check` | 编译器"坚信"某处类型是固定的，换了类型就炸 |
| `unstable_if` | 编译器"坚信"某个 `if` 只走一边，另一边出现就炸 |
| `make_not_entrant` | **永久作废**，下次调用进解释器（最重） |
| `reinterpret` | 当场跳解释器，可能稍后重编（较轻） |

7 条里 **6 个项目符号，3 种原因，根源是同一个**：编译器根据"启动期只有一种形态"的观察，做了一次投机。第一个请求带来第二种形态，投机失败。

---

## 4. 消除手段一：把可折叠的 `null` 从编译器视野里拿掉

### 4.1 先看旧的写法

```java
// 旧代码：一个独立的小 helper，无 scope 时返回 null
private static Scope top() {
  ArrayDeque<Scope> stack = STACK.get();
  if (stack.isEmpty()) {
    return null;                 // ← 启动期每一次都走这里
  }
  return stack.peekFirst();
}

static void setRanges(Object value, ArrayList<Range> ranges) {
  Scope top = top();
  if (top == null || value == null) {   // ← 陷阱就埋在这一行
    return;
  }
  top.marks.put(value, ranges);
}
```

### 4.2 编译器的推理链

启动期 `top()` 的返回值**每一次都是 null**。C2 看到的不是"可能为 null"，而是"**从来就是 null**"。于是：

1. `top()` 永远返回 null
2. → `top == null` 永远为真
3. → `top.marks.put(...)` 那三行**永远执行不到**
4. → 给那段代码加 `null_assert` 守卫："我坚信你到不了这里；真到了我就炸"

第一个请求开 scope，`top` 第一次非 null，走进"不该能走到"的代码 → `null_assert_or_unreached0` → 整段机器码作废。

### 4.3 为什么预热治不了这个？

我试过把预热次数从 800 调到 25000，`null_assert` 照样在。原因：

> **`null_assert` 是编译在 `top()` 这个方法内部的。**

`top()` 是一个独立的小方法，C2 对它单独编译时就知道"只能返回 null"。调用方被预热成什么样，都改不了 `top()` 自己的机器码。**预热只能改变"观察计数"，改不了"编译器对可空返回值的推理"。**

### 4.4 改法：把判空放回调用点

```java
// 新代码：判空和取值在同一个方法里，没有独立的 helper
static void setRanges(Object value, ArrayList<Range> ranges) {
  ArrayDeque<Scope> stack = STACK.get();
  if (stack.isEmpty() || value == null) {   // 空栈检查在调用点
    return;
  }
  Scope top = stack.peekFirst();            // 走到这里，编译器已知 stack 非空
  top.marks.put(value, ranges);             // peekFirst() 的返回值不能被推断成 null
}
```

差别在于**非空的事实由谁提供**：

- 旧写法：`top()` 的返回类型是 `Scope`，但它实际可以返回 null。所以调用方必须自己判空 → C2 有理由把它推断成"永远 null"。
- 新写法：`isEmpty()` 在这个方法内部返回，C2 能直接推出"`isEmpty()==false` 时 `peekFirst()` 非空" → **没有可折叠的 null 分支**。

`top()` 被整体删除了（仓库里 0 处调用点）。同样的改写也应用到 `addRanges`、`tag`、`registerBoxedNumber`、`registerParsedValues` 等 12 处热路径调用点。

### 4.5 A/B 实验：同一个方法，只改判空位置

这个实验**不需要 agent**，是最干净的证据（探针在 `docs/examples/AltTop.java`，原样可跑）：

```java
// (A) helper 返回 null
static Scope top() { return stack.isEmpty() ? null : peekFirst(); }
static void useA() { Scope t = top(); if (t == null) return; mark(t); }

// (B) 判空和取值都在调用点
static void useB() {
  ArrayDeque<Object> stack = STACK.get();
  if (stack.isEmpty()) return;
  mark((Scope) stack.peekFirst());
}
```

各跑 3 秒无 scope，然后开一次 scope。实测输出（`-Xlog:deoptimization=debug`）：

```
A 形态：
[3.025s] AltTop.useA   trap_bci=3  null_assert_or_unreached0  make_not_entrant   ← 炸了
done A

B 形态：
done B                                                                          ← 什么都没发生
```

`3.025s` 就是"开 scope 那一瞬"。**A 炸，B 不炸。只差判空写在哪。**

---

## 5. 消除手段二：把每种形态都喂一遍（预热）

### 5.1 现象

剩下两个方法（`propagateFromArray` 的 `class_check` ×4、`numberRanges` 的 `unstable_if` ×2），原因一样：**某条分支在启动期一次都没走过**。

```java
// propagateFromArray 的第一个判断
if (source instanceof char[]) { ... }
else if (source instanceof byte[]) { ... }   // ← 启动期从没进来过，C2 把它折叠掉

// numberRanges 的分派链
if (value instanceof Character) { ... }
if (value instanceof Integer || ...) { ... }
if (value instanceof Boolean) { ... }        // ← 启动期从没进来过
```

### 5.2 改法：安装末尾"预热"一次

在代理安装的最后，用真实的数据形态把这几个 helper 分别调用几百次，让编译器在**第一次编译之前**就见过两类结果。

关键的改动在 `TaintWarmup.java`，要把每种形态都喂到：

```java
// String(char[]) 与 String(byte[]) 两条构造路径都喂
propagateFromArray(marked, new Object[] {marked.toCharArray()});
propagateFromArray(clean,  new Object[] {clean.getBytes(UTF_8)});
// 带 (数组, offset, count) 的三参数重载也喂，它的两个 Integer 强转又是独立的 class_check
propagateFromArray(marked, new Object[] {marked.toCharArray(), 0, marked.length()});
propagateFromArray(clean,  new Object[] {clean.getBytes(UTF_8), 0, clean.length()});

// numberRanges 的每条 instanceof 臂都喂
isTaintedNumber(Integer.valueOf(i));           // 走第一条臂
isTaintedNumber(Boolean.valueOf(i % 2 == 0));  // 走 Boolean 臂
isTaintedNumber(Double.valueOf(i));            // 走 Double 臂
isTaintedNumber(clean);                        // 一条都不走，落在末尾
```

### 5.3 但"喂一遍"也有两种喂法，其中一种是错的

**错误做法（最初那版）：分段跑**

```
无 scope 跑 800 次  →  开 scope 跑 800 次  →  无 scope 跑 800 次
```

问题不在"次数"，在**每一段太长**。C2 的触发阈值远小于 800，所以 C2 在**第一段内部**就已经编译好了，看到的 profile 全是"无 scope" —— **预热自己变成了制造投机的地方**。

**正确做法：同一轮里交替，并且最后停在"请求形态"**

```java
for (int i = 0; i < CALLS; i++) {
  withScope(marked, clean, i);    // 开 scope，命中
  exercise(marked, clean, i);     // 关 scope，未命中
}
withScope(marked, clean, CALLS);  // ← 收尾：仍然停在"开 scope 命中"
```

两个要点：

1. **交错**：编译时看到的 profile 天然是"两种都有"，任何"某个答案永远成立"的折叠都无从发生。
2. **以开 scope 收尾**：最后一个观测形态必须是**第一个真请求到达时的形态**。否则哪怕全程交错，只要最后一次是无 scope，紧接着一次重编又按"无 scope"优化回去。

### 5.4 还有一个顺序问题：预热放在哪

预热原本在 `instrumentJdk()` **之前**。而装 transformer 的过程会 retransform 几十个 JDK 类，产生大量 String 流量 —— 会把预热刚建立的 profile 冲掉。

所以顺序改成：

```
① 装完所有 transformer
② 再预热（交错 + 以开 scope 收尾）
③ 返回
```

代码位置：`TaintBridgeBootstrap.java` 的 install 末尾。

---

## 6. 两种手段的分工（为什么缺一不可）

| 手段 | 管什么 | 能消掉哪几条 |
|---|---|---|
| ① 删 `top()` | **投机本身**：编译器没有可推断成 null 的东西 | `setRanges` 的 `null_assert` |
| ② 交错预热 | **分支形状**：每种分支都见过真和假 | `propagateFromArray` 的 `class_check`、`numberRanges` 的 `unstable_if` |

**预热消不掉 `null_assert`**（4.5 的 A/B 实验已证明：预热怎么调都在）。
**结构修复也消不掉 `class_check`**（`instanceof char[]` 的投机和 null 无关，纯粹是"没喂过 byte[]"）。

两半都做，才是 0。

---

## 7. 修复过程的分阶段实测

同一个 `ScopeLateProbe` 场景（3 秒无 scope → 开 scope → 再跑 3 秒），每次运行统计"第一个请求之后窗口内的 deopt 数"：

| 阶段 | 请求窗口内 deopt | 说明 |
|---|---:|---|
| 修复前 | **7**（3/3 次） | 7 条全落在请求窗口 |
| 只加"交错预热 + 补形态" | **0**（6/6 次） | 剩 2–3 个只在 install 期 |
| 再加"删 `top()`" | **0**（42 次连续复跑） | install 期也归零 |

`install 期` 指的是代理自己的安装+预热循环，那时还没有任何请求，所以不在用户感知路径上。

---

## 8. 顺手修掉的一个真 bug（不是 deopt，你可能会遇到）

复现过程中 `TaintBridge.<clinit>` 直接抛 `NoClassDefFoundError: TaintBridge$EmptyScopeStack`。

原因：**有两份手写的"要挂到 bootstrap 类加载器的类清单"，它们漂移了。**

- agent 入口的 `TAINT_BRIDGE_RESOURCES`
- core 的 `BRIDGE_RESOURCES`

上一轮给 core 那份加了 `EmptyScopeStack`，agent 那份没加。而 agent 在 `premain` 时**先从自己的 jar 追加**到 bootstrap，bootstrap 加载器只看得到被追加的条目 —— 于是少了那个类，`TaintBridge` 静态初始化失败。

修复：清单收进唯一来源 `api/taint/TaintBridgeClasses`，两处都读它；并把 `TaintBridge` 里三个匿名 `Comparator` 改为具名嵌套类（`$1/$2/$3` 编号会随编辑漂移，无法稳定列入清单）。

新增测试 `TaintBridgeClassesTest`：读 `TaintBridge`/`TaintPropagation`/`TaintConcat` 的常量池，断言**每个被引用的桥类都在清单里**。

---

## 9. 结论（一页纸）

**问题**：编译器基于"启动期只有一种形态"做投机；第一个请求带来第二种形态，投机失败 → 机器码作废 → 重新编译。这不是 bug，是 JVM 的合约。

**消除**，靠两类改动：

1. **结构上**：`top()` → `isEmpty() + peekFirst()`，把"可为 null 的返回值"从编译器视野里拿掉。这一条**预热治不了**。
2. **数据上**：预热交错两种形态、覆盖每条分支、**以请求形态收尾**、并放在 install 最后。

**效果**：请求窗口内 deopt 从 **7 → 0**（42 次连续复跑全为 0）。稳态成本不变：`substring` 无 agent 7 ns、agent 无 scope 18–19 ns、agent 开 scope 48–50 ns。

**代价**：预热单次实测 2–10 ms，与插件加载抖动同量级。

**遗留**：如果启动被并行构建拖慢到 1265/1885 ms（正常 1030–1160），会出现 2 个 install 期 deopt —— 属于 CPU 抢占，不在请求路径上。要做到任何负载下都为零，需要把空栈做成哨兵 scope（结构改动），本轮不做。

### 9.1 2026-12-15 复核：新增的派生值 helper 一度把这一类重新打开

第十四～十六轮的结论只对**当时存在的** helper 成立。2026-12-13 的「follow derived values」提交（`494471d6`）给 `TaintPropagation` 加了一批 advice **每次请求都会调用**的新入口（`propagateLength` / `propagateDerived` / `propagateDerivedDecimal` / `propagateAppendPrimitive` / `propagateElementWrite`），以及两条新的 `instanceof` 分派链（`numberRanges` 的 Float 臂、`derivedRangesDecimal`、`collectNumberSources` 的数字/非整数分支）。`TaintWarmup` 没跟着改，于是这些方法的编译剖面又只剩一种形态，第一个请求把它们全部翻掉。

同一份 `ScopeLateProbe` 场景，2026-12-15 复测（每个版本 3–5 次，按 JVM uptime ≥ 3 s 归因）：

| 版本 | 请求窗口内 taint deopt |
|---|---:|
| 当前 HEAD 构建（未改） | **7 / 7 / 7**（每次运行） |
| 补全预热形态 + 去掉可空返回值（本节改动后） | **0 / 0 / 0 / 0 / 0**（ScopeLate 5 次）；FirstRequest 8 次中 7 次为 0、1 次 1 |
| 对照：同一构建关掉预热 | 7–13 |

那 1 次是 `copyShifted` 的一条臂（"经 `via` 链接的整段切片"），2 万请求的长跑里还暴露出预热循环
自身在 CPU 抢占下被延后编译的几条（都在 2–6 s，不在头一秒，也不对应任何请求形态）。它是预热循环
的编译时机问题，不是形态缺口。

修法与第十六轮相同，只是覆盖面补齐：预热把每种装箱类型（Integer / Character / Boolean / Double / Float / 非装箱 String）分别喂一遍分派链，并同时喂 `Math.rint` 判断的**真/假两种答案**（整值 double 与 `i / 3.0` 这种非整值），外加 `String.format` 渲染一个浮点数（这是 `FirstRequestLatencyProbe` 自己的 `%.1f` 摘要行触发的那条路径）。改后的残留全部落在 install 期（1.4 s / 2.2 s），请求窗口为 0。

**同轮修掉的两个真 bug：**

1. **bootstrap 清单漏类（又发生了一次，换了形式）**：`TaintBridge` 里新增的 `VIA_DEPTH` 写成了匿名 `ThreadLocal` → 产物是 `TaintBridge$1`，它随文件里其它匿名类的增删漂移，因此不能列进清单，也就没列。后果不是"少一个优化"：`resolveVia` 在**任何** `via` 链上第一次运行时抛 `NoClassDefFoundError: TaintBridge$1`，而 `TaintBridge.<clinit>` 随即变成 `Could not initialize class`，**整个污点引擎失效**（实测：`Taint instrumentation failed: ... TaintBridge$1`，探针主线程直接 `NoClassDefFoundError`）。修法是把四类每线程计数器/帧队列全部改成具名嵌套类（`PerThreadCounter` / `ExecFrames` / `ViaDepth`），与 `EmptyScopeStack` 同一做法，并加进清单；`TaintBridgeClassesTest` 当场抓出了这个遗漏。
2. **`tryEnter` 的 null 折叠重新出现**：`DEPTH` / `RENDER_DEPTH` / `DISPATCH_DEPTH` 原先用 `get(); if (x == null) new int[1]; set(x)` 的调用点形态，返回值**可空**，且启动期从未走过非空路径。新线程（连接池线程开始服务、或新起一个线程）的第一次 advice 调用就踩 `null_check` + `make_not_entrant`（实测同一个毫秒 4–6 条 `tryEnter` 作废）。改成 `initialValue()` 里分配后 `get()` 永不返回 null，与第十六轮 `top()` → `isEmpty()/peekFirst()` 是同一条原则：**不给编译器一个可折叠的可空返回值**。

### 9.2 2026-12-16 复核：预热漏了"嵌套 scope"这一种形态

真实 `TaintBridge` + 真实 `TaintWarmup`，按应用形态跑：静默（只查 `hasScope`）→ 第一个请求（一个
scope）→ **嵌套请求（filter → servlet 两个 scope）**。旧预热下第一个请求窗口是 0，但**第一个嵌套
请求**稳定作废 `TaintBridge.hasAnyMark`（bci 30，`size()==1` 快路径）和 `ArrayDeque` 一个方法，
每一次运行都出现（run 1–3 与修复前复跑全部复现）；若请求是"询问一个没被标记的值"（miss），还多一条遍历末尾 `hasNext`（bci 131）的
`unstable_if`。

**根因**：每个 helper 都有"单 scope 快路径"和"多 scope 遍历"两种剖面，预热只喂了空与单 scope。

**修复**：`TaintWarmup` 在预热循环里每第 8 次 scope 再开一个嵌套 scope（`withNestedScope`），收尾
处也跑一次；嵌套 scope 内同时喂命中（外 scope 的标记）与未命中（从未被标记的值）两种答案。
修复后 miss/hit/none 三变体 × 3 次、应用形态 3 次**全部 0**。`TaintWarmupTest` 新增一项钉住
嵌套形态确实被喂过（旧预热下该测试必红）。

**部署侧含义**：一次请求开两个 scope 的部署（filter + servlet 各一个，插件默认就是这样）在旧版上
会在**第一个嵌套请求**上有一小段重编；这个修复把那一小段也压掉了。新增任何请求形态（异步 scope
恢复、多租户嵌套）时，同样要补预热。

### 9.3 2026-12-17：预热还必须放在**启动路径的最后**，否则被插件加载冲掉

上一节的"预热"是在 taint 自己的安装末尾跑的。但安装结束后，插件扫描与框架适配还会继续
产生大量**无 scope** 的 `String`/`StringBuilder` 调用。HotSpot 据此把内联进 JDK 方法里的
`ArrayDeque.isEmpty` 重新折叠成"恒真"，把预热铺好的 profile 冲掉；首请求一开 scope 就翻转。
`-XX:+LogCompilation` 对该 C2 版（163 字节 `String.substring`）的作废记录是
`unstable_if`，内联栈为 `ArrayDeque.isEmpty` → `TaintBridge.hasAnyMark` →
`propagateSubstring` → `String.substring`。

修复：`TaintInstrumentation.warmForTraffic()` 在 agent 把插件加载和 attach 扫描全部做完之后
再跑一次预热（`WeaverGirlAgent` 启动路径末尾调用）。实测首请求窗口内 `String.substring` 的
作废从 **2/2/2/2**（4 次运行）变成 **0/0/0/0**；细节与第 28 轮归因更正见
`docs/jit-regression.md` 第二十九轮。

---

## 10. 自己复现

### A/B 对照（无需 agent，最干净的证据）

```bash
mkdir -p /tmp/altcheck && cp docs/examples/AltTop.java /tmp/altcheck/
cd /tmp/altcheck && javac AltTop.java

java -Xlog:deoptimization=debug -Dwhich=A -cp . AltTop   # 看 useA 的 null_assert
java -Xlog:deoptimization=debug -Dwhich=B -cp . AltTop   # 什么都没有
```

预期输出（`3.0x s` 就是开 scope 那一瞬，A 跑得越久这个时刻越稳定）：

```
-A  [3.041s] AltTop.useA()V trap_bci=3 null_assert_or_unreached0 make_not_entrant
+B  （无 useB 相关行）
```

### 真实场景（agent）

```bash
java -javaagent:weaver-girl-agent.jar=plugins=<dir>,taint=true \
     -Xlog:deoptimization=debug \
     -cp <test-classpath> com.github.cc11001100.weavergirl.core.bench.ScopeLateProbe
```

数 `grep -c 'deoptimization.*taint\.'`，修复后为 **0**。

---

## 附录：本文引用的源码位置

| 改动 | 位置 |
|---|---|
| `top()` 删除，热路径 12 处改调用点判空 | `weaver-girl-api/.../taint/TaintBridge.java` |
| 预热交错 + 补形态 + 以开 scope 收尾 | `weaver-girl-core/.../taint/TaintWarmup.java` |
| 预热放到 install 最后 | `weaver-girl-core/.../taint/TaintBridgeBootstrap.java` |
| `propagateTrim` 干净值不再分配 ArrayList | `weaver-girl-api/.../taint/TaintPropagation.java` |
| bootstrap 清单收归唯一来源 | `weaver-girl-api/.../taint/TaintBridgeClasses.java` |

逐轮的详细实测记录（17 轮、含全部原始数字）在 `docs/jit-regression.md`；本文是它的入门版。
