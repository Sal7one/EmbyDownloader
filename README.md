# Emby Media Downloader

Open-source toolkit combining a self-hosted **Emby Download Server** (`server/`) and a zero-dependency **Firefox MV3 Extension** (`extension/`) for saving original media files and cleaned SubRip subtitles from Emby servers you have access to.

Both components work independently or paired together:

- **Firefox extension standalone:** save original movies and episodes directly from Emby details or playback pages, assemble parallel byte-range chunks in IndexedDB with `ETag`/`If-Range` verification, and save normalized `.srt` text subtitles in one click.
- **Companion server standalone:** run a Ktor/Kotlin JVM service with AES-256-GCM encrypted Emby sessions, DNS-pinned SSRF protection, parallel segmented `FileChannel` disk downloads with automatic resume after restarts, direct `Range` streaming proxy, season batch queueing, and automatic cleaned subtitle sidecars.
- **Paired mode:** point the extension's Settings tab at your companion server to hand off background downloads or entire seasons straight from Emby's web UI, without ever sending your browser's Emby token across the wire.

## Repository Layout

```text
emby-media-downloader/
├── server/          # Kotlin 2.4 / Ktor 3.6 / OkHttp 5 JVM service (Java 21)
├── extension/       # Zero-dependency Firefox MV3 extension (Firefox 140+)
├── Dockerfile       # Multi-stage container build for the server
├── compose.yaml     # Local Docker Compose setup
├── DESIGN.md        # Extension visual system and verified contrast tokens
└── SECURITY.md      # Token isolation, DNS pinning, and storage model
```

## Quick Start: Companion Server

Requires **Java 21** (or Docker).

```bash
cd server
./gradlew test installDist
PORT=8080 BIND_HOST=127.0.0.1 EMBY_ALLOWED_HOSTS=emby.example.com \
  SERVICE_API_TOKEN="$(openssl rand -hex 24)" \
  ./build/install/emby-media-downloader-server/bin/emby-media-downloader-server
```

Or run with Docker Compose:

```bash
docker compose up --build
```

### Server Endpoints

All `/api/emby/*` endpoints require `Authorization: Bearer <SERVICE_API_TOKEN>` when `SERVICE_API_TOKEN` is set (and optionally `X-User-Id` for multi-user deployments; when `SERVICE_API_TOKEN` is unset on loopback testing, `X-User-Id` selects the user slot).

| Method & Path | Purpose |
|---|---|
| `GET /health` | Server version and enabled feature flags |
| `POST /api/emby/connect` | Sign in to an Emby server (`{server, username, password}`), pin its resolved IP, and store the session encrypted at rest |
| `GET /api/emby/session` | Check whether the current user has a connected Emby session (token is never returned) |
| `DELETE /api/emby/session` | Disconnect and delete the stored session |
| `GET /api/emby/items/{id}` | Inspect versions, merged `PlaybackInfo` + item text subtitles (up to 64 tracks), and picture subtitle count |
| `GET /api/emby/items/{id}/episodes` | List downloadable episodes inside a Series or Season |
| `GET /api/emby/subtitles/{id}/{source}/{index}` | Fetch one text subtitle via 3-tier fallback (`Stream.srt`, `0/Stream.srt`, sanitized `DeliveryUrl`) normalized to strict SubRip (`?clean=false` to skip normalization, `?stripTags=true` to remove HTML/ASS tags) |
| `GET /api/emby/download/{id}` | Direct streaming proxy with `Range`, `If-Range`, `ETag`, and RFC 5987 `Content-Disposition` |
| `GET /api/emby/jobs` | List background download jobs for the current user |
| `POST /api/emby/jobs` | Queue a multi-segment resumable disk download (`{itemId, sourceId?, includeSubtitles?, subtitleIndexes?, cleanSubtitles?, saveArtwork?}`) |
| `POST /api/emby/jobs/batch` | Queue all episodes of a Series or Season (`{containerId, includeSubtitles?, cleanSubtitles?, saveArtwork?, maxItems?}`) |
| `GET /api/emby/jobs/{jobId}` | Inspect live byte progress, state, and saved subtitle filenames |
| `POST /api/emby/jobs/{jobId}/pause\|resume\|cancel` | Control a queued or running job |
| `DELETE /api/emby/jobs/{jobId}` | Remove a finished job (`?deleteFiles=true` also deletes saved output files) |
| `GET /api/emby/jobs/{jobId}/file` | Download the completed file from server storage with `Range` support |

### Local Mock Emby Test Harness

```bash
dd if=/dev/urandom of=/tmp/sample.mkv bs=1m count=4
python3 server/scripts/mock_emby.py --port 8901 --file /tmp/sample.mkv
```

Credentials for the mock server are `demo` / `demo-pass`, movie ID `movie-1`, season ID `season-1`.

## Quick Start: Firefox Extension

Requires **Node.js 20+** only for running tests and zipping the package (zero runtime dependencies).

```bash
cd extension
npm test
npm run lint
npm run build
```

Load `extension/extension/manifest.json` temporarily in Firefox via `about:debugging#/runtime/this-firefox` ("Load Temporary Add-on"), or upload `extension/dist/emby-media-downloader-2.0.0.zip` to Mozilla Add-ons for signing.

### Extension Features

1. **Direct original download:** saves the unmodified file from Emby's static playback endpoint (`Static=true`) with `X-Emby-Token` in headers only.
2. **Parallel byte-range chunk assembly:** fetches 4 MB chunks concurrently into IndexedDB with `Accept-Encoding: identity`, strong `ETag`/`If-Range` validation, and resume across interruptions, plus optional bundled `.srt` subtitle saving.
3. **Cleaned SubRip subtitles:** detects up to 64 text subtitle tracks (including external tracks and Arabic RTL tracks), tries Emby's 3-tier subtitle routes, and rewrites `.vtt`/malformed `.srt` cues into strict SubRip format.
4. **Optional companion server handoff:** configure your server URL and token under Settings to send single videos or entire seasons to the background server queue and pause, resume, or cancel server jobs from the popup.
5. **Dark and light themes:** switchable inside the popup and chunk transfer page, with WCAG AA verified contrast in both modes.

## License

MIT. See [LICENSE](LICENSE).
