# Server administration

Migi includes a small server-rendered administration panel in the server
binary. It shows event, device, acknowledgement, pairing and active-stream
state. It can set the persistent pager line displayed by the Android app, send
a real test notification, create short-lived one-time pairing QR codes and
revoke a device.

The panel is split into focused browser sections:

- **Overview** shows service health, delivery counters, pager controls, a test
  notification action and recent agent responses.
- **Responses** lists and renders stored Codex output.
- **Devices** owns pairing invitations, connection state and revocation.
- **Credentials** manages agent and APK publisher identities.
- **Files** owns the shared temporary inbox.
- **Музыка** plays saved playlists and catalog tracks in the browser, with
  search, artwork, a track queue, previous/next, volume and seeking.
- **System** shows listeners, endpoints, certificate identity and uptime.

All sections use relative navigation and form actions so the panel continues to
work when an authenticated reverse proxy publishes it below a path prefix.

The **Agent responses** section lists final messages submitted by Codex
`notify`. Migi stores the original Markdown and renders it on a detail page with
Goldmark and locally bundled KaTeX. Raw HTML is disabled, and the page's Content
Security Policy permits scripts, styles and fonts only from the Migi server.

The **Pager** form accepts up to 512 characters. Updating it creates a durable
`pager.message` event; submitting an empty field clears the line on connected
devices. A disconnected device receives the update through event replay when it
returns.

The **Shared files** section uses the same bounded temporary exchange as Android
and `migi-file`. Browser uploads are size-limited, CSRF-protected, committed
under random storage IDs and announced through `file.available`. The table
shows the source and expiry of every live object and serves downloads with the
stored MIME type, exact length and SHA-256 header. Access inherits the panel's
configured administration-listener security boundary.

In the web inbox, clicking a JPEG, PNG, GIF, WebP, BMP or AVIF thumbnail opens
an image over the file list. Click the image to toggle fit and actual size.
Use **View** beside **Download** for these additional formats.

- MP4 opens in the browser's video player with byte-range seeking. Playback
  depends on browser codec support. The inbox does no transcoding.
- A self-contained GLB 2.0 model opens in a WebGL 2 viewer. Drag to rotate,
  scroll or pinch to zoom, and right-drag or use two fingers to pan. Models
  with external buffers or textures are rejected. The browser loads Three.js
  from Migi only when a model is opened.
- HTML and HTM documents open in a sandboxed frame with an opaque origin.
  Inline JavaScript and styles, embedded WebAssembly modules and embedded
  images work. External resources, network fetches, forms and access to the
  administration page are blocked.

GLB and HTML previews are limited to 100 MiB. **Download** remains available
for all files. Dismiss the viewer with **Close**, Escape or the backdrop.
SVG originals remain download-only. Their thumbnails are raster images.

On Android, **View** downloads and verifies the image before opening it inside
Migi; pinch or double tap to zoom and drag to move. Large images are decoded
at a bounded resolution. Android verifies the advertised size and SHA-256 when
saving a file. Saving supports the server's file sizes, subject to available
device storage. Android uploads and built-in HTML and media viewers accept
files up to 100 MiB.

The web inbox uses a responsive list with the file name, size and actions
kept together. **Details** reveals the MIME type, source, upload time and
expiry without adding wide columns. On narrow screens, the action buttons
sit below the name.

The web list loads JPEG thumbnails up to 320 pixels across as rows approach
the viewport. Click a thumbnail to open the full viewer when available or
enlarge just the thumbnail. Files that cannot be rendered keep a placeholder.
The server handles JPEG, PNG, GIF, WebP and BMP sources up to 16 million
pixels directly, using the first frame of a GIF.

