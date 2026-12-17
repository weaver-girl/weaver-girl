#!/usr/bin/env python3
"""Send a repository-event card (issue, PR, comment, review, star, fork, release, discussion)
to the Feishu group bot.

Called from `.github/workflows/notify-feishu-events.yml`. Everything comes from the event
payload the runner put at GITHUB_EVENT_PATH; the bot transport (signing, retries, fail-open)
is shared with the build notifier through feishu_bot.py.

Every event produces a card with the same skeleton — what happened, by whom, on what, an
excerpt of the body and a button to the thing itself — plus the repository counters
(stars/forks/watchers/open issues) so a star or fork is easy to see in context.

Exit code is always 0: see feishu_bot.py.
"""

from __future__ import annotations

import json
import os
import sys

# Sibling import: put this script's directory on the path explicitly so it also works under
# isolated mode (PYTHONSAFEPATH), where the script directory is not prepended.
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import feishu_bot as bot  # noqa: E402

# One entry per event family: (emoji, header colour, label). Colour carries the meaning so a
# merged PR, a closed issue and a new star are distinguishable at a glance.
EVENTS = {
    ("issues", "opened"): ("🆕", "blue", "新 Issue"),
    ("issues", "closed"): ("✅", "green", "Issue 已关闭"),
    ("issues", "reopened"): ("🔄", "orange", "Issue 重新打开"),
    ("issues", "assigned"): ("👤", "wathet", "Issue 指派"),
    ("issues", "unassigned"): ("👤", "grey", "Issue 取消指派"),
    ("issues", "labeled"): ("🏷️", "wathet", "Issue 加标签"),
    ("issues", "unlabeled"): ("🏷️", "grey", "Issue 移除标签"),
    ("issues", "edited"): ("✏️", "wathet", "Issue 编辑"),
    ("issues", "deleted"): ("🗑️", "grey", "Issue 删除"),
    ("issues", "milestoned"): ("🎯", "wathet", "Issue 设置里程碑"),
    ("issues", "demilestoned"): ("🎯", "grey", "Issue 移除里程碑"),
    ("issue_comment", None): ("💬", "wathet", "Issue 评论"),
    ("pull_request", "opened"): ("🆕", "blue", "新 Pull Request"),
    ("pull_request", "closed"): ("✅", "green", "Pull Request 已关闭"),
    ("pull_request", "reopened"): ("🔄", "orange", "Pull Request 重新打开"),
    ("pull_request", "ready_for_review"): ("👀", "turquoise", "PR 可以评审了"),
    ("pull_request", "converted_to_draft"): ("📝", "grey", "PR 转为草稿"),
    ("pull_request", "synchronize"): ("🔁", "wathet", "PR 有新提交"),
    ("pull_request", "review_requested"): ("🙋", "turquoise", "PR 请求评审"),
    ("pull_request", "review_request_removed"): ("🙋", "grey", "PR 撤回评审请求"),
    ("pull_request", "auto_merge_enabled"): ("🤖", "turquoise", "PR 开启自动合并"),
    ("pull_request", "auto_merge_disabled"): ("🤖", "grey", "PR 关闭自动合并"),
    ("pull_request", "labeled"): ("🏷️", "wathet", "PR 加标签"),
    ("pull_request", "unlabeled"): ("🏷️", "grey", "PR 移除标签"),
    ("pull_request", "edited"): ("✏️", "wathet", "PR 编辑"),
    ("pull_request", "assigned"): ("👤", "wathet", "PR 指派"),
    ("pull_request", "unassigned"): ("👤", "grey", "PR 取消指派"),
    ("pull_request_review", "submitted"): ("📝", "turquoise", "PR 评审提交"),
    ("pull_request_review", "dismissed"): ("🚫", "grey", "PR 评审被驳回"),
    ("pull_request_review", "edited"): ("✏️", "wathet", "PR 评审编辑"),
    ("pull_request_review_comment", "created"): ("💬", "wathet", "PR 评审评论"),
    ("pull_request_review_comment", "edited"): ("✏️", "wathet", "PR 评审评论编辑"),
    ("pull_request_review_comment", "deleted"): ("🗑️", "grey", "PR 评审评论删除"),
    ("watch", "started"): ("⭐", "orange", "新的 Star"),
    ("fork", None): ("🍴", "orange", "仓库被 Fork"),
    ("release", "published"): ("🚀", "green", "新版本发布"),
    ("release", "prereleased"): ("🚀", "turquoise", "预发布版本"),
    ("release", "created"): ("📦", "blue", "Release 创建"),
    ("release", "edited"): ("✏️", "wathet", "Release 编辑"),
    ("release", "unpublished"): ("📤", "grey", "Release 取消发布"),
    ("release", "deleted"): ("🗑️", "grey", "Release 删除"),
    ("discussion", "created"): ("💭", "blue", "新 Discussion"),
    ("discussion", "edited"): ("✏️", "wathet", "Discussion 编辑"),
    ("discussion", "answered"): ("💬", "turquoise", "Discussion 回答"),
    ("discussion", "answered_by_user"): ("💬", "turquoise", "Discussion 回答"),
    ("discussion", "deleted"): ("🗑️", "grey", "Discussion 删除"),
}

