"use strict";

const view = Object.fromEntries(
  ["video", "mode", "status", "progress", "count", "size", "allow", "pause", "cancel", "sub-opt-row", "include-subs", "sub-opt-label", "theme-toggle"]
    .map(id => [id, document.getElementById(id)]),
);

const abort = new AbortController();
let paused = false;
let finished = false;
let started = false;
let source = null;
let extSettings = {cleanSubtitles: true, stripSubtitleTags: false, theme: "dark"};
let store = null;
let objectUrl = null;
let downloadId = null;

const formatBytes = count => count >= 1073741824
  ? `${(count / 1073741824).toFixed(2)} GB`
  : `${(count / 1048576).toFixed(1)} MB`;

function applyTheme(theme) {
  const mode = theme === "light" ? "light" : "dark";
  document.documentElement.dataset.theme = mode;
  view["theme-toggle"].textContent = mode === "dark" ? "Light" : "Dark";
}

view["theme-toggle"].addEventListener("click", async () => {
  const next = document.documentElement.dataset.theme === "dark" ? "light" : "dark";
  applyTheme(next);
  await browser.runtime.sendMessage({type: "SAVE_SETTINGS", settings: {theme: next}}).catch(() => {});
});

function setStatus(text, isError = false) {
  view.status.textContent = text;
  view.status.classList.toggle("error", isError);
}

async function checkpoint() {
  while (paused) {
    abort.signal.throwIfAborted();
    await new Promise(resolve => setTimeout(resolve, 150));
  }
}

async function waitForSave(id) {
  return new Promise((resolve, reject) => {
    const inspect = async () => {
      const [entry] = await browser.downloads.search({id});
      if (entry?.state === "complete") {
        browser.downloads.onChanged.removeListener(changed);
        resolve();
      }
      if (entry?.state === "interrupted") {
        browser.downloads.onChanged.removeListener(changed);
        reject(new EmbyChunks.ChunkError(EmbyDownload.downloadError(entry.error)));
      }
    };
    const changed = delta => { if (delta.id === id) inspect().catch(reject); };
    browser.downloads.onChanged.addListener(changed);
    inspect().catch(reject);
  });
}

async function saveSubtitlesBeside(windowIncognito) {
  const tracks = Array.isArray(source?.subtitles) ? source.subtitles : [];
  if (!tracks.length || !view["include-subs"].checked) return 0;
  let saved = 0;
  for (const track of tracks) {
    if (abort.signal.aborted) break;
    try {
      const srtText = await EmbySubRip.fetchCleanedSubtitle({
        serverAddress: source.serverAddress,
        accessToken: source.accessToken,
        itemId: source.itemId,
        sourceId: source.mediaSourceId,
        track,
        cleanSubRip: extSettings.cleanSubtitles !== false,
        stripFormattingTags: Boolean(extSettings.stripSubtitleTags),
      });
      const blobUrl = URL.createObjectURL(new Blob([srtText], {type: "application/x-subrip; charset=utf-8"}));
      try {
        await browser.downloads.download({
          url: blobUrl,
          filename: EmbyDownload.subtitleFilename(source.title, track),
          saveAs: false,
          conflictAction: "uniquify",
          incognito: windowIncognito,
        });
        saved++;
      } finally {
        setTimeout(() => URL.revokeObjectURL(blobUrl), 60000);
      }
    } catch {
      // Missing subtitles never fail the finished video save.
    }
  }
  return saved;
}

