"use strict";

const els = {
  themeToggle: document.getElementById("theme-toggle"),
  themeLabel: document.getElementById("theme-label"),
  tabs: [...document.querySelectorAll('[role="tab"]')],
  panels: [...document.querySelectorAll('[role="tabpanel"]')],
  message: document.getElementById("message"),
  targetLabel: document.getElementById("target-label"),
  title: document.getElementById("title"),
  detail: document.getElementById("detail"),
  metadata: document.getElementById("metadata"),
  downloadBtn: document.getElementById("download"),
  chunksBtn: document.getElementById("chunks"),
  sendServerBtn: document.getElementById("send-server"),
  chunkDetail: document.getElementById("chunk-detail"),
  subtitlesSection: document.getElementById("subtitles-section"),
  subtitleList: document.getElementById("subtitle-list"),
  pictureSubNote: document.getElementById("picture-sub-note"),
  downloadAllSubs: document.getElementById("download-all-subs"),
  recentSection: document.getElementById("recent-section"),
  recent: document.getElementById("recent"),
  serverEmpty: document.getElementById("server-empty"),
  serverConnected: document.getElementById("server-connected"),
  serverStateText: document.getElementById("server-state-text"),
  serverJobsEmpty: document.getElementById("server-jobs-empty"),
  serverJobs: document.getElementById("server-jobs"),
  goSettings: document.getElementById("go-settings"),
  refreshServer: document.getElementById("refresh-server"),
  settingsForm: document.getElementById("settings-form"),
  companionUrl: document.getElementById("companion-url"),
  companionToken: document.getElementById("companion-token"),
  companionUser: document.getElementById("companion-user"),
  cleanSubtitles: document.getElementById("clean-subtitles"),
  stripTags: document.getElementById("strip-tags"),
  testServerBtn: document.getElementById("test-server"),
};

let tabId;
let current = null;
let currentSettings = null;
let activeTabName = "video";
let busy = false;
let refreshing = false;

function formatBytes(value) {
  if (!value || value <= 0 || !Number.isFinite(value)) return "";
  if (value >= 1073741824) return `${(value / 1073741824).toFixed(2)} GB`;
  if (value >= 1048576) return `${(value / 1048576).toFixed(1)} MB`;
  return `${Math.max(1, Math.round(value / 1024))} KB`;
}

function showMessage(text, isError = false) {
  els.message.textContent = text;
  els.message.hidden = false;
  els.message.classList.toggle("error", isError);
}

function clearMessage() {
  els.message.hidden = true;
}

function applyTheme(theme) {
  const mode = theme === "light" ? "light" : "dark";
  document.documentElement.dataset.theme = mode;
  els.themeLabel.textContent = mode === "dark" ? "Light" : "Dark";
}

function selectTab(name) {
  activeTabName = name;
  for (const tab of els.tabs) {
    const selected = tab.id === `tab-${name}`;
    tab.setAttribute("aria-selected", String(selected));
    tab.tabIndex = selected ? 0 : -1;
  }
  for (const panel of els.panels) {
    panel.hidden = panel.id !== `panel-${name}`;
  }
  clearMessage();
  if (name === "server") refreshServer();
}

for (const tab of els.tabs) {
  tab.addEventListener("click", () => selectTab(tab.id.replace("tab-", "")));
  tab.addEventListener("keydown", event => {
    const idx = els.tabs.indexOf(tab);
    if (event.key === "ArrowRight") {
      const next = els.tabs[(idx + 1) % els.tabs.length];
      next.focus();
      selectTab(next.id.replace("tab-", ""));
    } else if (event.key === "ArrowLeft") {
      const prev = els.tabs[(idx - 1 + els.tabs.length) % els.tabs.length];
      prev.focus();
      selectTab(prev.id.replace("tab-", ""));
    }
  });
}

els.goSettings.addEventListener("click", () => selectTab("settings"));

els.themeToggle.addEventListener("click", async () => {
  const next = document.documentElement.dataset.theme === "dark" ? "light" : "dark";
  applyTheme(next);
  currentSettings = await browser.runtime.sendMessage({type: "SAVE_SETTINGS", settings: {theme: next}});
});

