/* Client for the optional self-hosted companion download server.
 * The browser's Emby token is never sent here; the server keeps its own encrypted session. */
globalThis.EmbyCompanion = (() => {
  "use strict";

  function normalizeBaseUrl(raw) {
    const trimmed = String(raw || "").trim();
    if (!trimmed) throw new Error("Enter a companion server URL first.");
    let url;
    try { url = new URL(trimmed); } catch { throw new Error("Companion server URL is not valid."); }
    if (!["http:", "https:"].includes(url.protocol) || url.username || url.password || url.search || url.hash) {
      throw new Error("Companion server URL must be plain http:// or https:// without credentials.");
    }
    return `${url.origin}${url.pathname.replace(/\/+$/, "")}`;
  }

  function hostPattern(raw) {
    const url = new URL(normalizeBaseUrl(raw));
    return `${url.protocol}//${url.hostname}/*`;
  }

  function buildHeaders(config, hasBody = false) {
    const headers = {Accept: "application/json"};
    if (hasBody) headers["Content-Type"] = "application/json";
    if (config.apiToken && !/[\r\n]/.test(config.apiToken)) {
      headers.Authorization = `Bearer ${config.apiToken.trim()}`;
    }
    if (config.userId && !/[\r\n]/.test(config.userId)) {
      headers["X-User-Id"] = config.userId.trim();
    }
    return headers;
  }

  async function callApi(config, path, {method = "GET", body = null, fetcher = (...args) => fetch(...args)} = {}) {
    const base = normalizeBaseUrl(config.baseUrl);
    const response = await fetcher(`${base}${path}`, {
      method,
      headers: buildHeaders(config, body !== null),
      body: body !== null ? JSON.stringify(body) : undefined,
      redirect: "error",
      credentials: "omit",
      cache: "no-store",
    });
    const text = await response.text();
    let parsed = null;
    if (text) {
      try { parsed = JSON.parse(text); } catch { parsed = null; }
    }
    if (!response.ok) {
      const msg = parsed?.error || `Companion server returned HTTP ${response.status}.`;
      const error = new Error(msg);
      error.status = response.status;
      throw error;
    }
    return parsed;
  }

  function createClient(config, fetcher = (...args) => fetch(...args)) {
    return {
      health: () => callApi(config, "/health", {fetcher}),
      sessionStatus: () => callApi(config, "/api/emby/session", {fetcher}),
      listJobs: () => callApi(config, "/api/emby/jobs", {fetcher}),
      enqueueJob: ({itemId, sourceId, includeSubtitles = true, subtitleIndexes = [], cleanSubtitles = true, saveArtwork = false}) =>
        callApi(config, "/api/emby/jobs", {
          method: "POST",
          body: {itemId, sourceId: sourceId || null, includeSubtitles, subtitleIndexes, cleanSubtitles, saveArtwork},
          fetcher,
        }),
      enqueueBatch: ({containerId, includeSubtitles = true, cleanSubtitles = true, saveArtwork = false, maxItems = 50}) =>
        callApi(config, "/api/emby/jobs/batch", {
          method: "POST",
          body: {containerId, includeSubtitles, cleanSubtitles, saveArtwork, maxItems},
          fetcher,
        }),
      controlJob: (jobId, action) => {
        if (!["pause", "resume", "cancel"].includes(action)) throw new Error("Unsupported job action.");
        return callApi(config, `/api/emby/jobs/${encodeURIComponent(jobId)}/${action}`, {method: "POST", fetcher});
      },
      removeJob: (jobId, deleteFiles = false) =>
        callApi(config, `/api/emby/jobs/${encodeURIComponent(jobId)}?deleteFiles=${deleteFiles ? "true" : "false"}`, {
          method: "DELETE",
          fetcher,
        }),
    };
  }

  return {normalizeBaseUrl, hostPattern, createClient};
})();
