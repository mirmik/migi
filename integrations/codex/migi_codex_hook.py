#!/usr/bin/env python3
"""Send Codex lifecycle notifications to a pinned Migi agent endpoint."""

from __future__ import annotations

import hashlib
import hmac
import http.client
import json
import mmap
import os
import re
import ssl
import stat
import subprocess
import sys
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any
from urllib.parse import SplitResult, urlsplit


DEFAULT_CONFIG_PATH = Path("~/.config/migi/agent.json").expanduser()
DEFAULT_LOG_PATH = Path("~/.local/state/migi/agent-hook.log").expanduser()
MAX_HOOK_INPUT = 1 << 20
MAX_RESPONSE_BODY = 4096
FINGERPRINT_RE = re.compile(r"^[0-9a-f]{64}$")


@dataclass(frozen=True)
class ClientConfig:
    endpoint: SplitResult
    token: str
    fingerprint: str


@dataclass(frozen=True)
class Notification:
    kind: str
    title: str
    body: str


@dataclass(frozen=True)
class AgentMessage:
    thread_id: str
    turn_id: str
    cwd: str
    title: str
    body: str


def config_path() -> Path:
    override = os.environ.get("MIGI_AGENT_CONFIG")
    return Path(override).expanduser() if override else DEFAULT_CONFIG_PATH


def load_config(path: Path) -> ClientConfig:
    flags = os.O_RDONLY | getattr(os, "O_CLOEXEC", 0) | getattr(os, "O_BINARY", 0)
    if hasattr(os, "O_NOFOLLOW"):
        flags |= os.O_NOFOLLOW
    fd = os.open(path, flags)
    try:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode):
            raise ValueError("agent config is not a regular file")
        if os.name == "posix" and info.st_uid != os.getuid():
            raise ValueError("agent config is owned by another user")
        if os.name == "posix" and info.st_mode & 0o077:
            raise ValueError("agent config permissions must be 0600 or stricter")
        with os.fdopen(fd, "r", encoding="utf-8") as stream:
            fd = -1
            raw = json.load(stream)
    finally:
        if fd >= 0:
            os.close(fd)

    if not isinstance(raw, dict):
        raise ValueError("agent config must be a JSON object")
    endpoint_text = raw.get("endpoint")
    token = raw.get("token")
    fingerprint_text = raw.get("tls_fingerprint")
    if not all(isinstance(value, str) for value in (endpoint_text, token, fingerprint_text)):
        raise ValueError("endpoint, token, and tls_fingerprint must be strings")

    endpoint = urlsplit(endpoint_text)
    try:
        port = endpoint.port
    except ValueError as exc:
        raise ValueError("agent endpoint has an invalid port") from exc
    if (
        endpoint.scheme != "https"
        or not endpoint.hostname
        or port is None
        or endpoint.username is not None
        or endpoint.password is not None
        or endpoint.query
        or endpoint.fragment
        or endpoint.path != "/v1/agent-events"
    ):
        raise ValueError("agent endpoint must be https://host:port/v1/agent-events")
    if not token.startswith("migi_at_") or len(token) > 256:
        raise ValueError("agent token has an invalid format")
    fingerprint = fingerprint_text.replace(":", "").strip().lower()
    if not FINGERPRINT_RE.fullmatch(fingerprint):
        raise ValueError("tls_fingerprint must be a SHA-256 certificate digest")
    return ClientConfig(endpoint=endpoint, token=token, fingerprint=fingerprint)


def windows_auto_review(payload: dict[str, Any]) -> bool:
    # PermissionRequest fires before review. Look up this turn, since users
    # can switch reviewers without starting a new session.
    transcript = payload.get("transcript_path")
    turn = payload.get("turn_id")
    if not isinstance(transcript, str) or not transcript:
        return False
    try:
        with open(transcript, "rb") as stream, mmap.mmap(
            stream.fileno(), 0, access=mmap.ACCESS_READ
        ) as data:
            end = len(data)
            while (pos := data.rfind(b'"turn_context"', 0, end)) >= 0:
                start = data.rfind(b"\n", 0, pos) + 1
                end = start
                data.seek(start)
                try:
                    row = json.loads(data.readline())
                except ValueError:
                    continue
                if not isinstance(row, dict) or row.get("type") != "turn_context":
                    continue
                context = row.get("payload")
                if isinstance(context, dict) and (not turn or context.get("turn_id") == turn):
                    return context.get("approvals_reviewer") == "auto_review"
    except (OSError, ValueError):
        pass
    # Keep manual prompts visible when the transcript is unavailable.
    return False


