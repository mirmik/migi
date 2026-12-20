# migi

Migi is a small, self-hosted Android companion for agents running on a home
server. Its first job is to keep a direct QUIC connection to the server and
raise an audible Android notification when an agent finishes or needs human
attention.

The name comes from Migi, the alien parasite in Hitoshi Iwaaki's manga
*Parasyte*.

The project deliberately has no FCM or Google Play Services runtime dependency.
On the target Android 16 device it uses a small native client built on Cloudflare
quiche for HTTP/3 over QUIC. The app pins the server's exact certificate, so a
self-signed server identity works without public DNS, a public CA, Google Play
Services, or a bundled Chromium network stack.

## Repository layout

- `android/` — Android application and foreground connection service.
- `server/` — self-hosted Go HTTP/3 event server and local administration UI.
- `integrations/` — lifecycle hooks for agent runtimes such as Codex.
- `docs/` — architecture, wire protocol, and development setup.

## Current status

This is an initial vertical slice. The server persists events and per-device
acknowledgements in SQLite, accepts submissions on a trusted loopback listener,
accepts per-agent bearer-authenticated submissions on an optional HTTPS/TCP
listener, and streams NDJSON events over public HTTP/3. The Android service verifies the
server certificate pin before sending HTTP,
deduplicates events, turns them into system notifications, and acknowledges the
durable cursor. QR-assisted pairing provisions a per-device revocable
credential protected by Android Keystore. Production deployment remains
follow-up work tracked on the `migi` Kanboard project.

A hardened systemd deployment kit is prepared but intentionally not installed;
see [docs/deployment.md](docs/deployment.md) for its validation and future-host
runbook.

The server's loopback-only web panel shows health and delivery state, creates
one-time pairing QR codes, updates a persistent pager line in the Android app,
and revokes paired devices. It is deliberately kept off the public listener;
see [docs/administration.md](docs/administration.md).

Paired phones and local agents also share a bounded temporary file inbox.
Android can upload through the system share sheet and save verified downloads;
agents use the loopback-only `migi-file` command, and the administration panel
can upload, list, and download the same objects. The panel also previews images,
MP4 videos, GLB models and HTML documents. File bodies stay outside the
event journal, while `file.available` events announce committed objects.
For Codex on Linux and Windows, install the [Migi plugin](integrations/codex/plugin/README.md)
with `./scripts/migi install` or `python scripts/migi install`. It includes the
four skills, notebook MCP, report and attention hooks and an optional local bell.
Review the commands in `/hooks` in a fresh session. Use `migi status` to check
an existing machine and `migi bell attention` to ring only for questions and
approval requests. For [signed plugin releases](docs/plugin-updates.md), the
installer gets the publisher key over the configured agent connection.
Use `migi plugin setup` if you configured the agent after installing Migi.
Then use `migi update` and `migi rollback`.
See the plugin guide for migration and offline installation.

For standalone installations, Codex agents can install the repository-owned `migi-file-exchange`,
`migi-android-publisher`, `migi-audio-player`, and `migi-notebook` skills with
`./scripts/install-migi-file-exchange-skill`.
To add just the notebook skill alongside existing installations, run
`./scripts/install-migi-file-exchange-skill migi-notebook`. The installer copies
self-contained directories into `~/.agents/skills` and refuses existing paths.
The [notebook skill](skills/migi-notebook/SKILL.md) teaches agents to recall and
maintain durable facts using MCP or its bundled Python client.

