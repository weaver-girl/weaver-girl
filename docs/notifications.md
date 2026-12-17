# 构建与仓库事件通知（GitHub Actions → 飞书）

两类通知，一套通道：

| 通知 | 工作流 | 触发 |
| --- | --- | --- |
| 构建结果 | `ci.yml` / `agent-smoke.yml` / `release.yml` 调用可复用工作流 `notify-feishu.yml` | CI 失败；发布始终 |
| 仓库事件 | `notify-feishu-events.yml`（Issues、PR、评论、评审、Star、Fork、Release、Discussion） | 事件发生即发 |
| 通道自检 | `notify-feishu-test.yml`（手动触发） | 需要时手发样例卡 |

仓库是公开仓库，**webhook 地址与签名密钥只存在于 GitHub Secrets，不写进任何文件**。

| Secret | 用途 |
| --- | --- |
| `FEISHU_WEBHOOK_URL` | 群机器人 webhook 地址 |
| `FEISHU_SIGN_SECRET` | 机器人「签名校验」密钥 |

配置：`gh secret set FEISHU_WEBHOOK_URL` / `gh secret set FEISHU_SIGN_SECRET`。任一未配置时，
作业只发一条 `::notice::` 并跳过，**不会**把构建弄红；fork 来的 PR 读不到仓库 secret，走的就是
这条路径。

## 卡片里有什么

**构建卡**——尽可能把一次运行的全貌塞进一张卡：

- 仓库（可点）、分支/标签、触发方式、发起人（可点）
- 提交：短 SHA（可点）+ 提交标题 + 作者
- 作业表：每个作业一行，✅/❌/⏸️/⏭️ + 名称 + 结果 + 实际耗时；失败作业额外列出失败步骤
- 产物：本次运行产出的 artifact 与大小
- 仓库计数：Star / Fork / Watch / 开放 Issue
- 按钮：查看运行详情、提交记录、Actions

**事件卡**——

- 谁触发了什么（`**actor** 触发了「新 Issue」事件`）
- 对象摘要：编号、类型、状态（PR 额外显示 `head → base`、`+N / −M` 行、是否已合并）、标签、标题（可点）
- 正文摘录（评论/评审时显示评论内容与作者）
- 评审卡额外显示评审结论（通过 / 请求修改 / 已评论）与评审人
- Star/Fork 卡显示新 fork 的去向仓库
- 仓库计数与「查看详情」「仓库」按钮

事件到卡片颜色的映射固定：新开=蓝、完成=绿、重开/Star/Fork=橙、需要关注=青、撤销=灰。

## 实现

- `scripts/feishu_bot.py` — 传输层：签名（`base64(HMAC-SHA256(ts+"\n"+secret, ""))`）、
  重试（3 次、2/4 秒退避）、GitHub API 读取、卡片原语、指纹日志。
- `scripts/notify-feishu.py` — 构建卡。
- `scripts/notify-feishu-event.py` — 事件卡（含 `SIMULATE_KIND` 样例）。
- `.github/workflows/notify-feishu.yml` — 可复用投递作业（`workflow_call`）。
- `.github/workflows/notify-feishu-events.yml` — 事件路由。
- `.github/workflows/notify-feishu-test.yml` — 手动通道自检。

**通知不会影响构建结论。** 网络失败重试后仍失败只打 `::warning::`、退出码 0；未配置 secret 只打
`::notice::` 跳过。构建的成败由它自己的作业决定。

**矩阵作业名。** run-jobs API 返回的矩阵作业名是未展开的 `Compatibility (JDK ${{ matrix.java }})`，
且不附带 matrix 取值。脚本优先从作业步骤名（`Set up JDK N`）推断；作业被跳过（从未启动）时没有
步骤，改为读**默认分支**上该工作流的 `matrix:` 列表按顺序补；两者都拿不到才省略占位符。卡片里
不会出现 `${{ … }}` 原文。

**脚本来源固定。** 两个通知工作流都显式 `checkout ref: 默认分支`：`pull_request` 默认检出
`refs/pull/N/merge`，若不固定，仓库内分支提交的 PR 可以改写 `scripts/notify-feishu*.py` 并带着
机器人密钥执行。`matrix_values` 也从同一棵树读，保证与执行代码一致。

