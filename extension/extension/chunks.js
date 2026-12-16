/* Parallel byte-range fetcher for original Emby files. Enforces identity encoding,
 * strict Content-Range verification, strong ETag If-Range checks, and optional checkpoint resume. */
globalThis.EmbyChunks = (() => {
  "use strict";

  class ChunkError extends Error {}

  function safeUrl(value, base, origin) {
    let url;
    try { url = new URL(value, base); } catch { throw new ChunkError("Invalid original-file address."); }
    if (!["http:", "https:"].includes(url.protocol) || url.origin !== origin || url.username || url.password) {
      throw new ChunkError("The file address points outside your Emby server. This transfer was stopped.");
    }
    url.hash = "";
    for (const key of [...url.searchParams.keys()]) {
      if (["api_key", "apikey", "x-emby-token", "access_token", "accesstoken", "token"].includes(key.toLowerCase())) {
        url.searchParams.delete(key);
      }
    }
    return url.href;
  }

  function serverPattern(address) {
    const url = new URL(address);
    if (!["http:", "https:"].includes(url.protocol)) throw new ChunkError("Unsupported Emby server address.");
    return `${url.protocol}//${url.hostname}/*`;
  }

  function parseContentRange(header) {
    const match = (header || "").match(/^bytes (\d+)-(\d+)\/(\d+)$/);
    if (!match) throw new ChunkError("The server did not return a valid byte range.");
    const [start, end, total] = match.slice(1).map(Number);
    if (![start, end, total].every(Number.isSafeInteger) || start < 0 || end < start || end >= total) {
      throw new ChunkError("The server returned an invalid byte range.");
    }
    return {start, end, total};
  }

  function strongEtag(raw) {
    const value = String(raw || "").trim();
    return /^"[^\r\n]{1,254}"$/.test(value) ? value : "";
  }

  class Downloader {
    constructor(recipe, {
      fetcher = (...args) => fetch(...args),
      signal,
      checkpoint = async () => {},
      progress = () => {},
      store,
      sleep = ms => new Promise(resolve => setTimeout(resolve, ms)),
      concurrency = 4,
    } = {}) {
      this.recipe = recipe;
      this.origin = new URL(recipe.serverAddress).origin;
      this.fetcher = fetcher;
      this.signal = signal;
      this.checkpoint = checkpoint;
      this.progress = progress;
      this.store = store;
      this.sleep = sleep;
      this.concurrency = Math.max(1, Math.min(8, concurrency));
      this.bytes = 0;
      this.completed = 0;
      this.total = 0;
      this.etag = "";
    }

    async check() {
      this.signal?.throwIfAborted();
      await this.checkpoint();
      this.signal?.throwIfAborted();
    }

    async chunk(range) {
      const url = safeUrl(this.recipe.url, this.recipe.url, this.origin);
      for (let attempt = 0; attempt < 6; attempt++) {
        await this.check();
        let response;
        try {
          response = await this.fetcher(url, {
            headers: {
              "X-Emby-Token": this.recipe.accessToken,
              "Accept-Encoding": "identity",
              Range: `bytes=${range.start}-${range.end}`,
              ...(this.etag ? {"If-Range": this.etag} : {}),
            },
            signal: this.signal,
            redirect: "error",
            credentials: "omit",
            cache: "no-store",
          });
        } catch {
          this.signal?.throwIfAborted();
          if (attempt === 5) throw new ChunkError("A file chunk could not be fetched. Check your server connection.");
        }

        if (response?.ok) {
          try {
            if (response.status !== 206) {
              throw new ChunkError("The server did not provide original-file byte ranges. Use Download original video instead.");
            }
            const encoding = (response.headers.get("Content-Encoding") || "").trim().toLowerCase();
            if (encoding && encoding !== "identity") {
              throw new ChunkError("The server returned a compressed media chunk. This transfer was stopped.");
            }
            const actual = parseContentRange(response.headers.get("Content-Range"));
            if (actual.start !== range.start || actual.end !== Math.min(range.end, actual.total - 1)) {
              throw new ChunkError("A file chunk has the wrong byte range. No partial file was saved.");
            }
            if ((this.total && actual.total !== this.total) ||
                (this.recipe.expectedSize > 0 && actual.total !== this.recipe.expectedSize)) {
              throw new ChunkError("The server returned a different file size than the original. Use Download original video instead.");
            }
            const etag = strongEtag(response.headers.get("ETag"));
            if (this.etag && etag && etag !== this.etag) {
              throw new ChunkError("The original file changed during this transfer. Start a new download.");
            }
            let blob;
            try { blob = await response.blob(); } catch { this.signal?.throwIfAborted(); }
            if (blob?.size === actual.end - actual.start + 1) {
              return {blob, total: actual.total, etag};
            }
            if (attempt === 5) throw new ChunkError("A file chunk is incomplete. No partial file was saved.");
          } catch (error) {
            await response.body?.cancel().catch(() => {});
            throw error;
          }
        } else {
          await response?.body?.cancel().catch(() => {});
          if (response?.status === 401) throw new ChunkError("Your Emby session expired. Sign in again and start a new chunk download.");
          if (response?.status === 403) throw new ChunkError("The server refused access to the original file. Use Download original video instead.");
          if (response && ![404, 408, 429, 500, 502, 503, 504].includes(response.status)) {
            throw new ChunkError(`The server could not provide a file chunk (HTTP ${response.status}).`);
          }
          if (attempt === 5) throw new ChunkError("A file chunk is unavailable. No partial file was saved.");
        }
        await this.sleep(Math.min(500 * 2 ** attempt, 5000));
      }
    }

    async put(index, blob, count) {
      await this.store.put("video", index, blob);
      this.bytes += blob.size;
      this.completed++;
      this.progress({bytes: this.bytes, completed: this.completed, totalBytes: this.total, totalChunks: count});
    }

    async ranged(chunkSize = 4 * 1024 * 1024) {
      const first = await this.chunk({start: 0, end: chunkSize - 1});
      this.total = first.total;
      this.etag = first.etag;
      const count = Math.ceil(this.total / chunkSize);

      // Reuse already-stored chunks only when the store supports resume and the file validator matches.
      const existing = typeof this.store.existingIndexes === "function" && this.etag
        ? await this.store.existingIndexes("video", {total: this.total, etag: this.etag, chunkSize})
        : new Map();

      if (existing.has(0)) {
        this.bytes += existing.get(0);
        this.completed++;
      } else {
        await this.put(0, first.blob, count);
      }

      const pending = [];
      for (let i = 1; i < count; i++) {
        if (existing.has(i)) {
          this.bytes += existing.get(i);
          this.completed++;
        } else {
          pending.push(i);
        }
      }
      if (existing.size > 0) {
        this.progress({bytes: this.bytes, completed: this.completed, totalBytes: this.total, totalChunks: count});
      }

      let cursor = 0;
      const workers = Math.min(this.concurrency, pending.length);
      await Promise.all(Array.from({length: workers}, async () => {
        while (cursor < pending.length) {
          const index = pending[cursor++];
          const part = await this.chunk({
            start: index * chunkSize,
            end: Math.min(this.total, (index + 1) * chunkSize) - 1,
          });
          await this.check();
          await this.put(index, part.blob, count);
        }
      }));

      const video = await this.store.assemble("video", count);
      if (video.size !== this.total) {
        throw new ChunkError("The assembled file is incomplete. No partial file was saved.");
      }
      return {kind: "range", video, extension: this.recipe.container, etag: this.etag};
    }
  }

  return {ChunkError, safeUrl, serverPattern, parseContentRange, strongEtag, Downloader};
})();
