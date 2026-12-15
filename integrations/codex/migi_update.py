"""Authenticated, signed releases for the Linux and Windows Migi Codex plugin."""
from __future__ import annotations

import base64
import hashlib
import http.client
import io
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import time
import zipfile

import migi_install as plugin
from migi_events import credentials
from _migi_transport import read_bounded, resolve_agent_client, resolve_publisher_client

ROUTE = "/v1/plugins/migi"
MAX_BYTES = 2 << 20
KEY = Path.home() / ".local/share/migi-plugin-signing/ed25519.pem"
CRYPTO = Path(__file__).with_name("plugin_crypto.cjs")
VERSION = re.compile(r"(?:0|[1-9][0-9]{0,8})(?:\.(?:0|[1-9][0-9]{0,8})){2}")


def crypto(action: str, pin: Path, other: str, body: bytes = b"") -> str:
    node = shutil.which("node")
    if not node:
        raise RuntimeError("Node.js is required for Ed25519 plugin signatures")
    result = subprocess.run([node, str(CRYPTO), action, str(pin), other], input=body,
                            capture_output=True, timeout=10)
    if result.returncode:
        raise RuntimeError(result.stderr.decode("utf-8", "replace").strip()[:256] or "Signature check failed")
    return result.stdout.decode("ascii")


def init_key() -> None:
    KEY.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    plugin.PUBLIC_KEY.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    crypto("create", plugin.PUBLIC_KEY, str(KEY))
    print("Created plugin signing key. Public key:", plugin.PUBLIC_KEY)


def fetch_key() -> bytes:
    config = credentials()
    if not config.is_file():
        raise ValueError(f"Configure the Migi agent profile first: {config}")
    # Explicit config requires HTTPS with a pinned leaf certificate. Never
    # use the file client's unauthenticated loopback fallback for enrollment.
    client = resolve_agent_client(config=str(config))
    client.timeout = 4
    with client.open("GET", ROUTE + "/public-key") as response:
        if response.status != 200:
            raise RuntimeError(f"Plugin signing key unavailable (HTTP {response.status})")
        return plugin.public_key(read_bounded(response, 1024))


def install_key() -> bytes | None:
    try:
        key = fetch_key()
    except (ValueError, RuntimeError, OSError, http.client.HTTPException) as exc:
        print(f"Plugin updates not configured: {exc}. Retry with migi plugin setup.", file=sys.stderr)
        return None  # The local bell and other offline features remain usable.
    print("Obtained the plugin signing key via the Migi agent profile.")
    return key


def setup() -> None:
    with plugin.install_lock():
        plugin.check_owner(plugin.read_config())
        if not plugin.version(plugin.MARKET):
            raise ValueError("Install the Migi plugin first")
        pin = plugin.MARKET / "migi" / plugin.PIN
        if plugin.read_key(pin) is not None:
            print("A plugin signing key is already pinned. Nothing changed.")
            return
        plugin.atomic_write(pin, fetch_key(), replace=False)
    print("Pinned the plugin signing key. Run migi status or migi update.")


def signed(metadata: dict) -> bytes:
    return ("migi-codex-plugin-v1\n{version}\n{size}\n{sha256}\n".format(**metadata)).encode("ascii")


def check_manifest(data: dict, pin: Path) -> None:
    if (not isinstance(data, dict) or set(data) != {"version", "size", "sha256", "signature"}
            or not isinstance(data["version"], str) or not VERSION.fullmatch(data["version"])
            or type(data["size"]) is not int or not 0 < data["size"] <= MAX_BYTES
            or not isinstance(data["sha256"], str) or not re.fullmatch("[0-9a-f]{64}", data["sha256"])
            or not isinstance(data["signature"], str)
            or not re.fullmatch("[A-Za-z0-9+/]{86}==", data["signature"])):
        raise ValueError("Invalid Migi plugin release metadata")
    if len(base64.b64decode(data["signature"], validate=True)) != 64:
        raise ValueError("Invalid Ed25519 signature length")
    crypto("verify", pin, data["signature"], signed(data))


