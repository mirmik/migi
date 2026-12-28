# Architecture

## Purpose

Migi gives one or more Android devices a direct, self-hosted notification path
to agents running on a home server. The first release reports two event classes:

- an agent completed its work;
- an agent needs human attention.

The design must remain useful for later interactive features without requiring
a transport replacement.

## Decisions

### Direct connection, no push intermediary

The Android application does not use Firebase Cloud Messaging or another hosted
push broker. A user-started foreground service owns a persistent connection to
the home server. The service always has a visible status notification.

This choice accepts two operational costs:

- the user must set battery use to **Unrestricted** on the Samsung device;
- delivery under deep idle must be measured on the real device and is not
  assumed reliable until those tests pass.

### HTTP/3 over QUIC

The application protocol uses HTTP/3 rather than raw QUIC streams. QUIC supplies
TLS 1.3, reliable streams, and connection migration; HTTP/3 supplies standard
routing, headers, status codes, and tooling.

Android uses Cloudflare quiche through a narrow Rust/JNI bridge on the target
Samsung A54 running Android 16. Only an ARM64 native library is packaged; there
is no embedded Chromium/Cronet binary and no Google Play Services dependency.
The JNI call owns the UDP socket, QUIC state, HTTP/3 stream and TLS certificate
check. Kotlin continues to own reconnect policy, durable cursors and Android
notifications.

The server uses Go and `github.com/quic-go/quic-go/http3`. It exposes four
independently configurable listeners:

- public HTTP/3 over UDP for phones;
- TCP HTTP on loopback for trusted local agent submissions;
- TLS/TCP with per-agent bearer credentials for remote submissions;
- TCP HTTP on loopback for the administration UI.

Agents therefore do not need a QUIC implementation. Neither the unauthenticated
bootstrap submission endpoint nor administrative actions are accidentally
exposed to the internet. The administration UI is server-rendered and embedded
in the Go binary, so it adds no Node or browser-framework deployment runtime.

### Streaming model

The phone opens a long-running request:

```text
GET /v1/events
```

The response is newline-delimited JSON for the bootstrap implementation. The
server flushes every event and emits a heartbeat line while idle. Reconnection
uses the last acknowledgement stored for the authenticated device. The server
is the cursor authority; local client state is used only to suppress a possible
duplicate after an acknowledgement is lost.

NDJSON is chosen for inspectability during bootstrap. The framing may later move
to length-prefixed CBOR without changing transport semantics.

### Delivery semantics

The target semantic is at-least-once transport with idempotent handling:

1. The server assigns a monotonically increasing event ID and persists it.
2. At stream open the server reads the durable per-device acknowledgement and
   the latest event ID in one snapshot. It sends all events after the acknowledgement,
   marking those through the snapshot ID with `"replay":true` only on this stream.
3. The phone applies each new ID to local state. Replayed events skip both audio
   cues and system notifications. Events published during catch-up remain live,
   even when included in a subsequent page. A missing replay flag means live.
4. The phone persists and acknowledges the processed cursor.
5. Duplicate IDs are ignored locally and acknowledged again.

The server persists both the event journal and monotonic per-device
acknowledgement cursors in SQLite. Live subscribers are buffered; when a client
falls behind that buffer, its stream is closed so it reconnects and replays from
the server's durable per-device acknowledgement instead of silently losing an
event.

### Pager state

The administration UI owns one server-wide pager string. Updating it atomically
stores the current state and appends a `pager.message` event, so connected
phones see it immediately and disconnected phones receive it through normal
event replay. Android saves the value before advancing its durable event cursor
and displays it on the main screen. An empty value represents a cleared pager.

The pager establishes a stateful server-to-device channel without treating
large media as JSON. Voice messages remain a future protocol; agent-curated
music uses the separate bounded media-object and playback-queue path below.

### Shared file exchange

Migi has a bounded, temporary file exchange rather than a general remote
filesystem. Paired phones upload and download objects over the same pinned,
authenticated HTTP/3 boundary as events. Local agents use matching HTTP routes
on the trusted loopback listener through the `migi-file` command.

File bodies are streamed into a staging directory, hashed, and atomically
renamed. Metadata is stored in a sidecar under the random file ID; the submitted
name is display-only and cannot select a server path. A `file.available` event
is appended only after the object is committed. Files expire after a configured
TTL and both per-object and aggregate byte limits bound disk consumption.

