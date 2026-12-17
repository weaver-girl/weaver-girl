#!/usr/bin/env python3
"""Send a GitHub Actions run summary to a Feishu (Lark) custom-bot webhook.

The bot is configured with "签名校验" (signature verification), so every request carries
``timestamp`` and ``sign``:

    string_to_sign = timestamp + "\n" + secret
    sign           = base64(HMAC-SHA256(key=string_to_sign, message=""))
    timestamp      = seconds since the epoch, as a string

This is Feishu's documented scheme and the one this repository's bot was verified against
(HTTP 200, ``code: 0``). The secret never appears in output: only a fingerprint and a
present/absent flag are logged.

Inputs are read from the environment so a caller workflow never has to quote a value. All
``GITHUB_*`` variables are supplied by the runner; the rest come from the reusable workflow:

    NEEDS_JSON        toJSON(needs) from the caller job — used to derive the status and to
                      list the jobs that failed
    NOTIFY_ON         "failure" (post only when something went wrong) or "always"
    NOTIFY_STATUS     optional explicit status override: success|failure|cancelled|neutral
    NOTIFY_NOTE       optional extra line shown under the fields
    NOTIFY_LINK       optional primary button target (defaults to the run URL)
    FEISHU_WEBHOOK_URL / FEISHU_SIGN_SECRET
                      the bot's webhook and signing secret
    NOTIFY_DRY_RUN    "1" prints the card instead of sending it

Exit code is always 0. The notification is an observer of the build, not part of it: a missing
secret, a bot rejection or a network failure is a `::warning::` in the job log, never a red
result of its own. GitHub keeps the calling workflow's own conclusion as the truth.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import sys
import time
import urllib.error
import urllib.request

# Status -> (emoji, card header colour, label, whether it is "alarming").
STATUS = {
    "success": ("✅", "green", "成功", False),
    "failure": ("❌", "red", "失败", True),
    "cancelled": ("⏸️", "yellow", "已取消", True),
    "neutral": ("ℹ️", "blue", "完成", False),
}

NEEDS_RESULT_LABEL = {
    "failure": "失败",
    "cancelled": "已取消",
    "success": "成功",
    "skipped": "跳过",
    "neutral": "中性",
}

EVENT_LABEL = {
    "push": "推送",
    "pull_request": "Pull Request",
    "pull_request_target": "Pull Request",
    "schedule": "定时任务",
    "workflow_dispatch": "手动触发",
    "workflow_call": "工作流调用",
    "release": "发布",
    "tag": "打标签",
}


def env(name: str, default: str = "") -> str:
    return os.environ.get(name, default).strip()


def truthy(name: str) -> bool:
    return env(name).lower() in ("1", "true", "yes", "on")


def log(message: str) -> None:
    # GitHub annotations keep skips and failures easy to find in the job summary.
    print(message, flush=True)


def notice(message: str) -> None:
    print(f"::notice::{message}", flush=True)


def fingerprint(value: str) -> str:
    """A stable, non-reversible identifier for an env value, for log correlation."""
    if not value:
        return "(empty)"
    digest = hashlib.sha256(value.encode("utf-8")).hexdigest()[:12]
    return f"sha256:{digest} (len={len(value)})"


def first_line(text: str, limit: int = 100) -> str:
    line = next((line.strip() for line in text.splitlines() if line.strip()), "")
    if len(line) > limit:
        line = line[: limit - 1] + "…"
    return line


def load_needs() -> dict:
    raw = env("NEEDS_JSON")
    if not raw:
        return {}
    try:
        parsed = json.loads(raw)
    except json.JSONDecodeError:
        log(f"notify-feishu: NEEDS_JSON is not valid JSON; ignoring it ({raw[:120]!r})")
        return {}
    return parsed if isinstance(parsed, dict) else {}


def derive_status(needs: dict) -> str:
    override = env("NOTIFY_STATUS").lower()
    if override:
        if override in STATUS:
            return override
        log(f"::warning::notify-feishu: NOTIFY_STATUS must be one of {sorted(STATUS)} (got {override!r}); deriving it instead")

    # needs.values() also carries each job's `outputs`; the result map is what matters.
    results = {job.get("result") for job in needs.values() if isinstance(job, dict)}
    if "failure" in results:
        return "failure"
    if "cancelled" in results:
        return "cancelled"
    return "success"


def failed_jobs(needs: dict) -> list[str]:
    failed = []
    for job_id, job in needs.items():
        if not isinstance(job, dict):
            continue
        result = job.get("result")
        if result in ("failure", "cancelled"):
            label = NEEDS_RESULT_LABEL.get(result, result)
            failed.append(f"{job_id}（{label}）")
    return failed


def event_commit_message() -> str:
    """Best-effort commit/PR/release title from the event payload."""
    path = env("GITHUB_EVENT_PATH")
    if not path or not os.path.exists(path):
        return ""
    try:
        with open(path, encoding="utf-8") as handle:
            payload = json.load(handle)
    except (OSError, json.JSONDecodeError):
        return ""
    head = payload.get("head_commit") or {}
    if isinstance(head, dict) and head.get("message"):
        return first_line(str(head["message"]))
    pr = payload.get("pull_request") or {}
    if isinstance(pr, dict) and pr.get("title"):
        return first_line(str(pr["title"]))
    release = payload.get("release") or {}
    if isinstance(release, dict) and release.get("name"):
        return first_line(str(release["name"]))
    return ""


def field(label: str, value: str) -> dict:
    return {
        "is_short": True,
        "text": {"tag": "lark_md", "content": f"**{label}**\n{value}"},
    }


def build_card(status: str, needs: dict) -> dict:
    emoji, colour, label, _ = STATUS[status]
    server = env("GITHUB_SERVER_URL", "https://github.com")
    repo = env("GITHUB_REPOSITORY", "unknown/unknown")
    run_id = env("GITHUB_RUN_ID")
    workflow = env("GITHUB_WORKFLOW", "workflow")
    run_url = env("NOTIFY_LINK") or f"{server}/{repo}/actions/runs/{run_id}"
    branch = env("GITHUB_REF_NAME") or env("GITHUB_REF") or "—"
    sha = env("GITHUB_SHA")
    short_sha = sha[:7] if sha else "—"
    actor = env("GITHUB_ACTOR") or "—"
    event = env("GITHUB_EVENT_NAME")
    event_text = EVENT_LABEL.get(event, event or "—")
    commit = event_commit_message()

    elements: list[dict] = [
        {
            "tag": "div",
            "fields": [
                field("仓库", repo),
                field("分支 / 标签", branch),
                field("触发方式", event_text),
                field("发起人", actor),
            ],
        },
        {
            "tag": "div",
            "text": {
                "tag": "lark_md",
                "content": f"**提交**\n[{short_sha}]({server}/{repo}/commit/{sha})"
                           + (f" · {commit}" if commit else ""),
            },
        },
    ]

    broken = failed_jobs(needs)
    if broken:
        elements.append({"tag": "hr"})
        elements.append(
            {
                "tag": "div",
                "text": {
                    "tag": "lark_md",
                    "content": "**未通过的作业**\n" + "\n".join(f"- {job}" for job in broken),
                },
            }
        )

    note = env("NOTIFY_NOTE")
    if note:
        elements.append(
            {"tag": "div", "text": {"tag": "lark_md", "content": note}}
        )

    buttons = [
        {
            "tag": "button",
            "text": {"tag": "plain_text", "content": "查看运行详情"},
            "type": "danger" if STATUS[status][3] else "primary",
            "url": run_url,
        }
    ]
    if sha:
        buttons.append(
            {
                "tag": "button",
                "text": {"tag": "plain_text", "content": "查看提交"},
                "type": "default",
                "url": f"{server}/{repo}/commit/{sha}",
            }
        )
    elements.append({"tag": "action", "actions": buttons})
    elements.append(
        {"tag": "note", "elements": [{"tag": "plain_text", "content": f"Weaver-Girl · GitHub Actions · {workflow}"}]}
    )

    return {
        "config": {"wide_screen_mode": True},
        "header": {
            "template": colour,
            "title": {"tag": "plain_text", "content": f"{emoji} {workflow} {label}"},
        },
        "elements": elements,
    }


def sign(secret: str, timestamp: str) -> str:
    string_to_sign = f"{timestamp}\n{secret}".encode("utf-8")
    digest = hmac.new(string_to_sign, msg=b"", digestmod=hashlib.sha256).digest()
    return base64.b64encode(digest).decode("utf-8")


def post(webhook: str, payload: dict, attempts: int = 3) -> bool:
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    last_error = ""
    for attempt in range(1, attempts + 1):
        request = urllib.request.Request(
            webhook,
            data=body,
            headers={"Content-Type": "application/json; charset=utf-8"},
            method="POST",
        )
        try:
            with urllib.request.urlopen(request, timeout=15) as response:
                text = response.read().decode("utf-8", "replace")
                status_code = response.status
        except urllib.error.HTTPError as error:
            text = error.read().decode("utf-8", "replace")
            status_code = error.code
        except (urllib.error.URLError, TimeoutError, OSError) as error:
            last_error = f"network error on attempt {attempt}/{attempts}: {error}"
            log(f"notify-feishu: {last_error}")
            if attempt < attempts:
                time.sleep(2 * attempt)
            continue

        if status_code >= 500:
            last_error = f"HTTP {status_code} on attempt {attempt}/{attempts}: {text[:300]}"
            log(f"notify-feishu: {last_error}")
            if attempt < attempts:
                time.sleep(2 * attempt)
            continue

        try:
            parsed = json.loads(text)
        except json.JSONDecodeError:
            parsed = {}
        # The bot answers {"code":0,"msg":"success"} (or the older {"StatusCode":0}).
        code = parsed.get("code", parsed.get("StatusCode", 0))
        if status_code != 200 or code not in (0, None):
            log(f"::warning::notify-feishu: the bot rejected the card (HTTP {status_code}, code {code}): {text[:500]}")
            return False
        log(f"notify-feishu: delivered (HTTP {status_code}, code {code})")
        return True

    log(f"::warning::notify-feishu: delivery failed after {attempts} attempts: {last_error}")
    return False


def main() -> None:
    webhook = env("FEISHU_WEBHOOK_URL")
    secret = env("FEISHU_SIGN_SECRET")
    notify_on = env("NOTIFY_ON", "failure").lower()

    # A fork's pull request cannot read the repository secrets; that is expected, not a fault.
    if not webhook:
        notice("notify-feishu: skipped — FEISHU_WEBHOOK_URL is not configured for this run")
        return
    if not secret:
        log("::warning::notify-feishu: FEISHU_SIGN_SECRET is missing; the bot requires a signature. "
            "Set both FEISHU_WEBHOOK_URL and FEISHU_SIGN_SECRET.")
        return
    log(f"notify-feishu: webhook {fingerprint(webhook)}, secret {fingerprint(secret)}")

    needs = load_needs()
    status = derive_status(needs)
    log(f"notify-feishu: status={status}, notify-on={notify_on}")

    if notify_on == "failure" and status in ("success", "neutral"):
        notice("notify-feishu: skipped — the run succeeded and notify-on is failure")
        return
    if notify_on not in ("failure", "always"):
        log(f"::warning::notify-feishu: NOTIFY_ON must be 'failure' or 'always' (got {notify_on!r})")
        return

    card = build_card(status, needs)
    timestamp = str(int(time.time()))
    payload = {
        "timestamp": timestamp,
        "sign": sign(secret, timestamp),
        "msg_type": "interactive",
        "card": card,
    }

    if truthy("NOTIFY_DRY_RUN"):
        logged = dict(payload)
        logged["sign"] = "(omitted)"
        log(json.dumps(logged, ensure_ascii=False, indent=2))
        return

    post(webhook, payload)


if __name__ == "__main__":
    main()
