# 切面底座成熟度评估（2026-12-02）

> 评估对象：Weaver-Girl `main` @ `bc149a76`（v1.0.0 之后 78 个提交）。
> 问题：作为"对外发布的第一个版本（切面底座）"，产品成熟度大概多少？还差哪些方面？
> 方法：本机实测 + 四路只读审计交叉核对。每条结论都附可复跑的证据。

## 一句话结论

**工程底子 8/10，产品成熟度 6.5/10。** 引擎、打包、隔离、测试这些"底座内功"已经到
1.0 水准；把它当成"要交付给第三方做 APM/IAST 产品的平台"来用，还差三块：

1. **契约没有机器在执行** —— SemVer 只写在文档里，没有 japicmp/API 基线；API 面积 187 个公开类型、
   `@since` 历史已经失真。
2. **能力面是"数量型"而非"证据型"** —— 126 个插件里只有 2 个（servlet / springmvc）有框架级 CI 断言，
   其余约 116 个是 best-effort；插件单测大多只断言"注册了什么"，不证明真的织入。
3. **运营面有真实 bug** —— Docker 镜像的 HEALTHCHECK 在 Temurin 8 的 dash 下必然失败；
   `endpointAuthToken` 只保护管理 API，health/prometheus/diagnostics 三个端点不受保护。

外加一条**当前最紧急的事实**：`main` 的 CI 从 2026-12-01 起连续 8 次红，全部是同一个
进程级单例泄漏测试。这条**已在本评估中修掉**（`bc149a76`）。

## 当前门禁实测（2026-12-02，本机 JDK 17）

```
-Pquality-gate clean verify  →  BUILD SUCCESS  9 分 10 秒
164 个模块（163 个 Weaver Girl 模块）
3,849 个测试  0 失败  0 错误  0 跳过
SpotBugs High  0  bug（22 处 ByteBuddy 参数写回误报已在 spotbugs-exclude.xml 记录）
Checkstyle     0 违规（163 个模块）
JaCoCo         19 个引擎/运行时模块全部 "All coverage checks have been met"
dist 包        weaver-girl-agent-*-dist.zip  146 个条目 / 126 插件 + 14 runtime jar
真实挂载       scripts/run-scenario-demos.sh  PASS（有 agent exit 0、无 agent exit 2，行为可区分）
JitPack       com.github.weaver-girl.weaver-girl:v1.0.0  status=ok
```

## CI 红这件事（已修）

`main` 自从 `07acec45`（2026-12-01 05:41）起，CI（JDK 17、JDK 21）和 Release Gate
**每次都在同一个测试** `AgentDiagnosticsTest.memoryTrend_returnsZeroWithFewSnapshots` 失败：

```
expected: <0.0> but was: <1.9E8 ~ 6.4E8>   （8 次运行数字不同、现象完全一致）
```

根因：`AgentDiagnostics` 是进程级单例，`generateReport()` 会记录一次内存快照；任何先渲染过
报告的测试都给同一 JVM 留下两条快照，`memoryTrend` 的"单快照应为 0"断言随之失败。
`ProcessWideState.restore()` 的注释列了一长串要重置的单例，但**漏了 AgentDiagnostics**。

修复：给 `AgentDiagnostics` 加 `resetForTest()`（内存历史 / 热点表 / 故障日志），并在
`ProcessWideState.restore()` 里调用它——这是已经自动包住每个核心测试的 ambient reset。
**验证**：强制失败那对方法的顺序，无 reset 必红（`<6.45E8>`），有 reset 全绿；
修复后核心套件 1,495 测试全过，全量门禁 3,849 测试全过。

（本次提交只含这两个文件；工作区里还有一组未提交的 `bean()` 点切面改动，不属于本次评估。）

## 分维度评分

| 维度 | 分 | 依据（强项 / 缺口） |
|---|---|---|
| **引擎内核**（拦截 / 织入 / 隔离 / 生命周期） | **8.5** | 端到端基准真实（one-hook 290-450 ns，telemetry 关 140-200 ns），1,000/5,000 切点对单次开销无影响；child-first + advice-bridge 父优先不变量有测试；install 后注册新切点能重织入（`isStale`/`reinstallAndRetransform`）；污点传播矩阵覆盖 concat/builder/线程传递。缺口：动态 attach 与 Gradle/Quarkus 等更多部署形态的自动化证据。 |
| **插件生态** | **6** | 126 个真实模块、13 个分组、每 jar 独立 loader、热插拔与卸载可回收（WeakReference 测试）齐；但只有 servlet/springmvc 有 CI 断言，约 116 个 best-effort；906 个插件测试多为 matcher/init 断言，`PluginTestHarness` 真实织入在 126 个内置插件里使用 **0** 次。 |
| **API 契约治理** | **5** | Javadoc 覆盖率高、有 SemVer 文档与 `API_VERSION` 加载校验、拆分包已修；但无 japicmp/revapi/基线，`ApiStabilityTest` 只覆盖 29/187 类型；`@since 1.9.0` 在 v1.0.0 tag 上已存在（26 处），版本历史与代码矛盾；doclint=none、checkstyle 只有 3 条非 Javadoc 规则；api 的 module-info 只 `requires java.base`，却公开签名里用 `java.instrument`/`jdk.httpserver`。 |
| **运营与供应链** | **6** | 发布链结构完整、7 个 workflow、多厂商 JVM nightly、指标/JMX/日志关联全接线；但 Docker HEALTHCHECK 在 dash 下必坏、`endpointAuthToken` 不覆盖 health/prometheus/diagnostics、配置参考不完整且有死键、无 SBOM/provenance/outputTimestamp/API 基线。 |
| **文档与示例** | **7** | 状态机文档诚实（compatibility-matrix 明确标 best-effort）、plugin-developer-guide 641 行、多份 demo 脚本可跑；但 docs 无索引、过程/审计文档混在对外 docs 里，模板仍锁 `1.0.0-SNAPSHOT` 且缺 capabilities 文件，示例仓库只有一个场景。 |

