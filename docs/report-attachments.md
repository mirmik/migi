# Automatic attachments in agent reports

**Design note, deferred.** No hook, API or Android behavior changes are part
of this proposal. Agents still use the Migi file inbox for deliberate shares.

## What the user sees

An agent finishes its work with an ordinary Markdown answer, for example
`![Result](out/frame.png)` and `[Video](out/demo.mp4)`. It needs no Migi
instructions, upload step or special markup. Opening the report on the phone
shows the picture at the reference and a play button next to the video. A
second reference to the same file reuses the attachment. No extra inbox item
or notification is needed. The original answer remains readable and copyable.

## Proposed flow

1. The local completion hook already has the final answer, working directory
   and turn identity. Inspect explicit Markdown image and file links in the
   **full answer** before the notification preview is truncated. Ignore code
   examples, incidental path mentions, remote URLs and unsupported schemes.
   Resolve relative paths against the agent's working directory. Consider
   absolute local paths only inside explicitly permitted roots. Check the
   resolved regular file, including symlinks, against those roots and an
   allowlist of media types. Never expose a general path lookup to the phone.
2. Register each eligible file locally under an opaque ID. Associate references
   in this report with that ID, display name, media type, size and availability.
   Keep paths local to the origin except for text already in the answer.
   Send this small manifest with the archived report. Keep notifications
   bounded and text-only. Deliver the text even if attachment discovery fails.
3. Use an outbound connection from the agent machine, following the audio
   player's [origin model](../skills/migi-audio-player/scripts/migi-origin).
   The existing player serves a limited set of music formats. Its transport
   would need a separate, report-scoped media operation. Authorize requests
   against the report and its origin, and request only registered IDs.
4. Load pictures when visible in the open report. Fetch heavy media on tap,
   with byte ranges for playback and seeking. Opening the feed should never
   transfer originals. Small persistent server previews could be optional.
   If the origin is offline, show the file name and a retry action. If the
   file expired, keep the text and mark the attachment unavailable.

## Lifetime and rollout questions

Temporary outputs may disappear or change between turns. Prefer a local
snapshot with deduplication by content hash, bounded by age and disk quota.
Avoid delaying the final notification while hashing or copying a large file.
If using a live reference instead, detect replacement and refuse to serve
different content under the old ID. Retrying a hook for the same turn should
reuse its registrations.

Before implementation, decide the permitted directories and formats, local
retention, whether any preview bytes may leave the host before a user request,
and how to handle machines without a running origin. A first experiment could
cover local PNG/JPEG links, duplicate references and offline handling. Video,
audio and 3D models can follow. Keep explicit file sharing for independent
deliveries and files that must remain available when the origin goes away.