def bundle(kit: Path) -> bytes:
    """Fixed timestamps, permissions and ordering make retries byte-identical."""
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as archive:
        for path in sorted(kit.rglob("*"), key=lambda item: item.as_posix()):
            if path.is_file():
                info = zipfile.ZipInfo(path.relative_to(kit).as_posix())
                info.create_system = 3
                info.external_attr = (stat.S_IFREG | 0o644) << 16
                archive.writestr(info, path.read_bytes())
    if len(buf.getvalue()) > MAX_BYTES:
        raise ValueError("Migi plugin exceeds the 2 MiB limit")
    return buf.getvalue()


def pack_zip(root: Path, output: Path) -> None:
    with tempfile.TemporaryDirectory() as work:
        kit = Path(work) / "kit"
        plugin.pack(root, kit)
        archive = bundle(kit)
    output.parent.mkdir(exist_ok=True, parents=True)
    with output.open("xb") as target:
        target.write(archive)
    print(f"{output}: {len(archive)} bytes, SHA-256 {hashlib.sha256(archive).hexdigest()}")


def extract(archive: bytes, dest: Path, version: str, pin: Path) -> None:
    """Only accept regular files with portable path components in a fresh directory."""
    seen = set()
    total = 0
    with zipfile.ZipFile(io.BytesIO(archive)) as z:
        if len(z.filelist) > 256:
            raise ValueError("Too many files in Migi kit")
        for entry in z.infolist():
            parts = entry.filename.split("/")
            key = entry.filename.casefold()
            total += entry.file_size
            if (entry.orig_filename != entry.filename or key in seen or len(parts) < 2
                    or parts[0] not in ("migi", ".agents") or total > MAX_BYTES
                    or entry.compress_type != zipfile.ZIP_STORED
                    or not stat.S_ISREG(entry.external_attr >> 16)
                    or any(not re.fullmatch(r"[a-zA-Z0-9._-]{1,120}", part) or part.endswith(".")
                           or re.fullmatch(r"(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9])(\..*)?", part)
                           for part in parts)):
                raise ValueError("Unsafe or unsupported file in Migi kit")
            seen.add(key)
            path = dest.joinpath(*parts)
            path.parent.mkdir(parents=True, exist_ok=True)
            with path.open("xb") as output:
                output.write(z.read(entry))
    key = plugin.read_key(dest / "migi" / plugin.PIN)
    if plugin.version(dest) != version or key is None or key != plugin.read_key(pin):
        raise ValueError("Migi kit version or signing key mismatch")
    if not (dest / "migi/scripts/migi").is_file() or not (dest / plugin.CATALOG).is_file():
        raise ValueError("Incomplete Migi kit")


def publish(root: Path, config: str | None) -> None:
    if not (root / "integrations/codex/plugin/.codex-plugin/plugin.json").is_file():
        raise ValueError("Publish from the Migi checkout root or use --source PATH")
    if not KEY.is_file() or KEY.is_symlink() or not plugin.PUBLIC_KEY.is_file():
        raise ValueError("Missing signing key. Run migi plugin init-key once on the publisher.")
    if os.name == "posix" and (KEY.stat().st_uid != os.getuid() or KEY.stat().st_mode & 0o077):
        raise ValueError("Signing key must be owner-only")
    with tempfile.TemporaryDirectory() as work:
        kit = Path(work) / "kit"
        # The checkout's current packer owns the list of files in the new version.
        subprocess.run([sys.executable, str(root / "scripts/migi"), "pack", str(kit)], check=True)
        version = plugin.version(kit)
        archive = bundle(kit)
        extract(archive, Path(work) / "check", version, plugin.PUBLIC_KEY)
    meta = {"version": version, "size": len(archive), "sha256": hashlib.sha256(archive).hexdigest()}
    meta["signature"] = crypto("sign", plugin.PUBLIC_KEY, str(KEY), signed(meta))
    check_manifest(meta, plugin.PUBLIC_KEY)
    client, _ = resolve_publisher_client(config)
    client.timeout = 30
    headers = {"Content-Type": "application/zip", "Content-Length": str(len(archive)),
               "X-Migi-Plugin-Version": version, "X-Migi-Plugin-Signature": meta["signature"]}
    with client.open("POST", ROUTE, headers=headers, body=archive) as response:
        if response.status not in (200, 201):
            raise RuntimeError(f"Migi plugin publication failed (HTTP {response.status})")
        if json.loads(read_bounded(response, 4096)) != meta:
            raise RuntimeError("Published plugin metadata mismatch")
    print(f"Migi plugin {version} published, {len(archive)} bytes, SHA-256 {meta['sha256']}")