## 发布判断

- **作为"能跑、能挂、有 126 个插件的底座"**：已达到可对外发布的水准（v1.0.0 已发、JitPack 可用）。
- **作为"第三方敢在上面押产品的平台"**：首发应当声明为 **1.0.0-rc / 预发布**，并把下面
  P0 项作为 RC 到 GA 之间的必修项；不要按"GA 稳定契约"的口径去宣传。

## 还差什么（按优先级）

### P0 —— 影响"敢不敢在上面押产品"的硬伤

1. **恢复绿 CI 并守住**（已修本次那条；把绿当发布前硬条件）。tag 发布链当前 `-DskipTests` 且
   release-gate 只在 PR 上跑，tag 出货时可以完全没过质量门禁——改成 tag 时至少校验该 commit 的 CI 结论。
2. ~~**给 API 契约上机器**~~ **已部分完成（2026-12-02，`8a5bdb33`）**：japicmp 已在 `verify` 对
   `weaver-girl-api`/`annotation`/`annotation-runtime` 三个契约模块与 `v1.0.0` 基线比较，二进制/源码
   不兼容即 BUILD FAILURE；其余模块 skip。详见 [`api-compatibility-enforcement.md`](api-compatibility-enforcement.md)。
   仍未做：修正 `@since`（v1.0.0 内的 1.9.0/1.0.1 回改为 1.0.0）、补 `@stable/@experimental/@internal`、
   把 `getInstrumentation()`/`registerTransformer()` 标 `@experimental`。
3. **端点安全收口**：`EndpointBinding` 的 loopback/token/线程上限应用到 health、prometheus、diagnostics；
   修 Dockerfile HEALTHCHECK（改 bash 或用 JVM 探针），否则镜像健康状态永久 unhealthy；
   Helm/Docker 在 `0.0.0.0` 时强制 token 或 fail-fast。
4. **把插件覆盖从"名字"变成"证据"**：TOP 20 插件各一个 smoke 应用并断言 plugin-specific counter
   （jdbc/hikari、redis、kafka、okhttp、dubbo、mybatis、mongo、rocketmq、druid、feign）；
   把 `*PluginTest` 从"断言注册"升级为 `PluginTestHarness.weave()` 真织入一个 stand-in 类并断言回调。

### 已在本评估中修掉的引擎硬伤（第 4 路审计发现，均已验证）

- **re-entrancy guard 覆盖缺口** —— `FieldAdvice`/`CatchAdvice`/`AsyncArgumentAdvice`/
  `ConstructorAdvice` 的入口有 `isInCallback()` 检查，但回调体没有 `enterCallback()`，回调内触发的
  嵌套被织入调用不会被挡（方法路径有挡、字段/捕获/参数改写没有），是一个无限递归窗口。已统一包上
  `enterCallback()/…/finally exitCallback()`，加 `CatchAdviceTest.dispatch_callbackRunsInsideTheReEntrancyGuard`
  回归（无修复必红）。
- **`cflowbelow`/`withincode` 单独使用恒不命中** —— `cflowTrackingRequired` 只在构造 `Type.CFLOW` 时置位，
  而 `cflowbelow`/`withincode` 同样依赖该调用栈；单独用它们时前端不推送帧，`evaluateCflow` 恒 false。
  已在构造时对三者都置位，加 `WildcardRuntimePointcutTest.cflowBelowAndWithinCodeRequireCallStackTracking`
  回归（无修复必红）。

### P1 —— 首个补丁窗口

5. **第三方入口收口**：模板改成解析已发布坐标（Central 或 JitPack 二选一），补 `META-INF/weavergirl-capabilities`，
   CI 对 tag 而非 core main 构建；guide 同步 testkit 片段；让"clone 模板 → mvn verify"5 分钟跑通。
6. **配置真值治理**：删/接死键（`alertRules`、YAML `samplingThreshold/circuitBreakerFailures/circuitBreakerCooldown/logLevel`），
   用真实键生成 `yaml-config-reference.md`，修 `weaver-example.yml` 的 `classNamePattern`、`troubleshooting.md` 的无效建议。
