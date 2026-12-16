"""Build the portable Codex marketplace from the canonical Migi clients."""
from __future__ import annotations

import base64
from collections.abc import Callable
from contextlib import contextmanager
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

HOME = Path.home()
CODEX_HOME = Path(os.environ.get("CODEX_HOME") or HOME / ".codex").expanduser()
MARKET = HOME / ".local/share/migi/codex-marketplace"
ENTRY = HOME / ".local/bin" / ("migi.cmd" if os.name == "nt" else "migi")
PLUGIN_ID = "migi@migi-local"
PUBLIC_KEY = Path(os.environ.get("XDG_CONFIG_HOME") or HOME / ".config").expanduser() / "migi/plugin-signing.pub"
PIN = "plugin-signing.pub"
CATALOG = Path(".agents/plugins/marketplace.json")
SKILLS = {
    "file-exchange": ("scripts/migi-file", "scripts/migi-file.ps1"),
    "android-publisher": ("scripts/migi-publish-app",),
    "audio-player": ("references/video.md", "scripts/migi-play", "scripts/migi-album",
                     "scripts/migi-origin", "scripts/migi-video"),
    "notebook": ("references/operations.md", "scripts/migi-notebook", "scripts/_migi_notebook.py"),
}


def copy(source: Path, target: Path) -> None:
    if source.is_symlink() or not source.is_file():
        raise ValueError(f"Expected a regular file at {source}")
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, target)
    if os.name == "posix" and target.parent.name == "scripts" and not target.suffix:
        # ZIP extraction and copies from Windows may discard executable bits.
        target.chmod(target.stat().st_mode | 0o100)


def public_key(data: bytes) -> bytes:
    """Accept exactly one Ed25519 SubjectPublicKeyInfo, in canonical PEM."""
    data = data.strip().replace(b"\r\n", b"\n")
    match = re.fullmatch(rb"-----BEGIN PUBLIC KEY-----\n(MCowBQYDK2VwAyEA[A-Za-z0-9+/]{43}=)\n"
                         rb"-----END PUBLIC KEY-----", data)
    if not match or base64.b64encode(base64.b64decode(match[1], validate=True)) != match[1]:
        raise ValueError("Expected an Ed25519 public key in plugin-signing.pub")
    return data + b"\n"


def read_key(path: Path) -> bytes | None:
    if path.is_symlink():
        raise ValueError(f"Refusing a symlinked plugin signing key at {path}")
    try:
        return public_key(path.read_bytes())
    except FileNotFoundError:
        return None


def pack(root: Path, directory: Path) -> None:
    """Only distribute known files, even if a checkout contains local configuration."""
    directory.mkdir(mode=0o700, parents=True)
    package = directory / "migi"
    source = root / "integrations/codex"
    checkout = (source / "plugin/.codex-plugin/plugin.json").is_file()
    template = source / "plugin" if checkout else root
    copy(source / "marketplace.json" if checkout else root.parent / CATALOG, directory / CATALOG)
    for name in (".codex-plugin/plugin.json", "README.md", "assets/bell.wav", "assets/CREDITS.md",
                 "hooks/migi_events.py", "hooks/hooks.json"):
        copy(template / name, package / name)
    copy(template / "notebook.json", package / "notebook.json")
    copy(root / "scripts/migi", package / "scripts/migi")
    key = read_key(PUBLIC_KEY if checkout else root / PIN)
    if key is not None:
        (package / PIN).write_bytes(key)
    for name in ("migi_install.py", "migi_update.py", "plugin_crypto.cjs", "migi_codex_hook.py", "wait_for_approval.cjs"):
        folder = "hooks" if name in ("migi_codex_hook.py", "wait_for_approval.cjs") else "scripts"
        copy((source if checkout else root / folder) / name, package / folder / name)
    for skill, files in SKILLS.items():
        for name in ("SKILL.md", "agents/openai.yaml", "scripts/_migi_transport.py", *files):
            relative = Path("skills") / f"migi-{skill}" / name
            copy(root / relative, package / relative)