Android's Files tab opens PDFs in a private built-in viewer after verifying the
downloaded length and SHA-256 against inbox metadata (up to 100 MiB). PDF MIME
types are recognized directly; a `.pdf` extension is accepted for missing or
generic binary MIME types. The platform `PdfRenderer` renders one page at a
time off the UI thread, with an 8-million-pixel / 4096-pixel-edge bitmap limit.
Previous/Next controls show the page number; pinch, drag, and double tap control
the view. Rotation preserves the page. Password-protected or invalid PDFs show
an error. The private cache survives recreation and is deleted on close;
abandoned downloads are pruned after 24 hours when another PDF is opened.

The first version is one server-wide inbox. It deliberately does not claim to
deliver an upload into a particular live agent session; session addressing and
agent wake-up are a separate future protocol layer.

### Agent playback media

Music is not stored in the shared inbox and media uploads do not append
`file.available` events. Authenticated agents may upload `audio/*` objects and
optional JPEG, PNG, or WebP playlist artwork to a separate random-ID media
store with independent per-object, aggregate and TTL limits. Those directly
uploaded bodies are staged, hashed and atomically committed just like other
untrusted uploads, but remain invisible to the Files tab.

An optional remote media origin avoids copying a whole album into that store.
The process that can read the music hashes each regular file and registers only
its display metadata, exact size, and digest over the authenticated agent
listener. It keeps the returned opaque ID, canonical path, and filesystem
fingerprint in its own mode-0600 registry. Paths never reach the server, a
curator agent, a phone, or an event.

The origin maintains an outbound authenticated long poll. Each device content
request for an origin-backed ID creates its own fetch job bound to the
credential that registered it. That origin reopens and revalidates its local
file, then uploads exactly the requested object. The server relays the request
body directly to that device with network backpressure while counting bytes and
hashing the stream. It retains no origin content or staging file. The origin's
PUT succeeds only after the complete stream was delivered and matched the
registered length and SHA-256; independently, Android verifies those values
before committing its private cache. A new server-side request therefore needs
the origin to be online, unless the phone already has its own verified copy.
Byte ranges and shared fan-out between concurrent downloads are not implemented.
The storage host, Migi server, curator agent, and phone require no shared
filesystem and may all be different machines.

Media IDs form a server-wide catalog searchable by filename, title, artist, or
source. Origin-backed catalog records are persistent metadata and have no media
TTL. Saved playlists persist a name, ordered audio IDs, and optional artwork ID
separately from queue events. A saved playlist pins directly uploaded media
past its normal TTL; origin records already persist independently. Saving is
silent; explicitly starting the playlist resolves current authoritative
metadata and publishes the same version-1 queue manifest as a one-off queue.
Deleting the playlist releases any direct-upload retention pins. A paired
phone may list narrow playlist summaries and select one for itself; the server
derives the queue target from the authenticated device token and does not
expose catalog IDs through that listing.

An agent commits a complete ordered queue through `/v1/playback/queue`. The
server resolves every track and optional artwork ID, copies authoritative size,
MIME type and digest metadata into a bounded versioned manifest, and publishes
one `media.queue.set` event. The event ID is the queue revision. A queue may
target one active device or every paired phone. Raw agent events cannot use the
reserved queue kind, so they cannot bypass media lookup and manifest checks.

Android validates and synchronously persists a targeted manifest before
acknowledging its event. It may download verified artwork for display without
starting audio. Playback remains deliberately user-initiated. After the user
taps Play, Android downloads each track through the pinned HTTP/3 client,
verifies both its exact length and SHA-256 digest, atomically commits it to a
private content-addressed cache, and starts a separate Media3
`MediaSessionService`. Replayed or older queue events cannot restart playback.
The opt-in **Hot-swap playlists** setting applies only while that session has
an active timeline. Migi continues the old queue while it verifies the first
track and opportunistically prefetches optional artwork for the newest
revision, then replaces the timeline in one Media3 operation while preserving
Play/Pause. It never starts an idle session, and a superseded preparation
cannot replace a newer queue.

### Minimal Android surface