# The dispatch input's vocabulary -> the real event name its card is meant to imitate.
SIMULATE_TO_EVENT = {
    "star": "watch",
    "fork": "fork",
    "issue": "issues",
    "pr": "pull_request",
    "release": "release",
    "comment": "issue_comment",
}

# GitHub does not send these; the workflow's dispatch input does.
SIMULATED = {
    "star": ("⭐", "orange", "新的 Star"),
    "fork": ("🍴", "orange", "仓库被 Fork"),
}

PR_REVIEW_STATES = {
    "approved": ("✅", "已通过"),
    "changes_requested": ("❌", "请求修改"),
    "commented": ("💬", "已评论"),
    "dismissed": ("🚫", "已驳回"),
}


def load_payload() -> dict:
    payload = bot.read_event_payload()
    if payload:
        return payload
    # workflow_dispatch: the event is passed explicitly as JSON, or a sample kind is built.
    payload = bot.env("EVENT_PAYLOAD")
    if payload:
        try:
            return json.loads(payload)
        except json.JSONDecodeError:
            bot.warning("notify-feishu-event: EVENT_PAYLOAD is not valid JSON; ignoring it")
    return sample_payload(bot.env("SIMULATE_KIND", "star").lower())


def sample_payload(kind: str) -> dict:
    """A made-up event of the requested kind, for proving the channel without a real event."""
    repo = bot.repo_slug()
    actor = bot.env("GITHUB_ACTOR") or "sample-user"
    server = bot.server_url()
    payload: dict = {"sender": {"login": actor}}
    if kind in ("issue", "pr", "comment"):
        number = 42
        entity = {
            "number": number,
            "title": "样例：这是一条用于验证飞书通知链路的标题",
            "body": "这是 **样例内容**，用来确认卡片排版与签名都正常。\n\n- 不含任何真实数据\n- 由 workflow_dispatch 触发",
            "state": "open",
            "html_url": f"{server}/{repo}/issues/{number}",
            "labels": [{"name": "test"}, {"name": "notification"}],
        }
        payload["action"] = "opened"
        if kind == "pr":
            entity["html_url"] = f"{server}/{repo}/pull/{number}"
            payload["pull_request"] = {
                **entity, "base": {"ref": "main"}, "head": {"ref": "test/notify"},
                "additions": 12, "deletions": 3,
            }
        elif kind == "comment":
            payload["issue"] = entity
            payload["action"] = "created"
            payload["comment"] = {
                "body": "样例评论：通知链路验证通过。",
                "user": {"login": actor},
                "html_url": f"{server}/{repo}/issues/{number}#issuecomment-1",
            }
        else:
            payload["issue"] = entity
    elif kind == "release":
        payload["action"] = "published"
        payload["release"] = {
            "name": "样例发布 v1.2.3", "tag_name": "v1.2.3", "prerelease": False,
            "body": "样例 Release 说明，用于验证发布卡片。",
            "html_url": f"{server}/{repo}/releases/tag/v1.2.3",
        }
    # "star" / "fork" keep the bare sender payload: the card names the repository itself.
    return payload