def find_cli(name: str) -> str | None:
    if sys.platform != "win32":
        return shutil.which(name)
    # Early Python 3.12 can return npm's extensionless Unix script before
    # name.cmd. Keep PATH order across installations, ignoring Unix and PS shims.
    for entry in os.get_exec_path():
        directory = Path(entry.strip('"'))
        if not directory.is_absolute():
            continue
        for suffix in (".exe", ".cmd", ".bat"):
            candidate = directory / (name + suffix)
            if candidate.is_file():
                return str(candidate)
    return None


def codex(*args: str) -> None:
    executable = find_cli("codex")
    if not executable:
        raise RuntimeError("No compatible Codex CLI found on PATH")
    # Prevent a marketplace in the caller's project from shadowing the staged package.
    try:
        subprocess.run([executable, "plugin", *args], cwd=MARKET.parent, check=True)
    except OSError as exc:
        raise RuntimeError(f"Cannot start Codex CLI at {executable}: {exc}") from exc


def parse_toml(text: str) -> dict:
    try:
        import tomllib
    except ImportError:
        try:
            import tomli as tomllib
        except ImportError:
            raise RuntimeError("Install tomli on Python 3.10, or use Python 3.11+") from None
    return tomllib.loads(text)


def read_config() -> dict:
    file = CODEX_HOME / "config.toml"
    return parse_toml(file.read_text(encoding="utf-8")) if file.exists() else {}


def standalone(config: dict) -> tuple[bool, list[dict]]:
    notify = config.get("notify", [])
    completion = bool(notify and len(notify) == 1 and Path(notify[0]).name in
                      ("migi-codex-hook", "migi_codex_hook.py"))
    path = CODEX_HOME / "hooks.json"
    hooks = json.loads(path.read_text(encoding="utf-8")) if path.exists() else {}
    groups = hooks.get("hooks", {})
    known = {"~/.local/libexec/migi/migi-codex-hook", str(HOME / ".local/libexec/migi/migi-codex-hook")}
    matches = [action for event in ("PreToolUse", "PermissionRequest", "Stop")
               for group in groups.get(event, []) for action in group.get("hooks", [])
               if action.get("type") == "command" and action.get("command") in known]
    return completion, matches


def atomic_write(path: Path, data: bytes, *, replace: bool = True) -> None:
    fd, temp = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as stream:
            stream.write(data)
        if replace:
            os.replace(temp, path)
        else:
            os.link(temp, path)  # Atomic create, never replace a concurrent pin.
    finally:
        Path(temp).unlink(missing_ok=True)


def migration_changes() -> dict[Path, bytes]:
    """Plan a narrow edit. A custom command or unsupported layout stays untouched."""
    config = read_config()
    completion, matches = standalone(config)
    changes = {}
    if completion:
        file = CODEX_HOME / "config.toml"
        original = file.read_bytes()
        revised, count = re.subn(rb"(?m)^[ \t]*notify[ \t]*=[ \t]*\[[^\r\n]*\][ \t]*(?:#[^\r\n]*)?\r?\n?",
                                 b"", original)
        expected = dict(config)
        expected.pop("notify")
        if count != 1 or parse_toml(revised.decode("utf-8")) != expected:
            raise ValueError("Custom notify setting. Remove the standalone Migi notifier manually.")
        changes[file] = revised
    if matches:
        file = CODEX_HOME / "hooks.json"
        current = json.loads(file.read_text(encoding="utf-8"))
        for event in ("PreToolUse", "PermissionRequest", "Stop"):
            groups = current["hooks"].get(event, [])
            for group in groups[:]:
                if not any(item in matches for item in group["hooks"]):
                    continue
                group["hooks"] = [item for item in group["hooks"] if item not in matches]
                if not group["hooks"]:
                    groups.remove(group)
        changes[file] = (json.dumps(current, indent=2, ensure_ascii=False) + "\n").encode()
    if any(path.is_symlink() for path in changes):
        raise ValueError("Refusing to replace a symlinked Codex configuration")
    return changes


