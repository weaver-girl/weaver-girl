# 切面底座成熟度评估（2026-12-26，2026-12-28 复评）

> 评估对象：Weaver-Girl `main` @ 本文提交前的 HEAD（v1.1.0 之后）。
> 问题：作为"交付给第三方做 APM/IAST 产品的切面底座"，现在成熟到什么程度？还差什么？
> 方法：**每条评分都附一条可复跑的命令与真实输出**，不引用旧评估的结论。上一份
> [`maturity-assessment-2026-12-02.md`](maturity-assessment-2026-12-02.md) 的 P0/P1/P2 逐条对照，
> 哪些已关闭写在每节末尾。

## 一句话结论

**工程底子 8.8/10，产品成熟度 7.9/10。** 比 12-02 的 8/6.5 提高，因为三块"敢不敢押产品"的
硬伤里有两块已经变成机器在执行：

1. **契约有机器在守** —— japicmp 对三个契约模块比对 `v1.1.0` 基线，二进制不兼容即 BUILD FAILURE；
2. **供应链有机器在守** —— SBOM、可复现构建、wrapper 校验、NOTICE 交叉核对四条，release 与 CI 都接入；
3. **插件覆盖面从"名字"变成"证据"** —— 142 个 jar 全部带元数据并在 `verify` 逐 jar 校验，
   `PluginTestHarness` 真实织入已经覆盖 **19 个 end-to-end 测试类 / 41 用例 / 0 失败
   （18 个内置插件**：servlet、springmvc、jdbc、hikari、druid、httpclient、caffeine、method-timing、
   trace-correlation、exception-monitor，加上本轮铺开的 reactor、rxjava、okhttp、lettuce、jedis、
   vertx、grpc、kafka）。插件目录 `plugins-catalogue.json` 的 `byEvidence` 从 Harness-tested 10
   升到 **17**（`CI-tested 2 / Harness-tested 17 / Loaded in CI 4 / Best-effort 120`）。

**还差最大的一块**：能力面依然是"数量型"—— 126 个插件里仍有 108 个（120 Best-effort 扣掉
catalogue 不计的 sample 侧插件）只有 matcher 断言，其余仍 best-effort；以及虚拟线程 / 协程 / 响应式
seam 上的**绝对**性能数据仍稀薄 —— 正确性证据已齐（虚拟线程 100,000 条实测 `856768ab`、Reactor/coroutine
上下文跨 hop 已由 `c54e0fca` 织入），缺的是"每条 hop 多花多少 ns / 峰值 metaspace 多少"这类可对外承诺的
数字。这两条都不是加一个事件能解决的，需要一个专门的证据计划。

## 本轮（2026-12-28）的实际改动

T7 的 8 个新 harness 用例不是"照着写就能绿"的，每一个先红，红出来的是**真实缺陷**：

- **`MethodWeaver` 组合协议丢了整段退出路径**（`weaver-girl-weave`）：`REWRITE_ARGUMENTS` 与
  `CARRY`/`STANDARD` 组合时，退出/异常分支仍读外层 rewrite 计划的 `mode()` 和占位钩子名
  （`unusedExit`/`unusedThrowable`），织成"有 enter 无 exit、异常路径调用不存在的方法、且 try/catch
  吞掉任何 Throwable"。改为统一走 `active()`。回归 `MethodWeaverTest` 2 例先红后绿；
  另补 2 例覆盖 `byte/char/short/float/double` boxing 与 `long/void` 默认返回，把模块分支覆盖率从
  **0.6978**（低于 0.70 门限，`-Pquality-gate verify` 曾因此 BUILD FAILURE）抬到 **0.7031**。
- **`TimingInterceptor` 单槽计时被内层 hop 覆盖**（`weaver-girl-api`，30+ 插件共用）：一次调用命中
  两条同名定义（lettuce 的 `StatefulRedisConnectionImpl.dispatch` → 基类 `RedisChannelHandler.dispatch`）
  时，内层覆盖并清掉外层开始时间，**外层静默无事件**。改为每线程 `ArrayDeque` 栈。回归 2 例先红后绿；
  lettuce 端到端同时断言内外两条 hop 都发事件。
