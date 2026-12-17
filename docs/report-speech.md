# Reading an agent report aloud

Open a report on Android and press **Слушать**. The first part starts while
the server prepares the rest. The controls pause, resume, stop or move between
Markdown paragraphs. Long paragraphs are split into shorter audio items.
The phone remembers the last interrupted report and part across restarts.
**Продолжить** starts that part again and **С начала** starts the report over.
Finishing a report, changing servers or pairing again clears the bookmark.

During ordinary reading, tap a paragraph in the formatted report to seek to
its first audio part. The current paragraph is highlighted. Seeking while
paused keeps playback paused. Long presses still select text. Source mode
and radio editions have no tap targets. If the rendered block count cannot
be reconciled with the speech plan, use the paragraph buttons.

Closing the report leaves playback running. A separate Media3 session handles
background playback, headset controls, audio focus and headset disconnect.
Its notification opens the report. Starting speech pauses the music player
and leaves its playlist intact. Receiving an answer never starts playback.

## Server setup on Aurora

The optional upstream is the existing Nemor user service
`nemor-voxcpm2.service` on the same host. It must already be running.
Install FFmpeg with libmp3lame and set these absolute paths in the Migi
user service environment file before restarting Migi.

```sh
MIGI_SPEECH_CA=/home/mirmik/.config/llm-proxy/certs/server.crt
MIGI_SPEECH_TOKEN_FILE=/home/mirmik/.config/nemor-voxcpm2/token
```

Migi uses HTTPS to 127.0.0.1:5058 with the configured CA, TLS server name
`llm-proxy`, bearer authentication and redirects disabled. The token stays on
the server. The fixed voice is `voxcpm2-aurora-fast5`. No model is started on
demand. For setup details see `~/project/nemor-voice-input/experiments/tts/VOXCPM2_SERVICE.md`.
The separate VoxCPM2 installation on 192.168.0.173 is manual and has no role
in report playback.

## Paired device HTTP/3 API

Both requests require device authentication and return `Cache-Control: no-store`.
They use the complete archived Markdown from the same broker lookup as
[report detail](protocol.md#read-agent-reports-on-a-paired-device).
There is no arbitrary text input, playback event or change to the event cursor.

* `GET /v1/reports/{eventID}/speech` returns the ordered part-to-paragraph
  mapping. For example, `{"paragraphs":[1,1,2]}` means parts 0 and 1 belong to
  the first paragraph. Paragraph numbers start at 1.
* `POST /v1/reports/{eventID}/speech?part=0` takes an empty body and returns
  streaming `audio/mpeg` (mono, 24 kHz, 48 kbit/s). Each part is a separate
  MP3. No byte ranges or persistent audio files are used. A truncated stream
  fails playback. Retrying synthesizes the interrupted part from its beginning.

The server extracts prose, headings, link labels and list items with Goldmark.
Code blocks, tables and recognized math expressions get brief spoken notices.
Raw URLs, long paths and hashes are filtered heuristically. The original
report remains unchanged. Each part is at most 180 Unicode characters.
The initial limits are 128 KiB of Markdown, 1024 parts and 60 seconds of PCM
per part. The shared synthesis worker accepts one request at a time.
The phone can fetch one part ahead and briefly retries a busy worker.

Errors include 400 for invalid IDs or indices, 404 for missing reports,
413 for oversized reports, 422 for no readable content, 501 for disabled
speech, 502 for synthesis or encoding failure and 503 for a busy worker.
Cancellation closes the upstream request and stops the encoder.

## Verification

Run the optional integration test from `server/` on Aurora with the two
configuration variables above exported and the worker idle.

```sh
MIGI_TEST_SPEECH=1 go test -count=1 ./cmd/migi-server -run '^TestSpeechAurora$' -v
```

It uses a temporary archive, an authenticated HTTP/3 test listener, the local
voice service and FFmpeg. It measures arrival of the first KiB, checks that
audio streams before synthesis finishes and decodes the MP3 without playing it.
On 2026-12-17 the first KiB arrived in 0.36 s and 6.29 s of speech took
5.42 s to receive. These timings exclude the mobile network and player buffer.

For Android acceptance, open a multi-paragraph report, start reading, pause,
skip, resume, dismiss the sheet, return from the notification, stop and resume
from the saved part. Check a locked physical phone, Bluetooth disconnection,
interaction with paused music and intelligibility of Russian technical text.

## Radio edition

**Радиоверсия** requests a Russian listening adaptation of the entire answer.
The editor is asked to retain qualifications, results and numbers, explain
tables and code in words and aim for about a minute. This is a generated
retelling. It can omit details or make mistakes. **Слушать** still uses the
original reading path without calling a language model.

To enable this option set `MIGI_RADIO_MODEL=gemma4-26b-heretic` alongside
the speech configuration and the existing `MIGI_VOICE_CONFIG` setting. The
server uses that profile's HTTPS inference URL, CA and authorization for
`/v1/chat/completions`. Only an explicit request sends the full archived
Markdown to the configured model. The voice agent is never invoked. The
response stays separate from the archive and the event stream.

* `POST /v1/reports/{eventID}/speech?radio=prepare` has an empty body.
  It returns the usual paragraph array and a `radio` revision string.
* `POST /v1/reports/{eventID}/speech?part=0&radio={revision}` streams MP3
  for that exact script. Both endpoints require the paired device credential.
  A stale revision returns 409. Request a plan again to restart.
* The server caches the last 64 generated scripts in memory and serializes
  generation independently from the speech worker. Restarting clears the
  cache. A bookmark applies only to the same report and script revision.
* The adaptation limit is 48 KiB of input, 1200 output tokens and 45 seconds.
  Oversized input returns 413, a busy editor returns 503, and incomplete or
  empty model output returns 502. These errors leave ordinary reading available.