function expectedTarget() {
  return {
    itemId: current?.itemId,
    mediaSourceId: current?.mediaSourceId,
    context: current?.context,
    serverId: current?.serverId,
  };
}

function renderSubtitles(snapshot) {
  const tracks = snapshot?.subtitles || [];
  const pictures = Number(snapshot?.pictureSubtitleCount) || 0;
  if (snapshot?.status !== "ready" || (!tracks.length && !pictures)) {
    els.subtitlesSection.hidden = true;
    return;
  }
  els.subtitlesSection.hidden = false;
  els.downloadAllSubs.hidden = tracks.length === 0;
  if (pictures > 0) {
    els.pictureSubNote.hidden = false;
    els.pictureSubNote.textContent = `${pictures} image-based subtitle track${pictures === 1 ? "" : "s"} (PGS/VobSub) ${pictures === 1 ? "remains" : "remain"} embedded inside the original video file.`;
  } else {
    els.pictureSubNote.hidden = true;
  }

  if (els.subtitleList.contains(document.activeElement)) return;
  els.subtitleList.replaceChildren();

  for (const track of tracks) {
    const li = document.createElement("li");
    li.className = "sub-row";

    const info = document.createElement("div");
    info.className = "sub-info";
    const labelEl = document.createElement("div");
    labelEl.className = "sub-label";
    labelEl.dir = "auto";
    labelEl.textContent = track.label;

    const tags = [
      track.codec ? track.codec.toUpperCase() : "SRT",
      track.default ? "Default" : "",
      track.external ? "External" : "Embedded",
    ].filter(Boolean).join(" / ");
    const metaEl = document.createElement("div");
    metaEl.className = "sub-meta";
    metaEl.textContent = tags;
    info.append(labelEl, metaEl);

    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "btn compact";
    btn.textContent = "Save .srt";
    btn.addEventListener("click", async () => {
      btn.disabled = true;
      btn.textContent = "Saving...";
      try {
        const result = await browser.runtime.sendMessage({
          type: "SUBTITLE",
          tabId,
          expected: expectedTarget(),
          trackIndex: track.index,
        });
        showMessage(result?.ok ? `Saved subtitle ${result.fileName}.` : result?.error || "Subtitle download failed.", !result?.ok);
      } catch {
        showMessage("Could not save subtitle. Reload Emby and try again.", true);
      } finally {
        btn.disabled = false;
        btn.textContent = "Save .srt";
      }
    });

    li.append(info, btn);
    els.subtitleList.append(li);
  }
}

function renderDownloads(entries) {
  els.recentSection.hidden = entries.length === 0;
  if (els.recent.contains(document.activeElement)) return;
  els.recent.replaceChildren();

  for (const entry of entries) {
    const row = document.createElement("div");
    row.className = "entry";
    const name = document.createElement("div");
    name.className = "entry-title";
    name.dir = "auto";
    name.textContent = entry.title;

    const status = document.createElement("div");
    status.className = "entry-status";
    status.textContent = entry.state === "complete"
      ? "Saved"
      : entry.state === "interrupted"
        ? entry.error || "Interrupted"
        : `${entry.paused ? "Paused" : "Downloading"}: ${formatBytes(entry.bytesReceived) || "Starting"}${formatBytes(entry.totalBytes) ? ` of ${formatBytes(entry.totalBytes)}` : ""}`;
    row.append(name, status);

    if (entry.state === "in_progress") {
      const progress = document.createElement("progress");
      progress.setAttribute("aria-label", `Download progress for ${entry.title}`);
      if (entry.totalBytes > 0) {
        progress.max = entry.totalBytes;
        progress.value = entry.bytesReceived;
      }
      const controls = document.createElement("div");
      controls.className = "controls";
      for (const [action, label] of [[entry.paused ? "resume" : "pause", entry.paused ? "Resume" : "Pause"], ["cancel", "Cancel"]]) {
        const control = document.createElement("button");
        control.type = "button";
        control.className = "btn compact";
        control.textContent = label;
        control.addEventListener("click", async () => {
          control.disabled = true;
          const result = await browser.runtime.sendMessage({type: "CONTROL", action, id: entry.id});
          if (!result?.ok) showMessage(result?.error || "Could not change the download.", true);
          control.blur();
          refresh();
        });
        controls.append(control);
      }
      row.append(progress, controls);
    }
    els.recent.append(row);
  }
}

