#!/usr/bin/env python3
"""Send a GitHub Actions run summary to the Feishu (Lark) group bot.

Called from the reusable workflow `.github/workflows/notify-feishu.yml`. Reads everything from
the environment, so the caller never has to quote a value:

    NEEDS_JSON        toJSON(needs) from the calling workflow — job results per job
    JOBS_JSON         optional override for the run-jobs table (the probe uses it); when
                      empty the run's jobs are read from the API
    NOTIFY_ON         "failure" (only when something went wrong) or "always"
    NOTIFY_STATUS     explicit status override: success|failure|cancelled|neutral
    NOTIFY_NOTE       extra markdown shown under the fields
    NOTIFY_LINK       primary button target (defaults to the run URL)
    NOTIFY_DRY_RUN    "1" prints the card instead of sending it

The card carries as much of the run as the API exposes without slowing the job down: repo
stats, trigger, branch/ref, commit, every job with its result and duration, the failed steps of
failed jobs, and the artifacts the run produced. Repo stats and artifacts come from the
GitHub API with the workflow token; a failed lookup is a warning, never a missing card.

Exit code is always 0 — see feishu_bot.py. GitHub keeps the workflow's own conclusion as the
truth, and a broken bot must never turn a green build red.
"""

from __future__ import annotations

import json
import os
import re
import sys

# Sibling import: put this script's directory on the path explicitly so it also works under
# isolated mode (PYTHONSAFEPATH), where the script directory is not prepended.
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import feishu_bot as bot  # noqa: E402

STATUS = {
    "success": ("✅", "green", "成功", False),
    "failure": ("❌", "red", "失败", True),
    "cancelled": ("⏸️", "yellow", "已取消", True),
    "neutral": ("ℹ️", "blue", "完成", False),
    "skipped": ("⏭️", "grey", "跳过", False),
}

RESULT_LABEL = {
    "success": "成功",
    "failure": "失败",
    "cancelled": "已取消",
    "skipped": "跳过",
    "neutral": "中性",
    "timed_out": "超时",
    "action_required": "需要处理",
}

RESULT_MARK = {
    "success": "✅",
    "failure": "❌",
    "cancelled": "⏸️",
    "skipped": "⏭️",
    "neutral": "ℹ️",
    "timed_out": "⏰",
    "action_required": "⚠️",
}

EVENT_LABEL = {
    "push": "推送",
    "pull_request": "Pull Request",
    "pull_request_target": "Pull Request",
    "pull_request_review": "PR 评审",
    "pull_request_review_comment": "PR 评审评论",
    "schedule": "定时任务",
    "workflow_dispatch": "手动触发",
    "workflow_call": "工作流调用",
    "release": "发布",
    "issues": "Issue",
    "workflow_run": "工作流联动",
}


def load_json(name: str) -> dict:
    raw = bot.env(name)
    if not raw:
        return {}
    try:
        parsed = json.loads(raw)
    except json.JSONDecodeError:
        bot.warning(f"notify-feishu: {name} is not valid JSON; ignoring it ({raw[:120]!r})")
        return {}
    return parsed if isinstance(parsed, dict) else {}


def load_jobs() -> dict:
    """The run's own jobs from the API, kept only for durations and failed steps.

    `toJSON(jobs)` cannot be passed from a calling workflow (a reusable workflow sees only its
    own `jobs` context, and the expression is rejected at `with:`), so the sender reads the
    API itself. An explicit JOBS_JSON still wins, which is what the channel probe uses.
    """
    override = load_json("JOBS_JSON")
    if override:
        return override
    run_id = bot.env("GITHUB_RUN_ID")
    repo = bot.repo_slug()
    if not run_id:
        return {}
    data = bot.github_api(f"/repos/{repo}/actions/runs/{run_id}/jobs?per_page=100") or {}
    jobs = data.get("jobs")
    if not isinstance(jobs, list):
        return {}
    return {f"job-{job.get('id', index)}": job for index, job in enumerate(jobs) if isinstance(job, dict)}


def derive_status(needs: dict) -> str:
    override = bot.env("NOTIFY_STATUS").lower()
    if override:
        if override in STATUS:
            return override
        bot.warning(f"notify-feishu: NOTIFY_STATUS must be one of {sorted(STATUS)} "
                    f"(got {override!r}); deriving it instead")

    # The caller's `needs` is the authoritative conclusion. The run-jobs API is used only for
    # durations and failed steps, never for the status.
    results = {job.get("result") for job in needs.values() if isinstance(job, dict)}
    if "failure" in results or "timed_out" in results:
        return "failure"
    if "cancelled" in results:
        return "cancelled"
    if "action_required" in results:
        return "failure"
    # Everything skipped or neutral usually means an upstream gate never ran the work.
    if results and results <= {"skipped", "neutral", None}:
        return "success"
    return "success"