def migrate_hooks() -> None:
    # Codex itself updates config.toml at install time, so re-read the current version.
    changes = migration_changes()
    if not changes:
        return
    backup = Path(tempfile.mkdtemp(prefix="migi-backup-", dir=CODEX_HOME))
    print("Standalone hook backup:", backup)
    for file in changes:
        atomic_write(backup / file.name, file.read_bytes())
    try:
        for file, data in changes.items():
            atomic_write(file, data)
    except OSError:
        for file in changes:
            atomic_write(file, (backup / file.name).read_bytes())
        raise


def launcher_bytes() -> bytes:
    return b'@echo off\r\npython "%~dp0..\\share\\migi\\codex-marketplace\\migi\\scripts\\migi" %*\r\n'


def check_owner(config: dict) -> None:
    source = config.get("marketplaces", {}).get("migi-local", {}).get("source")
    # Codex on Windows records a verbatim \\?\ path. Compare filesystem identities.
    if source and not (MARKET.exists() and Path(source).exists() and MARKET.samefile(source)):
        raise ValueError(f"migi-local already points elsewhere. Expected {MARKET}")
    if MARKET.is_symlink() or (MARKET.exists() and not (MARKET / ".migi-installed").is_file()):
        raise ValueError(f"Unmanaged marketplace at {MARKET}")
    if ENTRY.is_symlink() or ENTRY.exists():
        ours = (ENTRY.is_file() and not ENTRY.is_symlink() and ENTRY.read_bytes() == launcher_bytes()
                if os.name == "nt" else ENTRY.is_symlink() and ENTRY.readlink() == MARKET / "migi/scripts/migi")
        if not ours:
            raise ValueError(f"Refusing to replace another program at {ENTRY}")


def version(market: Path) -> str:
    file = market / "migi/.codex-plugin/plugin.json"
    if not file.exists():
        return ""
    info = json.loads(file.read_text(encoding="utf-8"))
    value = info.get("version")
    if info.get("name") != "migi" or not isinstance(value, str) or not re.fullmatch(
        r"(?:0|[1-9][0-9]{0,8})(?:\.(?:0|[1-9][0-9]{0,8})){2}", value
    ):
        raise ValueError("Invalid Migi plugin version")
    return value


def previous() -> Path:
    return MARKET.with_name("codex-previous")


@contextmanager
def install_lock():
    MARKET.parent.mkdir(parents=True, exist_ok=True)
    with (MARKET.parent / "codex-install.lock").open("a+b") as lock:
        try:
            if os.name == "nt":
                import msvcrt
                lock.seek(0)
                msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            raise RuntimeError("Another Migi installation is in progress") from exc
        yield  # Closing the descriptor releases the OS lock, even on failure.


def activate(stage: Path, work: Path) -> None:
    """Switch complete local marketplaces. Roll back the directory on CLI failure."""
    backup = previous()
    if backup.is_symlink() or (backup.exists() and not (backup / ".migi-installed").is_file()):
        raise ValueError(f"Unmanaged previous marketplace at {backup}")
    old = work / "old"
    current, incoming = version(MARKET), version(stage)
    if not incoming:
        raise ValueError("Missing Migi plugin manifest")
    pin = read_key(MARKET / "migi" / PIN)
    if pin is not None and pin != read_key(stage / "migi" / PIN):
        raise ValueError("Refusing to replace the trusted plugin signing key")
    if MARKET.exists():
        MARKET.rename(old)
    try:
        stage.rename(MARKET)
        codex("marketplace", "add", str(MARKET))
        codex("add", PLUGIN_ID)
        if current and current != incoming and (old / "migi" / PIN).is_file():
            if backup.exists():
                backup.rename(work / "retired")
            old.rename(backup)
    except BaseException:
        if MARKET.exists():
            MARKET.rename(stage)
        if old.exists():
            old.rename(MARKET)
        if (work / "retired").exists():
            (work / "retired").rename(backup)
        raise