def resolve(event: str, action: str) -> tuple[str, str, str]:
    key = (event, action)
    if key in EVENTS:
        return EVENTS[key]
    # A family has one entry per action, so an actionless event (a simulated "watch", a "fork"
    # whose payload carries no action) resolves to that family's single entry.
    family = [value for (candidate, _), value in EVENTS.items() if candidate == event]
    if len(family) == 1:
        return family[0]
    if key in SIMULATED:
        return SIMULATED[key]
    return ("🔔", "blue", f"仓库事件 {event}" + (f" · {action}" if action else ""))


def repo_stats() -> dict:
    stats = bot.github_api(f"/repos/{bot.repo_slug()}") or {}
    return {
        "stars": stats.get("stargazers_count"),
        "forks": stats.get("forks_count"),
        "watchers": stats.get("subscribers_count"),
        "issues": stats.get("open_issues_count"),
    }


def box(entity: dict) -> tuple[str, str, str]:
    """(number/title/labels) for the object the event is about."""
    number = entity.get("number")
    title = entity.get("title") or entity.get("name") or entity.get("tag_name") or ""
    labels = [
        label.get("name", "") if isinstance(label, dict) else str(label)
        for label in (entity.get("labels") or [])
    ][:6]
    return (str(number) if number else "", str(title), "、".join(filter(None, labels)))


