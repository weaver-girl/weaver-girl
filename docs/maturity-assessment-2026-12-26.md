# 切面底座成熟度评估（2026-12-26）

> 评估对象：Weaver-Girl `main` @ 本文提交前的 HEAD（v1.1.0 之后）。
> 问题：作为"交付给第三方做 APM/IAST 产品的切面底座"，现在成熟到什么程度？还差什么？
> 方法：**每条评分都附一条可复跑的命令与真实输出**，不引用旧评估的结论。上一份
> [`maturity-assessment-2026-12-02.md`](maturity-assessment-2026-12-02.md) 的 P0/P1/P2 逐条对照，
> 哪些已关闭写在每节末尾。

## 一句话结论

**工程底子 8.7/10，产品成熟度 7.5/10。** 比 12-02 的 8/6.5 提高，因为三块"敢不敢押产品"的
硬伤里有两块已经变成机器在执行：

1. **契约有机器在守** —— japicmp 对三个契约模块比对 `v1.1.0` 基线，二进制不兼容即 BUILD FAILURE；
2. **供应链有机器在守** —— SBOM、可复现构建、wrapper 校验、NOTICE 交叉核对四条，release 与 CI 都接入；
3. **插件覆盖面从"名字"变成"证据"** —— 142 个 jar 全部带元数据并在 `verify` 逐 jar 校验，
   `PluginTestHarness` 真实织入已经覆盖 11 个 end-to-end 测试类 / 22 用例（10 个内置插件：
   servlet、springmvc、jdbc、hikari、druid、httpclient、caffeine、timing、trace-correlation、
   exception，jdbc 另有 H2 端到端）。

**还差最大的一块**：能力面依然是"数量型"—— 126 个插件里只有一小部分有真实织入断言，其余仍
best-effort；以及虚拟线程 / 协程 / 响应式 seam 上的上下文传播零数据。这两条都不是加一个事件能
解决的，需要一个专门的证据计划。

## 分维度评分（每行都附复跑命令）

评分口径：10 分 = 与 SkyWalking / OTel 同一水准（有机器化证据）；8 分 = 能力齐、证据铺开但不全；
6 分 = 能力齐、证据稀疏；4 分 = 有明显缺口或问题未验证。

| 维度 | 2026-12-26 | 2026-12-02 | 依据 |
|---|---|---|---|
| **引擎内核**（拦截 / 织入 / 隔离 / 生命周期） | **8.7**（↑0.2） | 8.5 | 端到端基准真实可复跑（含 `verify-benchmarks.sh` 回归守卫）；28 个 weaver + `InstructionProbe.Event` 22 个事件族；child-first + advice 桥父优先不变量有测试；污点传播矩阵覆盖 concat/builder/线程传递。缺口：动态 attach 与 Gradle/Quarkus 等部署形态仍是手动验证。 |
| **插件生态** | **7.3**（↑1.3） | 6 | 142 jar 元数据全覆盖且在 `verify` 逐 jar 校验（从"没有机器看"到"机器每次看"）；`PluginTestHarness` 从 0 次使用到 11 个 end-to-end 类 / 22 用例 / 0 失败，覆盖 10 个内置插件；`check-plugin-harness.py` 变成独立门禁（读回 surefire 报告，防"没跑也算过"）。缺口：126 个插件里仍有 116 个没有真实织入断言（126 - 10）。 |
| **API 契约治理** | **6.5**（↑1.5） | 5 | japicmp 对 `api` / `annotation` / `annotation-runtime` 与 `v1.1.0` 基线比较，不兼容即 FAIL；`@since` 已统一为 1.0.0 真实值；`@stable/@experimental/@internal` 分级仍未引入；`ApiStabilityTest` 覆盖 160 个 `.class` 引用（185 个公开类型里的一部分）；`doclint=none` 仍是已知取舍。 |
| **运营与供应链** | **8.3**（↑2.3） | 6 | SBOM 176 组件 + 可复现 jar（两次 clean package 同哈希）+ wrapper 固定 + NOTICE 与 SBOM 交叉核对，四条全由 `supply-chain-check.py` 守，release.yml 与 release-gate 都接入；Docker HEALTHCHECK 已修（`bash` `/dev/tcp`，Temurin 8 可用）；四个端点统一 `EndpointBinding.authenticate()`。缺口：无 provenance / attestation；`alertRules` 仍是死键。 |
| **文档与示例** | **8.0**（↑1.0） | 7 | `docs/index.md` 按四组覆盖全部 59 篇非索引文档（`docs/` 共 60 篇含索引），`check-docs-links.py` 守卫覆盖率与全部相对链接；`docs/TODO.md` 统计改成可复跑口径；审计文档诚实（gap review 明确标"仍未修"）。缺口：没有版本化文档站；`docs/superpowers/plans/*` 11 篇归档仍混在 docs 下（已标注归档但未物理移入 `docs/internal/`）。 |