def waiting_for_approval(payload: dict[str, Any]) -> bool:
    if os.name == "nt":
        return not windows_auto_review(payload)
    import fcntl

    thread = payload.get("session_id")
    if not isinstance(thread, str) or not thread:
        return False
    # The daemon reports a thread-wide flag. Share one observer for overlapping requests.
    state = DEFAULT_LOG_PATH.parent
    state.mkdir(mode=0o700, parents=True, exist_ok=True)
    key = hashlib.sha256(thread.encode()).hexdigest()
    with (state / f"approval-{key}.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return False
        helper = Path(__file__).resolve().with_name("wait_for_approval.cjs")
        result = subprocess.run(
            ["node", str(helper), thread], timeout=34, stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
    if result.returncode not in (0, 1):
        raise RuntimeError("Could not check Codex approval status")
    return result.returncode == 0


def notification_for(payload: dict[str, Any]) -> Notification | None:
    event_name = payload.get("hook_event_name")
    cwd = payload.get("cwd")
    if not isinstance(cwd, str) or not cwd:
        cwd = "unknown directory"
    project = os.path.basename(os.path.normpath(cwd)) or cwd
    if event_name == "Stop":
        return Notification(
            kind="agent.completed",
            title=f"Codex finished: {project}"[:256],
            body=f"Codex completed a turn in {cwd}."[:8192],
        )
    if event_name == "PreToolUse" and payload.get("tool_name") in (
        "request_user_input", "request_user_input_async",
    ):
        args = payload.get("tool_input")
        questions = args.get("questions") if isinstance(args, dict) else None
        if not isinstance(questions, list):
            return None
        lines = []
        for item in questions:
            if isinstance(item, dict):
                question = item.get("question") or item.get("title")
                if isinstance(question, str) and question.strip():
                    lines.append(question.strip())
        if not lines:
            return None
        return Notification(
            kind="agent.attention_required",
            title=f"Codex asks: {project}"[:256],
            body="\n\n".join(lines)[:8192],
        )
    if event_name == "PermissionRequest":
        if not waiting_for_approval(payload):
            return None
        return Notification(
            kind="agent.attention_required",
            title=f"Codex needs approval: {project}"[:256],
            body=f"Codex is waiting for approval in {cwd}."[:8192],
        )
    return None


def agent_message_for(payload: dict[str, Any]) -> AgentMessage | None:
    if payload.get("type") != "agent-turn-complete":
        return None
    thread_id = payload.get("thread-id")
    turn_id = payload.get("turn-id")
    body = payload.get("last-assistant-message")
    if not all(isinstance(value, str) and value for value in (thread_id, turn_id, body)):
        return None
    cwd = payload.get("cwd")
    if not isinstance(cwd, str):
        cwd = ""
    project = os.path.basename(os.path.normpath(cwd)) if cwd else "Codex"
    return AgentMessage(
        thread_id=thread_id[:256],
        turn_id=turn_id[:256],
        cwd=cwd[:4096],
        title=f"Codex response: {project}"[:256],
        body=body,
    )


def send_notification(config: ClientConfig, notification: Notification) -> None:
    send_json(
        config,
        config.endpoint.path,
        {
            "kind": notification.kind,
            "title": notification.title,
            "body": notification.body,
        },
        {201},
    )


def send_agent_message(config: ClientConfig, message: AgentMessage) -> None:
    send_json(
        config,
        "/v1/agent-messages",
        {
            "thread_id": message.thread_id,
            "turn_id": message.turn_id,
            "cwd": message.cwd,
            "title": message.title,
            "body": message.body,
        },
        {200, 201},
    )


def send_json(
    config: ClientConfig,
    path: str,
    payload: dict[str, Any],
    expected_statuses: set[int],
) -> None:
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE

    connection = http.client.HTTPSConnection(
        config.endpoint.hostname,
        config.endpoint.port,
        timeout=5,
        context=context,
    )
    try:
        connection.connect()
        if connection.sock is None:
            raise RuntimeError("TLS connection has no socket")
        certificate = connection.sock.getpeercert(binary_form=True)
        actual = hashlib.sha256(certificate).hexdigest()
        if not hmac.compare_digest(actual, config.fingerprint):
            raise RuntimeError("Migi TLS certificate fingerprint mismatch")

        body = json.dumps(
            payload,
            ensure_ascii=False,
            separators=(",", ":"),
        ).encode("utf-8")
        connection.request(
            "POST",
            path,
            body=body,
            headers={
                "Authorization": f"Bearer {config.token}",
                "Content-Type": "application/json",
                "Content-Length": str(len(body)),
                "User-Agent": "migi-codex-hook/1",
                "Connection": "close",
            },
        )
        response = connection.getresponse()
        response_body = response.read(MAX_RESPONSE_BODY)
        if response.status not in expected_statuses:
            detail = response_body.decode("utf-8", errors="replace").strip()
            raise RuntimeError(f"Migi returned HTTP {response.status}: {detail[:256]}")
    finally:
        connection.close()


def record_failure(message: str) -> None:
    path = Path(os.environ.get("MIGI_AGENT_HOOK_LOG", str(DEFAULT_LOG_PATH))).expanduser()
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    try:
        os.chmod(path.parent, 0o700)
    except OSError:
        pass
    flags = os.O_WRONLY | os.O_APPEND | os.O_CREAT | getattr(os, "O_CLOEXEC", 0)
    if hasattr(os, "O_NOFOLLOW"):
        flags |= os.O_NOFOLLOW
    fd = os.open(path, flags, 0o600)
    try:
        if os.name == "posix":
            os.fchmod(fd, 0o600)
        timestamp = datetime.now(timezone.utc).isoformat()
        os.write(fd, f"{timestamp} {message}\n".encode("utf-8", errors="replace"))
    finally:
        os.close(fd)


def read_hook_payload() -> dict[str, Any]:
    raw = sys.stdin.buffer.read(MAX_HOOK_INPUT + 1)
    if len(raw) > MAX_HOOK_INPUT:
        raise ValueError("hook input exceeds 1 MiB")
    payload = json.loads(raw)
    if not isinstance(payload, dict):
        raise ValueError("hook input must be a JSON object")
    return payload


def read_notify_payload() -> dict[str, Any]:
    raw = sys.argv[1]
    if len(raw.encode("utf-8")) > MAX_HOOK_INPUT:
        raise ValueError("notify input exceeds 1 MiB")
    payload = json.loads(raw)
    if not isinstance(payload, dict):
        raise ValueError("notify input must be a JSON object")
    return payload


def failure_output(event_name: str) -> dict[str, Any]:
    warning: dict[str, Any] = {
        "systemMessage": "Migi notification delivery failed; see ~/.local/state/migi/agent-hook.log"
    }
    if event_name != "PermissionRequest":
        warning["continue"] = True
    return warning


def main() -> int:
    event_name = "unknown"
    try:
        if len(sys.argv) > 1:
            payload = read_notify_payload()
            message = agent_message_for(payload)
            if message is None:
                return 0
            send_agent_message(load_config(config_path()), message)
            return 0
        payload = read_hook_payload()
        if isinstance(payload.get("hook_event_name"), str):
            event_name = payload["hook_event_name"]
        notification = notification_for(payload)
        if notification is None:
            return 0
        send_notification(load_config(config_path()), notification)
        return 0
    except Exception as exc:  # A notification failure must never trap the agent turn.
        message = f"event={event_name} error={type(exc).__name__}: {exc}"
        try:
            record_failure(message)
        except Exception:
            pass
        print(json.dumps(failure_output(event_name), separators=(",", ":")))
        return 0


if __name__ == "__main__":
    raise SystemExit(main())