def build_card(payload: dict) -> dict:
    event = bot.env("GITHUB_EVENT_NAME") or str(payload.get("event") or "")
    if event == "workflow_dispatch":
        # A simulated card: no real event, but the kind is still what the user asked to see.
        event = SIMULATE_TO_EVENT.get(bot.env("SIMULATE_KIND", "star").lower(), "star")
    action = str(payload.get("action") or bot.env("EVENT_ACTION") or "")
    emoji, colour, label = resolve(event, action)
    server = bot.server_url()
    repo = bot.repo_slug()

    elements: list[dict] = []

    # --- who and what -----------------------------------------------------------------
    actor = (payload.get("sender") or {}).get("login") or bot.env("GITHUB_ACTOR") or "—"
    sender = f"[{actor}]({server}/{actor})" if actor != "—" else actor
    summary = f"**{actor}** 触发了「{label}」事件"
    elements.append(bot.md(summary))

    # --- the entity -------------------------------------------------------------------
    target_url = ""
    details: list[tuple[str, str]] = []
    excerpt = ""
    extra_lines: list[str] = []

    issue = payload.get("issue") or {}
    pr = payload.get("pull_request") or {}
    comment = payload.get("comment") or {}
    release = payload.get("release") or {}
    discussion = payload.get("discussion") or {}
    review = payload.get("review") or {}

    entity = issue or pr or discussion
    if entity:
        number, title, labels = box(entity)
        state = entity.get("state", "")
        target_url = entity.get("html_url", "")
        kind = "PR" if pr else ("Issue" if issue else "Discussion")
        details.append(("编号", f"#{number}" if number else "—"))
        details.append(("类型", kind))
        if state:
            state_label = {"open": "开启", "closed": "已关闭", "draft": "草稿"}.get(state, state)
            if pr and pr.get("merged"):
                state_label = "已合并"
            details.append(("状态", state_label))
        if pr:
            base = (pr.get("base") or {}).get("ref", "")
            head = (pr.get("head") or {}).get("ref", "")
            if base and head:
                details.append(("分支", f"{head} → {base}"))
            additions, deletions = pr.get("additions"), pr.get("deletions")
            if additions is not None:
                details.append(("改动", f"+{additions} / −{deletions or 0} 行"))
            elements.append(bot.md(f"**{(kind)} #{number}**\n[{title}]({target_url})"
                                   + (f"\n🏷️ {labels}" if labels else "")))
        else:
            elements.append(bot.md(f"**{kind} #{number}**\n[{title}]({target_url})"
                                   + (f"\n🏷️ {labels}" if labels else "")))
        body = entity.get("body") or ""
        excerpt = bot.excerpt(body, 320)
        if pr and action == "closed" and pr.get("merged"):
            colour = "green"
            # Merge is the headline of a closed PR; say so in the title.
    elif release:
        name = release.get("name") or release.get("tag_name") or ""
        target_url = release.get("html_url", "")
        details.append(("版本", f"`{release.get('tag_name', '—')}`"))
        details.append(("预发布", "是" if release.get("prerelease") else "否"))
        elements.append(bot.md(f"**Release**\n[{name}]({target_url})"))
        excerpt = bot.excerpt(release.get("body") or "", 320)
    elif event in ("watch", "fork"):
        # Star/fork events have no entity object; the repository itself is the subject.
        target_url = f"{server}/{repo}"
        details.append(("仓库", f"[{repo}]({target_url})"))
        if event == "fork":
            forked = payload.get("forkee") or {}
            if isinstance(forked, dict) and forked.get("full_name"):
                details.append(("新仓库", f"[{forked['full_name']}]({forked.get('html_url', target_url)})"))
        details.append(("说明", "新的 Star" if event == "watch" else "仓库被 Fork"))

    if comment:
        body = comment.get("body") or ""
        if body:
            excerpt = bot.excerpt(body, 320)
            commenter = (comment.get("user") or {}).get("login", "")
            comment_url = comment.get("html_url", "")
            elements.append(bot.md(f"**评论** · {commenter}\n{excerpt}"
                                   + (f"\n[查看评论]({comment_url})" if comment_url else "")))

    if review:
        state = str(review.get("state", ""))
        mark, state_label = PR_REVIEW_STATES.get(state, ("💬", state))
        reviewer = (review.get("user") or {}).get("login", "")
        details.append(("评审结论", f"{mark} {state_label}"))
        details.append(("评审人", reviewer or "—"))
        if review.get("html_url"):
            elements.append(bot.md(f"[查看评审]({review['html_url']})"))

    # --- fields ------------------------------------------------------------------------
    if details:
        elements.insert(1, bot.field_group(*details))

    body_excerpt = bot.excerpt(payload.get("body") or "", 320)
    if body_excerpt and not excerpt:
        excerpt = body_excerpt
    if excerpt:
        elements.append(bot.md(f"**内容**\n{excerpt}"))

    if extra_lines:
        elements.append(bot.md("\n".join(extra_lines)))

    # --- repository counters ------------------------------------------------------------
    stats = repo_stats()
    if stats:
        elements.append(bot.divider())
        elements.append(bot.field_group(
            ("⭐ Star", str(stats.get("stars", "—"))),
            ("🍴 Fork", str(stats.get("forks", "—"))),
            ("👀 Watch", str(stats.get("watchers", "—"))),
            ("📋 开放 Issue", str(stats.get("issues", "—"))),
        ))

    if target_url:
        elements.append(bot.buttons(
            ("查看详情", target_url, "orange" if emoji in ("⭐", "🍴") else "primary"),
            ("仓库", f"{server}/{repo}", "default"),
        ))
    elements.append(bot.note(f"Weaver-Girl · GitHub · {repo} · {event}"
                             + (f"/{action}" if action else "")))
    return bot.card(f"{emoji} {label}", colour, elements)


def main() -> None:
    payload = load_payload()
    if not payload:
        bot.notice("notify-feishu-event: no event payload; nothing to send")
        return
    if bot.truthy("EVENT_DRY_RUN"):
        bot.log(json.dumps(payload, ensure_ascii=False, indent=2))
    bot.send_card(build_card(payload), dry_run_var="EVENT_DRY_RUN")


if __name__ == "__main__":
    main()
    bot.sys_exit_zero_guard()
    sys.exit(0)