def rollback() -> None:
    with install_lock():
        check_owner(read_config())
        if not (MARKET / ".migi-installed").is_file() or not version(previous()):
            raise ValueError("No previous Migi plugin version available")
        with tempfile.TemporaryDirectory(dir=MARKET.parent) as tmp:
            activate(previous(), Path(tmp))
        print(f"Restored Migi {version(MARKET)}. Restart Codex and check /hooks.")


def install(root: Path, *, migrate: bool, fetch_key: Callable[[], bytes | None] | None = None) -> None:
    with install_lock():
        _install(root, migrate=migrate, fetch_key=fetch_key)


def _install(root: Path, *, migrate: bool, fetch_key: Callable[[], bytes | None] | None) -> None:
    config = read_config()
    check_owner(config)
    if any(standalone(config)) and not migrate:
        raise ValueError("Standalone Migi hooks detected. Use install --migrate to back them up and avoid duplicate notifications.")
    if migrate:
        migration_changes()  # Validate the old configuration before registering a second hook.
    ENTRY.parent.mkdir(parents=True, exist_ok=True)
    MARKET.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=MARKET.parent) as tmp:
        stage = Path(tmp) / "new"
        pack(root, stage)
        # A local reinstall keeps its existing pin, even offline. Only first
        # installs without a bundled key need the agent's trusted connection.
        staged_pin = stage / "migi" / PIN
        if not staged_pin.exists():
            pin = read_key(MARKET / "migi" / PIN)
            if pin is None and fetch_key is not None:
                pin = fetch_key()
            if pin is not None:
                staged_pin.write_bytes(pin)
        (stage / ".migi-installed").touch()
        # Codex's compatibility manifest does not resolve MCP argv relative
        # to the plugin. Keep the portable template free of machine paths.
        mcp = json.loads((stage / "migi/notebook.json").read_text(encoding="utf-8"))
        notebook = mcp["mcpServers"]["migi-notebook"]
        notebook["command"] = sys.executable
        notebook["args"] = [str(MARKET / "migi" / notebook["args"][0])]
        (stage / "migi/.mcp.json").write_text(json.dumps(mcp, indent=2) + "\n", encoding="utf-8")
        expected = os.environ.get("MIGI_UPDATE_FROM")
        if expected and expected != version(MARKET):
            raise ValueError("Installed version changed during update. Retry migi update.")
        activate(stage, Path(tmp))
    if not ENTRY.exists():
        if os.name == "nt":
            atomic_write(ENTRY, launcher_bytes())
        else:
            ENTRY.symlink_to(MARKET / "migi/scripts/migi")
    if migrate:
        migrate_hooks()
    print("Migi launcher:", ENTRY)
    if not find_cli("migi"):
        print("Add this directory to PATH to use the migi command:", ENTRY.parent)
    print("Start a fresh Codex session and review the Migi commands in /hooks.")
    print("Disable any old standalone sound hook before turning the bell on.")


def uninstall() -> None:
    with install_lock():
        _uninstall()


def _uninstall() -> None:
    config = read_config()
    check_owner(config)
    if PLUGIN_ID in config.get("plugins", {}):
        codex("remove", PLUGIN_ID)
    if "migi-local" in config.get("marketplaces", {}):
        codex("marketplace", "remove", "migi-local")
    print("Codex integration removed. Migi CLI, settings and credentials retained.")


def status() -> None:
    config = read_config()
    plugin = config.get("plugins", {}).get(PLUGIN_ID, {})
    print("Codex plugin:", "enabled" if plugin.get("enabled") else "disabled" if plugin else "not installed")
    completion, actions = standalone(config)
    print(f"Standalone Migi hooks: notify={completion}, commands={len(actions)}")
    if config.get("notify") and not completion:
        print("Another Codex notify command is configured. Check for an existing sound hook.")
    if "migi-notebook" in config.get("mcp_servers", {}):
        print("Standalone migi-notebook MCP configuration takes precedence.")
    for name in SKILLS:
        if (HOME / ".agents/skills" / f"migi-{name}").exists():
            print(f"Standalone skill present: migi-{name}")
