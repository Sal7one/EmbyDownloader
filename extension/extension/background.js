"use strict";

const inFlight = new Map();
const DEFAULT_SETTINGS = {
  companionUrl: "",
  companionApiToken: "",
  companionUserId: "owner",
  cleanSubtitles: true,
  stripSubtitleTags: false,
  theme: "dark",
};

async function loadSettings() {
  const stored = await browser.storage.local.get("settings");
  return {...DEFAULT_SETTINGS, ...(stored?.settings || {})};
}

async function saveSettings(next) {
  const current = await loadSettings();
  const merged = {
    companionUrl: typeof next.companionUrl === "string" ? next.companionUrl.trim() : current.companionUrl,
    companionApiToken: typeof next.companionApiToken === "string" ? next.companionApiToken.trim() : current.companionApiToken,
    companionUserId: typeof next.companionUserId === "string" && next.companionUserId.trim()
      ? next.companionUserId.trim() : current.companionUserId,
    cleanSubtitles: typeof next.cleanSubtitles === "boolean" ? next.cleanSubtitles : current.cleanSubtitles,
    stripSubtitleTags: typeof next.stripSubtitleTags === "boolean" ? next.stripSubtitleTags : current.stripSubtitleTags,
    theme: next.theme === "light" ? "light" : next.theme === "dark" ? "dark" : current.theme,
  };
  await browser.storage.local.set({settings: merged});
  return merged;
}

function publicSettings(settings) {
  return {
    companionUrl: settings.companionUrl,
    companionConfigured: Boolean(settings.companionUrl),
    hasApiToken: Boolean(settings.companionApiToken),
    companionUserId: settings.companionUserId,
    cleanSubtitles: settings.cleanSubtitles,
    stripSubtitleTags: settings.stripSubtitleTags,
    theme: settings.theme,
  };
}

async function snapshotFor(tabId) {
  if (!Number.isInteger(tabId)) return {status: "unavailable", detail: "Open an Emby tab first."};
  try {
    const results = await browser.scripting.executeScript({
      target: {tabId},
      world: "MAIN",
      func: readEmbyPlayback,
    });
    return results[0]?.result || {status: "unavailable", detail: "Reload the Emby tab and try again."};
  } catch {
    return {status: "unavailable", detail: "Open the Emby web app and select a video."};
  }
}

function matchesTarget(snapshot, expected) {
  return expected?.itemId === snapshot.itemId &&
    expected?.mediaSourceId === snapshot.mediaSourceId &&
    (expected.context == null || expected.context === snapshot.context) &&
    (expected.serverId == null || expected.serverId === snapshot.serverId);
}

async function recentDownloads() {
  const {downloads = []} = await browser.storage.session.get("downloads");
  const entries = await Promise.all(downloads.map(async entry => {
    const [download] = await browser.downloads.search({id: entry.id});
    if (!download) return null;
    return {
      id: entry.id,
      title: entry.title,
      state: download.state,
      paused: download.paused,
      bytesReceived: download.bytesReceived,
      totalBytes: download.totalBytes,
      error: download.error ? EmbyDownload.downloadError(download.error) : "",
    };
  }));
  return entries.filter(Boolean);
}

let recordQueue = Promise.resolve();
function rememberDownload(entry) {
  const update = recordQueue.then(async () => {
    const {downloads = []} = await browser.storage.session.get("downloads");
    await browser.storage.session.set({downloads: [entry, ...downloads].slice(0, 12)});
  });
  recordQueue = update.catch(() => {});
  return update;
}

async function startDownload(tabId, expected) {
  if (inFlight.has(tabId)) return {ok: false, error: "A download is already starting. Check the Save As window."};
  inFlight.set(tabId, true);
  try {
    const snapshot = await snapshotFor(tabId);
    if (snapshot.status !== "ready") return {ok: false, error: snapshot.detail};
    if (!matchesTarget(snapshot, expected)) {
      return {ok: false, error: "The selected video changed. Select Download again."};
    }
    const tab = await browser.tabs.get(tabId);
    const options = EmbyDownload.downloadOptions(snapshot, tab.incognito === true);
    const id = await browser.downloads.download(options);
    await rememberDownload({id, title: snapshot.title});
    return {ok: true, id};
  } catch {
    return {ok: false, error: "Download could not start. Check the Save As window, your Emby login, and server connection."};
  } finally {
    inFlight.delete(tabId);
  }
}