- **插件激活探测写死单版本 FQN**：`OkHttpPlugin` 只探测 4.x `internal.connection.RealCall`（3.x 应用上
  inactive、零定义）；`RxJavaPlugin` 只探测 RxJava 2 `io.reactivex.Observable`（RxJava 3 应用上同样）。
  改为 `instrumentedLibraries()` 任一可得即激活。OkHttp 3.x `RealCall` 是包私有类，
  `getMethod("request")` 抛 `IllegalAccessException` 被静默吞掉、url/method 全为 null——
  改为经公开接口 `okhttp3.Call.request()` 反射。
- **插件真值**：`LettucePlugin` 的 `instrumentedLibrary` 曾误写 `io.lettuce.core.protocol.RedisChannelHandler`;
  `VertxPlugin` 织接口 default `send` 从不命中，改为实现类 `HttpClientRequestImpl` 自己声明的
  `sendHead`/`end`；`JedisPlugin`/`GrpcPlugin` 的声明类盲区与接口/抽象类注释已校正。

门禁：`scripts/check-plugin-harness.py` EXPECTED 10 类/22 例 → 19 类/41 例、WATCHED_MODULES +8；
新增 `scripts/check-plugin-harness.sh`（此前任务 validate 指向一个不存在的脚本）。
`docs/compatibility-matrix.md` harness 表 +8 行（真实库版本 + 断言 + 已知限制）。

**T8 收口时又抓到一条隔离边界的真实缺陷。** 把 `ParentFirstClosureTest` 从"只遍历前缀包"扩成"也扫描精确类"
后（此前最关键的父优先桥类 `InterceptorHolder` 从不被检查），暴出三条既有违规：

- `ed10fc37` 把 `PointcutPreviewService` 放进父优先的 `core.management` 包，而它引用隔离引擎 —— **main 的
  CI 自该提交起一直红**（run 52102093433，JDK 17/21 两矩阵同一报错）。已把 `core.management` 由整包前缀收窄为
  `AgentMonitor`/`AgentMXBean`/`StartupMetrics`/`AgentSelfMonitor` 四个精确类，其余恢复隔离。
- `InterceptorHolder -> DefaultInterceptorRegistry/SelfTransformer` 在真 agent 下解析到**同一 jar 的第二份 Class**。
  打包 jar + 真 `-javaagent` 实测 `reg instanceof DefaultInterceptorRegistry == false`：每次被拦截调用都绕过
  按代 dispatch 缓存、重做整表匹配扫描 + 反射；`SelfTransformer` 的 `WOVEN_CLASSES` 也永远是空的（`bySuperClass`
  仍能触发，代价是每调用一次全量扫描）。把两个已字节码验证为闭集的包（`weave.`、`core.registry.`）与精确类
  `core.FieldAdvice` 提升父优先，实测同一探针 `instanceof == true`。这直接抬高"隔离与类加载"一维——
  此前该维度的机器化证据只覆盖前缀包，精确类（含最核心的 Holder）是盲区。

复验证据（打包 agent jar，不走测试框架，真 `-javaagent` + 一个 `bySuperClass` 切点）：

```
# 修复前（旧 jar）
PROBE_BEFORE work          # 切点确实触发 —— 不是功能静默失效
PROBE instanceof-as-Holder-sees-it = false
# 修复后（新 jar）
PROBE_BEFORE work
PROBE instanceof-as-Holder-sees-it = true
PROBE dispatch(String) count=1
```

配套门禁：`ParentFirstClosureTest`（1/1，此前只扫前缀包）与 `AgentClassLoaderTest`（9/9，含新加
"registry/weave 包父优先、`core.WeaverGirl`/`core.InterceptAdvice` 仍子优先"断言）在 `-pl weaver-girl-agent
-Dtest=…` 下全绿。

## 分维度评分（每行都附复跑命令）

评分口径：10 分 = 与 SkyWalking / OTel 同一水准（有机器化证据）；8 分 = 能力齐、证据铺开但不全；
6 分 = 能力齐、证据稀疏；4 分 = 有明显缺口或问题未验证。

