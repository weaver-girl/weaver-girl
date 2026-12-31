# Weaver-Girl 产品能力完善 TODO

> 目标：向业内成熟产品（SkyWalking / OpenTelemetry Java Agent）看齐
> 更新时间：2026-12-26（统计口径见下，全部可在本机复跑）

本文是**现行路线图**。`LOOP-TODO.md` 是 2026-06 的历史归档，只作记录保留，不再维护；
2026-05…07 的 `docs/superpowers/` 计划归档是本地工作材料（已被 `.gitignore` 排除，
新克隆看不到，`check-docs-links.py` 也只统计 git 跟踪的文件）。历史里程碑（P0-P33）见文末。

## 📊 当前统计（2026-12-26 实测）

命令与口径都写在表里，任何一条都可以照着复核。

| 指标 | 数值 | 口径 / 复跑命令 |
|------|------|------------------|
| 主源码文件 | **595** 个 / **115,801** 行 | `find . \( -path '*/src/main/java/*.java' -o -path '*/src/main/java9/*.java' \) -not -path '*/target/*' -not -path './examples/*' \| wc -l`（行数把 `find ... -print0 \| xargs -0 cat \| wc -l` 换成这条） |
| 测试源码文件 | **740** 个 / **112,612** 行 | `find . -path '*/src/test/java/*.java' -not -path '*/target/*' -not -path './examples/*' \| wc -l` |
| 测试用例 | **4,673** 个，0 失败 | 全量 `./mvnw -B -o test -Djacoco.skip -Dcheckstyle.skip -Dspotbugs.skip`，日志里 567 条 `Tests run: N ... -- in <class>` 的 N 求和 = 4,673；独立口径 `grep -rn --include=*.java --exclude-dir=target '@Test' . \| grep -v './examples/' \| wc -l` = 4,676（3 个差异来自带 `assumeTrue` 的跳过用例） |
| 有测试的模块 | **153** 个 | `find . -path '*/src/test/java' -type d -not -path '*/target/*' \| wc -l` |
| 提交总数 | **700** | `git rev-list --count HEAD` |
| Maven reactor 模块 | **167** 个（根 pom 声明 13 个顶层 `<module>`） | `./mvnw -B -o validate ... \| grep -c 'Building '`；`grep -c '<module>' pom.xml` |
| 内置插件（capability） | **126** 个模块 / **127** 个插件名 | `find weaver-girl-plugins -mindepth 2 -maxdepth 2 -type d -name 'weaver-girl-plugin-*' \| wc -l`；插件名以 `plugins-catalogue.json` 的 `counts.instrumentation` 为准（`async` 一个 jar 带两个 `name()`） |
| 运行时插件（runtime） | **16** 个 | `ls -d weaver-girl-runtime-plugins/*/ \| grep -v target \| wc -l` |
| 插件元数据覆盖 | **142** 个 jar 全部带 `META-INF/weaver-girl-plugin.properties` | `python3 scripts/check-plugin-metadata.py` → `PLUGIN METADATA OK on 142 jar(s)` |
| 插件目录覆盖 | **143** 个插件名 / 142 个模块，字段齐全 | `python3 scripts/gen-plugin-catalogue.py --check` → `PLUGIN CATALOGUE OK: 143 plugins in 142 modules, 142 packaged jars agree` |
| 真实织入 harness 用例 | **41** 例 / 18 个内置插件（19 个测试类）/ 0 失败 | `python3 scripts/check-plugin-harness.py` → `HARNESS GATE OK: 41 cases in 19 classes, 0 failures` |
| 文档 | git 跟踪 **51** 篇 / **14,983** 行（含 `docs/index.md`）；`check-docs-links.py` 实测 `50/50 documents、124 条相对链接`（另 12 篇 `docs/superpowers/` 本地草稿已被两处 `.gitignore` 排除，不入发布集） | `git ls-files docs \| grep -c '\.md$'`；`python3 scripts/check-docs-links.py` |
| CI workflow | **10** 个 | `ls .github/workflows/*.yml \| wc -l` |
| 构建/校验脚本 | **38** 个 | `ls scripts/*.sh scripts/*.py \| wc -l` |
| 第三方接入示例 | **11** 个文件，3 个测试全绿 | `./mvnw -B -f examples/third-party-plugin/pom.xml clean verify` → `Tests run: 3, Failures: 0` |
| 分发包 | `weaver-girl-agent-1.2.0-dist.zip`，150 条目 = 126 capability + 16 runtime + agent/CLI/示例配置/README/LICENSE/NOTICE | `unzip -l weaver-girl-agent/target/weaver-girl-agent-1.2.0-dist.zip` |

