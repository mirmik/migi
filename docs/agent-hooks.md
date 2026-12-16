# Agent hooks

An agent does not need a resident Migi client or a persistent connection. Its
completion hook reads a small local configuration file and submits one HTTPS
request to Migi's authenticated TCP listener.

## Provision a credential

Start Migi with an authenticated listener, for example `-agent-listen :8790`.
Forward a dedicated public TCP port to it. In the administration panel, enter
the externally reachable `https://host[:port]` endpoint and an agent name, then
create a token. The panel shows a configuration like this exactly once:

```json
{
  "endpoint": "https://203.0.113.10:10444/v1/agent-events",
  "token": "migi_at_<id>_<secret>",
  "tls_fingerprint": "AA:BB:CC:..."
}
```

Store it at `~/.config/migi/agent.json` with mode `0600`. A hook may override
that location with `MIGI_AGENT_CONFIG`. The containing `~/.config/migi`
directory should have mode `0700`.
Only the token hash is retained by Migi. The fingerprint is server-wide and
remains visible in the administration panel; changing the server certificate
requires updating the agent configuration.

## Submit an event

The hook must establish ordinary TLS over TCP, compare the SHA-256 digest of
the presented DER leaf certificate with `tls_fingerprint`, and only then send:

```http
POST /v1/agent-events HTTP/1.1
Authorization: Bearer migi_at_<id>_<secret>
Content-Type: application/json

{
  "kind": "agent.completed",
  "title": "Task completed",
  "body": "The build passed"
}
```

The body deliberately has no `agent` field. Migi derives that identity from
the credential. A successful `201 Created` means that the event has been
persisted and includes the complete stored event in the response.

The integration may be implemented directly in the agent or its hook system;
no Migi-specific daemon is involved. Certificate pinning must not be replaced
with an insecure "skip verification" option. A deployment using a certificate
from a trusted public CA may use normal hostname verification instead of an
explicit fingerprint.

Tokens are independently revocable in the administration panel. Requests are
limited to 64 KiB JSON bodies, 256 Unicode characters in `title`, 8192 in
`body`, and a conservative per-source request rate.

## Exchange files remotely

The same agent configuration authorizes `GET` and `POST` requests under
`/v1/files` on the authenticated HTTPS listener. `migi-file` automatically
loads `MIGI_AGENT_CONFIG` or `~/.config/migi/agent.json` and verifies its
certificate pin before sending the bearer token. On uploads, Migi derives the
source agent name from the credential and ignores caller-supplied identity.

## Queue playback media remotely

The same agent credential also authorizes the private media catalog, saved
playlist, and one-off queue routes. These objects never appear in the
shared-file inbox; indexing, uploading, and saving emit no event. `migi-play`
discovers the same config file and applies the same certificate pin before
sending the bearer token:

```bash
migi-play -name "Quiet morning" -device phone-1 -cover ./cover.jpg \
  play ./one.opus ./two.mp3
```

Only the final validated queue emits `media.queue.set`. JPEG, PNG, and WebP
covers use the same silent private media upload and are verified before display.
The phone persists the queue and requires a user tap before starting an idle
player. If **Hot-swap playlists** is enabled and a playlist is already active,
the phone verifies the new first track, opportunistically prefetches its cover,
and replaces the active queue when ready.

The music filesystem may be on a different machine from both this agent and
the Migi server. On that storage host, the bundled audio skill registers names
and digests and keeps paths in a private local registry:

```bash
scripts/migi-album --config ./origin-agent.json --index-only /srv/music/Album
scripts/migi-origin --config ./origin-agent.json
```

`migi-origin` makes only outbound authenticated requests. When a phone asks for
an opaque media ID, the server asks the credential that registered it for that
one file and relays it without keeping a server copy; another agent cannot see
the path or claim the request.

A curator on another machine can search the catalog, save a reusable playlist,
and start it any number of times:

```bash
scripts/migi-play -config ./curator-agent.json search album artist
scripts/migi-play -config ./curator-agent.json -name "Album" \
  -artwork-id COVER_MEDIA_ID save TRACK_MEDIA_ID...
scripts/migi-play -config ./curator-agent.json playlists
scripts/migi-play -config ./curator-agent.json -device phone-1 start PLAYLIST_ID
```

Saving remains silent. It pins referenced direct uploads past their ordinary
TTL; origin catalog entries already persist without retaining content on the
server. Only `start` creates `media.queue.set`.

## Codex notifications and lifecycle hooks

The Python notifier under `integrations/codex/` uses the standard library. It checks config ownership and permissions, establishes TLS, compares
the leaf-certificate SHA-256 fingerprint before transmitting the bearer token,
and then sends one request. It does not run a daemon or keep a connection open.

The approval check also needs Node.js, the `ws` module (Debian `node-ws`),
and a Codex app-server daemon hosting the thread. Keep the helper next to
the Python script. For a fresh install from the repository root use

```bash
install -d -m 0700 ~/.local/libexec/migi
ln -s "$PWD/integrations/codex/migi_codex_hook.py" \
  ~/.local/libexec/migi/migi-codex-hook
install -m 0600 integrations/codex/hooks.json ~/.codex/hooks.json
```

For existing installations merge the two entries into the existing hooks file.
Add the same executable as the user-level Codex notifier in
`~/.codex/config.toml`:

```toml
notify = ["/home/USER/.local/libexec/migi/migi-codex-hook"]
```

The repository helper applies that top-level setting atomically while
preserving the rest of the file:

```bash
python3 integrations/codex/configure_notify.py
```

Codex passes each completed turn as a JSON argument. The notifier stores
`last-assistant-message` as source Markdown through `/v1/agent-messages`; Migi
keeps the full response separately from the bounded event journal and emits a
short `agent.message` event to connected phones. The browser panel lists the
stored responses under `/admin/messages/` and renders mathematical notation
with locally bundled KaTeX assets.

Both hooks run in the background and send `agent.attention_required`.
`PreToolUse` forwards question text from `request_user_input` and
`request_user_input_async`. Free-form assistant messages are outside this hook.
`PermissionRequest` precedes automatic review. On Windows the hook reads the
matching `turn_context` from `transcript_path` (the latest context if no turn ID
is supplied). It suppresses both the bell and notification for `auto_review`,
including any later escalation to a human within that request. If the context
is unavailable, it keeps alerts enabled.

On Linux, for up to 30 seconds the helper
checks the session via the local Codex control socket using `thread/read`
without turns. Only `waitingOnApproval` triggers delivery. A missing daemon,
a thread hosted elsewhere or a prompt appearing after the timeout can result
in a missed notification. The flag is per thread, so the alert names the
project without attributing the prompt to a specific tool.

 Codex requires review of a new or changed command
hook. Start a new Codex session, open `/hooks`, inspect the command and trust it.
Until that review is completed, Codex deliberately skips the hook. The
user-level `notify` setting does not use the hook trust flow.

For a Migi server on the same machine, the generated client configuration may
use the local endpoint:

```json
{
  "endpoint": "https://127.0.0.1:8790/v1/agent-events",
  "token": "migi_at_<id>_<secret>",
  "tls_fingerprint": "AA:BB:CC:..."
}
```

This keeps the request on loopback while retaining both certificate pinning and
agent authentication. Delivery errors never block or extend an agent turn;
they are recorded without credentials in
`~/.local/state/migi/agent-hook.log` and surfaced as a Codex warning.

On the Migi host, `provision_local.py` can create a credential through the
trusted local administration listener and write the private config without
printing the token:

```bash
python3 integrations/codex/provision_local.py \
  --agent-name codex-aurora \
  --endpoint https://127.0.0.1:8790
```