def repo_stats() -> dict:
    stats = bot.github_api(f"/repos/{bot.repo_slug()}")
    if not stats:
        return {}
    return {
        "stars": stats.get("stargazers_count"),
        "forks": stats.get("forks_count"),
        "watchers": stats.get("subscribers_count"),
        "issues": stats.get("open_issues_count"),
    }


MATRIX_PLACEHOLDER = re.compile(r"\$\{\{\s*matrix\.([\w-]+)\s*\}\}")


def matrix_values(run_id: str) -> dict[str, list[str]]:
    """The matrix values of the run's workflow, read from the workflow file at its ref.

    The run-jobs API leaves a matrix job's name unexpanded and does not report its matrix
    values, so the only authoritative source is the workflow definition itself. Skipped
    (never-started) jobs have no step names to infer from, which is exactly when this is needed.
    """
    # The notifier runs the default branch's tree (the workflows checkout it explicitly, so a
    # PR cannot supply the sender), and the matrix must be read from that same tree: a PR's
    # head branch may not define the workflow's jobs, and may not even exist on the remote.
    ref = bot.env("DEFAULT_BRANCH") or "main"
    path = bot.env("GITHUB_WORKFLOW_PATH") or ""
    repo = bot.repo_slug()
    if not path:
        # The run's workflow file: `GITHUB_WORKFLOW_REF` carries
        # `<owner>/<repo>/.github/workflows/<file>@<ref>`, so drop owner and repo.
        workflow_ref = bot.env("GITHUB_WORKFLOW_REF")
        if workflow_ref and "@" in workflow_ref:
            path = workflow_ref.split("@", 1)[0]
            parts = path.split("/", 2)
            if len(parts) == 3:
                path = parts[2]
    if not path:
        return {}
    raw = bot.github_api(f"/repos/{repo}/contents/{path}?ref={ref}")
    if not raw or "content" not in raw:
        return {}
    try:
        import base64
        text = base64.b64decode(raw["content"]).decode("utf-8", "replace")
    except (ValueError, TypeError):
        return {}
    values: dict[str, list[str]] = {}
    # A simple, safe parse of `matrix: { java: [ 8, 11, 17, 21 ] }` and the block form:
    # `matrix:\n  java: [ 8, 11 ]`. Yaml is not a dependency here, so both are matched.
    for match in re.finditer(r"(\w+):\s*\[([^\]]*)\]", text):
        key = match.group(1)
        if key in ("java", "distribution", "jdk", "os"):
            values[key] = [item.strip().strip('"').strip("'") for item in match.group(2).split(",") if item.strip()]
    return values


def display_name(job: dict, matrices: dict[str, list[str]] | None = None, index: int = 0) -> str:
    """The job name with matrix placeholders filled in.

    Prefer the job's own step names (`Set up JDK N`), then the workflow's matrix list (a
    skipped job has no steps), and only then elide the placeholder — never print a raw
    `${{ matrix.java }}` expression in the card.
    """
    name = str(job.get("name") or "?")
    if "${{" not in name:
        return name
    for step in job.get("steps") or []:
        if not isinstance(step, dict):
            continue
        match = re.search(r"set up jdk ([\w.]+)", str(step.get("name", "")), re.IGNORECASE)
        if match:
            return MATRIX_PLACEHOLDER.sub(match.group(1), name, count=1)
    for key, candidates in (matrices or {}).items():
        if MATRIX_PLACEHOLDER.search(name) and candidates:
            value = candidates[index % len(candidates)]
            return MATRIX_PLACEHOLDER.sub(value, name, count=1)
    return MATRIX_PLACEHOLDER.sub("…", name)


def job_rows(needs: dict, jobs: dict, matrices: dict[str, list[str]] | None = None) -> list[str]:
    """One line per job: mark, name, duration and the failed steps when there are any."""
    rows: list[str] = []
    for name, job in jobs.items():
        if not isinstance(job, dict):
            continue
        conclusion = job.get("conclusion") or "neutral"
        mark = RESULT_MARK.get(conclusion, "•")
        label = RESULT_LABEL.get(conclusion, conclusion)
        started = job.get("started_at") or job.get("startedAt") or ""
        completed = job.get("completed_at") or job.get("completedAt") or ""
        start, end = bot.parse_time(started), bot.parse_time(completed)
        duration = bot.fmt_duration((end - start).total_seconds()) if start and end else "—"
        line = f"{mark} {display_name(job, matrices, len(rows))} · {label} · {duration}"
        # Only failed jobs need their failing steps spelled out; everything else stays one line.
        if conclusion in ("failure", "timed_out", "cancelled"):
            broken = [
                step.get("name", "?")
                for step in (job.get("steps") or [])
                if isinstance(step, dict) and step.get("conclusion") in ("failure", "timed_out")
            ]
            if broken:
                shown = "、".join(broken[:3])
                more = f" 等 {len(broken)} 步" if len(broken) > 3 else ""
                line += f"\n> 失败步骤：{shown}{more}"
        rows.append(line)
    return rows


