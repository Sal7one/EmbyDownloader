/* Strict SubRip (.srt) normalizer and 3-tier Emby subtitle fetcher. */
globalThis.EmbySubRip = (() => {
  "use strict";

  const PART = "(?:(\\d+):)?(\\d{1,2}):(\\d{1,2})[,.](\\d{1,3})";
  const TIMING = new RegExp(`^\\s*${PART}\\s*-->\\s*${PART}`);
  const NUMBER_ONLY = /^\s*\d+\s*$/;
  const HTML_TAGS = /<[^>]+>/g;
  const ASS_TAGS = /\{\\[^}]+\}/g;
  const MAX_SUBTITLE_BYTES = 8 * 1024 * 1024;

  function toMillis(match, offset) {
    const hours = match[offset] ? Number(match[offset]) : 0;
    const minutes = Number(match[offset + 1]);
    const seconds = Number(match[offset + 2]);
    const ms = Number(String(match[offset + 3]).padEnd(3, "0").slice(0, 3));
    return ((hours * 60 + minutes) * 60 + seconds) * 1000 + ms;
  }

  function formatStamp(ms) {
    const h = Math.floor(ms / 3600000);
    const m = Math.floor((ms / 60000) % 60);
    const s = Math.floor((ms / 1000) % 60);
    const rem = ms % 1000;
    return `${String(h).padStart(2, "0")}:${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")},${String(rem).padStart(3, "0")}`;
  }

  function clean(text, {stripFormattingTags = false} = {}) {
    const normalized = String(text || "").replace(/^\uFEFF/, "").replace(/\r\n/g, "\n").replace(/\r/g, "\n");
    const lines = normalized.split("\n");
    const out = [];
    let count = 0;
    let i = 0;
    while (i < lines.length) {
      const timing = TIMING.exec(lines[i]);
      if (!timing) { i++; continue; }
      const start = toMillis(timing, 1);
      const end = toMillis(timing, 5);
      i++;
      const body = [];
      while (i < lines.length && !TIMING.test(lines[i])) {
        body.push(lines[i]);
        i++;
      }
      // Drop the cue index line that sits immediately above the next cue's timestamp.
      if (i < lines.length && body.length > 0 && NUMBER_ONLY.test(body[body.length - 1])) {
        body.pop();
      }
      const cleanedLines = body.map(line => {
        let value = line.trimEnd();
        if (stripFormattingTags) {
          value = value.replace(HTML_TAGS, "").replace(ASS_TAGS, "").trimEnd();
        }
        return value;
      }).filter(line => line.trim().length > 0);
      if (!cleanedLines.length || end <= start) continue;
      count++;
      out.push(`${count}\n${formatStamp(start)} --> ${formatStamp(end)}\n${cleanedLines.join("\n")}\n`);
    }
    return out.length ? `${out.join("\n")}\n` : "";
  }

  /**
   * Builds Emby's 3-tier subtitle URL candidates confined to the exact server origin,
   * never embedding credentials in query strings.
   */
  function candidateUrls(serverAddress, itemId, sourceId, track) {
    const server = new URL(serverAddress);
    if (!["http:", "https:"].includes(server.protocol)) throw new Error("Unsupported Emby server address.");
    const basePrefix = server.pathname.replace(/\/+$/, "");
    const encItem = encodeURIComponent(String(itemId));
    const encSource = encodeURIComponent(String(sourceId));
    const idx = Number(track.index);
    if (!Number.isInteger(idx) || idx < 0) throw new Error("Invalid subtitle track index.");

    const directPath = `${basePrefix}/Videos/${encItem}/${encSource}/Subtitles/${idx}/Stream.srt`;
    const withStartPath = `${basePrefix}/Videos/${encItem}/${encSource}/Subtitles/${idx}/0/Stream.srt`;
    const list = [
      new URL(directPath, server.origin).href,
      new URL(withStartPath, server.origin).href,
    ];

    if (typeof track.deliveryUrl === "string" && track.deliveryUrl.startsWith("/") && !track.deliveryUrl.startsWith("//")) {
      const sanitizedPath = globalThis.EmbyDownload?.withoutTokenPath(track.deliveryUrl) || track.deliveryUrl;
      const route = sanitizedPath.split("?")[0].toLowerCase();
      if (route.endsWith(".srt") || route.endsWith(".vtt")) {
        const delivery = new URL(sanitizedPath.startsWith(basePrefix) ? sanitizedPath : `${basePrefix}${sanitizedPath}`, server.origin);
        if (delivery.origin === server.origin && !list.includes(delivery.href)) {
          list.push(delivery.href);
        }
      }
    }
    return list;
  }

  async function fetchCleanedSubtitle({
    serverAddress,
    accessToken,
    itemId,
    sourceId,
    track,
    cleanSubRip = true,
    stripFormattingTags = false,
    fetcher = (...args) => fetch(...args),
  }) {
    if (typeof accessToken !== "string" || !accessToken || /[\r\n]/.test(accessToken)) {
      throw new Error("Sign in to your Emby server again.");
    }
    const urls = candidateUrls(serverAddress, itemId, sourceId, track);
    let lastStatus = 0;
    for (const url of urls) {
      let response;
      try {
        response = await fetcher(url, {
          headers: {"X-Emby-Token": accessToken, Accept: "text/plain, application/x-subrip, text/vtt, */*"},
          redirect: "error",
          credentials: "omit",
          cache: "no-store",
        });
      } catch {
        continue;
      }
      lastStatus = response.status;
      if (response.status === 401) throw new Error("Your Emby session expired. Sign in again and retry.");
      if (!response.ok) continue;
      const rawText = await response.text();
      if (!rawText || rawText.length > MAX_SUBTITLE_BYTES) continue;
      if (!cleanSubRip) return rawText;
      const cleaned = clean(rawText, {stripFormattingTags});
      return cleaned || rawText;
    }
    if (lastStatus === 403) throw new Error("The server refused access to this subtitle track.");
    throw new Error("Could not fetch this subtitle track from Emby.");
  }

  return {clean, candidateUrls, fetchCleanedSubtitle};
})();
