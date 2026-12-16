(() => {
  "use strict";
  if (document.getElementById("emby-media-downloader-root")) return;

  const host = document.createElement("div");
  host.id = "emby-media-downloader-root";
  const shadow = host.attachShadow({mode: "closed"});

  // Static markup only. Every value coming from Emby is assigned via textContent.
  shadow.innerHTML = `
    <style>
      :host { position:fixed; bottom:88px; right:24px; z-index:2147483647; font-family:system-ui,-apple-system,sans-serif; color-scheme:dark; }
      :host([hidden]) { display:none!important; }
      :host([data-context="details"]) { position:static; display:block; width:100%; margin:12px 0; z-index:auto; }
      .wrap { display:flex; flex-direction:column; align-items:flex-end; gap:8px; }
      :host([data-context="details"]) .wrap { flex-direction:row; flex-wrap:wrap; align-items:center; justify-content:flex-start; }
      :host([data-context="details"]) p { order:4; flex-basis:100%; max-width:100%; }
      button {
        font:600 13px/1.25 system-ui,-apple-system,sans-serif;
        cursor:pointer;
        min-height:40px;
        border-radius:8px;
        padding:9px 15px;
        display:inline-flex;
        align-items:center;
        gap:7px;
        border:1px solid transparent;
        transition:background-color .15s ease, border-color .15s ease;
      }
      @media (prefers-reduced-motion: reduce) { button { transition:none; } }
      #download { color:#061F1E; background:#38C6B6; border-color:#38C6B6; }
      #download:hover:enabled { background:#58D5C7; border-color:#58D5C7; }
      #chunks, #server { background:#1B3038; color:#D8F3EF; border-color:#6A9AA8; }
      #chunks:hover:enabled, #server:hover:enabled { background:#243E48; }
      button:focus-visible { outline:2px solid #A8F5EC; outline-offset:2px; }
      button:disabled { cursor:not-allowed; opacity:.5; }
      button[data-busy] { cursor:wait; }
      button svg { width:16px; height:16px; flex:0 0 auto; }
      p {
        max-width:340px;
        font-size:13px;
        line-height:1.45;
        border-radius:8px;
        background:#142026;
        color:#EFF5F7;
        border:1px solid #6A9AA8;
        padding:10px 14px;
        margin:0;
      }
      [hidden] { display:none!important; }
      @media(max-width:600px) { :host { right:12px; bottom:96px; } }
    </style>
    <div class="wrap">
      <p role="status" aria-live="polite" hidden></p>
      <button id="download" type="button">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
          <path d="M12 3v12m-5-5 5 5 5-5M5 17v4h14v-4"/>
        </svg>
        <span id="download-label">Download video</span>
      </button>
      <button id="chunks" type="button">Fetch chunks</button>
      <button id="server" type="button" hidden>Send to server</button>
    </div>`;

  const downloadBtn = shadow.getElementById("download");
  const chunksBtn = shadow.getElementById("chunks");
  const serverBtn = shadow.getElementById("server");
  const label = shadow.getElementById("download-label");
  const notice = shadow.querySelector("p");

  let current = null;
  let busy = false;
  let pollPending = false;
  let noticeTimer;
  let visibilityFrame;
  let navigationVersion = 0;
  let refreshAgain = false;

  host.hidden = true;
  document.body.append(host);

  function detailsView() {
    return [...document.querySelectorAll(".itemView")].reverse().find(view =>
      !view.closest(".hide, [hidden]") && view.getClientRects().length);
  }

  function visiblyRendered(element) {
    if (!element || !element.isConnected || !element.getClientRects().length) return false;
    for (let node = element; node; node = node.parentElement) {
      if (node.hidden || node.getAttribute("aria-hidden") === "true" ||
          node.classList.contains("hide") || node.classList.contains("videoOsdBottom-hidden")) return false;
      const style = getComputedStyle(node);
      if (style.display === "none" || ["hidden", "collapse"].includes(style.visibility) || Number(style.opacity) === 0) return false;
    }
    return true;
  }

  function controlsVisible() {
    for (const selector of [".videoOsd-belowtransportbuttons", ".videoOsdBottom-maincontrols", ".videoOsdBottom"]) {
      const controls = [...document.querySelectorAll(selector)].filter(element => {
        const view = element.closest(".view");
        return !view || visiblyRendered(view);
      });
      if (controls.length) return controls.some(visiblyRendered);
    }
    return false;
  }

  function syncVisibility() {
    const fullscreen = document.fullscreenElement;
    const detailButtons = current?.context === "details" ? detailsView()?.querySelector(".mainDetailButtons") : null;
    const parent = detailButtons || (fullscreen && fullscreen.tagName !== "VIDEO" ? fullscreen : document.body);
    const context = current?.context || "playback";
    if (host.dataset.context !== context) host.dataset.context = context;
    if (host.parentNode !== parent) parent.append(host);
    const eligible = ["ready", "unsupported"].includes(current?.status) ||
      (current?.batchEligible && current?.companionConfigured);
    const show = !document.hidden && fullscreen?.tagName !== "VIDEO" && eligible && current?.title &&
      (context === "details" ? visiblyRendered(detailButtons) : controlsVisible());
    const hidden = !show;
    if (host.hidden !== hidden) host.hidden = hidden;
  }

  function scheduleVisibility() {
    if (visibilityFrame) return;
    visibilityFrame = requestAnimationFrame(() => { visibilityFrame = null; syncVisibility(); });
  }

  document.addEventListener("fullscreenchange", scheduleVisibility);
  document.addEventListener("video-osd-show", scheduleVisibility);
  document.addEventListener("transitionend", scheduleVisibility);
  new MutationObserver(records => {
    if (records.some(record => record.target !== host && !host.contains(record.target))) scheduleVisibility();
  }).observe(document.body, {
    subtree: true,
    childList: true,
    attributes: true,
    attributeFilter: ["class", "style", "hidden", "aria-hidden"],
  });

  function showNotice(text) {
    notice.textContent = text;
    notice.hidden = false;
    clearTimeout(noticeTimer);
    noticeTimer = setTimeout(() => { notice.hidden = true; }, 8000);
  }

  async function refresh() {
    if (pollPending || busy) { refreshAgain = true; return; }
    if (document.hidden) return;
    pollPending = true;
    const version = navigationVersion;
    try {
      const snapshot = await browser.runtime.sendMessage({type: "STATUS"});
      if (version !== navigationVersion) return;
      current = snapshot;
      const ready = current?.status === "ready";
      const batch = Boolean(current?.batchEligible && current?.companionConfigured);
      downloadBtn.hidden = !ready && batch;
      chunksBtn.hidden = !ready && batch;
      downloadBtn.disabled = !ready;
      chunksBtn.disabled = !ready;
      serverBtn.hidden = !current?.companionConfigured || (!ready && !batch);
      serverBtn.disabled = !ready && !batch;
      serverBtn.textContent = batch ? "Queue season on server" : "Send to server";
      label.textContent = ready ? "Download video" : "Download unavailable";
      downloadBtn.title = current?.detail || "Download the original video";
      chunksBtn.title = current?.chunkDetail || "Fetch original byte-range chunks";
      syncVisibility();
    } catch {
      host.hidden = true;
    } finally {
      pollPending = false;
      if (refreshAgain && !busy) { refreshAgain = false; refresh(); }
    }
  }

  function expectedTarget() {
    return {
      itemId: current.itemId,
      mediaSourceId: current.mediaSourceId,
      context: current.context,
      serverId: current.serverId,
    };
  }

  downloadBtn.addEventListener("click", async event => {
    if (!event.isTrusted || busy || current?.status !== "ready") return;
    event.stopPropagation();
    busy = true;
    downloadBtn.disabled = true;
    downloadBtn.setAttribute("data-busy", "");
    label.textContent = "Choose where to save...";
    try {
      const result = await browser.runtime.sendMessage({type: "DOWNLOAD", expected: expectedTarget()});
      showNotice(result?.ok ? "Download started. Progress is in Firefox Downloads or the toolbar popup." : result?.error || "Download could not start.");
    } catch {
      showNotice("Reload this tab and try again.");
    } finally {
      busy = false;
      downloadBtn.removeAttribute("data-busy");
      label.textContent = "Download video";
      refresh();
    }
  });

  chunksBtn.addEventListener("click", async event => {
    if (!event.isTrusted || current?.status !== "ready") return;
    event.stopPropagation();
    chunksBtn.disabled = true;
    try {
      const result = await browser.runtime.sendMessage({type: "CHUNKS", expected: expectedTarget()});
      if (!result?.ok) showNotice(result?.error || "Could not open the chunk downloader.");
    } catch {
      showNotice("Reload Emby and try again.");
    } finally {
      chunksBtn.disabled = false;
    }
  });

  serverBtn.addEventListener("click", async event => {
    if (!event.isTrusted || !current?.companionConfigured) return;
    event.stopPropagation();
    serverBtn.disabled = true;
    serverBtn.setAttribute("data-busy", "");
    try {
      const result = await browser.runtime.sendMessage({type: "SEND_TO_SERVER", expected: expectedTarget()});
      if (result?.ok) {
        showNotice(result.batch
          ? `Queued ${result.batch.queued} episodes on your companion server.`
          : "Queued on your companion server. Open the extension Server tab for live progress.");
      } else {
        showNotice(result?.error || "Could not send to companion server.");
      }
    } catch {
      showNotice("Could not reach the extension background script. Reload and retry.");
    } finally {
      serverBtn.disabled = false;
      serverBtn.removeAttribute("data-busy");
    }
  });

  function targetChanged() {
    navigationVersion++;
    current = null;
    host.hidden = true;
    refresh();
  }

  window.addEventListener("hashchange", targetChanged);
  document.addEventListener("viewshow", targetChanged);
  document.addEventListener("viewbeforehide", targetChanged);
  document.addEventListener("change", event => {
    if (event.target.matches?.(".itemView .selectSource")) targetChanged();
  });
  document.addEventListener("visibilitychange", () => { scheduleVisibility(); refresh(); });
  setInterval(refresh, 2000);
  refresh();
})();