The optional [thumbnail renderer](deployment.md#file-thumbnails) adds the
following previews to the web list.

- Videos show a frame from the beginning. Audio shows a waveform for up
  to the first minute.
- HTML shows the top of the document with scripts and external resources
  blocked. PDF shows the first page. Text and source files show an excerpt.
- GLB, STEP, IGES and STL show a rendered model. Blender files use their
  embedded cover. SVG, AVIF, TIFF, ICO, PSD, TGA and EXR are rasterized.
- Office and OpenDocument files use an embedded cover or text when available.
  Archives show a short list of entries without extracting files to disk.

The server checks expiry before looking up each thumbnail. The image decoder
and optional renderer have separate queues and memory caches, each limited
to 512 entries and 8 MiB. Android currently requests image thumbnails only,
downloads at most two at a time and verifies the digest over pinned QUIC.

The server embeds the Three.js bundle and MIT license. To regenerate them
with npm, run `scripts/build-three-viewer.sh` from the repository root.

Optional Chromium acceptance requires Playwright, its Chromium browser and
FFmpeg with libvpx-vp9. Run
`MIGI_BROWSER_PYTHON=/path/to/python go test ./internal/admin -run TestBrowserImagePreviewSmoke -v`
from `server/`. The test uses an isolated file exchange fixture.

Playback media is intentionally absent from **Shared files**. Agents manage the
separate media store with `migi-play`; silent track and artwork uploads do not
create inbox rows or `file.available` events. Catalog entries may instead be
registered by a storage-side `migi-origin`; it long-polls the authenticated
agent listener and streams one requested object over an outbound connection,
through the server, to the requesting phone. Origin content is not stored on
the server, so it needs neither an inbound route to storage nor a shared mount.
Origin catalog entries and saved playlists are persistent metadata. A saved
playlist pins only directly uploaded media that would otherwise expire.

Open **Музыка** (`/admin/music/`) to listen on the computer. Playback uses the
same catalog and origin connection as Android. Choosing music here does not
publish a phone queue event. The queue and position are saved in this browser;
returning to the page restores them paused. Keep the music tab open while
listening. Browser-supported audio formats play directly, without transcoding;
unavailable sources or unsupported formats show an error and allow retrying a
track. The read-only `/admin/music/api/` routes inherit the admin listener's
access boundary and support byte ranges for seeking, including origin media.

Open **Видео** (`/admin/video/`) for video collections. Native WebM and supported
MP4 audio play directly. Other containers and MP4 audio unsupported by the
browser are automatically prepared as a compatible MP4: H.264 video packets
are copied unchanged, incompatible audio is converted to stereo AAC 192 kbit/s,
existing AAC is copied, and embedded text subtitles are retained. This covers
the Cyberpunk H.264/E-AC-3 MKVs which otherwise played silently in Firefox.
The first play shows preparation progress and waits for the complete MP4;
later plays reuse it under the original catalog ID. This first version does
not start playback while conversion is still running and does not transcode
unsupported video codecs. Originals and Android playback are unchanged.

The private `.browser-compatible` directory inside the media store holds at
most 8 GiB of derived video, keyed by source digest and conversion profile.
Only one preparation process runs at a time, up to four jobs can wait/run,
jobs time out after 30 minutes and are cancelled after 45 seconds without a
status poll. Cache eviction skips files accessed within 30 minutes; a full
leased cache reports a retryable error. Interrupted temporary files are cleaned
on failure or after an hour. `ffmpeg`/`ffprobe` must be on the service PATH.
Preparation POSTs require the video page's CSRF token; status GETs are read-only.
Origin data is relayed through a short-lived random loopback URL with byte-range
support; no raw source movie is retained on the server. Completed output is
checked before an atomic cache commit. Partial files cannot be played.

The in-video **Настройки плеера** gear opens **Скорость**, **Звук** and
**Субтитры**, including in fullscreen. The playback bar also offers Play/Pause,
seeking, volume and fullscreen, with keyboard shortcuts Space/K, arrows, M and F.
It fades during playback and stays visible while settings or keyboard focus are
active. Narrow screens use the same scrollable settings panel.

The **Субтитры** selector offers available languages and
**Выключены**. Russian is preferred initially; language and the off setting
persist across episodes and reloads, independently of the music player.
Text subtitles embedded in server-uploaded MP4/MKV/WebM files are discovered
with `ffprobe` and extracted as WebVTT with `ffmpeg`. Both tools must be on the
server service's `PATH`. Origin videos use their declared separate ASS/SSA,
SRT or WebVTT objects; automatically prepared remote movies can also expose
their retained embedded tracks through the compatible file. Without preparing
a compatible movie, embedded origin tracks need separate origin attachments.
Listing declared sidecars does not download the movie.
Bitmap subtitles and full ASS styling are not supported by this WebVTT path.
Conversion is limited to one process at a time, a 30-second deadline and 4 MiB
of output. Failed subtitles have their own retry button and do not stop video.

The **Звук** selector offers **Автоматически** and individual audio languages
for ordinary MP4/MOV files, including origin files served by an updated
range-capable origin. It remembers the chosen language separately from subtitles
and preserves position and Play/Pause when switching. The server exposes only
the selected audio track in a virtual MP4 view: unused audio track boxes become
same-size `free` boxes, while media samples, file size and sample offsets stay
unchanged. Byte ranges and seeking work without transcoding or making a second
copy of the movie. Header parsing is limited to 8 MiB and 128 top-level boxes;
at most 32 small metadata entries are cached. Prepared MP4s also offer this
selector regardless of the original container. Direct fragmented MP4 is excluded.

Android opens **Настройки плеера** from the gear inside the video controls,
including fullscreen, with speed, **Звуковая дорожка**, **Субтитры** and external
subtitle file import/removal. Supported embedded tracks and attached
subtitles can be selected there; subtitles can also be switched off. Android
uses ExoPlayer track selection and does not require the browser MP4 view.

Both browser players offer **Скорость** from 0.25× to 3×, including 1.25×,
1.5× and 2×. Speed preserves audio pitch and does not change the current
position or Play/Pause. Video and music remember their speeds independently;
the value survives reload, queue navigation, audio-track changes and compatible
video preparation. Android video offers **Скорость** in the same settings gear
and remembers the chosen rate across episodes and app restarts.

## Start it

```bash
./migi-server \
  -listen :8443 \
  -ingest-listen 127.0.0.1:8787 \
  -agent-listen :8790 \
  -admin-listen 127.0.0.1:8788 \
  -public-endpoint https://203.0.113.10:10443 \
  -agent-endpoint https://203.0.113.10:10444 \
  -db ./migi.db \
  -cert /path/to/server.crt \
  -key /path/to/server.key
```

Open `http://127.0.0.1:8788/admin/`. The relevant network values are independent:

| Option | Transport | Purpose |
| --- | --- | --- |
| `-listen` | UDP | Local bind for public HTTP/3/QUIC traffic |
| `-public-endpoint` | HTTPS URL | Default address offered by the pairing form |
| `-ingest-listen` | TCP | Trusted agent event submission |
| `-agent-listen` | TLS/TCP | Authenticated event, file, catalog, saved-playlist, and media-origin access; empty disables it |
| `-agent-endpoint` | HTTPS URL | Default external address offered when creating agent credentials |
| `-admin-listen` | TCP | Local administration panel |
| `-artifact-dir` | filesystem | Immutable APK storage and staging directory |
| `-artifact-max-bytes` | bytes | Maximum accepted APK size |
| `-artifact-total-bytes` | bytes | Stop publication above this committed-storage limit |
| `-apksigner`, `-aapt2` | filesystem | Pinned Android Build Tools; both enable release delivery |
| `-file-dir` | filesystem | Temporary shared-file storage and staging directory |
| `-file-max-bytes` | bytes | Maximum accepted shared file (default 4 GiB) |
| `-file-total-bytes` | bytes | Aggregate shared-file limit, including uploads in progress (default 16 GiB) |
| `-file-ttl` | duration | Retention from upload time before a web-panel override is saved (default 30 days) |
| `-media-dir` | filesystem | Private media catalog, saved-playlist metadata, directly uploaded content, and upload staging directory; origin content is not retained |
| `-media-max-bytes` | bytes | Maximum accepted media object (default 256 MiB; artwork has an additional 8 MiB limit) |
| `-media-total-bytes` | bytes | Aggregate directly uploaded playback-media limit (default 4 GiB) |
| `-media-ttl` | duration | Unreferenced directly uploaded media retention from upload time (default 30 days; saved playlists pin these uploads) |

The **Files** page in the administration panel lets you save a retention
period, such as `168h` for seven days. It takes effect immediately for new
uploads from all clients and persists in the file storage directory across
restarts. Existing uploads keep their original expiration dates.

For example, a router can forward public UDP `10443` to server UDP `8443`; in
that case use `-listen :8443` and
`-public-endpoint https://PUBLIC_IP:10443`. HTTP/3 uses UDP, so the router rule
must not be TCP-only.

The pairing form lets the administrator edit the endpoint for each QR. It must
be a plain `https://host[:port]` URL reachable by the phone over UDP. The
`-public-endpoint` value only pre-fills that field; it may be empty. An empty
`-admin-listen` disables the web panel.

The agent credential form similarly allows its endpoint to be edited for each
new token. The authenticated listener uses the same certificate as HTTP/3 but
ordinary HTTPS over TCP. Forward it as a separate TCP router rule; do not
expose the unauthenticated `-ingest-listen` port. Agent tokens are shown once,
stored only as hashes, and can be revoked independently. See
[`agent-hooks.md`](agent-hooks.md) for the client contract.

Release publishers are a separate credential namespace. A valid publisher
token may upload any valid signed APK; ordinary agent tokens cannot publish
APKs. Every active paired device can resolve and download application releases.
Plain publisher tokens are shown once and should be saved in a mode-0600 file. See
[`development.md`](development.md#publish-the-pilot-apk) for the pinned
publisher client and [`android-app-delivery-test.md`](android-app-delivery-test.md)
for the device acceptance runbook.

## Public endpoint resource limits

The public HTTP/3 listener applies fixed conservative limits before the server
is exposed to untrusted UDP traffic:

| Resource | Limit |
| --- | --- |
| Active QUIC connections | 64 total, 8 per source IP |
| Unvalidated connections | 48, leaving 16 slots for address-validated reconnects |
| Incoming QUIC streams | 16 bidirectional and 8 unidirectional per connection |
| Event streams | 2 concurrent streams per paired device |
| Receive windows | 256 KiB per stream and 1 MiB per connection maximum |
| Handshake / idle | 5 second handshake, 2 minute idle, 30 second keepalive |
| Concurrent public requests | 128, including long-lived event streams |

Normal connection attempts avoid an extra round trip. Handshake validation uses
50/s globally with burst 100 and 5/s per source with burst 10; when either token
bucket is empty, new attempts require QUIC Retry address validation. Validated
attempts can use the reserved connection capacity, so spoofed or unvalidated
floods cannot consume every reconnect slot.
Connection migration stays attached to the admitted QUIC connection and does
not allocate another slot. TLS 0-RTT is disabled because the public API contains
state-changing pairing and acknowledgement requests.

Application endpoints also use global and per-source token buckets:

| Request | Per-source rate / burst | Global rate / burst |
| --- | --- | --- |
| `POST /v1/pair` | 2/s / 4 | 20/s / 40 |
| `GET /healthz` | 5/s / 10 | 50/s / 100 |
| Device authentication attempts | 10/s / 20 | 100/s / 200 |
| Failed device authentication | 2/s / 5 | 20/s / 40 |

Rate-limited requests receive HTTP 429 and `Retry-After: 1`. Source tables are
bounded to 4096 entries to keep address churn from becoming a memory attack.
Per-source and global tokens are reserved together, so traffic rejected for one
source cannot consume capacity available to other sources. Rejection logs have
an independent limit of 5/s globally with burst 20 and 0.2/s per source with
burst 2, preventing denied traffic from becoming an unbounded logging workload.
Pairing secrets and bearer credentials are never included in limit logs.

The authenticated agent HTTPS listener independently permits 32 concurrent
requests. Event submission is limited to 10/s per source with burst 20 and
100/s globally with burst 200. Failed authentication is limited to 2/s per
source with burst 5 and 20/s globally with burst 40. JSON request bodies are
limited to 64 KiB.

Durable event replay is read in pages of 64 events. The broker registers the
live subscription under the same lock as the final short replay query, so a
reconnect neither loads the complete journal into memory nor loses events in
the transition from replay to live delivery.

## Browser access

The panel intentionally has no password login and defaults to loopback. To use
it from browsers on a trusted LAN, set `-admin-listen` to a LAN address reachable
by those clients and open `http://host:port/admin/`. Limit that port to the
trusted network and do not forward it directly from the public internet.

For access from an untrusted network, place the panel behind an authenticated
HTTPS reverse proxy. The panel uses relative asset, form and redirect URLs, so
the proxy can own an external prefix without teaching Migi about it. For an
external `/migi/`, redirect exact `/migi` to `/migi/admin/` and rewrite
`/migi/(.*)` to the upstream `/$1`. Thus the direct `/admin/` panel is available
as `/migi/admin/` through the proxy. Apply the same authentication policy to
both proxy rules. The prefix is routing, not authentication; the upstream TCP
listener must remain unreachable from untrusted networks.

Administrative forms are protected by an in-memory CSRF token. Responses use
`Cache-Control: no-store` and a restrictive Content Security Policy. A pairing
QR embeds a random 256-bit secret and should still be treated as sensitive until
it is consumed or expires.

## Operational log

The server writes structured operational messages to standard error. They cover
listener startup and shutdown, accepted events and acknowledgement cursors,
pairing invitation creation, successful pairing, revocation, rejected device
authentication, and event-stream connection and disconnection. Stream records
include the device ID, remote address, replay cursor, duration and delivery
counts. Pairing secrets, device bearer tokens and QR contents are never logged.

## Shared agent chat

**Чат с агентом** (`/admin/chat/`) selects a paired, non-revoked phone and controls
its active agent conversation. The browser, phone and glasses use the same chat
selection. The screen includes history, streaming text, tool/run status, elapsed
time, approximate context tokens, Stop, manual compaction, New chat and switching
among retained conversations. Compaction preserves the full reading archive.

The panel also edits the **global system prompt**. Saving affects the next accepted
message in any conversation, including existing chats; an in-flight turn is left
unchanged. A reset button restores the built-in prompt. Revisions reject stale
writes from another tab; reload explicitly replaces the editor text. The setting
is stored privately in `~/.local/state/migi-agent/prompt.json` and survives restart.
It replaces the base system instruction; tool definitions remain managed by the
agent service. Unsaved prompt edits stay in the editor until navigation/reload.

The Go admin listener proxies `/migi/chat` and `/migi/prompt` to the configured
loopback agent URL. JSON mutations require the existing admin CSRF token. Device
selection is validated against paired devices; arbitrary owners are not accepted.
The agent listener remains loopback-only and rejects browser Origin headers.
Access inherits the existing administration-listener boundary.

Chat drafts and pending request IDs are kept in browser session storage per tab;
a retry after a lost response reuses the same ID. The page polls while visible.
History is server-owned and unavailable offline. The current model proxy does not
advertise a context window, so token occupancy is approximate and no percentage is
invented. A verified `--context-window` on the agent service enables the indicator.

Optional Chromium acceptance (requires Playwright and its Chromium browser):
`python scripts/test-agent-chat-browser.py --url http://HOST:8788/admin/chat/`.
It reads existing chat history/prompt, then intercepts mutations in a separate
browser page to test controls, lost-response retry, text escaping and prompt
revision conflicts without editing production conversations or settings.

Completed replies to web and Android text messages are automatically sent through
the same pager stream as voice replies. Keeping the chat page open is unnecessary.
If the agent published a reading document during the turn, the final textual
acknowledgement does not cover it on the glasses.