| 维度 | 2026-12-26 | 2026-12-02 | 依据 |
|---|---|---|---|
| **引擎内核**（拦截 / 织入 / 隔离 / 生命周期） | **8.8**（↑0.1） | 8.5 | 端到端基准真实可复跑（含 `verify-benchmarks.sh` 回归守卫）；28 个 weaver + `InstructionProbe.Event` 22 个事件族；child-first + advice 桥父优先不变量有测试；污点传播矩阵覆盖 concat/builder/线程传递。本轮修掉 `MethodWeaver` 组合协议丢退出/异常钩子（rewrite+CARRY 组合的退出路径读外层占位钩子，异常被吞）并加 4 条回归，`weaver-girl-weave` 分支覆盖率回到门限之上（0.7031 ≥ 0.70）；又把 `ParentFirstClosureTest` 扩到扫精确类，修掉 `core.management` 整包父优先（引用隔离引擎，main CI 因此连续红）与 `InterceptorHolder`→`registry`/`weave` 同 jar 双份 Class（真 agent 下 `instanceof` 恒假、热路径每次全量重扫，实测提升父优先后 `instanceof==true`）。缺口：动态 attach 与 Gradle/Quarkus 等部署形态仍是手动验证。 |
| **插件生态** | **7.8**（↑0.5） | 6 | 142 jar 元数据全覆盖且在 `verify` 逐 jar 校验；`PluginTestHarness` 从 0 次使用到 **19 个 end-to-end 类 / 41 用例 / 0 失败，覆盖 18 个内置插件**（本轮 +8：reactor/rxjava/okhttp/lettuce/jedis/vertx/grpc/kafka）；catalogue `byEvidence` Harness-tested 10→17；`check-plugin-harness.py` 是独立门禁（读回 surefire 报告、重装过期 jar、墙钟预算，防"没跑也算过"）。本轮顺带修掉三处"注册成功却不生效"：`TimingInterceptor` 单槽计时被内层 hop 覆盖、okhttp/rxjava 激活探测写死单版本 FQN、okhttp 3.x 包私有类反射静默失败。缺口：126 个插件里仍有约 108 个没有真实织入断言。 |
| **API 契约治理** | **6.5**（↑1.5） | 5 | japicmp 对 `api` / `annotation` / `annotation-runtime` 与 `v1.1.0` 基线比较，不兼容即 FAIL；`@since` 已统一为 1.0.0 真实值；`@stable/@experimental/@internal` 分级仍未引入；`ApiStabilityTest` 覆盖 160 个 `.class` 引用（185 个公开类型里的一部分）；`doclint=none` 仍是已知取舍。 |
| **运营与供应链** | **8.3**（↑2.3） | 6 | SBOM 176 组件 + 可复现 jar（两次 clean package 同哈希）+ wrapper 固定 + NOTICE 与 SBOM 交叉核对，四条全由 `supply-chain-check.py` 守，release.yml 与 release-gate 都接入；Docker HEALTHCHECK 已修（`bash` `/dev/tcp`，Temurin 8 可用）；四个端点统一 `EndpointBinding.authenticate()`；`alertRules` 已由 `wireAlerts` 消费（`ebc6222f`）。缺口：无 provenance / attestation；`helm lint` 不在 CI。 |
| **文档与示例** | **8.0**（↑1.0） | 7 | `docs/index.md` 按四组覆盖全部 50 篇非索引文档（git 跟踪 `docs/` 共 51 篇含索引），`check-docs-links.py` 守卫覆盖率与全部相对链接（实测 50/50 documents、124 条相对链接）；`docs/TODO.md` 统计改成可复跑口径；审计文档诚实（gap review 明确标"仍未修"）。缺口：没有版本化文档站；`docs/superpowers/` 12 篇计划归档仍是本地草稿（`.gitignore` 排除、不入发布集，需物理移入 `docs/internal/` 才可发布）。 |

加权（引擎 0.3 / 插件 0.25 / 契约 0.2 / 运营 0.15 / 文档 0.1）：
`8.8*0.3 + 7.8*0.25 + 6.5*0.2 + 8.3*0.15 + 8.0*0.1 = 7.935` → 对外口径 **7.9/10**。

## 门禁实测（2026-12-28 复评，本机 JDK 17）

```
JAVA_HOME=~/.sdkman/candidates/java/17.0.20-amzn bash scripts/release-check.sh   （2026-12-28）
  → clean quality-gated build: BUILD SUCCESS
  → 167 个 reactor project                        （[1/167] … [167/167]，Total time 18:30 min）
  → SpotBugs 153 个模块 "BugInstance size is 0"  （High 阈值，0 bug）
  → Checkstyle 167 个模块 "You have 0 Checkstyle violations"
  → JaCoCo 21 个模块 "All coverage checks have been met"
  → japicmp 对 api/annotation/annotation-runtime 与 v1.1.0 基线比较通过（其余模块 "japicmp skipped"）
  → distribution archive: 126 plugin jars
  → PLUGIN CATALOGUE OK: 143 plugins in 142 modules, 142 packaged jars agree
  → SUPPLY CHAIN OK: SBOM 176 components; ... NOTICE covers every component
  → RELEASE CHECK PASSED
```