> 口径提醒：`clean` 会删掉部分模块的 `target/surefire-reports/`，所以"按 surefire XML 统计"
> 得到的是该次构建实际留下报告的模块（本轮 562 个文件 / 4,615 例），**低于**日志里的真实总数
> 4,670。对外报数一律用日志口径（它覆盖全部 167 个 reactor 模块），XML 口径只作交叉验证。

## ✅ 已完成（2026-06 → 2026-12）

### 核心引擎 (P0-P10)
- Maven 多模块架构（api / weave / core / annotation / agent / plugins / runtime-plugins）
- 字节码织入引擎：28 个 weaver、`InstructionProbe` 的 22 个事件族、native 方法接管
- SPI 插件加载机制 + 每个 jar 独立 `PluginClassLoader`（child-first，advice 桥父优先）
- 126 个内置能力插件模块（127 个插件名，`async` 一个 jar 带两个）+ 16 个运行时插件，覆盖
  HTTP/Spring/JDBC/Redis/Kafka/gRPC/MongoDB/HTTP 客户端/调度/云/可观测等 11 个分组
- CI（GitHub Actions，JDK 8/11/17/21 矩阵 + 多厂商 JVM 夜间矩阵）
- Docker 集成测试（`Dockerfile` 的 HEALTHCHECK 已改为 `bash`，在 Temurin 8 下可用）

### 生产安全 (P11-P15)
- 熔断器（`InterceptorCircuitBreaker`）、自适应采样（`SamplingController`）
- `ThreadContext` 上下文传播 + `ContextPropagator` SPI（executor / 线程池 / 响应式 seam）
- YAML 配置 + 热重载、`AgentStatus` 运行状态

### 安全 + 文档 + 修复 (P16-P20)
- 安全加固（ClassLoader 隔离、资源上限、`EndpointBinding` 统一鉴权）
- 文档（README / quickstart / plugin guide / config reference，并已补齐 `docs/index.md`）
- 关键 MatchType 修复（Servlet/JDBC `byName`→`byInterface`/`bySuperClass`）+ 晚加载类匹配器

### 事件 + 发布 (P21-P24)
- 结构化事件系统（`InterceptorEvent` → Publisher → Listener）、JSON 事件输出
- MatchType 回归测试、Release workflow（tag → GitHub Release + SHA-256）

### 生产级能力 (P25-P29)
- 实战化 Sample App（嵌入式 Jetty + H2）、Prometheus 指标导出（`:9400`，4 个核心指标）
- 配置校验（`getConfigLong/Boolean/Enum` + 告警输出）
- JMX 自身监控（`AgentMXBean`：拦截计数 / 耗时 / 转换类数）
- 社区文档（CONTRIBUTING / ARCHITECTURE / CHANGELOG）

### 2026-12 完成的收口工作

- **供应链**（T3）：CycloneDX aggregate SBOM（176 组件）、`project.build.outputTimestamp` 可复现
  构建、wrapper `distributionSha256Sum` 固定、`NOTICE` 与 SBOM 交叉校验，全部由
  `scripts/supply-chain-check.py` 守（release / CI 均接入）。
- **插件元数据**（T1）：142 个插件 jar 全部带 `weaver-girl-plugin.properties`，`verify` 阶段逐 jar 校验。
- **插件证据等级**（T2/T7）：`PluginTestHarness` 真实织入真实类并断言回调，`check-plugin-harness.py`
  守 19 个 `*EndToEndTest` / 41 用例 / 0 失败，覆盖 18 个内置插件（servlet / springmvc / jdbc（含 H2）/
  hikari / druid / httpclient / caffeine / timing / trace-correlation / exception / reactor / rxjava /
  okhttp / lettuce / jedis / vertx / grpc / kafka）；另有 testkit 的
  harness 自测与 sample 侧的 redaction 插件 harness 测试。
- **API 契约上机器**：japicmp 对 `api` / `annotation` / `annotation-runtime` 与 `v1.1.0` 基线比较，
  不兼容改动直接 BUILD FAILURE。
- **文档索引**：`docs/index.md` 按「用户 / 开发者 / 运维 / 决策」四组覆盖全部文档，
  `scripts/check-docs-links.py` 校验覆盖率与全部相对链接。

## 🔮 后续（未完成，按优先级）

