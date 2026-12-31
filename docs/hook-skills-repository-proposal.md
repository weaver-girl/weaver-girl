# 要不要做专门的 SKILLS 仓库？（2026-12-22）

> 结论：**要**，但只做"可执行的那一半"。文档副本不值得做——
> `weaver-girl-plugin-template` 的 `docs/` 已经是完整的、给 agent 读的手册；
> 缺的是**写错时能立刻发现**的环节。本文给出仓库定位、内容清单、与底座/模板的边界，
> 以及第一版已经落地的形态。

## 1. 问题不是"文档不够"

现有资料已经很多：

| 资料 | 覆盖 |
|---|---|
| `weaver-girl-plugin-template/docs/`（15 篇 + 生成的 API 索引） | 契约、拦截点、配置、打包、测试、污点 |
| 底座 `docs/plugin-developer-guide.md`、`extension-point-guide.md` | 运行时扩展点 |
| 底座 `docs/pointcut-capability-matrix.md`、`hook-framework-classic-problems.md` | 切点词汇与坑清单 |
| 底座 `docs/hook-capability-gap-review-2026-12-22.md`（本次） | 能力缺口现状 |

AI 写 hook 失败的原因不是"没读到文档"，而是：

1. **陷阱分散**：同一条"`args()` 必须和类名作用域组合"写在三份文档里，但每次都只是一句；
   agent 读到的是局部，写代码时不会去交叉核对。
2. **验证只能靠跑**：底座没有"这条切点会命中哪些方法"的问答。
   `registered != woven`，而 woven 与否要等应用跑起来、看日志。
3. **没有可执行的检查单**：模板的 `mvn verify` 证明模板本身，不证明 agent 新写的那条规则。

## 2. 仓库定位

**`weaver-girl-skills`：Hook 编写规范的可执行封装。**

三块，按价值排序：

| 块 | 内容 | 为什么值得单独成库 |
|---|---|---|
| **切点预演工具**（`pointcut-preview`） | 输入切点 + jar/目录 → 输出会织入的类/方法、零命中原因、运行期条件的警告；退出码可进 CI | 底座目前无此 API；放底座需改 core 并承担 API 契约，放独立库可以先跑、再回迁 |
| **SKILL**（`skills/weaver-girl-hook`） | 形态选择、词汇边界、陷阱表、验证检查单、排障顺序；`references/` 给 agent 直接引用 | 给 Claude Code / 其它 agent 的入口；写 skill 需要"每条断言对应一次复现"，与底座文档的写作目标不同 |
| **样板与反例**（后续） | 每个陷阱一个最小可跑的 `PluginTestHarness` 用例（红/绿对照） | 让"会静默失败"变成可演示的测试，而不是文字 |

**明确不做**：市场/导航站、插件目录（那是 `weaver-girl-registry`）、规则包（那是产品层）。

## 3. 第一版已落地的形态

本仓库（与本文同批交付，独立 git 仓库 `weaver-girl-skills`）：

```
README.md
skills/weaver-girl-hook/
  SKILL.md
  references/pointcut-vocabulary.md
  references/advice-modes.md
  references/traps.md
pointcut-preview/            Maven 工程，依赖 weaver-girl-api + ASM，5 个测试
.claude-plugin/{plugin.json,marketplace.json}
```

预演工具已在一个真实 class 目录上验证：

```
$ java -jar weaver-girl-pointcut-preview.jar \
    'execution(* com.example.preview.PreviewTarget.missing(..))' target/test-classes
classes selected: 0, methods woven: 0
NOTHING WOULD BE WOVEN — this is the shape that fails silently under the agent.
$ echo $?      → 2
```

以及运行期条件的提示（避免把 `args()` 单独交给 agent 织遍全 JVM）：

```
note: a runtime condition (args/target/this/@args/if/cflow) narrows this at call time;
      the methods listed above are woven, not necessarily fired on every call.
WARNING: this pointcut is runtime-only and selects ANY class. ...
```

## 4. 与底座 / 模板的边界

| 关注点 | 归属 | 理由 |
|---|---|---|
| `previewPointcut` 作为**正式 API** | **底座**（`PluginContext` 或管理端点） | 需要引擎定义路径的判定规则保持单一来源；独立库只能"复现"，规则漂移风险一直在 |
| 预演工具的**先行版本** | 本仓库 | 不改 core、不动 API 契约；先让 agent 有检查手段 |
| 插件生命周期/契约/Javadoc | **模板** | 已经在做，且与"写对切点"不是一件事 |
| 陷阱清单的**可执行化** | 本仓库 | 每条陷阱配一个红/绿测试；底座单测不覆盖"文档里的说法" |
| 版本与发布 | 本仓库独立发（JitPack 先行） | 与底座发布节奏解耦 |

**回迁条件**（写进两边 README）：底座一旦提供 `previewPointcut`，本仓库的 `PointcutMatcher`
应改为调用它；保留的只是 CLI 包装与输出格式。

## 5. 下一步（按优先级）

1. **底座侧**：把本次 `ClassFileMetadata` 新增的 `fieldsOf/superTypesOf/isSubtypeOf` 与
   `PointcutExpression.toPointcut()` 组成 `PreviewService`（不进 core 热路径），
   开 `/pointcuts/preview`（`endpointAuthToken` 保护）。这是消除规则漂移的唯一办法。
2. **skills 侧**：每个陷阱一个 `PluginTestHarness` 最小用例（目前 `traps.md` 的 11 条
   → 11 个红/绿对照），用预演工具断言"零命中"的形状。
3. **AI 控制面**（底座 `weaver-girl-runtime-ai`）：把 `HookPrompt` 的动作词汇表扩到
   `ADD_PROBE` / `ADD_SENSOR` / `ADD_CONDITIONAL_HOOK`，并让它在应用前先调用预演，
   零命中就拒绝（而不是注册一条永远不会触发的规则）。