加权（引擎 0.3 / 插件 0.25 / 契约 0.2 / 运营 0.15 / 文档 0.1）：
`8.7*0.3 + 7.3*0.25 + 6.5*0.2 + 8.3*0.15 + 8.0*0.1 = 7.78` → 对外口径 **7.8/10**。

## 门禁实测（2026-12-26，本机 JDK 17）

```
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ./mvnw -B -Pquality-gate clean verify
  → BUILD SUCCESS                                   （2026-12-26 11:18:45，16 分 28 秒）
  → 167 个 reactor project                        （[1/167] … [167/167]）
  → Tests run 求和 4,671 例 / 0 失败 / 0 错误 / 5 skipped
  → SpotBugs 153 个模块 "BugInstance size is 0"  （High 阈值，0 bug）
  → Checkstyle 167 个模块 "You have 0 Checkstyle violations"
  → JaCoCo 21 个模块 "All coverage checks have been met"
  → japicmp 对 api/annotation/annotation-runtime 与 v1.1.0 基线比较通过（其余模块 "japicmp skipped"）
```

测试口径（两条都给出，因为 `clean` 会让部分模块不留报告）：

```bash
# 日志口径（覆盖全部模块，对外报这个）
./mvnw -B -o test -Djacoco.skip -Dcheckstyle.skip -Dspotbugs.skip > /tmp/full-test.log 2>&1
grep -c ' -- in ' /tmp/full-test.log          # 567 个类有 Tests run 行
# 求和 Tests run: N  → 4,670 例，0 失败

# XML 口径（该次构建留下的报告，交叉验证用）
python3 - <<'PY'
import glob, re
tests = fails = skips = 0
for f in glob.glob('**/target/surefire-reports/TEST-*.xml', recursive=True):
    suite = re.search(r'<testsuite[^>]*>', open(f, encoding='utf-8').read(2000)).group(0)
    def g(k): m = re.search(k + r'="(\d+)"', suite); return int(m.group(1)) if m else 0
    tests += g('tests'); fails += g('failures'); skips += g('skipped')
print(tests, fails, skips)
PY
```

本轮真实结果：`-Pquality-gate clean verify` 日志 **4,671 例 / 0 失败 / 5 skip**；平时的
`-o test` 口径是 **4,670 例 / 0 失败**。差的这 1 例不是新测试：`weaver-girl-agent` 有第二个
surefire 执行 `packaged-bytecode`，在 `verify` 阶段对打包好的 jar 再跑一次
`ShippedBytecodeVersionTest`（`/tmp/t4-quality-gate.log` 第 61,484 与 62,174 行两处
`Running ...ShippedBytecodeVersionTest`），而 `test` 阶段不触发它。XML 口径 **562 文件 /
4,615 例 / 0 失败 / 5 skip**；`clean` 之后 `weaver-girl-api` 等模块的 surefire 目录被删掉，所以
XML 口径必然小于日志口径，**三个数字都对，是口径不同**，对外引用日志口径（4,670）。

其余可复跑证据：

