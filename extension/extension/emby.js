/* Serialized into Emby's page (MAIN world). Strictly read-only: reads active
 * playback or the loaded details controller without ever starting playback. */
async function readEmbyPlayback() {
  const idle = {status: "idle", detail: "Open a movie or episode details page, or start a video."};
  if (!document.documentElement.hasAttribute("data-appversion") || typeof window.require !== "function") {
    return {status: "unavailable", detail: "Open the Emby web app and select a movie or episode."};
  }
  const textSubCodecs = new Set(["srt", "subrip", "vtt", "webvtt", "ass", "ssa", "smi", "sami", "mov_text", "ttml", "txt"]);
  const credParams = new Set(["api_key", "apikey", "x-emby-token", "access_token", "accesstoken", "token"]);

  function sanitizeDeliveryUrl(raw) {
    if (typeof raw !== "string" || !raw.startsWith("/") || raw.startsWith("//")) return "";
    const qIdx = raw.indexOf("?");
    const basePath = qIdx === -1 ? raw : raw.slice(0, qIdx);
    if (qIdx === -1) return basePath;
    const kept = raw.slice(qIdx + 1).split("&").filter(part => {
      if (!part) return false;
      const eq = part.indexOf("=");
      return !credParams.has((eq === -1 ? part : part.slice(0, eq)).toLowerCase());
    });
    return kept.length ? `${basePath}?${kept.join("&")}` : basePath;
  }

  function extractSubtitles(source) {
    const streams = Array.isArray(source?.MediaStreams) ? source.MediaStreams : [];
    const defaultIdx = Number.isInteger(source?.DefaultSubtitleStreamIndex) ? source.DefaultSubtitleStreamIndex : -1;
    let pictures = 0;
    const raw = [];
    for (const stream of streams) {
      if (!stream || stream.Type !== "Subtitle") continue;
      const codec = String(stream.Codec || "").toLowerCase();
      const isText = typeof stream.IsTextSubtitleStream === "boolean"
        ? stream.IsTextSubtitleStream
        : textSubCodecs.has(codec);
      if (!isText) { pictures++; continue; }
      const idx = Number(stream.Index);
      if (!Number.isInteger(idx) || idx < 0) continue;
      const lang = String(stream.Language || "").toLowerCase().trim();
      const validLang = /^[a-z]{2,3}(-[a-z0-9]{2,8})?$/.test(lang) && lang !== "und" ? lang : "";
      let langName = "";
      if (validLang && typeof Intl !== "undefined" && typeof Intl.DisplayNames === "function") {
        try { langName = new Intl.DisplayNames(["en"], {type: "language"}).of(validLang) || ""; } catch {}
      }
      const display = langName || String(stream.DisplayTitle || "").slice(0, 40) || `Subtitles ${idx + 1}`;
      const forced = Boolean(stream.IsForced);
      const baseLabel = forced ? `${display} (forced)` : display;
      const extraTitle = String(stream.Title || "").trim().slice(0, 28);
      raw.push({
        track: {
          index: idx,
          language: validLang,
          label: baseLabel,
          codec,
          default: Boolean(stream.IsDefault) || idx === defaultIdx,
          forced,
          external: Boolean(stream.IsExternal),
          deliveryUrl: sanitizeDeliveryUrl(stream.DeliveryUrl),
        },
        extraTitle: extraTitle && extraTitle.toLowerCase() !== display.toLowerCase() &&
          extraTitle.toLowerCase() !== baseLabel.toLowerCase() ? extraTitle : "",
      });
      if (raw.length >= 64) break;
    }
    const counts = new Map();
    for (const entry of raw) counts.set(entry.track.label, (counts.get(entry.track.label) || 0) + 1);
    const subtitles = raw.map(entry => {
      if ((counts.get(entry.track.label) || 0) > 1 && entry.extraTitle) {
        return {...entry.track, label: `${entry.track.label} - ${entry.extraTitle}`};
      }
      return entry.track;
    });
    return {subtitles, pictureSubtitleCount: pictures};
  }

  let timer;
  try {
    const modules = await Promise.race([
      new Promise((resolve, reject) => {
        const pending = window.require(["playbackManager", "connectionManager"], (...values) => resolve(values), reject);
        if (pending && typeof pending.then === "function") pending.then(resolve, reject);
      }),
      new Promise((_, reject) => { timer = setTimeout(() => reject(new Error("timeout")), 4000); }),
    ]);
    const manager = modules[0]?.default || modules[0];
    const connection = modules[1]?.default || modules[1];
    if (!manager || typeof manager.getCurrentPlayer !== "function") {
      return {status: "unavailable", detail: "This Emby player version is not supported."};
    }
    const player = manager.getCurrentPlayer();
    const detailsView = [...document.querySelectorAll(".itemView")].reverse().find(view =>
      !view.closest(".hide, [hidden]") && view.getClientRects().length && !view.controller?.paused);
    const controller = detailsView?.controller;
    let item, source, api;
    const context = detailsView ? "details" : "playback";

    if (detailsView) {
      item = controller?.currentItem;
      if (!item?.Id) return {...idle, detail: "Emby is loading this video's details. Try again in a moment."};
      if (item.IsFolder || ["Series", "Season", "BoxSet", "Folder"].includes(item.Type)) {
        const isBatch = ["Series", "Season"].includes(item.Type);
        return {
          status: "idle",
          context: "details",
          itemId: String(item.Id),
          itemType: String(item.Type || ""),
          title: item.Name || "Selected container",
          serverId: String((controller.getApiClient?.() || connection?.getApiClient(item) || window.ApiClient)?.serverId?.() || item.ServerId || ""),
          batchEligible: isBatch,
          detail: isBatch
            ? "Open an individual episode to download in Firefox, or queue the full season on your companion server."
            : "Open an individual movie or episode to download it.",
        };
      }
      if (item.MediaType !== "Video") return idle;
      const versions = controller._currentPlaybackMediaSources || item.MediaSources || [];
      const selectedId = detailsView.querySelector(".selectSource")?.value;
      source = selectedId ? versions.find(version => String(version.Id) === selectedId) : versions[0];
      if (!source) return {...idle, detail: "Emby is loading available versions. Try again in a moment."};
      api = controller.getApiClient?.() || connection?.getApiClient(item) || window.ApiClient;
    } else {
      item = player && manager.currentItem(player);
      source = player && manager.currentMediaSource(player) || {};
      if (item && !player.isLocalPlayer) {
        return {status: "unsupported", detail: "Open the video's details or play it in this browser to download it."};
      }
      api = item && (connection?.getApiClient(item) || window.ApiClient);
    }

    if (!item || !item.Id) return idle;
    if ((source.MediaType || item.MediaType) !== "Video") return idle;

    const title = item.Type === "Episode" ? [
      item.SeriesName,
      `${item.ParentIndexNumber != null ? `S${String(item.ParentIndexNumber).padStart(2, "0")}` : ""}${item.IndexNumber != null ? `E${String(item.IndexNumber).padStart(2, "0")}` : ""}`,
      item.Name,
    ].filter(Boolean).join(" - ") : item.Name || "Emby video";

    const {subtitles, pictureSubtitleCount} = extractSubtitles(source);
    const base = {
      title,
      itemId: String(item.Id),
      itemType: String(item.Type || "Video"),
      mediaSourceId: source.Id ? String(source.Id) : "",
      context,
      serverId: String(api?.serverId?.() || item.ServerId || ""),
      container: source.Container || item.Container || "",
      size: source.Size || item.Size || 0,
      subtitles,
      pictureSubtitleCount,
      batchEligible: false,
    };

    if (source.IsInfiniteStream || ["TvChannel", "Program", "EpgChannel"].includes(item.Type)) {
      return {...base, status: "unsupported", detail: "Live TV cannot be saved as a complete original file."};
    }
    if (!api || typeof api.getUrl !== "function") {
      return {...base, status: "unavailable", detail: "The Emby server connection is not ready."};
    }
    const accessToken = api.accessToken();
    if (!accessToken) return {...base, status: "unavailable", detail: "Sign in to your Emby server again."};

    const playSessionId = Array.from(crypto.getRandomValues(new Uint8Array(16)),
      byte => byte.toString(16).padStart(2, "0")).join("");
    const originalUrl = api.getUrl(`Videos/${encodeURIComponent(item.Id)}/stream`, {
      Static: true,
      MediaSourceId: source.Id || undefined,
      PlaySessionId: playSessionId,
      DeviceId: api.deviceId?.(),
      UserId: api.getCurrentUserId?.(),
      Container: base.container || undefined,
    });

    return {
      ...base,
      status: "ready",
      detail: context === "details"
        ? "Ready from details page without starting playback."
        : "Downloads in parallel while playback continues.",
      serverAddress: api.serverAddress(),
      downloadUrl: originalUrl,
      chunkRecipe: {kind: "range", url: originalUrl},
      accessToken,
    };
  } catch {
    return {status: "unavailable", detail: "Emby is still loading. Wait for the page or player to finish."};
  } finally {
    clearTimeout(timer);
  }
}