### P0 —— 影响"第三方敢不敢押产品"
- ~~API 契约上机器~~ 已完成（见上）；仍未做：`@stable/@experimental/@internal` 分级注解。
- **虚拟线程专项**：百万虚拟线程下的 metaspace / ThreadLocal 测量仍是零数据。
- **协程与响应式 seam 的上下文传播**：Kotlin coroutine 恢复点、Reactor `publishOn` 的
  `ThreadLocal` 搬运（需要各自的 `contextualize` 协议），当前只有入口包装。
- **"定义零命中"告警**：按定义的命中计数已有，缺"N 秒后命中 0 → WARN + 指标"。

### P1 —— 首个补丁窗口
- ~~`planCache` 以 `internalName` 为键（多产品隔离下同名类共享计划），应与 `WOVEN_CLASSES`
  一并改成 `(loader, name)`。~~ **已改（ClassIdentity）**。
- **父优先闭包门禁扩到精确类，修掉两处边界破损（2026-12-28）**：`ParentFirstClosureTest` 此前只扫前缀包，
  精确类（含最核心的 `InterceptorHolder`）从不被检查。扩展后暴出 `core.management` 整包父优先却引用隔离引擎
  （`PointcutPreviewService`，main CI 因此连续红），以及 `InterceptorHolder`→`DefaultInterceptorRegistry`/
  `SelfTransformer` 同 jar 双份 Class（真 agent 下 `instanceof` 恒假、热路径每次全量重扫）。修法：`core.management`
  收窄为四个指标类精确父优先；`weave.` 与 `core.registry.` 两个闭集包 + `core.FieldAdvice` 提升父优先，
  实测 `instanceof==true`。
- `if()` 未知条件"当 true"是静默放大，应改为"解析不了就拒绝注册 + WARN"（会改变已发布语义，
  需在 2.0 或明确的迁移窗口做）。
- ~~`alertRules` 仍是死键（`YamlConfigLoader` 认识它，core 不读）。~~ **已修（2026-12-27）**：
  `AlertRuleRegistrar` 把 YAML 规则注册进进程级 `api.alert.AlertEngine`，`AlertRuleEvaluator`
  周期评估 `error_rate` / `duration_ms` / `circuit_state`，`alertLog` / `alertWebhook` 打开通知渠道；
  见 `docs/yaml-config-reference.md` 的「Alert rules」与 `scripts/verify-alert-rules.sh`。
- 配置真值治理：用真实键生成 `yaml-config-reference.md`，清理遗留死键。

### P2 —— 1.x 生态
- 插件目录与最小第三方接入示例：**已做**——`plugins-catalogue.json` +
  `docs/plugin-catalogue.md` 由 `scripts/gen-plugin-catalogue.py` 生成（143 插件 / 142 模块，
  含 jar 交叉核对，CI 与 `release-check.sh` 都跑 `--check`），`examples/third-party-plugin`
  独立构建并在 `DistDiscoveryTest` 里解压真实 dist 子进程验证 ServiceLoader 发现。
  仍缺：第三方插件名录（catalogue 目前只覆盖内置插件）、Helm。
- 性能基准进 CI（`verify-benchmarks.sh` 目前只守 1 条端到端 scenario，且不在 CI）。
- Helm chart 补 deployment 与 `helm lint/template` CI。
- build provenance / attestation（当前只有 SBOM，没有签名证明）。

### 历史里程碑（P0-P33）

<details>
<summary>P0-P29 全部完成（2026-06 记录）</summary>

- 核心引擎 (P0-P10)：5 模块架构、ByteBuddy 转换引擎、SPI 插件加载、12 个内置插件、CI、Docker
- 生产安全 (P11-P15)：熔断器、自适应采样、ThreadContext、YAML 配置 + 热重载、AgentStatus
- 安全 + 文档 + 修复 (P16-P20)：ClassLoader 隔离、文档、MatchType 修复
- 事件 + 发布 (P21-P24)：结构化事件、JSON 事件、事件接入、MatchType 回归、Release workflow
- 生产级能力 (P25-P29)：Sample App、Prometheus、配置验证、JMX、社区文档
</details>

<details>
<summary>P30-P33 已部分完成</summary>

- P30 高级插件能力：around advice / skip 已有；异步拦截与返回值修改部分完成。
- P31 OpenTelemetry 集成：`weaver-girl-runtime-otlp` 已导出 OTLP，替代 Prometheus 仍未做。
- P32 插件市场：外部插件 jar 加载已有；版本兼容校验与依赖管理已由插件元数据 + `check-plugin-metadata.py` 覆盖。
- P33 性能基准：JMH 套件已有，进 CI 仍是待办。
</details>