**速率限制。** 飞书自定义机器人每分钟约 5 条。短时间内大量事件（连续 10 个 star、批量加标签）会
出现 `code 11232 frequency limited`；脚本会告警但不重试（重试只会继续撞限流）。需要时按事件类型
降噪（例如只订阅 `issues: opened/closed`）。

## 给新工作流接入

```yaml
  notify:
    name: Feishu notification
    needs: [ <该工作流的其它作业> ]
    if: always()                       # 缺了它，依赖失败时通知作业会被跳过
    # 被调用工作流只能收窄、不能扩大_token 权限；这里不写则默认只有 contents: read，
    # 而被调用方声明的 actions: read 比它宽 —— 整个 run 会在启动阶段 startup_failure。
    permissions:
      contents: read
      actions: read
    uses: ./.github/workflows/notify-feishu.yml
    with:
      notify-on: failure               # 或 always
      needs-json: ${{ toJSON(needs) }} # 可复用工作流拿不到调用方的 needs，必须显式传入
      note: "> 可选的一行补充说明"
    secrets: inherit
```

三个必踩点（第 3 条在首次上线时真把 CI 弄成了 `startup_failure`）：

1. 必须 `if: always()`。`needs` 里有失败作业时，默认该作业会被跳过——正是最需要通知的场景。
2. 必须显式传 `needs-json`。可复用工作流的 `needs` 上下文只包含它自己文件里的作业。每个作业的
   耗时与失败步骤不需要另传：脚本用 `GITHUB_RUN_ID` 调 run-jobs API 拉取（`jobs` 上下文同样不能
   在 `with:` 里用，actionlint 会报 `undefined variable "jobs"`）。
3. 调用作业必须授予 `actions: read`。被调用工作流在文件级声明了 `contents: read` + `actions: read`
   （要读仓库计数与运行作业），而调用方的默认 token 只有 `contents: read`；被调用方不得扩大权限，
   于是整次运行在启动阶段 `startup_failure`——报错页面只说 "workflow file issue"，真正的线索是
   run 的 `referenced_workflows` 指向被调用文件。实测本仓库 CI 与 Agent Smoke 都因此红过一轮。

## 手动验证通道

```bash
# 1) 通道自检：失败卡 + 成功卡 + 一张事件样例卡
gh workflow run notify-feishu-test.yml -f simulate=star
gh run watch $(gh run list --workflow=notify-feishu-test.yml --limit 1 --json databaseId --jq '.[0].databaseId')
# 日志里每张卡应出现 delivered (HTTP 200, code 0)

# 2) 只发某一种事件样例
gh workflow run notify-feishu-events.yml -f simulate=pr

# 3) 本地：真发 / 只打印
FEISHU_WEBHOOK_URL=... FEISHU_SIGN_SECRET=... \
GITHUB_REPOSITORY=weaver-girl/weaver-girl GITHUB_RUN_ID=1 GITHUB_WORKFLOW=CI \
GITHUB_REF_NAME=main GITHUB_SHA=$(git rev-parse HEAD) GITHUB_ACTOR=someone \
GITHUB_EVENT_NAME=push GITHUB_TOKEN=$(gh auth token) \
NEEDS_JSON='{"build":{"result":"failure"}}' NOTIFY_ON=failure \
python3 scripts/notify-feishu.py
```

脚本对 webhook 与密钥只打印 `sha256:<前12位> (len=N)` 指纹，不打印原值。

## 已知边界

- **Star / Fork 不是 Actions 事件**：GitHub 不提供 `star` webhook，Star 来自 `watch/started`，
  Fork 来自 `fork`。两者都依赖「任何人有动作才触发工作流」这一机制；私有的定时轮询可以补
  star 增量，但会带来轮询噪音，暂未做。
- **Discussion 事件需要仓库开启 Discussions**（本仓库已开启）。
- **不使用 `pull_request_target`**：事件路由只读事件 payload，不检出、不执行 PR 代码；fork PR 的
  卡因读不到 secret 而跳过。