```bash
python3 scripts/check-plugin-metadata.py     # PLUGIN METADATA OK on 142 jar(s)
python3 scripts/check-plugin-harness.py      # HARNESS GATE OK: 22 cases in 11 classes, 0 failures
python3 scripts/supply-chain-check.py        # SUPPLY CHAIN OK: SBOM 176 components; ...
python3 scripts/check-docs-links.py          # DOCS OK: index links 59/59 documents; 124 links resolve
unzip -l weaver-girl-agent/target/weaver-girl-agent-1.1.0-dist.zip   # 150 条目 = 126 + 16 + agent/CLI/资源
```

## 与 2026-12-02 那份的逐条对照

| 12-02 的待办 | 状态 | 本轮证据 |
|---|---|---|
| **P0.1** 恢复绿 CI 并守住 | ✅ 已守住 | CI 现由 `quality-gate` + `release-gate` 双门禁；本轮全量 test / quality-gate 均绿 |
| **P0.2** API 契约上机器 | ✅ 已完成（含 `@since`） | `pom.xml:78-87` japicmp 0.28.0，基线 `api.baseline.version=v1.1.0`；三个契约模块 re-enable |
| **P0.3** 端点安全收口 → Docker HEALTHCHECK | ✅ 已修 | `Dockerfile:27` `bash -c ... /dev/tcp`；`EndpointBinding.authenticate()` 在 health / prometheus / diagnostics 三处调用 |
| **P0.4** 插件覆盖从"名字"变成"证据" | ⚠️ 部分完成 | 元数据 142/142、harness 22 例已落地；**126 个插件仍有 116 个没有真实织入断言** |
| **P1.5** 第三方入口收口（模板 / capabilities） | ✅ 已完成 | `META-INF/weavergirl-capabilities` 已在 `check-plugin-metadata.py` 里逐 jar 校验 |
| **P1.6** 配置真值治理 | ⚠️ 部分 | `samplingThreshold` / `circuitBreaker*` 确认有消费（`WeaverGirl.java:1318-1341`）；**`alertRules` 仍是死键** |
| **P1.7** 内置插件版本治理 | ✅ 已完成 | 142 jar 全部 `plugin.version` 无未解析 `${...}`，`plugin.apiVersion` 与 `WeaverPlugin.API_VERSION` 一致 |
| **P1.8** 文档收口 | ⚠️ 部分 | `docs/index.md` + 链接门禁已完成；**过程文档物理迁入 `docs/internal/` 未做**；`doclint=none` 未恢复 |
| **P2.9** SBOM / provenance / outputTimestamp / wrapper pin | ⚠️ 部分 | SBOM + outputTimestamp + wrapper pin 已完成；**provenance / attestation 未做** |
| **P2.10** NOTICE / 第三方许可证 | ✅ 已完成 | `NOTICE` 列 12 个第三方 artifact，`supply-chain-check.py` 与 SBOM 交叉核对 |
| **P2.11** plugin catalogue / examples / 文档站 / Helm CI | ❌ 未做 | 无 `plugins-catalogue.json`；Helm chart 有（`deploy/helm/weaver-girl/Chart.yaml`）但无 `helm lint/template` CI |

12-02 标记"仍未修"的四条，本轮复核结论：

- **`ReturnVersion.LATEST_SNAPSHOT`**：仍是设计语义，非泄漏，可以保留在 known-limitations。
- **性能数字自证不一致**：`docs/benchmarks/baseline-v1.md` 已明确 `forks=0` 只用于回归、不作绝对承诺；
  对外口径应只承诺相对回归，这一条已经是文档化的取舍。
- **"语法兼容 ≠ 语义相同"**：`pointcut-capability-matrix.md` 仍需要一句统一的语义差异注解。
- **`@stable/@experimental/@internal` 分级**：确认**仍未引入**（`grep -rn 'Stable|Experimental|Internal' weaver-girl-annotation/src/main/java` = 0 行）。

## 2026-12-22 缺口审查的落实情况

本轮把那份审查的"能力数量领先、欠闭环"结论继续推进了一步：

