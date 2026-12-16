# Migi for Codex

Install once per user on Linux or Windows. This bundles the four Migi skills,
the notebook MCP server, completion reports, questions, approval alerts and
the local bell. Each machine keeps its own credentials and sound preferences.

## Install and update

Use the Codex CLI with local marketplace and hook support. Tested with
0.177.4 on Linux and 0.172.0 on Windows. Use Python 3.11+ on PATH
(`python3` on Linux, `python` on Windows). Python 3.10 also works with
`tomli` installed. Signed updates use Node.js on PATH with its built-in
Ed25519 implementation. Linux manual approval alerts also use the `ws`
module and the local Codex app-server daemon hosting the thread.

On Windows, keep a Windows launcher for Codex on PATH, such as
`codex.exe` or npm's `codex.cmd`. Starting with 0.2.3 the installer
skips the extensionless Unix script installed alongside `codex.cmd`.
If 0.2.2 failed to install with `WinError 193`, rerun `migi update`
once the channel offers 0.2.3 or later. The update runs the new installer.

From a checkout, use `./scripts/migi install` on Linux or
`python scripts/migi install` in Windows PowerShell. The installer uses the Codex CLI to register
`migi@migi-local` and copies the runtime under
`~/.local/share/migi/codex-marketplace`. The checkout can then be moved.

To distribute an offline installer, run `./scripts/migi pack /tmp/migi-kit.zip`
on the trusted publisher. A directory destination also works.
Copy the whole kit including hidden directories.
From the unpacked kit, run `python3 migi/scripts/migi install` on Linux
or `python migi/scripts/migi install` on Windows. The installer generates
the MCP configuration for the destination machine. The kit contains no
credentials, settings, log files or machine-specific interpreter paths.

Start a fresh session and **review the four Migi hooks in `/hooks`**.
Codex waits for your trust decision. Inspect the hooks again after updates.
Check `/mcp` for `migi-notebook`. The installer leaves PATH alone. Use
`~/.local/bin/migi` on Linux or `& "$HOME/.local/bin/migi.cmd"` in PowerShell
if this directory is outside PATH.

## Signed updates

With a configured `agent.json`, a first install from a checkout fetches
the publisher's public key over the certificate-pinned HTTPS connection.
A trusted offline kit can include `migi/plugin-signing.pub` instead.
Reinstalling keeps the existing key, including when offline.

* `migi plugin setup` retrieves a missing key after configuring the agent
  or restoring connectivity. It never replaces a pinned key. For an older
  CLI without this command, use `python scripts/migi plugin setup` from
  a current checkout (use `python3` on Linux) and then `migi update`.
  Version 0.1.0 needs a one-time reinstall.
* `migi status` shows installed, previous and latest signed versions.
  Use `migi status --offline` to skip the network request.
* `migi update` checks the signature, downloads a newer ZIP, verifies it
  and asks the local Codex CLI to register the new plugin.
* `migi rollback` switches to the previous local kit without contacting
  Migi. A second rollback swaps the two versions again. Only the last
  installation with a trusted key is kept.

Restart Codex after changing versions and review `/hooks`. Preferences and
credentials stay on the machine. The optional asynchronous SessionStart
hook checks version metadata at most once per day on startup or resume,
using the local agent profile. It shows a reminder once per newer version.
Only `migi update` downloads a release. Disable SessionStart in `/hooks`
to skip background checks. `migi notify` controls report delivery separately.

## Choose where to get alerts

| Command | Effect on this machine |
| --- | --- |
| `migi status` | Show the plugin registration, standalone integrations, credential presence and settings |
| `migi bell test` | Play once without sending anything or changing preferences |
| `migi bell on` | Ring for completion and attention |
| `migi bell attention` | Ring only for questions and approval requests |
| `migi bell done` | Ring only when an agent finishes |
| `migi bell off` | Mute the local bell (default) |
| `migi notify auto` | Send reports and alerts when an agent configuration exists (default) |
| `migi notify off` | Stop sending reports and alerts, keeping local sound and other clients available |
| `migi notify on` | Always attempt delivery and log configuration failures |
| `migi uninstall` | Unregister the plugin and marketplace, keeping the CLI, settings and credentials |

Changes apply to the next event. The preferences file is
`~/.config/migi/events.json`, respecting `XDG_CONFIG_HOME`. Use a separate
private `agent.json` on each machine or select it with `MIGI_AGENT_CONFIG`.
Keep it owner-only (0600 on Linux). The publisher has separate credentials.
Local sound works offline and without a Migi account. Linux tries `pw-play`,
`paplay` and `aplay`. Windows uses Python's built-in `winsound`. See
[the bell credits](assets/CREDITS.md).

The asynchronous Stop hook archives the final Markdown answer. The server
already emits an event for that answer, so the hook sends just one request.
If the answer or turn IDs are missing, the hook sends a simple completion.
PreToolUse handles both sync and async structured questions. PermissionRequest
can precede automatic review. Linux waits up to 30 seconds for
`waitingOnApproval` on the local control socket. Without that connection it
can miss a manual prompt. Windows suppresses both outputs when the session
transcript identifies the turn's reviewer as `auto_review`. Missing reviewer
information leaves alerts enabled. Neither channel makes
approval decisions. Check `~/.local/state/migi/agent-hook.log` for failures.

## Migrate existing machines

Run `migi status` from the checkout first (`python scripts/migi status`).
When the old Migi notifier or command hooks are present, run
`python scripts/migi install --migrate` (use `python3` on Linux).
This backs up the affected Codex files in `$CODEX_HOME/migi-backup-*`
(default `~/.codex`), retires recognized standalone Migi hooks, and
preserves other handlers and trust settings. Keep the backup private.
The installer leaves separate skill directories, custom sound commands
and explicit MCP configuration alone. Check for an existing sound command
before enabling the bell. An explicit `migi-notebook` MCP entry takes
precedence over the bundled one. Uninstalling the plugin leaves the old
hooks retired. Use the backup if you want to restore the previous setup.

## Other clients

Use `migi file`, `migi play`, `migi album`, `migi video`, `migi origin`,
`migi publish` and `migi notebook` with the original client arguments.
For example, `migi file --help` shows file transfer options.
