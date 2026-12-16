# Security Model

Emby Media Downloader handles Emby session credentials and serves original media files. Both the companion server and the Firefox extension enforce strict boundaries around tokens, origins, and file writes.

## Core Guarantees

1. **Credentials never travel in URLs or logs.**
   - All Emby requests carry `X-Emby-Token` in HTTP headers only.
   - Any credential query parameter (`api_key`, `apikey`, `x-emby-token`, `access_token`, `accesstoken`, `token`) is stripped before requests are sent or stored.
   - Session and target objects redact secrets in `toString()`.

2. **No redirects carrying tokens.**
   - Both the JVM server (`followRedirects = false`, `followSslRedirects = false`) and the Firefox extension (`redirect: "error"`) refuse HTTP redirects so a hostile upstream cannot bounce an authenticated request to another origin.

3. **SSRF and DNS-rebinding protection on the server.**
   - Connecting to an Emby server validates the URL scheme, rejects embedded credentials/queries/fragments, checks `EMBY_ALLOWED_HOSTS` when configured, and resolves the host IP once at connect time.
   - Public hosts require `https://`. Plain `http://` is permitted only for loopback or RFC 1918 private addresses (unless `EMBY_ALLOW_INSECURE_HTTP=true` is explicitly set).
   - Every subsequent request pins OkHttp DNS resolution to the resolved IP address with `Proxy.NO_PROXY`, preventing mid-download DNS rebinding.

4. **Encrypted session storage at rest.**
   - When `SESSION_STORAGE_DIR` is configured, sessions are encrypted with AES-256-GCM using a 32-byte key (`SESSION_ENCRYPTION_KEY_BASE64`, or a locally generated `0600` key file).
   - Each session binds its application user ID as GCM Additional Authenticated Data (AAD), so ciphertext copied from one user slot cannot be decrypted under another user ID.

5. **Strict response validation and atomic file writes.**
   - Downloads require `Accept-Encoding: identity` and reject compressed responses, unexpected MIME types, mismatched `Content-Range` bounds, or changing `ETag` validators mid-transfer.
   - Partial files are written as hidden `.part` files and atomically renamed only after every byte is verified.
   - Filenames strip path separators, control characters, BiDi override marks, and Windows reserved device names (`CON`, `PRN`, `AUX`, `NUL`, `COM1-9`, `LPT1-9`).

6. **Minimal extension privilege boundary.**
   - The extension declares `"data_collection_permissions": {"required": ["none"]}` and zero telemetry.
   - Host access to an individual Emby server or companion server is requested only on demand via `optional_host_permissions`.
   - Page snapshots sent to the popup or content script strip tokens and full server URLs. Only the private `chunk.html` extension page or the background script touches the Emby access token.

## Reporting Issues

If you discover a security vulnerability, open a private security advisory on the repository host rather than posting credentials or exploit details in a public issue.
