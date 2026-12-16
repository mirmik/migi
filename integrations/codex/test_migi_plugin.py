import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import wave

import migi_codex_hook as hook
import migi_install as plugin
from plugin.hooks import migi_events as events


ROOT = Path(__file__).resolve().parents[2]
DONE = {"hook_event_name": "Stop", "session_id": "thread1", "turn_id": "turn1",
        "cwd": "/tmp/migi", "last_assistant_message": "**Готово**"}
ASK = {"hook_event_name": "PreToolUse", "tool_name": "request_user_input_async",
       "tool_input": {"questions": [{"title": "Какой вариант?"}]}}


class EventTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.directory = Path(temp.name)
        self.enter_patch(mock.patch.object(events, "SETTINGS", self.directory / "events.json"))
        self.enter_patch(mock.patch.dict(os.environ, {"MIGI_AGENT_CONFIG": str(self.directory / "agent.json")}))
        self.bell = self.enter_patch(mock.patch.object(events, "play_bell"))
        self.config = self.enter_patch(mock.patch.object(hook, "load_config"))
        self.message = self.enter_patch(mock.patch.object(hook, "send_agent_message"))
        self.alert = self.enter_patch(mock.patch.object(hook, "send_notification"))
        self.log = self.enter_patch(mock.patch.object(hook, "record_failure"))

    def enter_patch(self, patch):
        value = patch.start()
        self.addCleanup(patch.stop)
        return value

    def test_defaults_are_silent_and_remote_needs_credentials(self):
        events.dispatch(DONE)
        self.config.assert_not_called()
        self.bell.assert_not_called()
        events.credentials().touch()
        events.dispatch(DONE)
        self.message.assert_called_once()
        message = self.message.call_args.args[1]
        self.assertEqual((message.thread_id, message.turn_id, message.body),
                         ("thread1", "turn1", "**Готово**"))
        self.alert.assert_not_called()

    def test_selection_is_local_and_keeps_mute(self):
        events.set_mode("notify", "off")
        for mode, done, ask in [("attention", 0, 1), ("done", 1, 0), ("off", 0, 0), ("on", 1, 1)]:
            events.set_mode("bell", mode)
            self.bell.reset_mock()
            events.dispatch(DONE)
            self.assertEqual(self.bell.call_count, done)
            events.dispatch(ASK)
            self.assertEqual(self.bell.call_count, done + ask)
            self.assertEqual(events.settings()["notify"], "off")
        self.config.assert_not_called()

    def test_no_sound_for_unrelated_tools_subagents_or_auto_review(self):
        events.set_mode("bell", "on")
        events.set_mode("notify", "on")
        events.dispatch(dict(DONE, agent_id="child"))
        events.dispatch(dict(ASK, tool_name="something_else"))
        with mock.patch.object(hook, "waiting_for_approval", return_value=False) as wait:
            events.dispatch({"hook_event_name": "PermissionRequest"})
            wait.assert_called_once()
        self.bell.assert_not_called()
        self.config.assert_not_called()

    def test_approval_is_checked_once_for_both_channels(self):
        events.set_mode("bell", "on")
        events.set_mode("notify", "on")
        with mock.patch.object(hook, "waiting_for_approval", return_value=True) as wait:
            events.dispatch({"hook_event_name": "PermissionRequest"})
            wait.assert_called_once()
        self.bell.assert_called_once()
        self.alert.assert_called_once()
        self.message.assert_not_called()

    def test_audio_failure_leaves_remote_working(self):
        events.set_mode("bell", "on")
        events.set_mode("notify", "on")
        self.bell.side_effect = RuntimeError("no sound card")
        events.dispatch(ASK)
        self.assertEqual(self.alert.call_args.args[1].body, "Какой вариант?")
        self.log.assert_called_once()

    def test_unreachable_server_leaves_sound_working_and_never_blocks(self):
        events.set_mode("bell", "on")
        events.set_mode("notify", "on")
        self.message.side_effect = OSError("private server detail")
        with mock.patch.object(hook, "read_hook_payload", return_value=DONE), mock.patch("builtins.print") as output:
            self.assertEqual(events.main(), 0)
        output.assert_called_once_with("{}")
        self.bell.assert_called_once()
        self.assertNotIn("private server detail", str(self.log.call_args))


