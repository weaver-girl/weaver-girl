# 晚加载类的非名字类匹配器：定义路径如何判定 `bySuperClass` / `byInterface`

审计日期 2026-12-06。问题来自 `open-iast-java-agent` 的实际集成：切面底座自研引擎
（`SelfTransformer`，默认）下，servlet / JDBC 这类插件用的
`ClassMatcher.bySuperClass(HttpServlet)` / `byInterface(Filter)` 在一个类
**在 agent 安装之后才被加载**时完全不织入，污点链从请求入口就断了，产品侧一条 finding 都没有；
换回 `-Dweavergirl.weave.engine=agent`（ByteBuddy）则正常。

## 一、根因

`SelfTransformer` 的两条路径：

| 路径 | `classBeingRedefined` | planner 入口 | 用什么判定类匹配器 |
|---|---|---|---|
| 定义路径（首次加载） | null | `plansFor(internalName, loader)` | 只用**类名** |
| retransform 路径 | 非 null | `plansForLoaded(loaded)` | 反射判定 |

`ClassMatcher.bySuperClass` / `byInterface` / `byAnnotation` 的 `matches(String)` 一律返回
false——名字里没有继承信息。于是：

1. 定义路径判定不出 → 不织；
2. 本该由“安装后扫描已加载类并 retransform”补上，但那一次扫描在 `install()` 那一刻就跑完了；
3. 应用服务器在**之后**才加载自己的 servlet/handler，于是永远没有第二遍。

`DefaultInterceptorRegistry.matchForClassBeingDefined` 的注释当时就写着这个设计取舍
（“Such a definition is selected when the class is retransformed after it loads”），
但它假设了“类加载前就装好 agent + 安装时扫描能覆盖”。对 servlet 这种形态不成立。

## 二、修法：从 class file 头读父子关系

class file 的头里就有 superclass 与 interface 的**内部名**，判定 `bySuperClass`/`byInterface`
不需要加载类，只需要顺着名字读 `.class` 资源：

```
定义路径：
  ClassReader(classfileBuffer).getSuperName() / getInterfaces()
        ↓
  DefaultInterceptorRegistry.matchForClassBeingDefined(name, superName, interfaces, loader)
        ↓
  matchesHierarchy(...)  // 沿父类/接口名 BFS，getResourceAsStream 读头，永不 defineClass
```

`Planner` 新增 `plansForBeingDefined(internalName, loader, superName, interfaces)`（默认回退到
`plansFor`），`SelfTransformer` 只在定义路径读一次头。`SelfWeavePlanner` 用它走注册表的
header 匹配，其余计划生成复用与 `computePlans` 相同的 `emitPlans` 尾部，避免两条路径漂移。

`ANNOTATION` 仍需加载类型（注解不在头里），保持原来的 retransform 补织。

## 三、验证

- 新增 `LateLoadedInterfaceMatcherWeavingTest`：安装后再用独立 `URLClassLoader` 定义夹具，
  覆盖 `byInterface` 与**两级父类**的 `bySuperClass`（框架 handler 的真实形状）。
- 端到端：修复前 `open-iast` demo 在自研引擎下 0 条 finding，修复后 xss / command-execution
  均产出（与 ByteBuddy 引擎一致）。SQL 一类在两引擎下都不报，属产品规则覆盖，不是底座问题。

## 四、对插件作者的意思

- `bySuperClass` / `byInterface` 现在**当类首次加载即生效**，不必再假定“等一次 reload”。
- 定义路径只读 class file，不加载类，所以对 bootstrap 类（`java.util.Arrays` 之类）同样安全。
- 一个类如果既不在 classpath 资源里、也无名字可判，仍然只能靠 retransform；这是 `getResource`
  能力的边界，不是逻辑遗漏。