- ✅ "注册成功 ≠ 生效"的**静默失败面**：`args/target/this` 单用不织入、去重帧泄漏两处已修并带回归；
- ✅ "插件证据"一条：harness 从 0 次到 12 个场景；
- ❌ **切点预演（dry-run）**：底座侧仍没有 `previewPointcut`，仍靠 `weaver-girl-skills` 仓库里的工具；
- ❌ **"定义零命中"告警**：`grep -rn 'zero.*hit|neverMatched|zeroMatch' weaver-girl-core` = 0 行，仍未落地；
- ❌ **`planCache` 以 `internalName` 为键**：`SelfWeavePlanner.java:48/77/87` 仍是单键，多产品隔离下同名类共享计划。

## 发布判断

- **作为"能跑、能挂、有 142 个可校验插件、供应链可审计"的底座**：已达到可对外发布的水准
  （v1.0.0 / v1.1.0 均已发，JitPack 可用，SBOM 与可复现构建已落地）。
- **作为"第三方敢在上面押产品核心"的平台**：**1.x 稳定契约可以承诺**（japicmp 在守），但应当
  明确声明**插件证据分级**：10 个内置插件有真实织入断言（servlet / springmvc / jdbc / hikari /
  druid / httpclient / caffeine / timing / trace-correlation / exception，对应
  `check-plugin-harness.py` 的 `EXPECTED` 列表），另有一个 sample 侧的 redaction 插件也有 harness
  测试；其余为 best-effort —— 这个分级在 `compatibility-matrix.md` 里已有 legend，基线是
  `python3 scripts/check-plugin-harness.py` 的 22 例 / 0 失败。

## 还差什么（按优先级，全部是本轮实测确认未做）

### P0 —— 影响"敢不敢押产品核心"

1. **虚拟线程专项**：零数据。需要百万虚拟线程下的 metaspace / ThreadLocal 测量，以及
   `ThreadLocal` 在虚拟线程 `carrier` 切换时的传播验证。
2. **协程 / 响应式 seam 的上下文传播**：Kotlin coroutine 恢复点、Reactor `publishOn` 的
   `contextualize` 协议未提供；现有 `ContextCompletableFuture` 是文档化的"入口包装"替代。
3. **"定义零命中"告警**：按定义计数已有，缺"N 秒后命中 0 → WARN + 指标"；这是 12-22 审查里
   明确写"仍未落地"的一条，也是"静默不生效"最后一块。

### P1 —— 首个补丁窗口

4. **插件证据铺开**：把 126 个插件里 top 20 从 matcher 断言升级为 `PluginTestHarness` 真织入；
   目标是把"有证据"从 12 个推到 30+ 个。
5. **`planCache` 改 `(loader, name)` 键**：与 `WOVEN_CLASSES` 的同名问题一并处理。
6. **`if()` 未知条件"当 true"**：改为"解析不了就拒绝注册 + WARN"（需迁移窗口）。
7. **`alertRules` 死键**：接上或删除，并把 `yaml-config-reference.md` 用真实键重新生成。
8. **切点预演进底座**：`PluginContext.previewPointcut(expr, ClassLoader)` 或 `/pointcuts/preview`，
   让"这条定义会织入哪些类"有一个不加载类的答案。

### P2 —— 1.x 生态

9. `plugins-catalogue.json` + 文档页 + 最小第三方接入示例（本轮 T5）。
10. 性能基准进 CI（`verify-benchmarks.sh` 已有，但不在任何 workflow 里跑）。
11. Helm `lint` / `template` CI；build provenance / attestation。
12. 过程文档物理迁入 `docs/internal/`；恢复 `doclint html,syntax,reference`。

## 复跑命令（汇总）

```bash
# 全量门禁（本机约 9-10 分钟）
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ./mvnw -B -Pquality-gate clean verify

# 四条独立门禁（秒级到分钟级）
python3 scripts/check-docs-links.py
python3 scripts/check-plugin-metadata.py
python3 scripts/check-plugin-harness.py
python3 scripts/supply-chain-check.py

# 发布前完整检查
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ./scripts/release-check.sh
```