class LauncherTests(unittest.TestCase):
    def test_windows_uses_npm_cmd_in_first_path_directory(self):
        with tempfile.TemporaryDirectory() as work:
            npm, native = Path(work) / "npm dir", Path(work) / "native"
            npm.mkdir()
            native.mkdir()
            for name in ("codex", "codex.ps1", "codex.cmd", "node"):
                (npm / name).touch()
            (native / "codex.exe").touch()
            (native / "node.exe").touch()
            with mock.patch.object(plugin.sys, "platform", "win32"), \
                    mock.patch.object(os, "get_exec_path", return_value=[f'"{npm}"', str(native)]), \
                    mock.patch.object(plugin.subprocess, "run") as run:
                plugin.codex("add", plugin.PLUGIN_ID)
                run.assert_called_once_with([str(npm / "codex.cmd"), "plugin", "add", plugin.PLUGIN_ID],
                                            cwd=plugin.MARKET.parent, check=True)
                self.assertEqual(plugin.find_cli("node"), str(native / "node.exe"))
                (npm / "codex.exe").touch()
                self.assertEqual(plugin.find_cli("codex"), str(npm / "codex.exe"))

    def test_windows_refuses_extensionless_and_powershell_launchers(self):
        with tempfile.TemporaryDirectory() as work, mock.patch.object(plugin.sys, "platform", "win32"), \
                mock.patch.object(os, "get_exec_path", return_value=[work]), \
                mock.patch.object(plugin.subprocess, "run") as run:
            (Path(work) / "codex").touch()
            (Path(work) / "codex.ps1").touch()
            with self.assertRaisesRegex(RuntimeError, "Codex CLI"):
                plugin.codex("add", plugin.PLUGIN_ID)
            run.assert_not_called()
            (Path(work) / "codex.bat").touch()
            run.side_effect = OSError("bad executable")
            with self.assertRaisesRegex(RuntimeError, r"codex\.bat.*bad executable"):
                plugin.codex("add", plugin.PLUGIN_ID)

    def test_posix_keeps_extensionless_commands(self):
        with mock.patch.object(plugin.sys, "platform", "linux"), \
                mock.patch.object(plugin.shutil, "which", return_value="/usr/bin/codex") as which:
            self.assertEqual(plugin.find_cli("codex"), "/usr/bin/codex")
            which.assert_called_once_with("codex")


class InstallerTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.home = Path(temp.name) / "Test Home"
        self.codex = self.home / ".codex"
        self.codex.mkdir(parents=True)
        for key, value in {"HOME": self.home, "CODEX_HOME": self.codex,
                           "MARKET": self.home / ".local/share/migi/codex-marketplace",
                           "ENTRY": self.home / ".local/bin/migi"}.items():
            patch = mock.patch.object(plugin, key, value)
            patch.start()
            self.addCleanup(patch.stop)
        patch = mock.patch.object(plugin, "codex")
        self.cli = patch.start()
        self.addCleanup(patch.stop)

    def test_pack_reinstall_and_no_machine_data(self):
        plugin.install(ROOT, migrate=False)
        plugin.install(plugin.MARKET / "migi", migrate=False)
        self.assertEqual(self.cli.call_count, 4)
        other = self.home / "portable"
        plugin.pack(plugin.MARKET / "migi", other)
        package = other / "migi"
        self.assertEqual(len(list(package.glob("skills/*/SKILL.md"))), 4)
        self.assertFalse(any(p.name in ("agent.json", "publisher.json", "__pycache__", "events.json")
                             for p in package.rglob("*")))
        self.assertNotIn(str(self.home), (package / "notebook.json").read_text())
        hooks = json.loads((package / "hooks/hooks.json").read_text())["hooks"]
        self.assertEqual(set(hooks), {"SessionStart", "PreToolUse", "Stop", "PermissionRequest"})
        for event, groups in hooks.items():
            task = groups[0]["hooks"][0]
            self.assertTrue(task["async"])
            command = "plugin notice" if event == "SessionStart" else "migi_events.py"
            for name in ("command", "commandWindows"):
                self.assertIn(command, task[name])
        with wave.open(str(package / "assets/bell.wav"), "rb") as sound:
            self.assertTrue(0 < sound.getnframes() < sound.getframerate())

    def test_migration_preserves_unrelated_actions_and_backups(self):
        toml = self.codex / "config.toml"
        toml.write_text('notify = ["/test/migi-codex-hook"]\n[features]\nhooks = true\n')
        path = self.codex / "hooks.json"
        old = {"type": "command", "command": "~/.local/libexec/migi/migi-codex-hook"}
        other = {"type": "command", "command": "custom"}
        path.write_text(json.dumps({"hooks": {"Stop": [{"hooks": [old, other]}]}}))
        with self.assertRaisesRegex(ValueError, "migrate"):
            plugin.install(ROOT, migrate=False)
        self.cli.assert_not_called()
        plugin.install(ROOT, migrate=True)
        self.assertEqual(plugin.read_config(), {"features": {"hooks": True}})
        self.assertEqual(json.loads(path.read_text())["hooks"]["Stop"][0]["hooks"], [other])
        backup, = self.codex.glob("migi-backup-*")
        self.assertIn("notify", (backup / "config.toml").read_text())
        self.assertIn("migi-codex-hook", (backup / "hooks.json").read_text())
        plugin.install(ROOT, migrate=True)
        self.assertEqual(len(list(self.codex.glob("migi-backup-*"))), 1)

    def test_unrecognized_launchers_and_configuration_are_preserved(self):
        file = self.codex / "config.toml"
        file.write_text('notify = ["custom-notifier"]\n')
        plugin.ENTRY.parent.mkdir(parents=True)
        plugin.ENTRY.write_text("custom")
        with self.assertRaisesRegex(ValueError, "another program"):
            plugin.install(ROOT, migrate=True)
        self.assertEqual(plugin.ENTRY.read_text(), "custom")
        self.assertEqual(file.read_text(), 'notify = ["custom-notifier"]\n')
        self.cli.assert_not_called()


if __name__ == "__main__":
    unittest.main()