Agent-curated audio is deliberately kept out of that inbox. A separate private
media catalog accepts silent audio and optional playlist-artwork uploads. A
storage-side origin may instead index names and digests under opaque media IDs,
keep filesystem paths in its own private registry, and maintain an outbound
authenticated connection to the Migi server. When a phone requests an indexed
track, the server asks that origin for only the selected object and verifies it
while relaying it directly to the phone with backpressure. Origin content is
never retained on the server; the phone verifies the complete object before
committing its own private cache. The server, curator agent, storage, and phone
may all be different machines. Agents can also persist named playlists of
catalog IDs and requeue them later without rebuilding the manifest. Paired
phones can browse narrow saved-playlist summaries and queue a selection only
for themselves; creating and editing playlists remains agent-owned. Only a
completed one-off queue or an explicit start of a saved playlist publishes a
`media.queue.set` event. Android persists the newest targeted queue, verifies
artwork before displaying it, downloads each track over the pinned HTTP/3
connection, verifies its size and SHA-256 digest, and starts a Media3 session
only after the user taps Play. An opt-in setting can prepare a newer queue
while that session remains active and atomically replace it without
autoplaying from an idle state. The `migi-play` command indexes or uploads
media, searches the catalog, and saves or starts playlists; `migi-origin`
serves indexed objects on demand.
The web panel's **Музыка** section plays the same music catalog and saved
playlists in the browser, with search, an independent queue, seeking and saved
position. Playback starts on user action and does not change the phone's queue.
The web panel also has a **Видео** section with saved video collections, search,
native video controls (including fullscreen and seeking), an episode queue and
position restore. It streams local and origin video without changing the phone
queue. Audio and video keep separate browser state. Playback formats depend on
the browser; the server does not transcode unsupported codecs or containers.

Video uses the same origin/catalog foundation with its own `video.queue.set`
event and Android library. The bundled `migi-video` helper indexes naturally
ordered seasons and saves collections silently. Phones stream videos from a
small buffer with remote seeking, or download individual videos (up to 8 GiB)
for verified offline playback. Both modes remember position and offer fullscreen
and embedded track selection, including Russian subtitles. Open
**Видео** in the bottom navigation; the first tab restores the current player
and episode list, and **Плейлисты** opens the catalog. Keep Migi open while downloading. See
[the video workflow](docs/development.md#index-and-watch-server-side-videos).

The `migi-audio-player` skill adds safe helpers for ordered album directories
and teaches agents to use this transport instead of the shared file inbox.

Remote agent hooks and file clients need no resident client or tunnel. The
administration panel creates their revocable credentials and one-time
connection configuration; see [docs/agent-hooks.md](docs/agent-hooks.md).
Codex `notify` can also archive every final response as Markdown. The browser
panel exposes a response history and renders embedded LaTeX notation with
server-bundled KaTeX while the ordinary event stream sends a bounded preview to
paired phones.

Android Home shows recent final responses from the same archive. Tap a card
or its notification to read the report and switch between Markdown rendering
and source text. Open reports render inline LaTeX (`$...$` or `\(...\)`) and
display math (`$$...$$` or `\[...\]`) locally, including in older reports.
Markdown tables preserve column alignment, inline formatting and formulas.
Swipe wide tables and equations horizontally. Code samples, very large tables
and unsupported expressions stay as text. The phone reuses incoming previews,
requests older entries in pages, and fetches missing full text only when a
report is opened. Paired devices can read the complete shared report history. See the
[device report API](docs/protocol.md#read-agent-reports-on-a-paired-device).
The [automatic report attachments proposal](docs/report-attachments.md)
describes a possible future workflow for local media links.
Use **Слушать** to [listen to an archived answer](docs/report-speech.md)
on Android when the server has local speech synthesis configured. **Радиоверсия**
asks a configured language model to adapt the answer for listening.

See [docs/development.md](docs/development.md) for build commands.

External agents can share durable facts and verified procedures through the
server notebook, with revision checks, search, history, an MCP adapter and a
web editor. See [docs/notebook.md](docs/notebook.md) for setup and the API;
[docs/agent-notebook.md](docs/agent-notebook.md) preserves the original design
starting points.

Structured agent notes with LaTeX formulas can be sent to the phone and Even G2.
See [Reading documents](docs/reading-documents.md) for the API, portable helper,
offline reader and supported markup.
