#!/usr/bin/env python3
"""Shared transport and card primitives for the Feishu (Lark) group bot.

The bot is configured with "签名校验" (signature verification), so every request carries
``timestamp`` and ``sign``:

    string_to_sign = timestamp + "\\n" + secret
    sign           = base64(HMAC-SHA256(key=string_to_sign, message=""))
    timestamp      = seconds since the epoch, as a string

This is Feishu's documented scheme and the one this repository's bot was verified against
(HTTP 200, ``code: 0``). The webhook and the secret are read from ``FEISHU_WEBHOOK_URL`` and
``FEISHU_SIGN_SECRET`` (repository secrets) and never appear in output: only a SHA-256
fingerprint and a length are logged.

Delivery is an observer, not part of the build: every failure path here is a ``::warning::``
and exit 0, so a broken bot can never turn a green workflow red.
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
import urllib.parse
import urllib.request
from datetime import datetime, timezone

WEBHOOK_ENV = "FEISHU_WEBHOOK_URL"
SECRET_ENV = "FEISHU_SIGN_SECRET"

# Card header colours understood by Feishu.
COLOURS = {
    "green", "red", "yellow", "blue", "purple", "turquoise", "orange", "grey", "wathet", "carmine",
}


# --------------------------------------------------------------------------- environment


def env(name: str, default: str = "") -> str:
    return os.environ.get(name, default).strip()


def truthy(name: str) -> bool:
    return env(name).lower() in ("1", "true", "yes", "on")


def log(message: str) -> None:
    print(message, flush=True)


def notice(message: str) -> None:
    print(f"::notice::{message}", flush=True)


def warning(message: str) -> None:
    print(f"::warning::{message}", flush=True)


def fingerprint(value: str) -> str:
    """A stable, non-reversible identifier for an env value, for log correlation."""
    if not value:
        return "(empty)"
    digest = hashlib.sha256(value.encode("utf-8")).hexdigest()[:12]
    return f"sha256:{digest} (len={len(value)})"


def require_bot() -> tuple[str, str] | None:
    """Return (webhook, secret) or None when the bot is not configured for this run.

    A fork's pull request cannot read repository secrets; that is expected, so it is reported
    as a notice rather than an error. A missing secret with a present webhook is a warning —
    the bot requires a signature and no delivery is attempted.
    """
    webhook = env(WEBHOOK_ENV)
    secret = env(SECRET_ENV)
    if not webhook:
        notice("feishu: skipped — FEISHU_WEBHOOK_URL is not configured for this run")
        return None
    if not secret:
        warning("feishu: FEISHU_SIGN_SECRET is missing; the bot requires a signature. "
                f"Set both {WEBHOOK_ENV} and {SECRET_ENV}.")
        return None
    log(f"feishu: webhook {fingerprint(webhook)}, secret {fingerprint(secret)}")
    return webhook, secret


# --------------------------------------------------------------------------- signing / send


def sign(secret: str, timestamp: str) -> str:
    string_to_sign = f"{timestamp}\n{secret}".encode("utf-8")
    digest = hmac.new(string_to_sign, msg=b"", digestmod=hashlib.sha256).digest()
    return base64.b64encode(digest).decode("utf-8")


def signed_payload(card: dict, secret: str, timestamp: str | None = None) -> dict:
    timestamp = timestamp or str(int(time.time()))
    return {
        "timestamp": timestamp,
        "sign": sign(secret, timestamp),
        "msg_type": "interactive",
        "card": card,
    }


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
            log(f"feishu: {last_error}")
            if attempt < attempts:
                time.sleep(2 * attempt)
            continue

        if status_code >= 500:
            last_error = f"HTTP {status_code} on attempt {attempt}/{attempts}: {text[:300]}"
            log(f"feishu: {last_error}")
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
            warning(f"feishu: the bot rejected the card (HTTP {status_code}, code {code}): {text[:500]}")
            return False
        log(f"feishu: delivered (HTTP {status_code}, code {code})")
        return True

    warning(f"feishu: delivery failed after {attempts} attempts: {last_error}")
    return False


def send_card(card: dict, dry_run_var: str = "NOTIFY_DRY_RUN") -> bool:
    """Sign and deliver a card. Unconfigured bot and delivery failures are exit-0 warnings."""
    bot = require_bot()
    if bot is None:
        return False
    webhook, secret = bot
    payload = signed_payload(card, secret)
    if truthy(dry_run_var):
        logged = dict(payload)
        logged["sign"] = "(omitted)"
        log(json.dumps(logged, ensure_ascii=False, indent=2))
        return True
    return post(webhook, payload)


# --------------------------------------------------------------------------- card primitives


def md(content: str) -> dict:
    return {"tag": "div", "text": {"tag": "lark_md", "content": content}}


def field(label: str, value: str) -> dict:
    return {"is_short": True, "text": {"tag": "lark_md", "content": f"**{label}**\n{value}"}}


def field_group(*pairs: tuple[str, str]) -> dict:
    return {"tag": "div", "fields": [field(label, value) for label, value in pairs]}


def buttons(*items: tuple[str, str, str]) -> dict:
    return {
        "tag": "action",
        "actions": [
            {"tag": "button", "text": {"tag": "plain_text", "content": text}, "type": kind, "url": url}
            for text, url, kind in items
        ],
    }


def note(text: str) -> dict:
    return {"tag": "note", "elements": [{"tag": "plain_text", "content": text}]}


def divider() -> dict:
    return {"tag": "hr"}


def card(title: str, template: str, elements: list[dict], subtitle: str | None = None) -> dict:
    if template not in COLOURS:
        template = "blue"
    return {
        "config": {"wide_screen_mode": True},
        "header": {"template": template, "title": {"tag": "plain_text", "content": title}},
        "elements": elements,
    }


def excerpt(text: str, limit: int = 300) -> str:
    """Collapse a user-supplied body into a short, single-line-safe card snippet."""
    if not text:
        return ""
    collapsed = " ".join(str(text).split())
    if len(collapsed) > limit:
        collapsed = collapsed[: limit - 1] + "…"
    return collapsed.replace("`", "ˋ")


def short_sha(sha: str) -> str:
    return sha[:7] if sha else "—"


# --------------------------------------------------------------------------- time / formatting


def parse_time(value: str) -> datetime | None:
    if not value:
        return None
    try:
        return datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None


def fmt_time(value: str) -> str:
    parsed = parse_time(value)
    if parsed is None:
        return value or "—"
    return parsed.astimezone(timezone.utc).strftime("%Y-%m-%d %H:%M UTC")


def fmt_duration(seconds: float) -> str:
    seconds = int(seconds)
    if seconds <= 0:
        return "—"
    minutes, seconds = divmod(seconds, 60)
    hours, minutes = divmod(minutes, 60)
    if hours:
        return f"{hours}h {minutes}m"
    if minutes:
        return f"{minutes}m {seconds}s"
    return f"{seconds}s"


# --------------------------------------------------------------------------- GitHub API


def github_api(path: str) -> dict | None:
    """GET an api.github.com path with GITHUB_TOKEN. Never raises: a miss is a warning."""
    token = env("GITHUB_TOKEN")
    url = "https://api.github.com" + (path if path.startswith("/") else "/" + path)
    request = urllib.request.Request(
        url,
        headers={
            "Accept": "application/vnd.github+json",
            "User-Agent": "weaver-girl-notify",
            **({"Authorization": f"Bearer {token}"} if token else {}),
        },
    )
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            return json.loads(response.read().decode("utf-8", "replace"))
    except (urllib.error.URLError, urllib.error.HTTPError, TimeoutError, OSError,
            json.JSONDecodeError) as error:
        warning(f"feishu: GitHub API {urllib.parse.urlparse(url).path} failed ({error}); continuing without it")
        return None


def repo_slug() -> str:
    return env("GITHUB_REPOSITORY", "unknown/unknown")


def server_url() -> str:
    return env("GITHUB_SERVER_URL", "https://github.com")


def read_event_payload() -> dict:
    """The triggering event payload, or {} when there is none (workflow_dispatch)."""
    path = env("GITHUB_EVENT_PATH")
    if not path or not os.path.exists(path):
        return {}
    try:
        with open(path, encoding="utf-8") as handle:
            payload = json.load(handle)
    except (OSError, json.JSONDecodeError):
        return {}
    return payload if isinstance(payload, dict) else {}


def commit_line(payload: dict) -> str:
    """Short SHA + message + author, from the head commit, PR or release payload."""
    repo = repo_slug()
    server = server_url()
    sha = env("GITHUB_SHA")
    head = payload.get("head_commit") or {}
    message = ""
    author = ""
    if isinstance(head, dict):
        message = str(head.get("message") or "").splitlines()[0] if head.get("message") else ""
        author = (head.get("author") or {}).get("name", "") if isinstance(head.get("author"), dict) else ""
    pr = payload.get("pull_request") or {}
    if not message and isinstance(pr, dict):
        message = str(pr.get("title") or "")
        author = (pr.get("user") or {}).get("login", "") if isinstance(pr.get("user"), dict) else ""
    release = payload.get("release") or {}
    if not message and isinstance(release, dict):
        message = str(release.get("name") or release.get("tag_name") or "")
    if not sha:
        return ""
    link = f"[{short_sha(sha)}]({server}/{repo}/commit/{sha})"
    tail = " · ".join(part for part in (author, excerpt(message, 80)) if part)
    return f"{link} · {tail}" if tail else link


def sys_exit_zero_guard() -> None:
    """Nothing here may fail the workflow; only unexpected programming errors surface."""
    try:
        sys.stdout.flush()
    except Exception:  # noqa: BLE001 - never let a broken pipe change the outcome
        pass
