from contextlib import redirect_stdout
import hashlib
import io
import json
import os
from pathlib import Path
import stat
import sys
import tempfile
import unittest
from unittest import mock
import zipfile

import migi_install as plugin

ROOT = Path(__file__).resolve().parents[2]
with mock.patch.object(sys, "path", [str(ROOT / "skills/migi-file-exchange/scripts"),
                                    str(ROOT / "integrations/codex/plugin/hooks"), *sys.path]):
    import migi_update as updates


def response(data):
    stream = io.BytesIO(data)
    stream.status = 200
    return stream


class UpdateTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        home = self.home = Path(temp.name) / "Test Machine"
        for name, value in {"HOME": home, "CODEX_HOME": home / ".codex",
                            "MARKET": home / ".local/share/migi/codex-marketplace",
                            "ENTRY": home / ".local/bin/migi",
                            "PUBLIC_KEY": home / ".config/migi/plugin-signing.pub"}.items():
            self.patched(mock.patch.object(plugin, name, value))
        self.patched(mock.patch.object(updates, "KEY", home / "publisher/ed25519.pem"))
        self.patched(mock.patch.dict(os.environ, {"MIGI_AGENT_CONFIG": str(home / "agent.json")}))
        self.cli = self.patched(mock.patch.object(plugin, "codex"))
        self.patched(redirect_stdout(io.StringIO()))
        updates.init_key()
        self.kit = home / "kit"
        plugin.pack(ROOT, self.kit)
        self.archive = updates.bundle(self.kit)
        self.version = plugin.version(self.kit)
        self.meta = {"version": self.version, "size": len(self.archive),
                     "sha256": hashlib.sha256(self.archive).hexdigest()}
        self.meta["signature"] = updates.crypto("sign", plugin.PUBLIC_KEY, str(updates.KEY),
                                                updates.signed(self.meta))

    def patched(self, context):
        result = context.__enter__()
        self.addCleanup(context.__exit__, None, None, None)
        return result

    def install_as(self, version):
        file = self.kit / "migi/.codex-plugin/plugin.json"
        data = json.loads(file.read_text())
        data["version"] = version
        file.write_text(json.dumps(data))
        plugin.install(self.kit / "migi", migrate=False)

    def test_signed_reproducible_public_kit(self):
        updates.check_manifest(self.meta, plugin.PUBLIC_KEY)
        with self.assertRaisesRegex(RuntimeError, "overwrite"):
            updates.init_key()
        self.assertNotIn(updates.KEY.read_bytes(), self.archive)
        self.assertIn(plugin.PUBLIC_KEY.read_bytes(), self.archive)
        copy = self.home / "other"
        updates.extract(self.archive, copy, self.version, plugin.PUBLIC_KEY)
        self.assertEqual(self.archive, updates.bundle(copy))
        self.assertTrue(updates.newer("1.11.0", "1.9.9"))
        self.assertFalse(updates.newer("1.0.0", "1.0.0"))

    def test_metadata_tampering_and_wrong_signing_key(self):
        for changed in [dict(version="1.2.3"), dict(size=1), dict(sha256="0" * 64)]:
            with self.assertRaisesRegex(RuntimeError, "verification failed"):
                updates.check_manifest({**self.meta, **changed}, plugin.PUBLIC_KEY)
        for changed in [dict(version="01.1.1"), dict(size=True), dict(signature="bogus"), dict(url="bad")]:
            with self.assertRaises(ValueError):
                updates.check_manifest({**self.meta, **changed}, plugin.PUBLIC_KEY)
        other = self.home / "other.pub"
        updates.crypto("create", other, str(self.home / "other.pem"))
        with self.assertRaisesRegex(RuntimeError, "does not match"):
            updates.crypto("sign", other, str(updates.KEY), b"message")
        with self.assertRaisesRegex(ValueError, "mismatch"):
            updates.extract(self.archive, self.home / "bad", self.version, other)

    def test_archive_rejects_nonportable_paths_and_links(self):
        for i, name in enumerate(["migi/../outside", "migi/C:bad", "migi/NUL.py", "/root", "migi/LINK",
                                  "migi/dir.", "migi/abc", "migi/a\\b"]):
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w") as archive:
                for path in ["migi/ABC", name]:
                    info = zipfile.ZipInfo(path)
                    info.external_attr = (stat.S_IFLNK if path.endswith("LINK") else stat.S_IFREG) << 16
                    archive.writestr(info, b"data")
            with self.assertRaisesRegex(ValueError, "Unsafe"):
                updates.extract(buf.getvalue(), self.home / str(i), self.version, plugin.PUBLIC_KEY)
        self.assertFalse((self.home / "0/outside").exists())

    def test_update_verifies_body_and_skips_download_when_current(self):
        self.install_as("0.0.1")
        client = mock.Mock()
        client.open.side_effect = [response(json.dumps(self.meta).encode()), response(self.archive[:-1] + b"!")]
        with mock.patch.object(updates, "resolve_agent_client", return_value=client):
            with self.assertRaisesRegex(ValueError, "signed manifest"):
                updates.update()
        self.assertEqual(plugin.version(plugin.MARKET), "0.0.1")
        self.install_as(self.version)
        with mock.patch.object(updates, "latest", return_value=(client, self.meta)):
            updates.update()
        self.assertEqual(client.open.call_count, 2)

    def test_rollback_switches_both_ways_and_recovers_on_failure(self):
        self.install_as("0.0.1")
        self.install_as("0.0.2")
        failed = [None, RuntimeError("registration failed")]
        self.cli.side_effect = failed
        with self.assertRaisesRegex(RuntimeError, "registration"):
            plugin.rollback()
        self.assertEqual(plugin.version(plugin.MARKET), "0.0.2")
        self.assertEqual(plugin.version(plugin.previous()), "0.0.1")
        self.cli.side_effect = None
        plugin.rollback()
        self.assertEqual(plugin.version(plugin.MARKET), "0.0.1")
        plugin.rollback()
        self.assertEqual(plugin.version(plugin.MARKET), "0.0.2")
        self.install_as("0.0.3")
        self.assertEqual(plugin.version(plugin.previous()), "0.0.2")
        with mock.patch.dict(os.environ, {"MIGI_UPDATE_FROM": "0.0.1"}):
            with self.assertRaisesRegex(ValueError, "changed"):
                self.install_as("0.0.4")
        self.assertEqual(plugin.version(plugin.MARKET), "0.0.3")

    def test_install_will_not_change_pinned_key(self):
        self.install_as("0.0.1")
        key = self.kit / "migi" / plugin.PIN
        key.unlink()
        updates.crypto("create", key, str(self.home / "other.pem"))
        with self.assertRaisesRegex(ValueError, "trusted"):
            self.install_as("0.0.2")
        self.assertEqual(plugin.version(plugin.MARKET), "0.0.1")

    def test_notice_is_quiet_offline_and_once_per_release(self):
        self.install_as("0.0.1")
        cache = plugin.MARKET.parent / "plugin-notice.json"
        with mock.patch.object(updates, "latest", return_value=(None, self.meta)) as latest:
            self.assertEqual(updates.notice(), {})
            latest.assert_not_called()
            updates.credentials().touch()
            self.assertIn("migi update", updates.notice()["systemMessage"])
            self.assertEqual(updates.notice(), {})
            latest.assert_called_once_with(timeout=2)
            os.utime(cache, (1, 1))
            self.assertEqual(updates.notice(), {})
            self.assertEqual(latest.call_count, 2)
            os.utime(cache, (1, 1))
            latest.side_effect = RuntimeError("no connection")
            self.assertEqual(updates.notice(), {})
            self.assertEqual(latest.call_count, 3)

    def test_signed_metadata_only_on_status_and_no_implicit_update(self):
        self.install_as("0.0.1")
        updates.credentials().touch()
        with mock.patch.object(updates, "latest", return_value=(None, self.meta)) as latest:
            updates.status(True)
            latest.assert_not_called()
            with redirect_stdout(io.StringIO()) as output:
                updates.status(False)
            self.assertIn("migi update", output.getvalue())
            self.assertEqual(plugin.version(plugin.MARKET), "0.0.1")
            latest.assert_called_once()

    def test_offline_zip_matches_publication(self):
        path = self.home / "kit.zip"
        updates.pack_zip(ROOT, path)
        self.assertEqual(path.read_bytes(), self.archive)
        with self.assertRaises(FileExistsError):
            updates.pack_zip(ROOT, path)

    def test_setup_legacy_install_then_reinstall_from_checkout_offline(self):
        public = plugin.PUBLIC_KEY.read_bytes()
        plugin.PUBLIC_KEY.unlink()
        (self.kit / "migi" / plugin.PIN).unlink()
        self.install_as("0.2.1")
        pin = plugin.MARKET / "migi" / plugin.PIN
        self.assertFalse(pin.exists())
        updates.credentials().touch()
        with mock.patch.object(updates, "resolve_agent_client") as resolve:
            with redirect_stdout(io.StringIO()) as output:
                updates.status(False)
            self.assertIn("migi plugin setup", output.getvalue())
            self.assertEqual(updates.notice(), {})
            resolve.assert_not_called()
            resolve.return_value.open.return_value = response(public)
            self.cli.reset_mock()
            updates.setup()
            self.cli.assert_not_called()
            self.assertEqual(pin.read_bytes(), public)
            updates.setup()
            plugin.install(ROOT, migrate=False, fetch_key=updates.install_key)
            resolve.assert_called_once_with(config=str(updates.credentials()))
            resolve.return_value.open.assert_called_once_with("GET", "/v1/plugins/migi/public-key")
        self.assertEqual(pin.read_bytes(), public)
        self.assertEqual(plugin.version(plugin.MARKET), self.version)
        plugin.rollback()
        self.assertEqual(plugin.version(plugin.MARKET), "0.2.1")
        self.assertEqual(pin.read_bytes(), public)

    def test_first_checkout_install_pins_once_and_verifies_release(self):
        public = plugin.PUBLIC_KEY.read_bytes()
        plugin.PUBLIC_KEY.unlink()
        updates.credentials().touch()
        client = mock.Mock()
        client.open.side_effect = [response(public.replace(b"\n", b"\r\n")),
                                   response(json.dumps(self.meta).encode())]
        with mock.patch.object(updates, "resolve_agent_client", return_value=client):
            plugin.install(ROOT, migrate=False, fetch_key=updates.install_key)
            self.assertEqual(updates.latest()[1], self.meta)
        self.assertEqual((plugin.MARKET / "migi" / plugin.PIN).read_bytes(), public)
        self.assertFalse(plugin.PUBLIC_KEY.exists())
        self.assertEqual(client.open.call_args_list, [mock.call("GET", updates.ROUTE + "/public-key"),
                                                     mock.call("GET", updates.ROUTE + "/latest")])

    def test_bundled_key_does_not_contact_server(self):
        updates.credentials().touch()
        with mock.patch.object(updates, "resolve_agent_client") as resolve:
            plugin.install(self.kit / "migi", migrate=False, fetch_key=updates.install_key)
            updates.setup()
            resolve.assert_not_called()

    def test_setup_requires_a_managed_install_and_pinned_https_profile(self):
        with self.assertRaisesRegex(ValueError, "Install the Migi plugin"):
            updates.setup()
        plugin.PUBLIC_KEY.unlink()
        pin = plugin.MARKET / "migi" / plugin.PIN
        with mock.patch.object(updates, "resolve_agent_client") as resolve:
            with mock.patch("sys.stderr", new_callable=io.StringIO) as errors:
                plugin.install(ROOT, migrate=False, fetch_key=updates.install_key)
            self.assertIn("migi plugin setup", errors.getvalue())
            with self.assertRaisesRegex(ValueError, "profile"):
                updates.setup()
            resolve.assert_not_called()
        config = updates.credentials()
        config.touch(mode=0o600)
        config.write_text(json.dumps({"endpoint": "http://127.0.0.1:8787/v1/agent-events",
                                      "token": "migi_at_test", "tls_fingerprint": "0"*64}))
        with self.assertRaisesRegex(RuntimeError, "https"):
            updates.setup()
        self.assertFalse(pin.exists())

    def test_setup_rejects_bad_response_and_never_replaces_a_pin(self):
        public = plugin.PUBLIC_KEY.read_bytes()
        plugin.PUBLIC_KEY.unlink()
        plugin.install(ROOT, migrate=False)
        updates.credentials().touch()
        pin = plugin.MARKET / "migi" / plugin.PIN
        denial = response(public)
        denial.status = 403
        client = mock.Mock()
        client.open.side_effect = [denial, response(public + public), response(b"x" * 1025),
                                   response(public.replace(b"PUBLIC", b"PRIVATE")), TimeoutError()]
        with mock.patch.object(updates, "resolve_agent_client", return_value=client):
            for error in (RuntimeError, ValueError, RuntimeError, ValueError, TimeoutError):
                with self.assertRaises(error):
                    updates.setup()
                self.assertFalse(pin.exists())
            pin.write_bytes(b"damaged")
            with self.assertRaisesRegex(ValueError, "Ed25519"):
                updates.setup()
            self.assertEqual(pin.read_bytes(), b"damaged")
        pin.unlink()

        def concurrent_writer():
            pin.write_bytes(b"other")
            return public

        with mock.patch.object(updates, "fetch_key", side_effect=concurrent_writer):
            with self.assertRaises(FileExistsError):
                updates.setup()
        self.assertEqual(pin.read_bytes(), b"other")