function renderServerJobs(jobs) {
  els.serverJobsEmpty.hidden = jobs.length > 0;
  if (els.serverJobs.contains(document.activeElement)) return;
  els.serverJobs.replaceChildren();

  for (const job of jobs) {
    const row = document.createElement("div");
    row.className = "entry";

    const name = document.createElement("div");
    name.className = "entry-title";
    name.dir = "auto";
    name.textContent = job.title;

    const status = document.createElement("div");
    status.className = "entry-status";
    const pct = job.totalBytes > 0 ? `${Math.min(100, Math.round((job.doneBytes / job.totalBytes) * 100))}%` : "";
    const bytesPart = [formatBytes(job.doneBytes), formatBytes(job.totalBytes)].filter(Boolean).join(" of ");
    const subPart = job.savedSubtitles?.length ? `, ${job.savedSubtitles.length} subtitle${job.savedSubtitles.length === 1 ? "" : "s"}` : "";
    status.textContent = [job.state, pct, bytesPart, job.reason].filter(Boolean).join(" | ") + subPart;
    row.append(name, status);

    if (job.state === "RUNNING" || job.state === "QUEUED" || job.state === "PAUSED" || job.state === "WAITING") {
      const progress = document.createElement("progress");
      progress.setAttribute("aria-label", `Server job progress for ${job.title}`);
      if (job.totalBytes > 0) {
        progress.max = job.totalBytes;
        progress.value = job.doneBytes;
      }
      row.append(progress);
    }

    const controls = document.createElement("div");
    controls.className = "controls";
    const actions = [];
    if (job.state === "RUNNING" || job.state === "QUEUED" || job.state === "WAITING") {
      actions.push(["pause", "Pause"], ["cancel", "Cancel"]);
    } else if (job.state === "PAUSED" || job.state === "FAILED") {
      actions.push(["resume", "Resume"], ["cancel", "Cancel"]);
    } else {
      actions.push(["remove", "Clear"]);
    }

    for (const [action, label] of actions) {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "btn compact";
      btn.textContent = label;
      btn.addEventListener("click", async () => {
        btn.disabled = true;
        const result = await browser.runtime.sendMessage({type: "SERVER_JOB_CONTROL", jobId: job.id, action});
        if (!result?.ok) showMessage(result?.error || "Could not update job.", true);
        btn.blur();
        refreshServer();
      });
      controls.append(btn);
    }
    row.append(controls);
    els.serverJobs.append(row);
  }
}

async function refreshServer() {
  const status = await browser.runtime.sendMessage({type: "SERVER_STATUS"});
  if (!status?.configured) {
    els.serverEmpty.hidden = false;
    els.serverConnected.hidden = true;
    return;
  }
  els.serverEmpty.hidden = true;
  els.serverConnected.hidden = false;
  if (!status.reachable) {
    els.serverStateText.textContent = status.error || "Could not reach the companion server. Check Settings and host permission.";
    renderServerJobs([]);
    return;
  }
  const embyConnected = status.session?.connected
    ? `Connected to Emby as ${status.session.userName || status.session.userId}.`
    : "Server reachable, but no Emby session is connected yet. Run POST /api/emby/connect on the server.";
  els.serverStateText.textContent = `Server v${status.health?.version || "2.0.0"}. ${embyConnected}`;
  renderServerJobs(Array.isArray(status.jobs) ? status.jobs : []);
}