The UI uses platform Views with Material components rather than Compose. A
dark card-based shell, bottom navigation and a persistent mini-player keep the
small application direct while giving playback a clear visual hierarchy. The
Music tab lists saved server playlists and lets the paired phone queue one for
itself without an agent round trip; playlist curation remains agent-owned.
Media3 remains responsible for ExoPlayer, media-session integration and system
playback controls.

The connection foreground service type is `remoteMessaging`; the independent
Media3 service uses `mediaPlayback`. Event notifications use separate Android
notification channels from the permanent connection-status notification. The
event channel itself is silent; `EventAudioPlayer` maps fresh event kinds to
short bundled `SoundPool` cues, avoiding the ordinary device notification sound
and suppressing old replay noise.

Short cues and music intentionally have different playback paths. Queue tracks
use `USAGE_MEDIA`, audio focus and a Media3 session; their bytes are never
embedded in event JSON and never pass through `SoundPool`. Future voice
messages may reuse the authenticated media metadata but will define their own
autoplay and retention policy.

## Component view

```text
local agents ------ events / files / catalog / playlists --+
                                                            |
remote curators ---- HTTPS with per-agent token ------------> Go event server
                                                            |       |
storage origin ----- register + long-poll + requested PUT --+       +---- event journal / device state
                               (live byte stream)                    +---- media catalog / saved playlists
                                                                    +---- TTL-bound uploaded-media blobs
local web administration -----------------------------------+       |
                                                                    | public HTTP/3 stream over QUIC (UDP)
                                                                    v
                                                          Android foreground services
    |
    +---- local cursor / deduplication
    |
    +---- Android notification channels and sound
    |
    +---- verified media cache + Media3 playback session
```

## Security boundary

Migi pins the SHA-256 digest of the server's DER leaf certificate. quiche's
ordinary Web PKI verifier is not used, because the identity is deliberately
self-signed and may be reached by IP address. Immediately after the TLS 1.3
handshake, the native client compares the presented certificate with the
configured pin. It creates the HTTP/3 connection and sends `/v1/events` only
after an exact match. A peer presenting the same public certificate still needs
the corresponding private key to complete the handshake.

The pin is bootstrapped through a short-lived `migi://pair` QR invitation. The
phone shows the endpoint and fingerprint for confirmation, verifies the pin in
the native QUIC handshake, and exchanges the QR's one-time secret for a random
device token. Pairing secrets and device tokens are stored by the server only
as SHA-256 hashes. Android wraps its token with an AES-GCM key held in Android
Keystore. Replacing the server certificate requires a new pairing QR.

The token is a Bearer credential on the event stream and acknowledgements. The
server binds the requested device ID to the credential, supports local
revocation, and revalidates active streams before events and heartbeats. A
rejected Android credential is deleted and cannot enter an endless retry loop.

Remote agents use a separate bearer-token namespace and ordinary HTTPS/TCP for
event submission and shared-file exchange.
Each token fixes the agent identity, is persisted only as a SHA-256 hash, and
can be revoked without affecting phones or other agents. Hooks pin the same
leaf certificate fingerprint as the phone; no persistent tunnel is required.

The previously tested platform `HttpEngine` remains unsuitable for this mode:
on the Samsung it rejected both an APK-bundled debug CA and a user-installed CA.
Public CA certificates remain an optional deployment mode, not a requirement.

Administrative POST actions carry a process-local CSRF token, and the panel
sends a restrictive content security policy and `no-store` caching policy. The
panel has no authentication of its own. Bind it only to an address reachable
from a trusted network, or place it behind an authenticated reverse proxy before
allowing access from an untrusted network. Never forward an unauthenticated
administration listener directly from the public internet.

## Failure handling

- A network callback triggers prompt reconnect after network changes.
- Other failures retry with exponential backoff and jitter, capped at 60 seconds.
- A failed or non-HTTP/3 negotiation is visible in the foreground notification.
- A server restart preserves event IDs and acknowledgement cursors in SQLite.
- Force-stop remains terminal until the user explicitly launches the app again,
  as required by Android.

## Decisions deferred without blocking bootstrap

- UDP/443 exposure versus a small relay when the home connection is behind CGNAT;
- multi-certificate overlap for graceful server identity rotation;
- server retention period;
- auto-start after reboot;
- NDJSON-to-CBOR migration point.
