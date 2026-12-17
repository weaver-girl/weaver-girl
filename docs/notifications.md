# 构建通知（GitHub Actions → 飞书）

CI 结果通过飞书群自定义机器人推送。仓库是公开仓库，**webhook 地址与签名密钥只存在于
GitHub Secrets，不写进任何文件**。

| Secret | 用途 |
| --- | --- |
| `FEISHU_WEBHOOK_URL` | 群机器人 webhook 地址（`https://open.feishu.cn/open-apis/bot/v2/hook/<id>`） |
| `FEISHU_SIGN_SECRET` | 机器人「签名校验」的密钥 |

配置：`gh secret set FEISHU_WEBHOOK_URL` / `gh secret set FEISHU_SIGN_SECRET`（或用仓库
Settings → Secrets and variables → Actions）。任一未配置时，通知作业只发一条 `::notice::`
并跳过，**不会**把构建弄红；fork 来的 PR 读不到仓库 secret，走的就是这条路径。

## 覆盖范围

| 工作流 | 触发 | 时机 |
| --- | --- | --- |
| `ci.yml` | push / PR 到 main | 仅失败（任一作业失败或取消） |
| `agent-smoke.yml` | push / PR 到 main | 仅失败 |
| `release.yml` | 打 `v*` 标签 | 总是（含成功；dry run 不发） |

`container.yml`、`release-gate.yml`、`pages.yml`、`vendor-matrix.yml` 没有接通知：前两个是
构建/发布链上的附带步骤，`vendor-matrix` 是夜间定时任务，失败本身不阻塞合并。需要时照下面
的模板加一个 `notify` 作业即可。

## 实现

- `.github/workflows/notify-feishu.yml`：可复用工作流（`workflow_call`），唯一一处实现。
- `scripts/notify-feishu.py`：只用 Python 标准库，负责签名、组卡、重试与日志。

签名按飞书文档：

```
string_to_sign = timestamp + "\n" + secret
sign           = base64(HMAC-SHA256(key=string_to_sign, message=""))
```

发送的是 `msg_type: interactive` 的卡片：标题带状态色（红/绿/黄/蓝），字段是仓库、分支/标签、
触发方式、发起人、提交（短 SHA + 提交标题），失败时额外列出未通过的作业，底部是「查看运行详情」
和「查看提交」两个按钮。

**通知不会影响构建结论。** 网络失败重试 3 次（退避 2/4 秒），仍失败时只打
`::warning::` 并以退出码 0 结束——构建的成败由它自己的作业决定，通知只是旁观者。

## 给新工作流接入

```yaml
  notify:
    name: Feishu notification
    needs: [ <该工作流的其它作业> ]
    if: always()                       # 缺了它，依赖失败时通知作业会被跳过
    uses: ./.github/workflows/notify-feishu.yml
    with:
      notify-on: failure               # 或 always
      needs-json: ${{ toJSON(needs) }} # 可复用工作流拿不到调用方的 needs，必须显式传入
    secrets: inherit
```

两个容易踩的点：

1. 必须 `if: always()`。`needs` 里有失败作业时，默认该作业会被跳过——正是最需要通知的场景。
2. 必须显式传 `needs-json`。可复用工作流的 `needs` 上下文只包含它自己文件里的作业，不包含
   调用方的作业；调用方用 `${{ toJSON(needs) }}` 把结果快照传进去。

## 本地验证

```bash
export FEISHU_WEBHOOK_URL=... FEISHU_SIGN_SECRET=...
export GITHUB_REPOSITORY=weaver-girl/weaver-girl GITHUB_RUN_ID=1 \
       GITHUB_WORKFLOW=CI GITHUB_REF_NAME=main GITHUB_SHA=$(git rev-parse HEAD) \
       GITHUB_ACTOR=someone GITHUB_EVENT_NAME=push
export NEEDS_JSON='{"build":{"result":"failure"}}' NOTIFY_ON=failure

python3 -I scripts/notify-feishu.py                     # 真发一张失败卡
NOTIFY_DRY_RUN=1 python3 -I scripts/notify-feishu.py   # 只打印卡片 JSON，不发
```

脚本对 webhook 和密钥只打印 `sha256:<前12位> (len=N)` 指纹，不打印原值。