async function refresh() {
  if (refreshing) return;
  refreshing = true;
  try {
    if (!busy) {
      current = await browser.runtime.sendMessage({type: "STATUS", tabId});
      if (current?.theme) applyTheme(current.theme);
      const ready = current?.status === "ready";
      const batch = Boolean(current?.batchEligible && current?.companionConfigured);
      els.targetLabel.textContent = batch
        ? "Season or series container"
        : current?.context === "details" ? "Selected video" : "Now playing";
      els.title.textContent = current?.title || "No video selected";
      els.detail.textContent = current?.detail || "Open a movie or episode details page, or start a video.";
      const meta = [current?.container?.toUpperCase(), formatBytes(current?.size)].filter(Boolean).join(" / ");
      els.metadata.textContent = meta;
      els.metadata.hidden = !meta;
      els.downloadBtn.disabled = !ready;
      els.chunksBtn.disabled = !ready;
      els.sendServerBtn.hidden = !current?.companionConfigured;
      els.sendServerBtn.disabled = !ready && !batch;
      els.sendServerBtn.textContent = batch ? "Queue season on server" : "Send to server";
      els.chunkDetail.textContent = current?.chunkDetail || "";
      els.chunkDetail.hidden = !current?.chunkDetail;
      renderSubtitles(current);
    }
    const entries = await browser.runtime.sendMessage({type: "RECENT"});
    renderDownloads(entries || []);
    if (activeTabName === "server") await refreshServer();
  } catch {
    els.detail.textContent = "Reload the Emby tab and try again.";
    els.downloadBtn.disabled = true;
    els.chunksBtn.disabled = true;
    els.sendServerBtn.disabled = true;
  } finally {
    refreshing = false;
  }
}

els.downloadBtn.addEventListener("click", async () => {
  if (busy || current?.status !== "ready") return;
  busy = true;
  els.downloadBtn.disabled = true;
  els.downloadBtn.textContent = "Choose where to save...";
  try {
    const result = await browser.runtime.sendMessage({type: "DOWNLOAD", tabId, expected: expectedTarget()});
    showMessage(result?.ok ? "Download started. Firefox is saving the video." : result?.error || "Could not start the download.", !result?.ok);
  } catch {
    showMessage("Reload the Emby tab and try again.", true);
  } finally {
    busy = false;
    els.downloadBtn.textContent = "Download original video";
    refresh();
  }
});

els.chunksBtn.addEventListener("click", async () => {
  if (current?.status !== "ready") return;
  els.chunksBtn.disabled = true;
  try {
    const result = await browser.runtime.sendMessage({type: "CHUNKS", tabId, expected: expectedTarget()});
    if (!result?.ok) showMessage(result?.error || "Could not open the chunk downloader.", true);
    else window.close();
  } catch {
    showMessage("Reload the Emby tab and try again.", true);
  } finally {
    els.chunksBtn.disabled = false;
  }
});

els.sendServerBtn.addEventListener("click", async () => {
  if (!current?.companionConfigured) return;
  els.sendServerBtn.disabled = true;
  els.sendServerBtn.textContent = "Queueing...";
  try {
    const result = await browser.runtime.sendMessage({type: "SEND_TO_SERVER", tabId, expected: expectedTarget()});
    if (result?.ok) {
      showMessage(result.batch
        ? `Queued ${result.batch.queued} episodes on your companion server.`
        : "Queued on your companion server. Switch to the Server tab for progress.");
    } else {
      showMessage(result?.error || "Companion server refused the request.", true);
    }
  } catch {
    showMessage("Could not reach companion server. Check Settings.", true);
  } finally {
    els.sendServerBtn.textContent = current?.batchEligible ? "Queue season on server" : "Send to server";
    els.sendServerBtn.disabled = false;
  }
});

els.downloadAllSubs.addEventListener("click", async () => {
  if (current?.status !== "ready") return;
  els.downloadAllSubs.disabled = true;
  els.downloadAllSubs.textContent = "Saving...";
  try {
    const result = await browser.runtime.sendMessage({type: "SUBTITLES_ALL", tabId, expected: expectedTarget()});
    showMessage(result?.ok
      ? `Saved ${result.saved} of ${result.total} text subtitles.`
      : result?.error || "Could not download subtitles.", !result?.ok);
  } catch {
    showMessage("Could not download subtitles. Reload Emby and try again.", true);
  } finally {
    els.downloadAllSubs.disabled = false;
    els.downloadAllSubs.textContent = "Download all .srt";
  }
});

