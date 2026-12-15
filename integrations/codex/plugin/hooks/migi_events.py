"""One Codex event, two independent outputs. Shared with the migi CLI."""
from __future__ import annotations

import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

import migi_codex_hook as hook


SOUND = Path(__file__).resolve().parents[1] / "assets" / "bell.wav"
CONFIG = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config").expanduser() / "migi"
SETTINGS = CONFIG / "events.json"
MODES = {"bell": ("off", "on", "done", "attention"), "notify": ("auto", "on", "off")}


def credentials() -> Path:
    return Path(os.environ.get("MIGI_AGENT_CONFIG") or CONFIG / "agent.json").expanduser()


def settings() -> dict[str, str]:
    current = {name: choices[0] for name, choices in MODES.items()}
    if SETTINGS.exists():
        saved = json.loads(SETTINGS.read_text(encoding="utf-8"))
        if not isinstance(saved, dict) or any(
            key not in MODES or value not in MODES[key] for key, value in saved.items()
        ):
            raise ValueError(f"Invalid event settings in {SETTINGS}")
        current.update(saved)
    return current


def set_mode(name: str, mode: str) -> None:
    if mode not in MODES[name]:
        raise ValueError(f"Unknown {name} mode")
    current = settings()
    current[name] = mode
    SETTINGS.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
    fd, path = tempfile.mkstemp(dir=SETTINGS.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as stream:
            json.dump(current, stream, indent=2)
            stream.write("\n")
        os.replace(path, SETTINGS)
    finally:
        Path(path).unlink(missing_ok=True)


def play_bell() -> None:
    if os.name == "nt":
        import winsound
        winsound.PlaySound(str(SOUND), winsound.SND_FILENAME | winsound.SND_NODEFAULT)
        return
    for player in ("pw-play", "paplay", "aplay"):
        path = shutil.which(player)
        if path:
            try:
                result = subprocess.run(
                    [path, str(SOUND)], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL, timeout=1.5,
                )
                if result.returncode == 0:
                    return
            except (OSError, subprocess.TimeoutExpired):
                continue
    raise RuntimeError("Cannot play the bell. Check the audio session and pw-play, paplay or aplay.")


def report_error(event: str, output: str, exc: Exception) -> None:
    # Do not log message text, server responses, arguments or credential contents.
    try:
        hook.record_failure(f"event={event} output={output} error={type(exc).__name__}")
    except OSError:
        pass


def dispatch(payload: dict) -> None:
    if payload.get("agent_id"):
        return  # A child agent finishing is not the user's final reply.
    prefs = settings()
    event = payload.get("hook_event_name")
    category = "done" if event == "Stop" else "attention"
    audible = prefs["bell"] in ("on", category)
    remote = prefs["notify"] == "on" or (prefs["notify"] == "auto" and credentials().is_file())
    if not audible and not remote:
        return

    # Filter questions and wait for approval once, before either output runs.
    notification = hook.notification_for(payload)
    if notification is None:
        return
    if audible:
        try:
            play_bell()
        except Exception as exc:
            report_error(event, "bell", exc)
    if not remote:
        return

    config = hook.load_config(credentials())
    if event == "Stop":
        message = hook.agent_message_for({
            "type": "agent-turn-complete",
            "thread-id": payload.get("session_id"),
            "turn-id": payload.get("turn_id"),
            "last-assistant-message": payload.get("last_assistant_message"),
            "cwd": payload.get("cwd"),
        })
        if message:
            hook.send_agent_message(config, message)
            return  # Storing an answer already emits a phone notification.
    hook.send_notification(config, notification)


def main() -> int:
    try:
        dispatch(hook.read_hook_payload())
    except Exception as exc:
        report_error("dispatch", "hook", exc)
    # A notification must never decide an approval or request another turn.
    print("{}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