测试计数口径（同一次 `clean verify` 日志）：

- 逐类行（` Tests run: ... -- in <class>`）：**591 个类 / 4,810 例 / 0 失败 / 0 错误 / 7 skip**；
- 日志里另有各模块的汇总行（与逐类行重复计入），把两种行一起求和会得到 9,620，**不能当总数用**；
- XML 口径（该次构建留下的报告）：**469 文件 / 3,526 例 / 0 失败 / 7 skip**；`clean` 后部分模块 surefire 目录被删，
  XML 必然小于日志口径，**两个数字都对，是口径不同**，对外引用逐类行口径（4,810）。

门禁之外独立复跑的另外两条（`release-check.sh` 不含它们）：

```
python3 scripts/check-plugin-metadata.py   → PLUGIN METADATA OK on 142 jar(s)
bash scripts/check-plugin-harness.sh       → HARNESS GATE OK: 41 cases in 19 classes, 0 failures, 45.0s total
```

其余可复跑证据（2026-12-28 复评逐条复跑）：

```bash
python3 scripts/supply-chain-check.py        # SUPPLY CHAIN OK: SBOM 176 components; ...
python3 scripts/check-docs-links.py          # DOCS OK: index links 50/50 documents; 124 links resolve
unzip -l weaver-girl-agent/target/weaver-girl-agent-1.2.0-dist.zip   # 126 plugin jars + agent/CLI/资源
```

日志口径的复跑方式（不触发 `verify` 的 `packaged-bytecode` 第二个 surefire 执行，故比上面少 1 例）：

```bash
./mvnw -B -o test -Djacoco.skip -Dcheckstyle.skip -Dspotbugs.skip > /tmp/full-test.log 2>&1
grep -c ' -- in ' /tmp/full-test.log   # 有 Tests run 行的类数
python3 - <<'PY'
import re
lines=[l for l in open('/tmp/full-test.log',encoding='utf-8',errors='replace')
       if ' -- in ' in l and 'Tests run:' in l]
f=lambda k: sum(int(re.search(k+r': (\d+)',l).group(1)) for l in lines if re.search(k+r': (\d+)',l))
print(len(lines),"classes", f('Tests run'),"tests", f('Failures'),"fail", f('Errors'),"err", f('Skipped'),"skip")
PY
```


## 与 2026-12-02 那份的逐条对照

| 12-02 的待办 | 状态 | 本轮证据 |
|---|---|---|
| **P0.1** 恢复绿 CI 并守住 | ✅ 已守住 | CI 现由 `quality-gate` + `release-gate` 双门禁；本轮全量 test / quality-gate 均绿 |
| **P0.2** API 契约上机器 | ✅ 已完成（含 `@since`） | `pom.xml:78-87` japicmp 0.28.0，基线 `api.baseline.version=v1.1.0`；三个契约模块 re-enable |
| **P0.3** 端点安全收口 → Docker HEALTHCHECK | ✅ 已修 | `Dockerfile:27` `bash -c ... /dev/tcp`；`EndpointBinding.authenticate()` 在 health / prometheus / diagnostics 三处调用 |
| **P0.4** 插件覆盖从"名字"变成"证据" | ⚠️ 部分完成 | 元数据 142/142、harness **41 例 / 19 类 / 18 个插件**；**126 个 capability 模块里仍有约 108 个没有真实织入断言**（catalogue `byEvidence`：Harness-tested 17 / CI-tested 2 / Loaded-in-CI 4 / Best-effort 120） |
| **P1.5** 第三方入口收口（模板 / capabilities） | ✅ 已完成 | `META-INF/weavergirl-capabilities` 已在 `check-plugin-metadata.py` 里逐 jar 校验 |
| **P1.6** 配置真值治理 | ✅ 已完成 | `samplingThreshold` / `circuitBreaker*` 有消费（`WeaverGirl.java:1318-1341`）；`alertRules` 已由 `WeaverGirl.wireAlerts` 消费（`ebc6222f`），仅在声明了规则时才起评估器 |
| **P1.7** 内置插件版本治理 | ✅ 已完成 | 142 jar 全部 `plugin.version` 无未解析 `${...}`，`plugin.apiVersion` 与 `WeaverPlugin.API_VERSION` 一致 |
| **P1.8** 文档收口 | ⚠️ 部分 | `docs/index.md` + 链接门禁已完成；**过程文档物理迁入 `docs/internal/` 未做**；`doclint=none` 未恢复 |
| **P2.9** SBOM / provenance / outputTimestamp / wrapper pin | ⚠️ 部分 | SBOM + outputTimestamp + wrapper pin 已完成；**provenance / attestation 未做** |
| **P2.10** NOTICE / 第三方许可证 | ✅ 已完成 | `NOTICE` 列 12 个第三方 artifact，`supply-chain-check.py` 与 SBOM 交叉核对 |
| **P2.11** plugin catalogue / examples / 文档站 / Helm CI | ⚠️ 部分完成 | `plugins-catalogue.json` + `docs/plugin-catalogue.md` 由 `gen-plugin-catalogue.py` 生成且 `--check` 在 CI 里（143 plugins/142 modules）；`examples/third-party-plugin/` 已落地；Helm chart 在 `container.yml` 里 `helm package` + `helm push`，但仍**无 `helm lint/template` 门禁** |

