# 底座为 IAST 提供的 Hook 能力（2026-12-07 汇总）

本文对照 `open-iast-java-agent` 的 `docs/capability-audit.md`，列出**属于底座**的那部分现在如何
表达。产品层的规则、漏洞类型、严重级、内容检查仍属于产品，不在本文范围。

## 一、位置模型：`TaintPosition` ↔ 底座 API

| IAST 位置 | 底座表达 | 能力 |
|---|---|---|
| `P<n>` 参数 | `SinkSite.Target.argument(n)` / `CallSite(...argumentIndexes)` | 方法体入口或调用点检查第 n 个实参 |
| `R` 返回值 | `SinkSite.Target.returnValue()` / `CallSite(..., returnValue=true)` | 返回前 / 调用后检查结果 |
| `O` 对象本身 | `SinkSite.Target.receiver()` | 检查 `this`；静态方法自动跳过 |

参数索引是 **0-based**，与 IAST 的 `P0` 一致。索引越界的重载会被跳过，所以一个 sink 站点可以
安全地匹配多个重载。

## 二、sink 的几个形态，各自用哪个 API

| 场景 | API | 说明 |
|---|---|---|
| 应用自己的方法（可织入） | `SinkSensor` | 方法体内 `Taint.sink`；可在 `SinkSite.matching(ClassMatcher…)` 上声明框架基类，到达所有子类 |
| JDK / 第三方类（不可织入） | `CallSiteSensor` | 在调用方检查实参或返回值，callee 类一行不改 |
| 想在方法体里跑产品代码 | `PluginContext.registerTransformer` | 逃生口；字节码只调底座 public 类 |

## 三、传播：跨越边界

| 边界 | 底座能力 |
|---|---|
| 字符串惯用式（concat/trim/replace/split…） | `taint=true` 的 JDK advice |
| 解码（Base64 / URLDecoder） | 已织入，结果整值继承源（编码不织：编码是净化） |
| 请求体（JSON/XML） | `HttpSourceCapture.captureBody(kind, text)` |
| 原生线程 `new Thread` | 构造器织入，任务自动包裹 |
| 线程池 / ForkJoin / 定时 | 已织入 |
| 跨进程（HTTP / MQ） | `TaintSummaries.captureCurrentScope()` / `captureOf(value)` → `restore(digest, value)`；摘要封顶 32 条标签 |

## 四、sink 判定语义

| 需求 | 底座能力 |
|---|---|
| “对 XSS 安全、对 SQL 仍危险” | `Taint.exemptFromSink(value, source, sinkKind)` |
| 只看值的一部分 | `Taint.ranges(value)` 返回 `[start,end)` 切片，产品自行做内容检查 |
| 净化 | `Taint.untaint(value)` / `untaint(value, label)` |

## 五、刻意不做（属于产品，或平台不安全）

- 集合元素写入（`list.add` / `map.put`）：织入 JDK 集合实现会让 JVM 退出。产品在自己的容器类型
  上声明 propagator 规则。
- 值级内容检查（`../`、URL 主机、白名单）：模式与产品规则强绑定，底座只提供切片。
- 漏洞类型、严重级、规则 DSL：产品层。