async function downloadSubtitleTrack(tabId, expected, trackIndex, saveAs = true) {
  const snapshot = await snapshotFor(tabId);
  if (snapshot.status !== "ready") return {ok: false, error: snapshot.detail};
  if (!matchesTarget(snapshot, expected)) {
    return {ok: false, error: "The selected video changed. Refresh and try again."};
  }
  const track = (snapshot.subtitles || []).find(item => Number(item.index) === Number(trackIndex));
  if (!track) return {ok: false, error: "Subtitle track is no longer available on this video."};

  const settings = await loadSettings();
  let srtText;
  try {
    srtText = await EmbySubRip.fetchCleanedSubtitle({
      serverAddress: snapshot.serverAddress,
      accessToken: snapshot.accessToken,
      itemId: snapshot.itemId,
      sourceId: snapshot.mediaSourceId,
      track,
      cleanSubRip: settings.cleanSubtitles,
      stripFormattingTags: settings.stripSubtitleTags,
    });
  } catch (err) {
    return {ok: false, error: err?.message || "Could not fetch subtitle from Emby."};
  }

  const tab = await browser.tabs.get(tabId);
  const blob = new Blob([srtText], {type: "application/x-subrip; charset=utf-8"});
  const blobUrl = URL.createObjectURL(blob);
  try {
    const fileName = EmbyDownload.subtitleFilename(snapshot.title, track);
    const id = await browser.downloads.download({
      url: blobUrl,
      filename: fileName,
      saveAs,
      conflictAction: "uniquify",
      incognito: tab.incognito === true,
    });
    await rememberDownload({id, title: `${snapshot.title} (${track.label})`});
    const revokeTimer = setTimeout(() => URL.revokeObjectURL(blobUrl), 60000);
    if (typeof revokeTimer?.unref === "function") revokeTimer.unref();
    return {ok: true, id, fileName};
  } catch {
    URL.revokeObjectURL(blobUrl);
    return {ok: false, error: "Firefox could not save the subtitle file."};
  }
}

async function downloadAllSubtitles(tabId, expected) {
  const snapshot = await snapshotFor(tabId);
  if (snapshot.status !== "ready") return {ok: false, error: snapshot.detail};
  if (!matchesTarget(snapshot, expected)) {
    return {ok: false, error: "The selected video changed. Refresh and try again."};
  }
  const tracks = snapshot.subtitles || [];
  if (!tracks.length) return {ok: false, error: "No text subtitles are listed for this video."};
  let saved = 0;
  for (const track of tracks) {
    const res = await downloadSubtitleTrack(tabId, expected, track.index, false);
    if (res.ok) saved++;
  }
  if (!saved) return {ok: false, error: "None of the text subtitles could be fetched from Emby."};
  return {ok: true, saved, total: tracks.length};
}

function companionFromSettings(settings) {
  if (!settings.companionUrl) throw new Error("Configure a companion server URL in Settings first.");
  return EmbyCompanion.createClient({
    baseUrl: settings.companionUrl,
    apiToken: settings.companionApiToken,
    userId: settings.companionUserId,
  });
}

async function sendToCompanion(tabId, expected, subtitleIndexes = []) {
  const settings = await loadSettings();
  let api;
  try { api = companionFromSettings(settings); } catch (err) { return {ok: false, error: err.message}; }

  const snapshot = await snapshotFor(tabId);
  if (snapshot.status === "ready") {
    if (!matchesTarget(snapshot, expected)) {
      return {ok: false, error: "The selected video changed. Select Send to server again."};
    }
    try {
      const job = await api.enqueueJob({
        itemId: snapshot.itemId,
        sourceId: snapshot.mediaSourceId,
        includeSubtitles: true,
        subtitleIndexes,
        cleanSubtitles: settings.cleanSubtitles,
      });
      return {ok: true, job};
    } catch (err) {
      return {ok: false, error: err?.message || "Companion server refused the job."};
    }
  }
  if (snapshot.batchEligible && expected?.itemId === snapshot.itemId) {
    try {
      const batch = await api.enqueueBatch({
        containerId: snapshot.itemId,
        includeSubtitles: true,
        cleanSubtitles: settings.cleanSubtitles,
      });
      return {ok: true, batch};
    } catch (err) {
      return {ok: false, error: err?.message || "Companion server could not queue the season."};
    }
  }
  return {ok: false, error: snapshot.detail || "No video or season is selected."};
}