12-02 标记"仍未修"的四条，本轮复核结论：

- **`ReturnVersion.LATEST_SNAPSHOT`**：仍是设计语义，非泄漏，可以保留在 known-limitations。
- **性能数字自证不一致**：`docs/benchmarks/baseline-v1.md` 已明确 `forks=0` 只用于回归、不作绝对承诺；
  对外口径应只承诺相对回归，这一条已经是文档化的取舍。
- **"语法兼容 ≠ 语义相同"**：`pointcut-capability-matrix.md` 仍需要一句统一的语义差异注解。
- **`@stable/@experimental/@internal` 分级**：确认**仍未引入**（`grep -rn 'Stable|Experimental|Internal' weaver-girl-annotation/src/main/java` = 0 行）。

## 2026-12-22 缺口审查的落实情况

本轮把那份审查的"能力数量领先、欠闭环"结论继续推进了一步：

（2026-12-28 复评时逐条复跑，原先三条 ❌ 都已落地，事实更新如下。）

- ✅ "注册成功 ≠ 生效"的**静默失败面**：`args/target/this` 单用不织入、去重帧泄漏两处已修并带回归；
  本轮又补了两条：`MethodWeaver` 组合协议丢退出/异常钩子、`TimingInterceptor` 单槽计时；
- ✅ "插件证据"一条：harness 从 0 次到 **19 类 / 41 例 / 18 个插件**（`check-plugin-harness.py` 门禁）；
- ✅ **切点预演（dry-run）**：`PluginContext.previewPointcut(expr, ClassLoader)` 已在 api
  （`weaver-girl-api/.../plugin/PluginContext.java:846`、`pointcut/PointcutPreviewResult.java`），
  并有 `scripts/verify-pointcut-preview.sh` 与 `docs/pointcut-preview.md`；
- ✅ **"定义零命中"告警**：`weaver-girl-core/.../status/ZeroHitWatch.java` + `NeverHitRegistry`
  （`-Dweavergirl.hook.zeroHitSeconds` 控制宽限期），Prometheus 有 never-hit 计数器；
- ✅ **`planCache` 以类身份为键**：`SelfWeavePlanner` 的缓存键已是 `ClassIdentity`（含 loader 身份），
  不再是单一 `internalName`；
- ✅ **`alertRules` 死键已接上**：`WeaverGirl.wireAlerts` 把 YAML 的规则送进进程级 AlertEngine，
  且只有存在规则时才启动评估器（`ebc6222f`）。

## 发布判断

- **作为"能跑、能挂、有 142 个可校验插件、供应链可审计"的底座**：已达到可对外发布的水准
  （v1.0.0 / v1.1.0 均已发，JitPack 可用，SBOM 与可复现构建已落地）。
- **作为"第三方敢在上面押产品核心"的平台**：**1.x 稳定契约可以承诺**（japicmp 在守），但应当
  明确声明**插件证据分级**：18 个内置插件有真实织入断言（servlet / springmvc / jdbc / hikari /
  druid / httpclient / caffeine / method-timing / trace-correlation / exception-monitor / reactor /
  rxjava / okhttp / lettuce / jedis / vertx / grpc / kafka，对应 `check-plugin-harness.py` 的
  `EXPECTED` 列表），另有一个 sample 侧的 redaction 插件也有 harness 测试；其余为 best-effort ——
  这个分级在 `compatibility-matrix.md` 里已有 legend，也在 `plugins-catalogue.json` 的
  `counts.byEvidence` 里量化（Harness-tested 17 / CI-tested 2 / Loaded in CI 4 / Best-effort 120），
  基线是 `python3 scripts/check-plugin-harness.py` 的 41 例 / 0 失败。