def artifact_list() -> list[str]:
    run_id = bot.env("GITHUB_RUN_ID")
    repo = bot.repo_slug()
    if not run_id:
        return []
    data = bot.github_api(f"/repos/{repo}/actions/runs/{run_id}/artifacts?per_page=20") or {}
    items = data.get("artifacts") or []
    lines = []
    total = data.get("total_count", len(items))
    for artifact in items[:6]:
        if not isinstance(artifact, dict):
            continue
        size = artifact.get("size_in_bytes", 0) or 0
        lines.append(f"- {artifact.get('name', '?')}（{size / 1024 / 1024:.1f} MB）")
    if total > len(lines):
        lines.append(f"- …共 {total} 个")
    return lines


def build_card(needs: dict, jobs: dict) -> dict:
    status = derive_status(needs)
    emoji, colour, label, alarming = STATUS[status]
    server = bot.server_url()
    repo = bot.repo_slug()
    run_id = bot.env("GITHUB_RUN_ID")
    run_number = bot.env("GITHUB_RUN_NUMBER")
    run_attempt = bot.env("GITHUB_RUN_ATTEMPT")
    workflow = bot.env("GITHUB_WORKFLOW", "workflow")
    run_url = bot.env("NOTIFY_LINK") or f"{server}/{repo}/actions/runs/{run_id}"
    branch = bot.env("GITHUB_REF_NAME") or bot.env("GITHUB_REF") or "—"
    event = bot.env("GITHUB_EVENT_NAME")
    actor = bot.env("GITHUB_ACTOR") or "—"
    payload = bot.read_event_payload()

    elements: list[dict] = []

    trigger = EVENT_LABEL.get(event, event or "—")
    run_tag = f"#{run_number}" + (f"（重试 {run_attempt}）" if run_attempt.isdigit() and int(run_attempt) > 1 else "")
    elements.append(bot.field_group(
        ("仓库", f"[{repo}]({server}/{repo})"),
        ("分支 / 标签", branch),
        ("触发方式", trigger),
        ("发起人", f"[{actor}]({server}/{actor})" if actor != "—" else actor),
    ))

    commit = bot.commit_line(payload)
    if commit:
        elements.append(bot.md(f"**提交**\n{commit}"))
    else:
        # The probe run has no triggering commit; say what it is instead of leaving a gap.
        note = bot.env("NOTIFY_NOTE")
        if note:
            elements.append(bot.md(note))

    rows = job_rows(needs, jobs, matrix_values(run_id))
    if rows:
        elements.append(bot.divider())
        elements.append(bot.md("**作业**\n" + "\n".join(rows)))

    artifacts = artifact_list()
    if artifacts:
        elements.append(bot.divider())
        elements.append(bot.md("**产物**\n" + "\n".join(artifacts)))

    stats = repo_stats()
    if stats:
        elements.append(bot.divider())
        elements.append(bot.field_group(
            ("⭐ Star", str(stats.get("stars", "—"))),
            ("🍴 Fork", str(stats.get("forks", "—"))),
            ("👀 Watch", str(stats.get("watchers", "—"))),
            ("📋 开放 Issue", str(stats.get("issues", "—"))),
        ))

    note = bot.env("NOTIFY_NOTE")
    if note and commit:
        elements.append(bot.md(note))

    elements.append(bot.buttons(
        ("查看运行详情", run_url, "danger" if alarming else "primary"),
        ("提交记录", f"{server}/{repo}/commits/{branch}" if branch != "—" else f"{server}/{repo}/commits", "default"),
        ("Actions", f"{server}/{repo}/actions", "default"),
    ))
    elements.append(bot.note(
        f"Weaver-Girl · GitHub Actions · {workflow} {run_tag} · 状态 {label}"
    ))
    return bot.card(f"{emoji} {workflow} {label}", colour, elements)


def main() -> None:
    needs = load_json("NEEDS_JSON")
    jobs = load_jobs()
    notify_on = bot.env("NOTIFY_ON", "failure").lower()

    if notify_on not in ("failure", "always"):
        bot.warning(f"notify-feishu: NOTIFY_ON must be 'failure' or 'always' (got {notify_on!r})")
        return

    status = derive_status(needs)
    incoming = bool(bot.env("JOBS_JSON"))
    bot.log(f"notify-feishu: status={status}, notify-on={notify_on}, "
            f"needs={len(needs)}, job table={'JOBS_JSON' if incoming else 'run-jobs API'} ({len(jobs)})")

    if notify_on == "failure" and status in ("success", "neutral"):
        bot.notice("notify-feishu: skipped — the run succeeded and notify-on is failure")
        return

    bot.send_card(build_card(needs, jobs))


if __name__ == "__main__":
    main()
    bot.sys_exit_zero_guard()
    sys.exit(0)