def newer(candidate: str, current: str) -> bool:
    return tuple(map(int, candidate.split("."))) > tuple(map(int, current.split(".")))


def latest(timeout: float = 4) -> tuple:
    pin = plugin.MARKET / "migi" / plugin.PIN
    if plugin.read_key(pin) is None:
        raise ValueError("No trusted plugin signing key. Run migi plugin setup.")
    client = resolve_agent_client(config=str(credentials()))
    client.timeout = timeout
    with client.open("GET", ROUTE + "/latest") as response:
        if response.status != 200:
            raise RuntimeError(f"Plugin channel unavailable (HTTP {response.status})")
        meta = json.loads(read_bounded(response, 4096))
    check_manifest(meta, pin)
    return client, meta


def status(offline: bool) -> None:
    current = plugin.version(plugin.MARKET)
    print("Installed version:", current or "none")
    print("Rollback version:", plugin.version(plugin.previous()) or "none")
    if not offline and current and credentials().is_file():
        try:
            _, meta = latest()
            suffix = " (run migi update)" if newer(meta["version"], current) else ""
            print("Latest signed version:", meta["version"] + suffix)
        except (ValueError, RuntimeError, OSError, subprocess.SubprocessError, http.client.HTTPException) as exc:
            print("Version check failed:", exc)


def notice() -> dict:
    """Best-effort SessionStart hook. Never download the archive or delay other installs."""
    cache = plugin.MARKET.parent / "plugin-notice.json"
    try:
        if not credentials().is_file() or not (plugin.MARKET / "migi" / plugin.PIN).is_file():
            return {}
        with plugin.install_lock():
            # Claim today's check before making the request. Multiple sessions can start together.
            if cache.exists() and 0 <= time.time() - cache.stat().st_mtime < 86400:
                return {}
            try:
                previous = json.loads(cache.read_text(encoding="utf-8"))
            except (FileNotFoundError, ValueError):
                previous = None
            plugin.atomic_write(cache, json.dumps(previous).encode())
        _, meta = latest(timeout=2)
        version = meta["version"]
        current = plugin.version(plugin.MARKET)
        if current and newer(version, current) and previous != version:
            plugin.atomic_write(cache, json.dumps(version).encode())
            return {"systemMessage": f"Доступна Migi {version}. Для установки выполни migi update."}
    except (ValueError, RuntimeError, OSError, subprocess.SubprocessError, http.client.HTTPException):
        pass  # The interactive status command exposes errors. This hook must stay quiet.
    return {}


def update() -> None:
    plugin.check_owner(plugin.read_config())
    current = plugin.version(plugin.MARKET)
    if not current:
        raise ValueError("Install a trusted Migi kit before updating")
    client, meta = latest()
    version = meta["version"]
    if not newer(version, current):
        print(f"Migi {current} is up to date.")
        return
    client.timeout = 30
    with client.open("GET", ROUTE + "/archive/" + meta["sha256"]) as response:
        if response.status != 200:
            raise RuntimeError(f"Plugin download failed (HTTP {response.status}). Retry migi update.")
        archive = read_bounded(response, meta["size"])
    if len(archive) != meta["size"] or hashlib.sha256(archive).hexdigest() != meta["sha256"]:
        raise ValueError("Migi plugin content does not match the signed manifest")
    with tempfile.TemporaryDirectory() as work:
        kit = Path(work)
        extract(archive, kit, version, plugin.MARKET / "migi" / plugin.PIN)
        subprocess.run([sys.executable, str(kit / "migi/scripts/migi"), "install"],
                       env=dict(os.environ, MIGI_UPDATE_FROM=current), check=True)
    if plugin.version(plugin.MARKET) != version:
        raise RuntimeError("Installed Migi version differs from the signed manifest")
    print(f"Migi updated from {current} to {version}. Undo with migi rollback.")