## 还差什么（按优先级，全部是本轮实测确认未做）

### P0 —— 影响"敢不敢押产品核心"

1. ~~虚拟线程专项：零数据~~ → **已有正确性证据**（`856768ab` 实测 100,000 虚拟线程，见
   `docs/virtual-thread.md` / `scripts/verify-virtual-threads.sh`）；仍缺的是百万级下的
   metaspace 峰值与每线程成本曲线，以及 carrier 切换时的`Taint` scope 传播压力测试。
2. ~~协程 / 响应式 seam 的上下文传播~~ → **已落地**（`c54e0fca`）：`reactor` 插件用
   ARGUMENT_REWRITE 织 `Flux/Mono.subscribe(Subscriber)` 与各 operator 子类的
   `subscribe(CoreSubscriber)`，用基于目标 loader 的 JDK Proxy 包下游订阅者（零编译依赖，
   并转发 `currentContext()` 以免遮蔽 `contextWrite`）；`kotlin` 插件织协程 dispatch seam。
   仍缺的是：非 Reactor 的自研响应式框架只能用 `ContextCompletableFuture` 入口包装。
3. ~~"定义零命中"告警~~ → **已落地**（`ZeroHitWatch` + `NeverHitRegistry` + Prometheus 计数器 +
   `scripts/verify-hook-diagnostics.sh`）。

### P1 —— 首个补丁窗口

4. **插件证据铺开（下一批）**：本轮从 10 推到 18 个；下批目标 30+，优先 Dubbo / MyBatis /
   RocketMQ / Druid-datasource / Feign（与竞品插件缺口表一致）。
5. ~~`planCache` 改 `(loader, name)` 键~~ → **已改成 `ClassIdentity`**。
6. ~~`if()` 未知条件"当 true"~~ → **已改为拒绝注册 + WARN**：`DefaultInterceptorRegistry.java:486`
   的注释写明"Before this, an unparseable condition answered `true` at dispatch, so a typo silently..."，
   `:519` 的 `firstUnsupportedOperand()` 在注册时就给出诊断。
7. ~~`alertRules` 死键~~ → **已接上**（`ebc6222f`），`yaml-config-reference.md` 已用真实键。
8. ~~切点预演进底座~~ → **已落地**（`PluginContext.previewPointcut` + `/pointcuts/preview`）。

### P2 —— 1.x 生态

9. `plugins-catalogue.json` + 文档页 + 最小第三方接入示例（本轮 T5）。
10. 性能基准进 CI：`verify-benchmarks.sh` 已有（并有 `docs/benchmarks/baseline-v1.md`），但
   `grep -rn verify-benchmarks .github/workflows` = 0 行，仍不在任何 workflow 里跑。同理
   `verify-virtual-threads.sh` / `verify-reactive-context.sh` / `verify-pointcut-preview.sh`
   都是"本机能跑、CI 不跑"的脚本，建议挂到 `release-gate.yml` 的夜间矩阵。
11. Helm `lint` / `template` CI（`container.yml` 只做 `helm package`/`push`）；build provenance / attestation
   （`grep -rn attestation .github/workflows` = 0 行）。
12. 过程文档物理迁入 `docs/internal/`（目录不存在，12 篇 `docs/superpowers` 计划/TODO 仍是本地草稿，被
   `.gitignore` 排除在发布集之外）；恢复 `doclint html,syntax,reference`（`pom.xml:1183` 仍是 `doclint=none`）。

## 复跑命令（汇总）

> 2026-12-28 复评时全部复跑过；全量 `-Pquality-gate clean verify` 的真实计时与计数见"门禁实测"一节，
> 这里只列命令。

```bash
# 全量门禁（本机 JDK 17，16 分钟量级；与并行 Maven 会话同时跑会互相 clean 掉 target）
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ./mvnw -B -Pquality-gate clean verify

# 四条独立门禁（秒级到分钟级）
python3 scripts/check-docs-links.py
python3 scripts/check-plugin-metadata.py
python3 scripts/check-plugin-harness.py
python3 scripts/supply-chain-check.py

# 发布前完整检查
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ./scripts/release-check.sh
```
