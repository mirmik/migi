# Signed releases of Migi for Codex

The publisher builds a single portable ZIP for Linux and Windows.
Python runs the installer and CLI. Node.js supplies Ed25519 signing and
verification. The package includes the Python clients, hooks, audio,
skills and notebook MCP template. Each machine supplies its own runtimes,
Codex CLI and Migi credentials. See the [client guide](../integrations/codex/plugin/README.md).

## Set up the publisher and server once

1. Run `./scripts/migi plugin init-key` in the checkout on the trusted
   publishing machine. The private key is
   `~/.local/share/migi-plugin-signing/ed25519.pem`. Keep it owner-only
   and back it up separately. The public key is
   `~/.config/migi/plugin-signing.pub` (respects `XDG_CONFIG_HOME`).
   Generation refuses to overwrite either file.
2. Copy only the public key to the server. With the user unit, a drop-in
   at `~/.config/systemd/user/migi.service.d/plugin-updates.conf` can contain

   ```ini
   [Service]
   Environment=MIGI_PLUGIN_PUBLIC_KEY=%h/.config/migi/plugin-signing.pub
   InaccessiblePaths=-%h/.local/share/migi-plugin-signing
   ```

   Run `systemctl --user daemon-reload` and `systemctl --user restart migi.service`.
   The equivalent server flag is `-plugin-public-key PATH`. The channel is
   disabled by default and requires the authenticated agent TLS listener.

## Enroll a client

Starting with 0.2.2, run `./scripts/migi install` from a checkout on Linux
or `python scripts/migi install` on Windows. On first install without a
bundled key the installer uses the agent's `agent.json` (or
`MIGI_AGENT_CONFIG`) to fetch the publisher's public key from the configured
server. This trusts that server to identify the publisher at enrollment.
The client requires the pinned TLS certificate and agent authentication.
There is no unauthenticated loopback fallback.

The client stores the key in
`~/.local/share/migi/codex-marketplace/migi/plugin-signing.pub`.
If enrollment fails, local installation still works. Configure the agent or
restore connectivity and run `migi plugin setup`. For an unpinned 0.2.0 or
0.2.1 installation, run `python scripts/migi plugin setup` from a current
checkout (use `python3` on Linux) and then use the installed `migi update`.
Version 0.1.0 requires a one-time reinstall.

Setup, reinstalls and normal updates preserve an existing key. Status and
background checks never enroll a client. Even if the server changes,
replacing a pinned key requires a separate trusted migration.

For offline installation, build `./scripts/migi pack build/migi-kit.zip`
on the publisher. Distribute this ZIP through a trusted channel and
check its SHA-256 against the publisher's output. Extract into a fresh
directory, including hidden files. Run `python3 migi/scripts/migi install`
on Linux or `python migi/scripts/migi install` on Windows. The installer
uses the included public key without contacting the server.

## Publish from the checkout

Bump the three-part version in
`integrations/codex/plugin/.codex-plugin/plugin.json`, run the plugin tests,
then publish with the existing Migi publisher profile.

```sh
python3 -m unittest discover -s integrations/codex
node --test integrations/codex/test_wait_for_approval.cjs
./scripts/migi plugin publish --config ~/.config/migi/publisher.json
```

The installed CLI also accepts `migi plugin publish --source PATH`. Without
`--source`, run it in the checkout root. Without `--config` the publisher
uses `MIGI_PUBLISHER_CONFIG`, then the standard publisher profile. The
agent and publisher profiles keep their original endpoint paths. Plugin
operations use the same host, TLS certificate pin and respective tokens.

The server accepts a byte-identical retry. A changed artifact needs a
higher version. `migi pack PATH.zip` from the same checkout on the publisher
reproduces the ZIP for offline use. The release channel emits no Android
notifications and leaves the APK catalog and shared files alone.

## Update a machine

Run `migi status`, then `migi update`. The optional SessionStart hook
only requests signed metadata. Check `migi status --offline` for the
previous version. Use `migi rollback` to swap locally with that version.
Start a fresh Codex session and review the hooks after changing versions.
The installer uses the Codex CLI and leaves trust decisions to the user.

## Protocol and storage

* Authenticated agents request `GET /v1/plugins/migi/public-key` for the
  running server's Ed25519 public key in SubjectPublicKeyInfo PEM format.
  The key is available even before publication of the first release.
* The publisher posts an `application/zip` body to `/v1/plugins/migi`
  with `X-Migi-Plugin-Version` and `X-Migi-Plugin-Signature`.
* Agents request `GET /v1/plugins/migi/latest` for JSON containing
  `version`, `size`, `sha256` and `signature`. Ed25519 signs
  `migi-codex-plugin-v1\n{version}\n{size}\n{sha256}\n` as ASCII with
  decimal size and lowercase hexadecimal SHA-256. Signatures use standard
  padded Base64.
* `GET /v1/plugins/migi/archive/{sha256}` returns the matching ZIP.
  Retry `migi update` if another release replaced it between requests.
  The client checks size, digest, filenames, embedded version and pinned
  key before running the installer. Archives are limited to 2 MiB.
* The server keeps the latest release in `<artifact-dir>/plugins/migi.json`,
  replaces it atomically, and verifies it on startup. A corrupt file or
  wrong public key prevents startup. Restore the matching public key and
  valid file or disable the channel before restarting. No SQLite migration
  is involved. The previous client kit stays under
  `~/.local/share/migi/codex-previous` on each machine.