7. **内置插件版本治理**：126 个 jar 补 `weaver-girl-plugin.properties`（version/apiVersion=项目版本），
   release-gate 检查"每个插件都声明且一致"；`/plugins` 返回 incompatible/failed 原因并出对应指标。
8. **文档收口**：`docs/` 加索引；过程/审计文档移入 `docs/internal/`；恢复 Javadoc 门禁（doclint 开 html,syntax,reference）。

### 本轮已修掉（2026-12-02 第二轮修复）

- ~~**`PerInstanceStore` 强引用**~~ **已修**：改为身份弱引用 key（`IdentityWeakKey` + `ReferenceQueue`），
  被回收的 target 在下一次写入时清除；`PerInstanceStoreTest.aCollectedTargetIsNotRetained` 证明（旧强引用版本必红）。
- ~~**`DefaultPluginManager.shutdown()` 未接入**~~ **已修**：`WeaverGirl.shutdown()` 现在调用它，停止健康检查调度线程。
- ~~**`maxTransformations` 累计不重置**~~ **已修**：`reinstallAndRetransform` 开头重置（每次重装独立计量），
  `WeaverTransformerInstallTest.reinstallResetsTheTransformationCap` 钉住。
- ~~**Docker HEALTHCHECK 在 dash 下必坏**~~ **已修**：改 `bash -c`（Temurin 8 有 bash、`/dev/tcp` 可用）；
  真实 200 服务下 `HEALTHCHECK OK`，旧 sh 版报 `No such file or directory`。
- ~~**`endpointAuthToken` 不覆盖 health/prometheus/diagnostics**~~ **已修**：新增 `EndpointBinding.authenticate()`
  包装器，四个端点统一鉴权；`DiagnosticsPluginTest.endpointAuthTokenProtectsTheKillSwitch` 证明未带 token 的
  `POST /agent/interception` 返回 401 且不能关拦截。
- ~~**api 的 module-info 缺 `requires`**~~ **已修**：补 `requires java.instrument` 与 `requires jdk.httpserver`，
  导出 `api.util`。
- ~~**`@since` 失真**~~ **已修**：`1.1.0..1.10.0` 全部归为 `1.0.0`（它们在 v1.0.0 tag 上就已随包发布）。
  另把 `getInstrumentation()`/`registerTransformer()` 标为实验性（Javadoc），`suppressProcessStart` 注明为测试钩子。
- ~~**LICENSE 版权主体**~~ 已改为 `2026 weaver-girl contributors`。
- ~~**死配置键被文档当生效**~~ `weaver-example.yml`、`troubleshooting.md`、`ARCHITECTURE.md` 改指真实 agent 参数
  （`samplingRate` / `circuitBreakerThreshold` / `circuitBreakerCooldownMs`）。

### 仍未修（须写进 known-limitations）

- **`ReturnVersion.LATEST_SNAPSHOT`**：按方法签名保留最后一个返回值（有界于方法数、是设计语义），非泄漏；
  若返回值是大对象且长期不更新，可在 1.x 改为弱引用或可配置保留策略。
- **性能数字自证不一致**：README/RELEASE 的 88–335 ns 与 11-19 同机探针 663–691 ns 相差约 2 倍（基准自述 forks=0、共享机 ±20–30%）；
  `verify-benchmarks.sh` 只守 1 条端到端 scenario，且不在 CI。对外应只承诺"相对回归"，不承诺绝对 ns。
- **"语法兼容 ≠ 语义相同"**：`call` 是 execution 别名、`handler` 匹配名为 handler 的方法、`bean` 按类名、
  `get/set` 是 accessor、`if()` 未知条件默认放行——点切面矩阵的 `supported` 需配一句"语义差异"注解。
- **`@stable/@experimental/@internal` 分级**尚未引入（只有 Javadoc prose 标注）；`japicmp` 不覆盖行为变化与
  `final` 修饰符变化。

### P2 —— 1.x 生态

9. SBOM（CycloneDX）+ build provenance + `project.build.outputTimestamp` + wrapper `distributionSha256Sum`；
10. 补 `NOTICE`/第三方许可证；LICENSE 版权主体由 "Agent Father" 改为实际主体；
11. plugin catalogue、更完整的 examples 仓库、版本化文档站；Helm chart 补 deployment 与 `helm lint/template` CI。

## 复跑命令

```bash
# 全量门禁（本机 9 分钟出头）
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ./mvnw -B -Pquality-gate clean verify

# 本次 CI 修复的定向验证（强制失败顺序）
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ./mvnw -B -pl weaver-girl-core test \
  -Djacoco.skip=true -Dcheckstyle.skip=true -Dspotbugs.skip=true \
  -Dsurefire.runOrder=alphabetical \
  -Dtest='AgentDiagnosticsTest#memoryTrend_returnsZeroWithFewSnapshots+generateReport_containsKeySections'

# 真实挂载路径
SKIP_BUILD=1 scripts/run-scenario-demos.sh

# 容器健康检查（该行在 eclipse-temurin:8-jre 下应报错，证明确是坏的）
docker run --rm eclipse-temurin:8-jre sh -c 'exec 3<>/dev/tcp/127.0.0.1/9401'
```