async function start() {
  if (started) return;
  started = true;
  view.allow.hidden = true;
  view.pause.hidden = false;
  view.cancel.hidden = false;
  view["include-subs"].disabled = true;

  try {
    const original = EmbyDownload.downloadOptions(source);
    const recipe = {
      url: original.url,
      serverAddress: source.serverAddress,
      accessToken: source.accessToken,
      container: source.container,
      expectedSize: Number(source.size) || 0,
    };
    // Deterministic store ID per server + item + source allows resuming from IndexedDB if interrupted.
    const storeId = `v2:${source.serverId || "default"}:${source.itemId}:${source.mediaSourceId || "0"}`;
    store = await new ChunkStore(storeId).open();

    const downloader = new EmbyChunks.Downloader(recipe, {
      store,
      signal: abort.signal,
      checkpoint,
      progress: info => {
        view.count.textContent = `${info.completed}${info.totalChunks ? ` / ${info.totalChunks}` : ""} chunks`;
        view.size.textContent = formatBytes(info.bytes);
        if (info.totalBytes) {
          view.progress.max = 1;
          view.progress.value = info.bytes / info.totalBytes;
        }
        if (!paused) setStatus("Fetching original file chunks...");
      },
    });

    setStatus("Checking original file and byte-range support...");
    const result = await downloader.ranged();
    abort.signal.throwIfAborted();

    setStatus("Original file assembled. Choose where to save it...");
    view.pause.hidden = true;
    objectUrl = URL.createObjectURL(result.video);
    const windowInfo = await browser.windows.getCurrent();
    abort.signal.throwIfAborted();

    downloadId = await browser.downloads.download({
      url: objectUrl,
      filename: EmbyDownload.filename(source.title, result.extension),
      saveAs: true,
      conflictAction: "uniquify",
      incognito: windowInfo.incognito,
    });

    if (abort.signal.aborted) {
      await browser.downloads.cancel(downloadId).catch(() => {});
      abort.signal.throwIfAborted();
    }

    await browser.runtime.sendMessage({type: "CHUNK_SAVED", id: downloadId, title: `${source.title} (chunks)`});
    setStatus("Saving the assembled video...");
    await waitForSave(downloadId);

    const savedSubs = await saveSubtitlesBeside(windowInfo.incognito);
    view.progress.max = 1;
    view.progress.value = 1;
    await store.clear().catch(() => {});
    setStatus(savedSubs > 0
      ? `Saved video and ${savedSubs} cleaned subtitle file${savedSubs === 1 ? "" : "s"}. You can close this tab.`
      : "Saved. You can close this tab.");
  } catch (error) {
    setStatus(
      abort.signal.aborted
        ? "Chunk download canceled."
        : error instanceof EmbyChunks.ChunkError
          ? error.message
          : "The chunk download could not finish. Check your server connection and available disk space.",
      true,
    );
    abort.abort();
    // Clear scratch store only on explicit cancel; keep cached chunks if a transient network error occurred.
    if (abort.signal.aborted) await store?.clear().catch(() => {});
  } finally {
    finished = true;
    view.pause.hidden = true;
    view.cancel.hidden = true;
    if (objectUrl) URL.revokeObjectURL(objectUrl);
    source = null;
  }
}

view.pause.addEventListener("click", () => {
  paused = !paused;
  view.pause.textContent = paused ? "Resume" : "Pause";
  setStatus(paused ? "Paused. Fetched chunks are kept in cache until you resume." : "Resuming chunk download...");
});

view.cancel.addEventListener("click", async () => {
  abort.abort();
  if (downloadId) await browser.downloads.cancel(downloadId).catch(() => {});
});

window.addEventListener("beforeunload", event => {
  if (started && !finished) {
    event.preventDefault();
    event.returnValue = "";
  }
});

view.allow.addEventListener("click", async () => {
  try {
    const origin = new URL(source.serverAddress).origin;
    const granted = await browser.permissions.request({origins: [EmbyChunks.serverPattern(origin)]});
    if (!granted) {
      setStatus("Server access was not granted. Click Allow server access to retry.", true);
      return;
    }
    await start();
  } catch {
    setStatus("Firefox could not grant access to this server.", true);
  }
});

(async () => {
  try {
    const params = new URLSearchParams(location.search);
    const reply = await browser.runtime.sendMessage({
      type: "CHUNK_SOURCE",
      tabId: Number(params.get("tab")),
      expected: {
        itemId: params.get("item"),
        mediaSourceId: params.get("source"),
        context: params.get("context"),
        serverId: params.get("server"),
      },
    });
    if (!reply?.ok) {
      setStatus(reply?.error || "Return to Emby and select Fetch chunks again.", true);
      return;
    }
    source = reply.snapshot;
    if (reply.settings) extSettings = reply.settings;
    applyTheme(extSettings.theme);

    view.video.textContent = source.title;
    view.mode.textContent = "Original file, unmodified quality";
    const subCount = Array.isArray(source.subtitles) ? source.subtitles.length : 0;
    if (subCount > 0) {
      view["sub-opt-row"].hidden = false;
      view["sub-opt-label"].textContent = `Also save ${subCount} cleaned SubRip (.srt) subtitle track${subCount === 1 ? "" : "s"}`;
    }

    const origin = new URL(source.serverAddress).origin;
    if (await browser.permissions.contains({origins: [EmbyChunks.serverPattern(origin)]})) {
      await start();
    } else {
      setStatus(`Allow this extension to fetch byte ranges from ${new URL(origin).host}.`);
      view.allow.hidden = false;
    }
  } catch {
    setStatus("Could not prepare the chunk download. Return to Emby and try again.", true);
  }
})();