browser.runtime.onMessage.addListener((message, sender) => {
  const ownPage = sender.url?.startsWith(browser.runtime.getURL(""));
  const embyPage = sender.tab && sender.frameId === 0 &&
    sender.url?.startsWith("https://app.emby.media/");
  if (sender.id !== browser.runtime.id || (!ownPage && !embyPage)) return undefined;

  const tabId = ownPage ? message.tabId : sender.tab?.id;

  if (message.type === "STATUS") {
    return Promise.all([snapshotFor(tabId), loadSettings()]).then(([snap, settings]) => ({
      ...EmbyDownload.publicSnapshot(snap),
      companionConfigured: Boolean(settings.companionUrl),
      theme: settings.theme,
    }));
  }

  if (message.type === "DOWNLOAD") return startDownload(tabId, message.expected);

  if (message.type === "SUBTITLE") {
    return downloadSubtitleTrack(tabId, message.expected, message.trackIndex, message.saveAs !== false);
  }

  if (message.type === "SUBTITLES_ALL") {
    return downloadAllSubtitles(tabId, message.expected);
  }

  if (message.type === "CHUNKS") {
    return (async () => {
      const snapshot = await snapshotFor(tabId);
      if (snapshot.status !== "ready") return {ok: false, error: snapshot.detail};
      if (!matchesTarget(snapshot, message.expected)) {
        return {ok: false, error: "The video changed. Select Fetch chunks again."};
      }
      const query = new URLSearchParams({
        tab: String(tabId),
        item: snapshot.itemId,
        source: snapshot.mediaSourceId,
        context: snapshot.context || "playback",
        server: snapshot.serverId || "",
      });
      const jobTab = await browser.tabs.create({url: browser.runtime.getURL(`chunk.html?${query}`)});
      return {ok: true, tabId: jobTab.id};
    })();
  }

  if (message.type === "SEND_TO_SERVER") {
    return sendToCompanion(tabId, message.expected, Array.isArray(message.subtitleIndexes) ? message.subtitleIndexes : []);
  }

  if (ownPage && sender.url?.startsWith(browser.runtime.getURL("chunk.html")) && message.type === "CHUNK_SOURCE") {
    return (async () => {
      const snapshot = await snapshotFor(message.tabId);
      if (snapshot.status !== "ready") return {ok: false, error: snapshot.detail};
      if (!matchesTarget(snapshot, message.expected)) {
        return {ok: false, error: "The video changed. Return to Emby and select Fetch chunks again."};
      }
      const settings = await loadSettings();
      return {ok: true, snapshot, settings: publicSettings(settings)};
    })();
  }

  if (ownPage && sender.url?.startsWith(browser.runtime.getURL("chunk.html")) && message.type === "CHUNK_SAVED") {
    return browser.downloads.search({id: message.id}).then(async ([entry]) => {
      if (!entry?.url.startsWith(`blob:${browser.runtime.getURL("")}`)) return {ok: false};
      await rememberDownload({id: entry.id, title: String(message.title || "Chunk download").slice(0, 500)});
      return {ok: true};
    });
  }

  if (ownPage && message.type === "RECENT") return recentDownloads();

  if (ownPage && message.type === "CONTROL") {
    return (async () => {
      const {downloads = []} = await browser.storage.session.get("downloads");
      if (!downloads.some(entry => entry.id === message.id)) return {ok: false};
      const actions = {
        pause: browser.downloads.pause,
        resume: browser.downloads.resume,
        cancel: browser.downloads.cancel,
      };
      if (!Object.hasOwn(actions, message.action)) return {ok: false};
      try {
        await actions[message.action](message.id);
        return {ok: true};
      } catch {
        return {ok: false, error: "Firefox could not change this download. Check Firefox Downloads."};
      }
    })();
  }

  if (ownPage && message.type === "GET_SETTINGS") {
    return loadSettings().then(publicSettings);
  }

  if (ownPage && message.type === "SAVE_SETTINGS") {
    return saveSettings(message.settings || {}).then(publicSettings);
  }

  if (ownPage && message.type === "SERVER_STATUS") {
    return (async () => {
      const settings = await loadSettings();
      if (!settings.companionUrl) return {configured: false};
      try {
        const api = companionFromSettings(settings);
        const [health, session, jobs] = await Promise.all([
          api.health(),
          api.sessionStatus().catch(() => ({connected: false})),
          api.listJobs().catch(() => []),
        ]);
        return {configured: true, reachable: true, health, session, jobs};
      } catch (err) {
        return {configured: true, reachable: false, error: err?.message || "Could not reach companion server."};
      }
    })();
  }

  if (ownPage && message.type === "SERVER_JOB_CONTROL") {
    return (async () => {
      const settings = await loadSettings();
      try {
        const api = companionFromSettings(settings);
        if (message.action === "remove") {
          await api.removeJob(message.jobId, Boolean(message.deleteFiles));
        } else {
          await api.controlJob(message.jobId, message.action);
        }
        return {ok: true};
      } catch (err) {
        return {ok: false, error: err?.message || "Companion server could not update this job."};
      }
    })();
  }

  return undefined;
});