els.refreshServer.addEventListener("click", () => refreshServer());

async function loadSettingsForm() {
  currentSettings = await browser.runtime.sendMessage({type: "GET_SETTINGS"});
  applyTheme(currentSettings.theme);
  els.companionUrl.value = currentSettings.companionUrl || "";
  els.companionUser.value = currentSettings.companionUserId || "owner";
  els.companionToken.value = "";
  els.companionToken.placeholder = currentSettings.hasApiToken ? "Saved (leave blank to keep)" : "Matches SERVICE_API_TOKEN";
  els.cleanSubtitles.checked = Boolean(currentSettings.cleanSubtitles);
  els.stripTags.checked = Boolean(currentSettings.stripSubtitleTags);
}

async function requestCompanionPermission(rawUrl) {
  if (!rawUrl.trim()) return true;
  const pattern = EmbyCompanion.hostPattern(rawUrl);
  const already = await browser.permissions.contains({origins: [pattern]});
  if (already) return true;
  return browser.permissions.request({origins: [pattern]});
}

els.settingsForm.addEventListener("submit", async event => {
  event.preventDefault();
  const rawUrl = els.companionUrl.value.trim();
  try {
    if (rawUrl) {
      EmbyCompanion.normalizeBaseUrl(rawUrl);
      const granted = await requestCompanionPermission(rawUrl);
      if (!granted) {
        showMessage("Host access was not granted for the companion server URL.", true);
        return;
      }
    }
    const payload = {
      companionUrl: rawUrl,
      companionUserId: els.companionUser.value.trim() || "owner",
      cleanSubtitles: els.cleanSubtitles.checked,
      stripSubtitleTags: els.stripTags.checked,
    };
    if (els.companionToken.value.trim()) {
      payload.companionApiToken = els.companionToken.value.trim();
    }
    currentSettings = await browser.runtime.sendMessage({type: "SAVE_SETTINGS", settings: payload});
    els.companionToken.value = "";
    els.companionToken.placeholder = currentSettings.hasApiToken ? "Saved (leave blank to keep)" : "Matches SERVICE_API_TOKEN";
    showMessage("Settings saved.");
    refresh();
  } catch (err) {
    showMessage(err?.message || "Invalid settings.", true);
  }
});

els.testServerBtn.addEventListener("click", async () => {
  const rawUrl = els.companionUrl.value.trim();
  if (!rawUrl) {
    showMessage("Enter a companion server URL before testing.", true);
    return;
  }
  els.testServerBtn.disabled = true;
  els.testServerBtn.textContent = "Testing...";
  try {
    const normalized = EmbyCompanion.normalizeBaseUrl(rawUrl);
    const granted = await requestCompanionPermission(normalized);
    if (!granted) {
      showMessage("Host access was not granted for the companion server.", true);
      return;
    }
    const payload = {
      companionUrl: normalized,
      companionUserId: els.companionUser.value.trim() || "owner",
      cleanSubtitles: els.cleanSubtitles.checked,
      stripSubtitleTags: els.stripTags.checked,
    };
    if (els.companionToken.value.trim()) payload.companionApiToken = els.companionToken.value.trim();
    await browser.runtime.sendMessage({type: "SAVE_SETTINGS", settings: payload});
    const status = await browser.runtime.sendMessage({type: "SERVER_STATUS"});
    if (status?.reachable) {
      showMessage(`Connected to companion server v${status.health?.version || "2.0.0"}.`);
    } else {
      showMessage(status?.error || "Could not reach companion server.", true);
    }
  } catch (err) {
    showMessage(err?.message || "Invalid companion server URL.", true);
  } finally {
    els.testServerBtn.disabled = false;
    els.testServerBtn.textContent = "Test connection";
  }
});

(async () => {
  const [tab] = await browser.tabs.query({active: true, currentWindow: true});
  tabId = tab?.id;
  await loadSettingsForm();
  await refresh();
  setInterval(refresh, 2000);
})();
